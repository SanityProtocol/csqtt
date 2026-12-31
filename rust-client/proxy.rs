//! Card p3-proxy-core («Только прокси»): the third front end, in the place of the phone's TUN. Another VPN app holds the
//! phone's VPN and has this SOCKS5 port on 127.0.0.1 as its last server. What it asks for becomes packets with the session's
//! tunnel address and goes the phone's own road: the dispatcher's dispatch, so the domain and address rules, the owner's
//! forced one and the resting tunnel's wake work as with a TUN. The answers come out of the same inbound queue.
//!
//! stdin: `PROXY|<port>|<dns>[,<dns>]`, sent where the app would start or rebuild its VPN interface: the first opens the port,
//! a later one brings a new DNS or another port, the same one again changes nothing. → `PROXY {"listening":N}`,
//! `{"error":"port_busy"}`; `{"client":true}` once a run, at the first good login.
//!
//! TCP: a stack for each connection (stack.rs). UDP: headers written and read by hand, one tunnel port for each association,
//! answers taken from any sender. IPv4 only, as the tunnel is.
use crate::{
    direct_relay::build_udp_packet,
    dispatcher::Dispatcher,
    events::Events,
    ip_fragments::ipv4_fragment,
    stack::{LOCAL_BUFFER, QUEUE, Quiet, RECEIVE_BUFFER, Road, Rules, Stack, tcp_ends},
    stats::Stats,
};
use arc_swap::ArcSwap;
use std::{
    collections::HashMap,
    io::ErrorKind,
    net::{Ipv4Addr, SocketAddr, SocketAddrV4},
    sync::{
        Arc, Mutex, MutexGuard, PoisonError,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant},
};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::{TcpListener, TcpStream, UdpSocket},
    sync::{Semaphore, mpsc},
    time::{timeout, timeout_at},
};
use tokio_util::sync::CancellationToken;

/// The password comes in this variable, never in argv or on stdin (stdin lines go to «Логи»).
pub const PASSWORD_ENV: &str = "CSQTT_PROXY_PASSWORD";
const LOGIN: &[u8] = b"csqtt";

const LOGIN_TIMEOUT: Duration = Duration::from_secs(5);
/// The name and the target's answer together.
const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const NAME_TIMEOUT: Duration = Duration::from_secs(2);
/// A connection one side has closed ends after this long with no byte.
const HALF_CLOSED: Duration = Duration::from_secs(120);

const MAX_CONNECTIONS: usize = 512;
const MAX_ASSOCIATIONS: usize = 256;
const MAX_LOGINS: usize = 64;
/// Files the process asks for, and those of them left to the run itself (its streams, up to 100, are one each).
const FILES: usize = 2048;
const RUN_FILES: usize = 256;

/// Up to where the core's own connections begin (dial.rs).
const PORTS: std::ops::Range<u16> = 1024..61_000;
const RULES: Rules =
    Rules { quiet: Quiet::Stays(HALF_CLOSED), receive: RECEIVE_BUFFER, send: 128 * 1024, mends: true };
/// The first connections open at once have more room: a long way carries more with it. Not all of them: an app that opened
/// [MAX_CONNECTIONS] downloads and read none would hold half a gigabyte.
const ROOMY: Rules = Rules { receive: 1024 * 1024, send: 512 * 1024, ..RULES };
const MAX_ROOMY: usize = 64;
/// Packets on their way to the one that dispatches them. A full queue makes a connection wait.
const UPLINK: usize = 128;
/// Of a UDP datagram, in a packet of the TUN's default 1500 bytes.
const MAX_DATAGRAM: usize = 1500 - 28;
/// Names an association asked for, and how long an answer holds: each of its datagrams may carry one.
const MAX_NAMES: usize = 16;
const NAME_HOLDS: Duration = Duration::from_secs(300);

const DONE: u8 = 0;
const FAILED: u8 = 1;
const NOT_ALLOWED: u8 = 2;
const NO_ANSWER: u8 = 4;
const REFUSED: u8 = 5;
const NO_SUCH_COMMAND: u8 = 7;
const NO_SUCH_ADDRESS: u8 = 8;

/// The tunnel as the last `PROXY` line found it.
struct Way {
    tunnel: Ipv4Addr,
    resolvers: Vec<Ipv4Addr>,
}

struct Connection {
    id: u64,
    target: SocketAddrV4,
    answers: mpsc::Sender<Vec<u8>>,
}

enum Datagrams {
    /// The association's local socket, connected to the app's from its first datagram on.
    Association(Arc<UdpSocket>),
    /// A question to a resolver.
    Question(SocketAddrV4, mpsc::Sender<Vec<u8>>),
}

/// Who holds a tunnel port.
#[derive(Default)]
struct Table {
    tcp: HashMap<u16, Connection>,
    udp: HashMap<u16, (u64, Datagrams)>,
    last_id: u64,
}

impl Table {
    fn id(&mut self) -> u64 {
        self.last_id += 1;
        self.last_id
    }
}

fn free_port<T>(held: &HashMap<u16, T>) -> u16 {
    loop {
        let port = rand::random_range(PORTS);
        if !held.contains_key(&port) {
            return port;
        }
    }
}

/// Gives the tunnel port up however its task ends; not one that is another's by now.
struct Held<'a> {
    proxy: &'a Proxy,
    tcp: bool,
    port: u16,
    id: u64,
}

impl Drop for Held<'_> {
    fn drop(&mut self) {
        let mut table = self.proxy.table();
        if self.tcp {
            if table.tcp.get(&self.port).is_some_and(|held| held.id == self.id) {
                table.tcp.remove(&self.port);
            }
        } else if table.udp.get(&self.port).is_some_and(|held| held.0 == self.id) {
            table.udp.remove(&self.port);
        }
    }
}

/// A connection's packets go to the one uplink task: the streams' counters have one writer (M-32).
struct Uplink(mpsc::Sender<Vec<u8>>);

impl Road for Uplink {
    async fn send(&self, packets: &mut Vec<Vec<u8>>) {
        for packet in packets.drain(..) {
            let _ = self.0.send(packet).await;
        }
    }

    /// A new tunnel address takes the connections out of the table, which ends each ([Proxy::command]).
    fn stands(&self) -> bool {
        true
    }
}

/// Where a client wants to.
#[derive(Debug, PartialEq, Eq)]
enum Host {
    Address(Ipv4Addr),
    Name(String),
    /// an IPv6 address
    None,
}

pub struct Proxy {
    password: String,
    events: Events,
    way: ArcSwap<Way>,
    table: Mutex<Table>,
    up: mpsc::Sender<Vec<u8>>,
    /// The uplink task's end, until it takes it.
    packets: Mutex<Option<mpsc::Receiver<Vec<u8>>>>,
    /// The open port and what closes it.
    port: Mutex<Option<(u16, CancellationToken)>>,
    visitors: Arc<Semaphore>,
    connections: Semaphore,
    /// The places with [ROOMY], among the connections'.
    roomy: Semaphore,
    associations: Semaphore,
    /// A client has logged in in this run.
    known: AtomicBool,
    full_said: Mutex<Option<Instant>>,
    /// tests: the target, in the workers' place
    #[cfg(test)]
    tap: std::sync::OnceLock<mpsc::UnboundedSender<Vec<u8>>>,
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

impl Proxy {
    pub fn new(password: String, events: Events) -> Arc<Self> {
        let (up, packets) = mpsc::channel(UPLINK);
        let files = more_files();
        let (connections, associations, visitors) = limits(files);
        if connections < MAX_CONNECTIONS {
            crate::log_error!(
                "[ПРОКСИ] Система дала только {files} файлов: одновременно до {connections} соединений и {associations} по UDP"
            );
        }
        Arc::new(Self {
            password,
            events,
            way: ArcSwap::from_pointee(Way { tunnel: Ipv4Addr::UNSPECIFIED, resolvers: Vec::new() }),
            table: Mutex::default(),
            up,
            packets: Mutex::new(Some(packets)),
            port: Mutex::default(),
            visitors: Arc::new(Semaphore::new(visitors)),
            connections: Semaphore::new(connections),
            roomy: Semaphore::new(MAX_ROOMY),
            associations: Semaphore::new(associations),
            known: AtomicBool::new(false),
            full_said: Mutex::default(),
            #[cfg(test)]
            tap: std::sync::OnceLock::new(),
        })
    }

    fn table(&self) -> MutexGuard<'_, Table> {
        lock(&self.table)
    }

    /// The stdin command. Nothing in it waits, so the lines are carried out in their order.
    pub fn command(self: &Arc<Self>, args: &str, tunnel: [u8; 4], cancel: &CancellationToken) {
        let Some((port, resolvers)) = parse_command(args) else {
            return self.events.proxy(serde_json::json!({"error": "invalid"}));
        };
        let tunnel = Ipv4Addr::from(tunnel);
        if self.way.swap(Arc::new(Way { tunnel, resolvers })).tunnel != tunnel {
            // each connection hears that its answers' other end is gone
            self.table().tcp.clear();
        }
        let mut open = lock(&self.port);
        if open.as_ref().is_none_or(|(held, _)| *held != port) {
            let listener = match listen(port) {
                Ok(listener) => listener,
                Err(error) => {
                    crate::log_error!("[ПРОКСИ] Порт {port} не открыт: {error}");
                    let why = if error.kind() == ErrorKind::AddrInUse { "port_busy" } else { "port" };
                    return self.events.proxy(serde_json::json!({"error": why}));
                }
            };
            let closed = cancel.child_token();
            tokio::spawn(self.clone().accept(listener, closed.clone(), cancel.clone()));
            if let Some((_, before)) = open.replace((port, closed)) {
                before.cancel();
            }
            crate::log_error!("[ПРОКСИ] Открыт 127.0.0.1:{port}");
        }
        self.events.proxy(serde_json::json!({"listening": port}));
    }

    async fn accept(self: Arc<Self>, listener: TcpListener, closed: CancellationToken, cancel: CancellationToken) {
        loop {
            let accepted = tokio::select! {
                _ = closed.cancelled() => return,
                accepted = listener.accept() => accepted,
            };
            let Ok((stream, _)) = accepted else {
                // no file left: the next try would fail the same way at once
                tokio::time::sleep(Duration::from_millis(100)).await;
                continue;
            };
            let Ok(visitor) = self.visitors.clone().try_acquire_owned() else {
                self.full();
                continue;
            };
            let (proxy, cancel) = (self.clone(), cancel.clone());
            tokio::spawn(async move {
                let _visitor = visitor;
                tokio::select! {
                    _ = cancel.cancelled() => {}
                    _ = proxy.serve(stream) => {}
                }
            });
        }
    }

    /// Said once a minute at most.
    fn full(&self) {
        let mut said = lock(&self.full_said);
        if said.is_none_or(|at| at.elapsed() >= Duration::from_secs(60)) {
            *said = Some(Instant::now());
            crate::log_error!("[ПРОКСИ] Слишком много соединений сразу: новые не принимаются");
        }
    }

    async fn serve(&self, mut stream: TcpStream) {
        let _ = stream.set_nodelay(true);
        let Ok(Ok(Some((command, host, port)))) = timeout(LOGIN_TIMEOUT, self.greet(&mut stream)).await else {
            return;
        };
        match command {
            1 => self.connect(stream, host, port).await,
            3 => self.associate(stream).await,
            _ => {
                let _ = answer(&mut stream, NO_SUCH_COMMAND, None).await;
            }
        }
    }

    /// The login (RFC 1929, the one way in) and the request (RFC 1928). None: the client was told no.
    async fn greet(&self, stream: &mut TcpStream) -> std::io::Result<Option<(u8, Host, u16)>> {
        let mut head = [0; 2];
        stream.read_exact(&mut head).await?;
        let mut ways = vec![0; usize::from(head[1])];
        stream.read_exact(&mut ways).await?;
        if head[0] != 5 {
            return Ok(None);
        }
        if !ways.contains(&2) {
            stream.write_all(&[5, 0xff]).await?;
            return Ok(None);
        }
        stream.write_all(&[5, 2]).await?;
        if stream.read_u8().await? != 1 {
            return Ok(None);
        }
        let (name, password) = (text(stream).await?, text(stream).await?);
        let known = aws_lc_rs::constant_time::verify_slices_are_equal(&password, self.password.as_bytes()).is_ok();
        if name != LOGIN || !known {
            stream.write_all(&[1, 1]).await?;
            return Ok(None);
        }
        stream.write_all(&[1, 0]).await?;
        if !self.known.swap(true, Ordering::Relaxed) {
            self.events.proxy(serde_json::json!({"client": true}));
        }
        let mut request = [0; 4];
        stream.read_exact(&mut request).await?;
        let host = match request[3] {
            1 => {
                let mut address = [0; 4];
                stream.read_exact(&mut address).await?;
                Host::Address(address.into())
            }
            3 => Host::of(&text(stream).await?),
            4 => {
                stream.read_exact(&mut [0; 16]).await?;
                Host::None
            }
            _ => {
                answer(stream, NO_SUCH_ADDRESS, None).await?;
                return Ok(None);
            }
        };
        let port = stream.read_u16().await?;
        Ok((request[0] == 5).then_some((request[1], host, port)))
    }

    async fn connect(&self, mut stream: TcpStream, host: Host, port: u16) {
        let Ok(_seat) = self.connections.try_acquire() else {
            self.full();
            let _ = answer(&mut stream, FAILED, None).await;
            return;
        };
        let room = self.roomy.try_acquire().ok();
        let rules = if room.is_some() { ROOMY } else { RULES };
        let mut opened = match self.open(host, port, rules).await {
            Ok(opened) => opened,
            Err(why) => {
                let _ = answer(&mut stream, why, None).await;
                return;
            }
        };
        if answer(&mut stream, DONE, None).await.is_err() {
            return opened.0.abort().await;
        }
        opened.0.carry(stream).await;
    }

    /// A connection whose target has answered, or the reply that says why there is none.
    async fn open(&self, host: Host, port: u16, rules: Rules) -> Result<(Stack<Uplink>, Held<'_>), u8> {
        let deadline = tokio::time::Instant::now() + CONNECT_TIMEOUT;
        let ip = timeout_at(deadline, self.address(host)).await.map_err(|_| NO_ANSWER)??;
        let tunnel = self.way.load().tunnel;
        if tunnel.is_unspecified() {
            return Err(FAILED);
        }
        let target = SocketAddrV4::new(ip, port);
        let (held, answers) = self.hold_connection(target);
        let own = SocketAddrV4::new(tunnel, held.port);
        let road = Uplink(self.up.clone());
        let mut stack = Stack::new(road, rules, own, target, answers).ok_or(NOT_ALLOWED)?;
        match timeout_at(deadline, stack.connect()).await {
            Ok(Ok(())) => Ok((stack, held)),
            Ok(Err("refused")) => Err(REFUSED),
            Ok(Err(_)) => Err(FAILED),
            Err(_) => {
                stack.abort().await;
                Err(NO_ANSWER)
            }
        }
    }

    fn hold_connection(&self, target: SocketAddrV4) -> (Held<'_>, mpsc::Receiver<Vec<u8>>) {
        let (answers, receiver) = mpsc::channel(QUEUE);
        let mut table = self.table();
        let (id, port) = (table.id(), free_port(&table.tcp));
        table.tcp.insert(port, Connection { id, target, answers });
        (Held { proxy: self, tcp: true, port, id }, receiver)
    }

    fn hold_datagrams(&self, whose: Datagrams) -> Held<'_> {
        let mut table = self.table();
        let (id, port) = (table.id(), free_port(&table.udp));
        table.udp.insert(port, (id, whose));
        Held { proxy: self, tcp: false, port, id }
    }

    async fn address(&self, host: Host) -> Result<Ipv4Addr, u8> {
        let ip = match host {
            Host::Address(ip) => ip,
            Host::Name(name) => self.resolve(&name).await.ok_or(NO_ANSWER)?,
            Host::None => return Err(NO_SUCH_ADDRESS),
        };
        // the phone's own addresses and multicast: no tunnel leads there, and the packets would be lost in silence
        let [first, second, ..] = ip.octets();
        if first == 0 || first == 127 || first >= 224 || (first, second) == (169, 254) || ip == self.way.load().tunnel {
            return Err(NOT_ALLOWED);
        }
        Ok(ip)
    }

    /// The name's first IPv4 address from the run's DNS, asked through the tunnel as an app of the phone asks: never
    /// through [crate::dns::global], which asks past it.
    async fn resolve(&self, name: &str) -> Option<Ipv4Addr> {
        let way = self.way.load_full();
        for resolver in way.resolvers.iter().cycle().take(2) {
            let resolver = SocketAddrV4::new(*resolver, 53);
            let id = rand::random();
            let question = crate::dns::build_query(name, id, 1).ok()?;
            let (answers, mut receiver) = mpsc::channel(4);
            let held = self.hold_datagrams(Datagrams::Question(resolver, answers));
            self.send_datagram(SocketAddrV4::new(way.tunnel, held.port), resolver, &question).await;
            let answer = async {
                loop {
                    let mut answer = receiver.recv().await?;
                    if answer.len() > 2 && answer[..2] == u16::to_be_bytes(id) {
                        // an answer cut to fit has whole addresses all the same
                        answer[2] &= !2;
                        return crate::dns::parse_response(&answer).ok();
                    }
                }
            };
            if let Ok(Some(answer)) = timeout(NAME_TIMEOUT, answer).await
                && let Some(ip) = answer.addresses.iter().find_map(|ip| match ip {
                    std::net::IpAddr::V4(ip) => Some(*ip),
                    std::net::IpAddr::V6(_) => None,
                })
            {
                return Some(ip);
            }
        }
        None
    }

    async fn send_datagram(&self, from: SocketAddrV4, to: SocketAddrV4, payload: &[u8]) {
        if let Some(packet) = build_udp_packet(from.into(), to.into(), payload) {
            let _ = self.up.send(packet).await;
        }
    }

    /// UDP ASSOCIATE: lives as long as the connection that asked for it.
    async fn associate(&self, mut control: TcpStream) {
        let Ok(_seat) = self.associations.try_acquire() else {
            self.full();
            let _ = answer(&mut control, FAILED, None).await;
            return;
        };
        let bound = UdpSocket::bind((Ipv4Addr::LOCALHOST, 0)).await.and_then(|socket| Ok((socket.local_addr()?, socket)));
        let Ok((at, socket)) = bound else {
            let _ = answer(&mut control, FAILED, None).await;
            return;
        };
        let socket = Arc::new(socket);
        let held = self.hold_datagrams(Datagrams::Association(socket.clone()));
        if answer(&mut control, DONE, Some(at)).await.is_err() {
            return;
        }
        let mut client = None;
        let mut names: HashMap<String, (Ipv4Addr, Instant)> = HashMap::new();
        let (mut datagram, mut word) = ([0; 2048], [0; 64]);
        loop {
            let (length, from) = tokio::select! {
                read = control.read(&mut word) => match read {
                    Ok(0) | Err(_) => return,
                    Ok(_) => continue,
                },
                received = socket.recv_from(&mut datagram) => match received {
                    Ok(received) => received,
                    // the app's socket is closed for now: said of a datagram sent to it
                    Err(_) => continue,
                },
            };
            // the first sender is the app; another program's datagram is nobody's
            if *client.get_or_insert(from) != from {
                continue;
            }
            if socket.peer_addr().is_err() && socket.connect(from).await.is_err() {
                return;
            }
            let Some((host, port, payload)) = parse_datagram(&datagram[..length]) else {
                continue;
            };
            let name = if let Host::Name(name) = &host { Some(name.clone()) } else { None };
            let held_name = name.as_ref().and_then(|name| names.get(name));
            let ip = match held_name.filter(|(_, at)| at.elapsed() < NAME_HOLDS) {
                Some((ip, _)) => *ip,
                None => {
                    let Ok(ip) = self.address(host).await else {
                        continue;
                    };
                    if let Some(name) = name {
                        if names.len() >= MAX_NAMES {
                            names.clear();
                        }
                        names.insert(name, (ip, Instant::now()));
                    }
                    ip
                }
            };
            let own = SocketAddrV4::new(self.way.load().tunnel, held.port);
            self.send_datagram(own, SocketAddrV4::new(ip, port), payload).await;
        }
    }

    /// The front end's way out: every connection's packets, one after another, as [Dispatcher::read_tun] does the phone's.
    pub async fn send_up(self: Arc<Self>, dispatcher: Arc<Dispatcher>, stats: Arc<Stats>) {
        let Some(mut packets) = lock(&self.packets).take() else {
            return;
        };
        let cancel = dispatcher.cancelled();
        loop {
            let bytes = tokio::select! {
                biased;
                _ = cancel.cancelled() => return,
                bytes = packets.recv() => match bytes {
                    Some(bytes) => bytes,
                    None => return,
                },
            };
            dispatcher.demand.want("трафик");
            #[cfg(test)]
            if let Some(target) = self.tap.get() {
                let _ = target.send(bytes);
                continue;
            }
            // no stream now: lost, and sent again by whoever sent it
            if dispatcher.workers_snapshot().is_empty() {
                if let Some(diag) = &stats.diag {
                    diag.no_worker_drops.fetch_add(1, Ordering::Relaxed);
                }
                continue;
            }
            let mut packet = loop {
                if let Some(packet) = dispatcher.pool().try_acquire() {
                    break packet;
                }
                tokio::select! {
                    biased;
                    _ = cancel.cancelled() => return,
                    _ = dispatcher.pool().wait_available() => {}
                }
            };
            let area = packet.read_area();
            if bytes.len() > area.len() {
                continue;
            }
            area[..bytes.len()].copy_from_slice(&bytes);
            if packet.set_read_len(bytes.len()).is_err() {
                continue;
            }
            stats.total_bytes_up.fetch_add(bytes.len() as i64, Ordering::Relaxed);
            dispatcher.dispatch(packet).await;
        }
    }

    /// The front end's way in: what the TUN's writer would write goes to whoever holds its tunnel port.
    pub async fn take_down(self: Arc<Self>, dispatcher: Arc<Dispatcher>, stats: Arc<Stats>) {
        let cancel = dispatcher.cancelled();
        let mut datagram = Vec::with_capacity(2048);
        let mut burst = 0;
        loop {
            let Some(packet) = dispatcher.pop_inbound() else {
                burst = 0;
                tokio::select! {
                    biased;
                    _ = cancel.cancelled() => return,
                    _ = dispatcher.inbound_ready() => {}
                }
                continue;
            };
            stats.total_bytes_down.fetch_add(packet.len() as i64, Ordering::Relaxed);
            self.hand(packet.as_slice(), &mut datagram);
            burst += 1;
            if burst == BURST {
                burst = 0;
                tokio::task::yield_now().await;
            }
        }
    }

    fn hand(&self, packet: &[u8], datagram: &mut Vec<u8>) {
        if let Some((from, port)) = tcp_ends(packet) {
            let table = self.table();
            if let Some(connection) = table.tcp.get(&port).filter(|connection| connection.target == from) {
                let _ = connection.answers.try_send(packet.to_vec());
            }
            return;
        }
        let Some((from, port, payload)) = udp_parts(packet) else {
            return;
        };
        let socket = match self.table().udp.get(&port) {
            Some((_, Datagrams::Association(socket))) => socket.clone(),
            Some((_, Datagrams::Question(resolver, answers))) => {
                if *resolver == from {
                    let _ = answers.try_send(payload.to_vec());
                }
                return;
            }
            None => return,
        };
        datagram.clear();
        datagram.extend_from_slice(&[0, 0, 0, 1]);
        datagram.extend_from_slice(&from.ip().octets());
        datagram.extend_from_slice(&from.port().to_be_bytes());
        datagram.extend_from_slice(payload);
        // a full socket loses it, as UDP does
        let _ = socket.try_send(datagram);
    }
}

/// Packets handed over before the other tasks get their turn.
const BURST: usize = 128;

impl Host {
    /// A name; one that is an address written out is that address.
    fn of(name: &[u8]) -> Self {
        let name = String::from_utf8_lossy(name).into_owned();
        match name.parse() {
            Ok(std::net::IpAddr::V4(ip)) => Self::Address(ip),
            Ok(std::net::IpAddr::V6(_)) => Self::None,
            Err(_) => Self::Name(name),
        }
    }
}

fn parse_command(args: &str) -> Option<(u16, Vec<Ipv4Addr>)> {
    let (port, resolvers) = args.split_once('|')?;
    let port = port.trim().parse().ok().filter(|port| *port != 0)?;
    // an IPv6 resolver cannot be asked: the tunnel is IPv4 only
    let resolvers: Vec<_> = resolvers.split(',').filter_map(|address| address.trim().parse().ok()).collect();
    (!resolvers.is_empty()).then_some((port, resolvers))
}

fn listen(port: u16) -> std::io::Result<TcpListener> {
    let listener = std::net::TcpListener::bind((Ipv4Addr::LOCALHOST, port))?;
    listener.set_nonblocking(true)?;
    socket2::SockRef::from(&listener).set_recv_buffer_size(LOCAL_BUFFER)?;
    TcpListener::from_std(listener)
}

/// How many files the process may open: raised to [FILES] where the system lets it, else what it has (often 1,024).
#[cfg(unix)]
pub(crate) fn more_files() -> usize {
    unsafe {
        let mut limit = std::mem::zeroed::<libc::rlimit>();
        if libc::getrlimit(libc::RLIMIT_NOFILE, &mut limit) != 0 {
            return 1024;
        }
        let had = limit.rlim_cur;
        limit.rlim_cur = had.max(limit.rlim_max.min(FILES as libc::rlim_t));
        let raised = limit.rlim_cur == had || libc::setrlimit(libc::RLIMIT_NOFILE, &limit) == 0;
        (if raised { limit.rlim_cur } else { had }).min(FILES as libc::rlim_t) as usize
    }
}

#[cfg(not(unix))]
pub(crate) fn more_files() -> usize {
    FILES
}

/// Connections, associations and all visitors of the port (those two and the logins under way) that so many files hold: a
/// connection is one file, an association two. Fewer files cut all three alike.
fn limits(files: usize) -> (usize, usize, usize) {
    const NEEDED: usize = MAX_CONNECTIONS + 2 * MAX_ASSOCIATIONS + MAX_LOGINS;
    let room = files.saturating_sub(RUN_FILES).min(NEEDED);
    let share = |most: usize| (most * room / NEEDED).max(1);
    let (connections, associations) = (share(MAX_CONNECTIONS), share(MAX_ASSOCIATIONS));
    (connections, associations, connections + associations + share(MAX_LOGINS))
}

/// A length and as many bytes.
async fn text(stream: &mut TcpStream) -> std::io::Result<Vec<u8>> {
    let mut bytes = vec![0; usize::from(stream.read_u8().await?)];
    stream.read_exact(&mut bytes).await?;
    Ok(bytes)
}

async fn answer(stream: &mut TcpStream, reply: u8, at: Option<SocketAddr>) -> std::io::Result<()> {
    let mut bytes = [5, reply, 0, 1, 0, 0, 0, 0, 0, 0];
    if let Some(SocketAddr::V4(at)) = at {
        bytes[4..8].copy_from_slice(&at.ip().octets());
        bytes[8..].copy_from_slice(&at.port().to_be_bytes());
    }
    stream.write_all(&bytes).await
}

/// A client's datagram: where to, and what. None for a piece of one, and for what no packet holds.
fn parse_datagram(bytes: &[u8]) -> Option<(Host, u16, &[u8])> {
    let ([_, _, 0, kind], rest) = bytes.split_first_chunk()? else {
        return None;
    };
    let (host, rest) = match kind {
        1 => {
            let (address, rest) = rest.split_first_chunk::<4>()?;
            (Host::Address((*address).into()), rest)
        }
        3 => {
            let (length, rest) = rest.split_first()?;
            let (name, rest) = rest.split_at_checked(usize::from(*length))?;
            (Host::of(name), rest)
        }
        _ => return None,
    };
    let (port, payload) = rest.split_first_chunk()?;
    (payload.len() <= MAX_DATAGRAM).then_some((host, u16::from_be_bytes(*port), payload))
}

/// A whole IPv4 UDP packet's sender, the port it came to and what it carries.
fn udp_parts(packet: &[u8]) -> Option<(SocketAddrV4, u16, &[u8])> {
    if packet.len() < 28 || packet[0] >> 4 != 4 || packet[9] != 17 || ipv4_fragment(packet).is_some() {
        return None;
    }
    let from = Ipv4Addr::new(packet[12], packet[13], packet[14], packet[15]);
    let udp = packet.get(usize::from(packet[0] & 0x0f) * 4..)?;
    let word = |at: usize| Some(u16::from_be_bytes([*udp.get(at)?, *udp.get(at + 1)?]));
    let payload = udp.get(8..usize::from(word(4)?))?;
    Some((SocketAddrV4::new(from, word(0)?), word(2)?, payload))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        direct_relay::craft_udp_packet_into,
        packet::PacketPool,
        stack::tests::{TARGET, serve},
    };
    use tokio::task::JoinHandle;

    const TUNNEL: [u8; 4] = [10, 66, 67, 2];
    const PASSWORD: &str = "sixteen-letters-";
    const RESOLVER: &str = "10.66.67.1:53";

    struct Rig {
        dispatcher: Arc<Dispatcher>,
        proxy: Arc<Proxy>,
        events: Events,
        port: u16,
        /// The names asked, and by which resolver.
        asked: Arc<Mutex<Vec<(String, SocketAddr)>>>,
        tasks: Vec<JoinHandle<()>>,
    }

    impl Drop for Rig {
        fn drop(&mut self) {
            self.tasks.iter().for_each(JoinHandle::abort);
        }
    }

    fn some_port() -> u16 {
        std::net::TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port()
    }

    /// The proxy open, and behind it [serve] on [TARGET]:22, a resolver that knows `site.example`, and an echo of every
    /// other datagram.
    fn rig(loses: usize, connections: usize) -> Rig {
        let dispatcher = Arc::new(Dispatcher::for_test(PacketPool::new(4096), 1024));
        dispatcher.share.set_tunnel("10.66.67.2");
        let events = Events::new(true);
        let proxy = Proxy::new(PASSWORD.to_owned(), events.clone());
        let (tap, mut sent) = mpsc::unbounded_channel::<Vec<u8>>();
        assert!(proxy.tap.set(tap).is_ok());
        let (tcp, packets) = mpsc::unbounded_channel();
        serve(&dispatcher, loses, packets, true, connections);
        let asked = Arc::new(Mutex::new(Vec::new()));
        let far = tokio::spawn({
            let (dispatcher, asked) = (dispatcher.clone(), asked.clone());
            async move {
                while let Some(packet) = sent.recv().await {
                    if packet[9] == 6 {
                        let _ = tcp.send(packet);
                        continue;
                    }
                    let (from, port, payload) = udp_parts(&packet).unwrap();
                    let to = SocketAddrV4::new(Ipv4Addr::new(packet[16], packet[17], packet[18], packet[19]), port);
                    let answer = if port == 53 {
                        let name = crate::sni::parse_ip_packet_dns(&packet).unwrap().0;
                        let known = name == "site.example";
                        lock(&asked).push((name, to.into()));
                        dns_answer(payload, known.then(|| TARGET.parse().unwrap()))
                    } else {
                        payload.to_vec()
                    };
                    down(&dispatcher, to, from, &answer);
                }
            }
        });
        let stats = Arc::new(Stats::default());
        let tasks = vec![
            far,
            tokio::spawn(proxy.clone().send_up(dispatcher.clone(), stats.clone())),
            tokio::spawn(proxy.clone().take_down(dispatcher.clone(), stats)),
        ];
        let port = some_port();
        proxy.command(&format!("{port}|10.66.67.1"), TUNNEL, &dispatcher.cancelled());
        Rig { dispatcher, proxy, events, port, asked, tasks }
    }

    fn down(dispatcher: &Dispatcher, from: SocketAddrV4, to: SocketAddrV4, payload: &[u8]) {
        let mut packet = dispatcher.pool().acquire();
        assert!(craft_udp_packet_into(from.into(), to.into(), payload, packet.read_area()));
        packet.set_read_len(28 + payload.len()).unwrap();
        dispatcher.return_packet(packet);
    }

    /// The question with one A record, or NXDOMAIN.
    fn dns_answer(question: &[u8], ip: Option<Ipv4Addr>) -> Vec<u8> {
        let mut answer = question.to_vec();
        answer[2] = 0x81;
        match ip {
            Some(ip) => {
                answer[7] = 1;
                answer.extend_from_slice(&[0xc0, 12, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4]);
                answer.extend_from_slice(&ip.octets());
            }
            None => answer[3] = 3,
        }
        answer
    }

    impl Rig {
        fn said(&self) -> Vec<String> {
            self.events.captured().into_iter().filter(|(kind, _)| kind == "PROXY").map(|(_, json)| json).collect()
        }

        async fn login(&self) -> TcpStream {
            let mut stream = TcpStream::connect(("127.0.0.1", self.port)).await.unwrap();
            stream.write_all(&[5, 2, 0, 2]).await.unwrap();
            assert_eq!(read::<2>(&mut stream).await, [5, 2]);
            stream.write_all(&login("csqtt", PASSWORD)).await.unwrap();
            assert_eq!(read::<2>(&mut stream).await, [1, 0]);
            stream
        }

        /// The request's reply, and the stream after it.
        async fn ask(&self, command: u8, host: &[u8], port: u16) -> (u8, SocketAddrV4, TcpStream) {
            let mut stream = self.login().await;
            stream.write_all(&[&[5, command, 0], host, &port.to_be_bytes()].concat()).await.unwrap();
            let answer = tokio::time::timeout(Duration::from_secs(15), read::<10>(&mut stream)).await.unwrap();
            assert_eq!((answer[0], answer[2], answer[3]), (5, 0, 1));
            let at = Ipv4Addr::new(answer[4], answer[5], answer[6], answer[7]);
            (answer[1], SocketAddrV4::new(at, u16::from_be_bytes([answer[8], answer[9]])), stream)
        }

        async fn nothing_held(&self) {
            tokio::time::timeout(Duration::from_secs(10), async {
                loop {
                    let held = {
                        let table = self.proxy.table();
                        table.tcp.len() + table.udp.len()
                    };
                    let free = [&self.proxy.connections, &self.proxy.associations, &self.proxy.roomy, &self.proxy.visitors]
                        .map(|places| places.available_permits());
                    let (connections, associations, visitors) = limits(FILES);
                    if held == 0 && free == [connections, associations, MAX_ROOMY, visitors] {
                        return;
                    }
                    tokio::time::sleep(Duration::from_millis(10)).await;
                }
            })
            .await
            .expect("something is held still");
        }
    }

    fn login(name: &str, password: &str) -> Vec<u8> {
        [&[1, name.len() as u8], name.as_bytes(), &[password.len() as u8], password.as_bytes()].concat()
    }

    async fn read<const N: usize>(stream: &mut TcpStream) -> [u8; N] {
        let mut bytes = [0; N];
        stream.read_exact(&mut bytes).await.unwrap();
        bytes
    }

    fn address(ip: &str) -> Vec<u8> {
        [&[1][..], &ip.parse::<Ipv4Addr>().unwrap().octets()].concat()
    }

    fn name(name: &str) -> Vec<u8> {
        [&[3, name.len() as u8], name.as_bytes()].concat()
    }

    #[test]
    fn fewer_files_mean_fewer_connections() {
        assert_eq!(limits(FILES), (512, 256, 832));
        for files in [0, 300, 1024, 1343] {
            let (connections, associations, visitors) = limits(files);
            let logins = visitors - connections - associations;
            assert!(connections >= 1 && associations >= 1 && logins >= 1, "{files}");
            // nothing but the last place of each is over what was granted
            assert!(connections + 2 * associations + logins <= files.saturating_sub(RUN_FILES).max(4), "{files}");
        }
        assert_eq!(limits(1024), (361, 180, 586));
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn connections_carry_bytes_both_ways_by_address_and_by_name() {
        let rig = rig(97, 3);
        let sent: Vec<u8> = (0..1_000_000u32).map(|i| (i.wrapping_mul(2_654_435_761) >> 24) as u8).collect();
        let hosts = [address(TARGET), name("site.example"), name(TARGET)];
        futures::future::join_all(hosts.iter().map(|host| async {
            let (reply, _, mut stream) = rig.ask(1, host, 22).await;
            assert_eq!(reply, DONE);
            assert_eq!(&read::<14>(&mut stream).await, b"SSH-2.0-test\r\n");
            let (mut reader, mut writer) = stream.into_split();
            let writing = async {
                writer.write_all(&sent).await.unwrap();
                writer.shutdown().await.unwrap();
            };
            let mut back = Vec::new();
            let reading = tokio::time::timeout(Duration::from_secs(60), reader.read_to_end(&mut back));
            let (_, read) = tokio::join!(writing, reading);
            read.unwrap().unwrap();
            assert!(back == sent, "{} bytes back of {}", back.len(), sent.len());
        }))
        .await;
        rig.nothing_held().await;
        // the one name went to the run's resolver, through the tunnel
        assert_eq!(*lock(&rig.asked), [("site.example".to_owned(), RESOLVER.parse().unwrap())]);
        // the first login is said, the others not
        assert_eq!(rig.said(), [format!("{{\"listening\":{}}}", rig.port), "{\"client\":true}".to_owned()]);
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn nobody_gets_in_without_the_password() {
        let rig = rig(0, 1);
        for wrong in [login("csqtt", "sixteen-letters"), login("csqtt", ""), login("someone", PASSWORD)] {
            let mut stream = TcpStream::connect(("127.0.0.1", rig.port)).await.unwrap();
            stream.write_all(&[5, 1, 2]).await.unwrap();
            assert_eq!(read::<2>(&mut stream).await, [5, 2]);
            stream.write_all(&wrong).await.unwrap();
            assert_eq!(read::<2>(&mut stream).await, [1, 1]);
            assert_eq!(stream.read(&mut [0; 8]).await.unwrap_or(0), 0, "the port goes on after a wrong password");
        }
        // no password offered
        let mut stream = TcpStream::connect(("127.0.0.1", rig.port)).await.unwrap();
        stream.write_all(&[5, 1, 0]).await.unwrap();
        assert_eq!(read::<2>(&mut stream).await, [5, 0xff]);
        assert_eq!(stream.read(&mut [0; 8]).await.unwrap_or(0), 0);
        // nothing said at all
        let mut silent = TcpStream::connect(("127.0.0.1", rig.port)).await.unwrap();
        let started = Instant::now();
        assert_eq!(silent.read(&mut [0; 8]).await.unwrap_or(0), 0);
        assert!((4.0..7.0).contains(&started.elapsed().as_secs_f32()), "{:?}", started.elapsed());
        assert_eq!(rig.said().len(), 1, "a login that failed was taken for a client");
        rig.nothing_held().await;
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn a_request_that_cannot_be_says_why() {
        let rig = rig(0, 1);
        let six = [&[4][..], &[0x20, 1, 0xd, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1]].concat();
        for (command, host, port, reply) in [
            (1, six, 22, NO_SUCH_ADDRESS),
            (1, name("2001:db8::1"), 22, NO_SUCH_ADDRESS),
            (2, address(TARGET), 22, NO_SUCH_COMMAND),
            (1, address("127.0.0.1"), 22, NOT_ALLOWED),
            (1, address("224.0.0.251"), 5353, NOT_ALLOWED),
            (1, address("169.254.1.1"), 80, NOT_ALLOWED),
            (1, address("10.66.67.2"), 80, NOT_ALLOWED),
            (1, address(TARGET), 23, REFUSED),
        ] {
            let started = Instant::now();
            assert_eq!(rig.ask(command, &host, port).await.0, reply, "{command} {host:?} {port}");
            assert!(started.elapsed() < Duration::from_secs(1), "{command} {host:?} {port}: {:?}", started.elapsed());
        }
        // a name nobody knows, and a target that never answers
        assert_eq!(rig.ask(1, &name("nowhere.example"), 22).await.0, NO_ANSWER);
        let started = Instant::now();
        assert_eq!(rig.ask(1, &address("203.0.113.8"), 22).await.0, NO_ANSWER);
        assert!((9.5..12.0).contains(&started.elapsed().as_secs_f32()), "{:?}", started.elapsed());
        // full: the new one is refused, those that are stay
        let held = rig.proxy.connections.try_acquire_many(MAX_CONNECTIONS as u32).unwrap();
        assert_eq!(rig.ask(1, &address(TARGET), 22).await.0, FAILED);
        drop(held);
        let held = rig.proxy.associations.try_acquire_many(MAX_ASSOCIATIONS as u32).unwrap();
        assert_eq!(rig.ask(3, &address("0.0.0.0"), 0).await.0, FAILED);
        drop(held);
        assert_eq!(rig.ask(1, &address(TARGET), 22).await.0, DONE);
        rig.nothing_held().await;
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn an_association_carries_datagrams_while_its_connection_lives() {
        let rig = rig(0, 1);
        let (reply, at, control) = rig.ask(3, &address("0.0.0.0"), 0).await;
        assert_eq!((reply, *at.ip()), (DONE, Ipv4Addr::LOCALHOST));
        let app = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        app.connect(at).await.unwrap();
        let datagram = |piece: u8, host: &[u8], payload: &[u8]| [&[0, 0, piece], host, &443u16.to_be_bytes(), payload].concat();
        let heard = async |socket: &UdpSocket| {
            let mut bytes = [0; 2048];
            let read = tokio::time::timeout(Duration::from_millis(500), socket.recv(&mut bytes)).await;
            read.ok().map(|read| bytes[..read.unwrap()].to_vec())
        };
        let from = |ip: &str, payload: &[u8]| Some(datagram(0, &address(ip), payload));
        // by address, by name (asked once), the largest that fits
        app.send(&datagram(0, &address("203.0.113.9"), b"one")).await.unwrap();
        assert_eq!(heard(&app).await, from("203.0.113.9", b"one"));
        for payload in [&[1; 1200][..], &[2; MAX_DATAGRAM]] {
            app.send(&datagram(0, &name("site.example"), payload)).await.unwrap();
            assert_eq!(heard(&app).await, from(TARGET, payload));
        }
        assert_eq!(lock(&rig.asked).len(), 1);
        // a piece, a datagram no packet holds, an address no tunnel leads to, another program's: nothing, and it goes on
        app.send(&datagram(1, &address(TARGET), b"piece")).await.unwrap();
        app.send(&datagram(0, &address(TARGET), &[3; MAX_DATAGRAM + 1])).await.unwrap();
        app.send(&datagram(0, &address("127.0.0.1"), b"own")).await.unwrap();
        app.send(&[0, 0, 0]).await.unwrap();
        let other = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        other.send_to(&datagram(0, &address(TARGET), b"other"), at).await.unwrap();
        assert_eq!(heard(&app).await, None);
        // an answer from an address nothing was sent to: a call's other end
        let port = *rig.proxy.table().udp.keys().next().unwrap();
        down(&rig.dispatcher, "198.51.100.4:3478".parse().unwrap(), SocketAddrV4::new(TUNNEL.into(), port), b"call");
        assert_eq!(heard(&app).await.unwrap()[10..], *b"call");
        // a new tunnel address: the association goes on with it
        rig.proxy.command(&format!("{}|10.66.67.1", rig.port), [10, 66, 67, 9], &rig.dispatcher.cancelled());
        app.send(&datagram(0, &address(TARGET), b"two")).await.unwrap();
        assert_eq!(heard(&app).await, from(TARGET, b"two"));
        drop(control);
        rig.nothing_held().await;
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn the_apps_line_opens_the_port_once_and_a_new_address_ends_the_connections() {
        let mut rig = rig(0, 1);
        let line = |port: u16, dns: &str| format!("{port}|{dns}");
        let cancel = rig.dispatcher.cancelled();
        let (_, _, mut stream) = rig.ask(1, &address(TARGET), 22).await;
        read::<14>(&mut stream).await;
        // the same line, and one with another DNS: the connection goes on
        rig.proxy.command(&line(rig.port, "10.66.67.1"), TUNNEL, &cancel);
        rig.proxy.command(&line(rig.port, "2001:db8::1, 9.9.9.9 ,1.1.1.1"), TUNNEL, &cancel);
        stream.write_all(b"on").await.unwrap();
        assert_eq!(&read::<2>(&mut stream).await, b"on");
        rig.ask(1, &name("nowhere.example"), 22).await;
        assert_eq!(lock(&rig.asked).iter().map(|(_, at)| at.to_string()).collect::<Vec<_>>(), ["9.9.9.9:53", "1.1.1.1:53"]);
        // a taken port: said, and the open one stays
        let taken = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        rig.proxy.command(&line(taken.local_addr().unwrap().port(), "1.1.1.1"), TUNNEL, &cancel);
        rig.proxy.command("0|1.1.1.1", TUNNEL, &cancel);
        rig.proxy.command("27788|", TUNNEL, &cancel);
        drop(rig.login().await);
        let listening = |port: u16| format!("{{\"listening\":{port}}}");
        let mut said = vec![listening(rig.port), "{\"client\":true}".to_owned(), listening(rig.port), listening(rig.port)];
        said.extend(["port_busy", "invalid", "invalid"].map(|why| format!("{{\"error\":\"{why}\"}}")));
        assert_eq!(rig.said(), said);
        // another port: the old one is closed
        let (before, port) = (rig.port, some_port());
        rig.proxy.command(&line(port, "10.66.67.1"), TUNNEL, &cancel);
        rig.port = port;
        drop(rig.login().await);
        tokio::time::sleep(Duration::from_millis(50)).await;
        assert!(TcpStream::connect(("127.0.0.1", before)).await.is_err(), "the old port is open");
        // another tunnel address
        rig.proxy.command(&line(port, "10.66.67.1"), [10, 66, 67, 9], &cancel);
        let ended = tokio::time::timeout(Duration::from_secs(5), stream.read(&mut [0; 8])).await.expect("it goes on");
        assert_eq!(ended.unwrap_or(0), 0);
        rig.nothing_held().await;
        // the run's end closes the port
        cancel.cancel();
        tokio::time::sleep(Duration::from_millis(50)).await;
        assert!(TcpStream::connect(("127.0.0.1", port)).await.is_err(), "the port is open after the run");
    }
}
