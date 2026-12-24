//! Card p3-ssh-via-vpn: a TCP connection of the app's own through the tunnel. The app's UID is excluded from its own VPN and
//! Android refuses to bind such an app's socket to it, so its SSH and its calls to a panel went past the tunnel, on a
//! network that may let neither through. The core dials for it: a small TCP stack with the session's tunnel address, whose
//! packets go straight to the workers, past the domain and address rules, and whose answers are taken out before the TUN.
//!
//! stdin: `DIAL|<id>|<host>|<port>` → `DIAL {"id","ip","port"}` once the target answered, or `DIAL {"id","error"}`, `error` one of
//! `invalid`, `no_tunnel`, `name`, `no_ipv4`, `private`, `busy`, `refused`, `timeout`. `port` is a listener on 127.0.0.1 for one connection:
//! it sends an HTTP CONNECT head (all Android's HTTPS client can send to a proxy), gets a 200, and is the pipe from there.
use crate::{dispatcher::Dispatcher, events::Events};
use smoltcp::{
    iface::{Config, Interface, SocketHandle, SocketSet},
    phy::{Device, DeviceCapabilities, Medium, RxToken, TxToken},
    socket::tcp,
    time::Instant as StackInstant,
    wire::{HardwareAddress, IpAddress, IpCidr},
};
use std::{
    collections::VecDeque,
    io::{Error, ErrorKind},
    net::{IpAddr, Ipv4Addr, SocketAddrV4},
    sync::{
        Arc, Mutex,
        atomic::{AtomicUsize, Ordering},
    },
    time::{Duration, Instant},
};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::{TcpListener, TcpStream},
    sync::mpsc,
};

/// The name and the target's answer together. A server that answers only the user's own address costs this much before the
/// app goes to it directly.
const DIAL_TIMEOUT: Duration = Duration::from_secs(4);
/// The app connects to the port at once: it was waiting for it.
const TAKE_TIMEOUT: Duration = Duration::from_secs(10);
/// What is left of a connection the app has closed: its last bytes and the goodbye.
const LINGER: Duration = Duration::from_secs(10);
/// Nothing heard from the target for this long ends the connection, an idle one too: SSH pings every 10 s, and the app's calls
/// to a panel do not wait as long.
const SILENCE: u64 = 60;
const MAX_DIALS: usize = 16;
/// Above the phone's own ports (32768–60999 on Linux) and the hotspot guests' (share.rs).
const FIRST_PORT: u16 = 61_000;
const PORTS: u16 = 4_000;
/// What is under way in each direction at most; of the sent bytes [Pace] lets out no more than the link carries.
const SEND_BUFFER: usize = 256 * 1024;
const RECEIVE_BUFFER: usize = 256 * 1024;
/// The local connection's, on the core's side; the app sets the same on its own (TunnelDial).
const LOCAL_BUFFER: usize = 64 * 1024;
/// Packets waiting for a dial's task; one more is lost, as on any full queue, and sent again by the target.
const QUEUE: usize = 512;
const HEADERS: usize = 40;
const MTU: usize = crate::wire_protocol::TUNNEL_TCP_MSS as usize + HEADERS;
/// Packets made before what arrives waits until they are sent on.
const BURST: usize = 16;
const MAX_HEAD: usize = 4096;

struct Entry {
    port: u16,
    target: SocketAddrV4,
    answers: mpsc::Sender<Vec<u8>>,
}

#[derive(Default)]
pub struct Dials {
    /// The table's length; zero while nothing is dialled, so the downlink pays one relaxed load.
    open: AtomicUsize,
    table: Mutex<Vec<Entry>>,
    /// tests: the target, in the workers' place
    #[cfg(test)]
    tap: std::sync::OnceLock<mpsc::UnboundedSender<Vec<u8>>>,
}

impl Dials {
    /// True when `packet` belongs to a dialled connection: it is consumed and must not reach the TUN.
    #[inline(always)]
    pub fn intercept(&self, packet: &[u8]) -> bool {
        self.open.load(Ordering::Relaxed) != 0 && self.intercept_open(packet)
    }

    fn intercept_open(&self, packet: &[u8]) -> bool {
        // the port range before the lock: with a dial open every packet of the phone's own traffic comes by here
        let Some((from, port)) = tcp_ends(packet) else {
            return false;
        };
        if !(FIRST_PORT..FIRST_PORT + PORTS).contains(&port) {
            return false;
        }
        let table = self.lock();
        let Some(entry) = table.iter().find(|entry| entry.port == port && entry.target == from) else {
            return false;
        };
        let _ = entry.answers.try_send(packet.to_vec());
        true
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, Vec<Entry>> {
        self.table.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn register(&self, target: SocketAddrV4) -> Option<(u16, mpsc::Receiver<Vec<u8>>)> {
        let mut table = self.lock();
        if table.len() >= MAX_DIALS {
            return None;
        }
        let port = loop {
            let port = FIRST_PORT + rand::random::<u16>() % PORTS;
            if table.iter().all(|entry| entry.port != port) {
                break port;
            }
        };
        let (answers, receiver) = mpsc::channel(QUEUE);
        table.push(Entry { port, target, answers });
        self.open.store(table.len(), Ordering::Relaxed);
        Some((port, receiver))
    }
}

/// Takes the dial out of the table however its task ends.
struct Registration<'a> {
    dials: &'a Dials,
    port: u16,
}

impl Drop for Registration<'_> {
    fn drop(&mut self) {
        let mut table = self.dials.lock();
        table.retain(|entry| entry.port != self.port);
        self.dials.open.store(table.len(), Ordering::Relaxed);
    }
}

/// An IPv4 TCP packet's sender and the port it came to; None for anything else, a later fragment among it.
fn tcp_ends(packet: &[u8]) -> Option<(SocketAddrV4, u16)> {
    if packet.first()? >> 4 != 4 {
        return None;
    }
    let ihl = usize::from(packet[0] & 0x0f) * 4;
    if ihl < 20 || packet.len() < ihl + 20 || packet[9] != 6 || packet[6] & 0x1f != 0 || packet[7] != 0 {
        return None;
    }
    let from = Ipv4Addr::new(packet[12], packet[13], packet[14], packet[15]);
    let port = |at: usize| u16::from_be_bytes([packet[ihl + at], packet[ihl + at + 1]]);
    Some((SocketAddrV4::new(from, port(0)), port(2)))
}

/// The stack's wire: packets from the tunnel, and packets for it.
#[derive(Default)]
struct Wire {
    arrived: VecDeque<Vec<u8>>,
    leaving: Vec<Vec<u8>>,
}

struct Arrived(Vec<u8>);
struct Leaving<'a>(&'a mut Vec<Vec<u8>>);

impl RxToken for Arrived {
    fn consume<R, F: FnOnce(&[u8]) -> R>(self, f: F) -> R {
        f(&self.0)
    }
}

impl TxToken for Leaving<'_> {
    fn consume<R, F: FnOnce(&mut [u8]) -> R>(self, len: usize, f: F) -> R {
        let mut packet = vec![0; len];
        let result = f(&mut packet);
        self.0.push(packet);
        result
    }
}

impl Device for Wire {
    type RxToken<'a> = Arrived;
    type TxToken<'a> = Leaving<'a>;

    fn receive(&mut self, _now: StackInstant) -> Option<(Arrived, Leaving<'_>)> {
        if self.leaving.len() >= BURST {
            return None;
        }
        Some((Arrived(self.arrived.pop_front()?), Leaving(&mut self.leaving)))
    }

    fn transmit(&mut self, _now: StackInstant) -> Option<Leaving<'_>> {
        // never refused: smoltcp 0.14 takes a fast resend off its list, and stops its timer, before it asks for this token, so
        // a refusal lost both and the connection stood still. What one poll makes is bounded without it: the window once
        // ([SEND_BUFFER], resent or not) and an answer to each of [BURST] arrivals
        Some(Leaving(&mut self.leaving))
    }

    fn capabilities(&self) -> DeviceCapabilities {
        let mut capabilities = DeviceCapabilities::default();
        capabilities.medium = Medium::Ip;
        capabilities.max_transmission_unit = MTU;
        capabilities
    }
}

/// How many sent bytes may wait for the target's word. The stack's own Reno and Cubic take every packet out of its order for a
/// loss and need a timer's second for a second loss in a window: with 5 ms of jitter 6 MB took 45 s, the phone's own TCP 2 s.
/// So the time to the word is watched instead: while it stays near the least seen the amount grows, and past that (a queue
/// on the way, or losses being mended) it is cut to what the link carries in the time allowed.
struct Pace {
    window: usize,
    least: Duration,
    given: u64,
    /// The end of the bytes being timed, and when they were given.
    timed: Option<(u64, Instant)>,
    /// The window held bytes back since the last look, so its size is what the time says something about.
    full: bool,
    /// The link's measure was found once: from there on small steps, or a relay that drops what is over its rate would
    /// meet the same burst every few rounds.
    cut: bool,
}

impl Pace {
    const FIRST: usize = 16 * 1024;
    const STEP: usize = 4 * 1024;
    const SLACK: Duration = Duration::from_millis(50);

    fn new() -> Self {
        Self { window: Self::FIRST, least: Duration::MAX, given: 0, timed: None, full: false, cut: false }
    }

    /// How many bytes may be given with `waiting` without the target's word yet.
    fn room(&mut self, waiting: usize) -> usize {
        let room = self.window.saturating_sub(waiting);
        self.full |= room == 0;
        room
    }

    fn gave(&mut self, bytes: usize, now: Instant) {
        self.given += bytes as u64;
        self.timed.get_or_insert((self.given, now));
    }

    fn heard(&mut self, waiting: usize, now: Instant) {
        let Some((end, at)) = self.timed else {
            return;
        };
        if self.given - (waiting as u64) < end {
            return;
        }
        let took = (now - at).max(Duration::from_millis(1));
        self.least = self.least.min(took);
        let allowed = self.least * 2 + Self::SLACK;
        if took > allowed {
            let fits = self.window as f64 * allowed.as_secs_f64() / took.as_secs_f64();
            self.window = (fits as usize).max(Self::FIRST);
            self.cut = true;
        } else if self.full {
            let more = if self.cut { Self::STEP } else { self.window };
            self.window = (self.window + more).min(SEND_BUFFER);
        }
        self.full = false;
        self.timed = None;
    }
}

struct Stack<'a> {
    dispatcher: &'a Dispatcher,
    tunnel: [u8; 4],
    started: Instant,
    wire: Wire,
    interface: Interface,
    sockets: SocketSet<'static>,
    handle: SocketHandle,
    answers: mpsc::Receiver<Vec<u8>>,
}

impl<'a> Stack<'a> {
    fn new(
        dispatcher: &'a Dispatcher,
        tunnel: [u8; 4],
        port: u16,
        target: SocketAddrV4,
        answers: mpsc::Receiver<Vec<u8>>,
    ) -> Option<Self> {
        let started = Instant::now();
        let mut wire = Wire::default();
        let mut config = Config::new(HardwareAddress::Ip);
        config.random_seed = rand::random();
        let mut interface = Interface::new(config, &mut wire, StackInstant::ZERO);
        let own = Ipv4Addr::from(tunnel);
        interface.update_ip_addrs(|addresses| {
            let _ = addresses.push(IpCidr::new(IpAddress::Ipv4(own), 32));
        });
        interface.routes_mut().add_default_ipv4_route(own).ok()?;
        let mut socket = tcp::Socket::new(
            tcp::SocketBuffer::new(vec![0; RECEIVE_BUFFER]),
            tcp::SocketBuffer::new(vec![0; SEND_BUFFER]),
        );
        socket.set_timeout(Some(smoltcp::time::Duration::from_secs(SILENCE)));
        // the app's own writes are whole messages already, and an SSH keystroke must not wait for an answer
        socket.set_nagle_enabled(false);
        socket.connect(interface.context(), (IpAddress::Ipv4(*target.ip()), target.port()), (own, port)).ok()?;
        let mut sockets = SocketSet::new(Vec::with_capacity(1));
        let handle = sockets.add(socket);
        Some(Self { dispatcher, tunnel, started, wire, interface, sockets, handle, answers })
    }

    fn now(&self) -> StackInstant {
        StackInstant::from_micros(self.started.elapsed().as_micros() as i64)
    }

    fn socket(&mut self) -> &mut tcp::Socket<'static> {
        self.sockets.get_mut(self.handle)
    }

    /// Everything the stack has to say now, on its way to the workers.
    async fn flush(&mut self) {
        loop {
            let now = self.now();
            self.interface.poll(now, &mut self.wire, &mut self.sockets);
            if self.wire.leaving.is_empty() {
                return;
            }
            self.dispatcher.demand.want("соединение приложения");
            let workers = self.dispatcher.workers_snapshot();
            for bytes in self.wire.leaving.drain(..) {
                #[cfg(test)]
                if let Some(target) = self.dispatcher.dials.tap.get() {
                    let _ = target.send(bytes);
                    continue;
                }
                // no stream now: lost, and sent again by the stack
                if workers.is_empty() {
                    continue;
                }
                let Some(mut packet) = self.dispatcher.pool().try_acquire() else {
                    continue;
                };
                let area = packet.read_area();
                if bytes.len() > area.len() {
                    continue;
                }
                area[..bytes.len()].copy_from_slice(&bytes);
                if packet.set_read_len(bytes.len()).is_ok() {
                    self.dispatcher.send_to_workers(packet, &workers, false).await;
                }
            }
        }
    }

    /// Until a packet came or the stack's own timer is due; false when the tunnel this was dialled in is gone.
    async fn wait(&mut self) -> bool {
        let now = self.now();
        let delay = self
            .interface
            .poll_delay(now, &self.sockets)
            .map_or(Duration::from_secs(5), |delay| Duration::from_micros(delay.total_micros()));
        tokio::select! {
            packet = self.answers.recv() => match packet {
                Some(packet) => self.arrive(packet),
                None => return false,
            },
            _ = tokio::time::sleep(delay) => {}
        }
        self.dispatcher.share.tunnel() == self.tunnel
    }

    fn arrive(&mut self, packet: Vec<u8>) {
        self.wire.arrived.push_back(packet);
        while let Ok(packet) = self.answers.try_recv() {
            self.wire.arrived.push_back(packet);
        }
    }

    /// The target answered: Ok; or why not.
    async fn connect(&mut self) -> Result<(), &'static str> {
        loop {
            self.flush().await;
            match self.socket().state() {
                tcp::State::Established | tcp::State::CloseWait => return Ok(()),
                tcp::State::Closed => return Err("refused"),
                _ => {}
            }
            if !self.wait().await {
                return Err("no_tunnel");
            }
        }
    }

    /// Ends the connection for the target too.
    async fn abort(&mut self) {
        self.socket().abort();
        self.flush().await;
    }

    /// Bytes both ways until both sides are done.
    async fn pipe(&mut self, listener: TcpListener) {
        let taken = take(listener);
        tokio::pin!(taken);
        // the target may speak first (SSH does), so the stack runs while the app is on its way to the port
        let local = loop {
            self.flush().await;
            tokio::select! {
                stream = &mut taken => match stream {
                    Some(stream) => break stream,
                    None => return self.abort().await,
                },
                alive = self.wait() => if !alive {
                    return self.abort().await;
                },
            }
        };
        let (mut heard_out, mut said_all) = (false, false);
        let mut linger = None;
        let mut pace = Pace::new();
        loop {
            self.flush().await;
            // to the app
            let socket = self.socket();
            let mut stuck = false;
            while socket.can_recv() {
                match socket.recv(|bytes| match local.try_write(bytes) {
                    Ok(written) => (written, Ok(written)),
                    Err(error) => (0, Err(error)),
                }) {
                    Ok(Ok(0)) => return self.abort().await,
                    Ok(Ok(_)) => {}
                    Ok(Err(error)) if error.kind() == ErrorKind::WouldBlock => {
                        stuck = true;
                        break;
                    }
                    _ => return self.abort().await,
                }
            }
            if !said_all && !socket.can_recv() && !socket.may_recv() {
                said_all = true;
                let _ = socket2::SockRef::from(&local).shutdown(std::net::Shutdown::Write);
            }
            // from the app
            pace.heard(socket.send_queue(), Instant::now());
            let mut held = false;
            while !heard_out && socket.can_send() {
                let allowed = pace.room(socket.send_queue());
                if allowed == 0 {
                    held = true;
                    break;
                }
                match socket.send(|room| {
                    let most = room.len().min(allowed);
                    match local.try_read(&mut room[..most]) {
                        Ok(read) => (read, Ok(read)),
                        Err(error) => (0, Err(error)),
                    }
                }) {
                    Ok(Ok(0)) => {
                        heard_out = true;
                        socket.close();
                        linger = Some(tokio::time::Instant::now() + LINGER);
                    }
                    Ok(Ok(read)) => pace.gave(read, Instant::now()),
                    Ok(Err(error)) if error.kind() == ErrorKind::WouldBlock => break,
                    _ => return self.abort().await,
                }
            }
            match socket.state() {
                tcp::State::Closed | tcp::State::TimeWait if !socket.can_recv() => return self.flush().await,
                _ => {}
            }
            let more = !heard_out && !held && socket.can_send();
            self.flush().await;
            let end = linger.unwrap_or_else(|| tokio::time::Instant::now() + Duration::from_secs(3600));
            let alive = tokio::select! {
                alive = self.wait() => alive,
                ready = local.readable(), if more => ready.is_ok(),
                ready = local.writable(), if stuck => ready.is_ok(),
                _ = tokio::time::sleep_until(end), if linger.is_some() => false,
            };
            if !alive {
                return self.abort().await;
            }
        }
    }
}

/// The one connection of the port, after its CONNECT head. The port is closed with the listener, taken or not.
async fn take(listener: TcpListener) -> Option<TcpStream> {
    tokio::time::timeout(TAKE_TIMEOUT, async move {
        let (mut stream, _) = listener.accept().await?;
        drop(listener);
        stream.set_nodelay(true)?;
        let mut head = Vec::new();
        while !head.ends_with(b"\r\n\r\n") {
            if head.len() >= MAX_HEAD {
                return Err(Error::from(ErrorKind::InvalidData));
            }
            head.push(stream.read_u8().await?);
        }
        if !head.starts_with(b"CONNECT ") {
            return Err(Error::from(ErrorKind::InvalidData));
        }
        stream.write_all(b"HTTP/1.1 200 OK\r\n\r\n").await?;
        Ok(stream)
    })
    .await
    .ok()?
    .ok()
}

fn parse_request(args: &str) -> Option<(u64, String, u16)> {
    let mut fields = args.split('|');
    let id = fields.next()?.trim().parse().ok()?;
    let host = fields.next()?.trim().to_owned();
    let port: u16 = fields.next()?.trim().parse().ok()?;
    (fields.next().is_none() && !host.is_empty() && port != 0).then_some((id, host, port))
}

async fn address(host: &str) -> Result<Ipv4Addr, &'static str> {
    let addresses = crate::dns::global().lookup(host).await.map_err(|_| "name")?;
    addresses
        .into_iter()
        .find_map(|address| match address {
            IpAddr::V4(address) => Some(address),
            IpAddr::V6(_) => None,
        })
        .ok_or("no_ipv4")
}

/// The stdin command: one task per dial, one `DIAL` event when the target answered or did not.
pub fn start(dispatcher: Arc<Dispatcher>, args: &str, events: Events) {
    // no id, nobody to answer
    let Some((id, host, port)) = parse_request(args) else {
        return;
    };
    tokio::spawn(async move {
        let cancel = dispatcher.cancelled();
        let said = |payload: serde_json::Value| events.dial(payload);
        tokio::select! {
            _ = cancel.cancelled() => {}
            _ = run(&dispatcher, id, &host, port, said) => {}
        }
    });
}

async fn run(dispatcher: &Dispatcher, id: u64, host: &str, port: u16, said: impl Fn(serde_json::Value)) {
    let refuse = |error: &str| said(serde_json::json!({"id": id, "error": error}));
    let deadline = tokio::time::Instant::now() + DIAL_TIMEOUT;
    let tunnel = dispatcher.share.tunnel();
    if tunnel == [0; 4] {
        return refuse("no_tunnel");
    }
    let ip = match tokio::time::timeout_at(deadline, address(host)).await {
        Ok(Ok(ip)) => ip,
        Ok(Err(error)) => return refuse(error),
        Err(_) => return refuse("name"),
    };
    // a home network's address is another machine where the tunnel ends: the app goes to it directly
    if crate::direct_relay::is_local_or_private_ip(&IpAddr::V4(ip)) {
        return refuse("private");
    }
    let target = SocketAddrV4::new(ip, port);
    let Some((own_port, answers)) = dispatcher.dials.register(target) else {
        return refuse("busy");
    };
    let _registration = Registration { dials: &dispatcher.dials, port: own_port };
    let Some(mut stack) = Stack::new(dispatcher, tunnel, own_port, target, answers) else {
        return refuse("invalid");
    };
    match tokio::time::timeout_at(deadline, stack.connect()).await {
        Ok(Ok(())) => {}
        Ok(Err(error)) => return refuse(error),
        Err(_) => {
            stack.abort().await;
            return refuse("timeout");
        }
    }
    let listener = match TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await {
        // what waits here waits unseen by the app: on a slow uplink SSH's own ping would stand minutes behind an upload
        // (the kernel's default takes megabytes)
        Ok(listener) if socket2::SockRef::from(&listener).set_recv_buffer_size(LOCAL_BUFFER).is_ok() => listener,
        _ => {
            stack.abort().await;
            return refuse("busy");
        }
    };
    let Ok(local) = listener.local_addr() else {
        return refuse("busy");
    };
    said(serde_json::json!({"id": id, "ip": ip.to_string(), "port": local.port()}));
    stack.pipe(listener).await;
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::packet::PacketPool;
    use serde_json::Value;

    const TUNNEL: &str = "10.66.67.2";
    const TARGET: &str = "203.0.113.7";

    /// A server behind the tunnel on port 22: it greets first, as SSH does, and sends back what it hears. One packet in
    /// `loses` is lost each way (0: none).
    fn server(dispatcher: &Arc<Dispatcher>, loses: usize) {
        let (tap, packets) = mpsc::unbounded_channel();
        assert!(dispatcher.dials.tap.set(tap).is_ok());
        serve(dispatcher, loses, packets, true);
    }

    fn serve(dispatcher: &Arc<Dispatcher>, loses: usize, mut packets: mpsc::UnboundedReceiver<Vec<u8>>, echoes: bool) {
        let dispatcher = dispatcher.clone();
        tokio::spawn(async move {
            let started = Instant::now();
            let now = || StackInstant::from_micros(started.elapsed().as_micros() as i64);
            let mut wire = Wire::default();
            let mut interface = Interface::new(Config::new(HardwareAddress::Ip), &mut wire, now());
            let own: Ipv4Addr = TARGET.parse().unwrap();
            interface.update_ip_addrs(|a| a.push(IpCidr::new(IpAddress::Ipv4(own), 32)).unwrap());
            interface.routes_mut().add_default_ipv4_route(own).unwrap();
            let buffer = || tcp::SocketBuffer::new(vec![0; 65_536]);
            let mut socket = tcp::Socket::new(buffer(), buffer());
            socket.listen(22).unwrap();
            let mut sockets = SocketSet::new(Vec::new());
            let handle = sockets.add(socket);
            let (mut greeted, mut heard, mut count) = (false, VecDeque::new(), 0usize);
            let mut lost = || {
                count += 1;
                loses != 0 && count % loses == 0
            };
            loop {
                interface.poll(now(), &mut wire, &mut sockets);
                let socket = sockets.get_mut::<tcp::Socket>(handle);
                if socket.can_send() && !greeted {
                    greeted = true;
                    socket.send_slice(b"SSH-2.0-test\r\n").unwrap();
                }
                while socket.can_recv() && heard.len() < 65_536 {
                    socket.recv(|bytes| (bytes.len(), heard.extend(bytes.iter().copied()))).unwrap();
                }
                if !echoes {
                    heard.clear();
                }
                while socket.can_send() && !heard.is_empty() {
                    let sent = socket.send_slice(heard.make_contiguous()).unwrap();
                    heard.drain(..sent);
                }
                if socket.state() == tcp::State::CloseWait && heard.is_empty() {
                    socket.close();
                }
                interface.poll(now(), &mut wire, &mut sockets);
                for bytes in wire.leaving.drain(..) {
                    if lost() {
                        continue;
                    }
                    let mut packet = dispatcher.pool().acquire();
                    packet.read_area()[..bytes.len()].copy_from_slice(&bytes);
                    packet.set_read_len(bytes.len()).unwrap();
                    dispatcher.return_packet(packet);
                }
                match tokio::time::timeout(Duration::from_millis(2), packets.recv()).await {
                    Ok(Some(packet)) => {
                        let mut next = Some(packet);
                        while let Some(packet) = next {
                            if !lost() {
                                wire.arrived.push_back(packet);
                            }
                            next = packets.try_recv().ok();
                        }
                    }
                    Ok(None) => return,
                    Err(_) => {}
                }
            }
        });
    }

    fn dispatcher() -> Arc<Dispatcher> {
        let dispatcher = Arc::new(Dispatcher::for_test(PacketPool::new(1024), 64));
        dispatcher.share.set_tunnel(TUNNEL);
        dispatcher
    }

    fn dial(dispatcher: &Arc<Dispatcher>, host: &str, port: u16) -> mpsc::UnboundedReceiver<Value> {
        let (said, answer) = mpsc::unbounded_channel();
        let (dispatcher, host) = (dispatcher.clone(), host.to_owned());
        tokio::spawn(async move {
            run(&dispatcher, 7, &host, port, |payload| said.send(payload).unwrap()).await;
        });
        answer
    }

    async fn connect(port: &Value) -> TcpStream {
        let mut stream = TcpStream::connect(("127.0.0.1", port.as_u64().unwrap() as u16)).await.unwrap();
        stream.write_all(b"CONNECT 203.0.113.7:22 HTTP/1.1\r\nHost: 203.0.113.7:22\r\n\r\n").await.unwrap();
        let mut answer = [0; 19];
        stream.read_exact(&mut answer).await.unwrap();
        assert_eq!(&answer, b"HTTP/1.1 200 OK\r\n\r\n");
        stream
    }

    async fn ended(dispatcher: &Dispatcher) {
        tokio::time::timeout(Duration::from_secs(15), async {
            while dispatcher.dials.open.load(Ordering::Relaxed) != 0 {
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
        })
        .await
        .expect("the dial never ended");
        assert!(dispatcher.dials.lock().is_empty());
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn a_dialled_connection_carries_bytes_both_ways_over_a_lossy_tunnel() {
        let dispatcher = dispatcher();
        server(&dispatcher, 97);
        let answer = dial(&dispatcher, TARGET, 22).recv().await.unwrap();
        assert_eq!((&answer["id"], &answer["ip"]), (&Value::from(7), &Value::from(TARGET)));
        let stream = connect(&answer["port"]).await;
        let (mut reader, mut writer) = stream.into_split();
        let mut greeting = [0; 14];
        reader.read_exact(&mut greeting).await.unwrap();
        assert_eq!(&greeting, b"SSH-2.0-test\r\n");
        let sent: Vec<u8> = (0..3_000_000u32).map(|i| (i.wrapping_mul(2_654_435_761) >> 24) as u8).collect();
        let copy = sent.clone();
        let writing = tokio::spawn(async move {
            writer.write_all(&copy).await.unwrap();
            // the app is done: the target hears it, and what it still sends arrives
            writer.shutdown().await.unwrap();
        });
        let mut back = Vec::new();
        tokio::time::timeout(Duration::from_secs(60), reader.read_to_end(&mut back)).await.unwrap().unwrap();
        writing.await.unwrap();
        assert!(back == sent, "{} bytes back of {}", back.len(), sent.len());
        ended(&dispatcher).await;
        // the port is given up with the connection: the target's last bare ACK may come after it, and is the phone's to refuse
        while let Some(late) = dispatcher.pop_inbound() {
            let late = late.as_slice();
            assert!(late.len() == HEADERS && late[33] == 0x10, "a packet of the dial reached the TUN: {late:02x?}");
        }
        assert!(dispatcher.demand.is_wanted());
    }

    /// The target asks for a lost segment in the same poll in which [BURST] of its packets are answered: the resend must not
    /// be lost for want of room (CI 51478142266: the connection stood until its limit).
    #[test]
    fn a_resend_is_not_lost_when_many_packets_wait() {
        let (own, target): (std::net::SocketAddr, std::net::SocketAddr) =
            (format!("{TUNNEL}:{FIRST_PORT}").parse().unwrap(), format!("{TARGET}:22").parse().unwrap());
        let packet = |seq: u32, ack: u32, flags: u8, payload: &[u8]| {
            let mut bytes = vec![0; HEADERS + payload.len() + if flags & 2 != 0 { 4 } else { 0 }];
            assert!(crate::direct_relay::craft_tcp_packet_into(target, own, seq, ack, flags, payload, &mut bytes));
            bytes
        };
        let word = |packet: &[u8], at: usize| u32::from_be_bytes(packet[at..at + 4].try_into().unwrap());
        let mut wire = Wire::default();
        let mut interface = Interface::new(Config::new(HardwareAddress::Ip), &mut wire, StackInstant::ZERO);
        let address: Ipv4Addr = TUNNEL.parse().unwrap();
        interface.update_ip_addrs(|a| a.push(IpCidr::new(IpAddress::Ipv4(address), 32)).unwrap());
        interface.routes_mut().add_default_ipv4_route(address).unwrap();
        let mut socket = tcp::Socket::new(
            tcp::SocketBuffer::new(vec![0; RECEIVE_BUFFER]),
            tcp::SocketBuffer::new(vec![0; SEND_BUFFER]),
        );
        let to = (IpAddress::Ipv4(TARGET.parse().unwrap()), 22);
        socket.connect(interface.context(), to, (address, FIRST_PORT)).unwrap();
        let mut sockets = SocketSet::new(Vec::new());
        let handle = sockets.add(socket);
        let mut poll = |ms: i64, arrives: Vec<Vec<u8>>, sockets: &mut SocketSet| {
            wire.arrived.extend(arrives);
            interface.poll(StackInstant::from_millis(ms), &mut wire, sockets);
            std::mem::take(&mut wire.leaving)
        };
        let first = word(&poll(0, Vec::new(), &mut sockets)[0], 24).wrapping_add(1);
        poll(1, vec![packet(1_000, first, 0x12, &[])], &mut sockets);
        let socket = sockets.get_mut::<tcp::Socket>(handle);
        assert_eq!(socket.state(), tcp::State::Established);
        assert_eq!(socket.send_slice(&[7; 4_000]).unwrap(), 4_000);
        assert!(poll(2, Vec::new(), &mut sockets).iter().any(|sent| word(sent, 24) == first && sent.len() > HEADERS));
        // the first segment is lost: the target says so four times, and what it sends past a hole is answered at once
        let mut arrives = vec![packet(1_001, first, 0x10, &[]); 4];
        arrives.extend(vec![packet(3_001, first, 0x18, &[7; 100]); BURST]);
        let mut sent = poll(3, arrives, &mut sockets);
        assert!(sent.len() >= BURST, "{} answers: the room was never taken", sent.len());
        sent.extend(poll(4, Vec::new(), &mut sockets));
        assert!(sent.iter().any(|sent| word(sent, 24) == first && sent.len() > HEADERS), "the resend was lost");
    }

    /// A 1 Mbit/s uplink, whose queue delays every answer by more than a round trip: what waits is not sent again (3 MB went
    /// out as 17 over smoltcp 0.12, whose timer stood 5 ms above the usual answer).
    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn a_slow_uplink_carries_little_more_than_was_given() {
        const GIVEN: usize = 500_000;
        let dispatcher = dispatcher();
        let (tap, mut sent) = mpsc::unbounded_channel::<Vec<u8>>();
        let (arrive, packets) = mpsc::unbounded_channel();
        assert!(dispatcher.dials.tap.set(tap).is_ok());
        serve(&dispatcher, 0, packets, false);
        let wire = Arc::new(AtomicUsize::new(0));
        let counted = wire.clone();
        tokio::spawn(async move {
            let mut free = tokio::time::Instant::now();
            while let Some(packet) = sent.recv().await {
                counted.fetch_add(packet.len(), Ordering::Relaxed);
                free = free.max(tokio::time::Instant::now()) + Duration::from_micros(packet.len() as u64 * 8);
                tokio::time::sleep_until(free).await;
                let _ = arrive.send(packet);
            }
        });
        let answer = dial(&dispatcher, TARGET, 22).recv().await.unwrap();
        let mut stream = connect(&answer["port"]).await;
        stream.write_all(&vec![7; GIVEN]).await.unwrap();
        stream.shutdown().await.unwrap();
        let mut rest = Vec::new();
        tokio::time::timeout(Duration::from_secs(30), stream.read_to_end(&mut rest)).await.unwrap().unwrap();
        let wire = wire.load(Ordering::Relaxed);
        assert!((GIVEN..GIVEN * 5 / 4).contains(&wire), "{wire} bytes sent for {GIVEN}");
        ended(&dispatcher).await;
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn the_port_takes_one_connection() {
        let dispatcher = dispatcher();
        server(&dispatcher, 0);
        let answer = dial(&dispatcher, TARGET, 22).recv().await.unwrap();
        let first = connect(&answer["port"]).await;
        let port = answer["port"].as_u64().unwrap() as u16;
        assert!(TcpStream::connect(("127.0.0.1", port)).await.is_err(), "the port is still open");
        drop(first);
        ended(&dispatcher).await;
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn a_new_tunnel_address_ends_the_connection() {
        let dispatcher = dispatcher();
        server(&dispatcher, 0);
        let answer = dial(&dispatcher, TARGET, 22).recv().await.unwrap();
        let mut stream = connect(&answer["port"]).await;
        dispatcher.share.set_tunnel("10.66.67.9");
        stream.write_all(b"anyone there?").await.unwrap();
        let mut rest = Vec::new();
        let _ = tokio::time::timeout(Duration::from_secs(10), stream.read_to_end(&mut rest)).await.unwrap();
        ended(&dispatcher).await;
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn a_dial_that_cannot_be_says_why() {
        let dispatcher = dispatcher();
        // a silent target: no worker, no answer
        let started = Instant::now();
        let mut silent = dial(&dispatcher, TARGET, 22);
        assert_eq!(dial(&dispatcher, "2001:db8::1", 22).recv().await.unwrap()["error"], "no_ipv4");
        assert_eq!(dial(&dispatcher, "192.168.1.10", 22).recv().await.unwrap()["error"], "private");
        assert_eq!(silent.recv().await.unwrap()["error"], "timeout");
        assert!((4.0..5.0).contains(&started.elapsed().as_secs_f32()), "{:?}", started.elapsed());
        ended(&dispatcher).await;
        // a closed port: the target's RST
        server(&dispatcher, 0);
        assert_eq!(dial(&dispatcher, TARGET, 23).recv().await.unwrap()["error"], "refused");
        ended(&dispatcher).await;
        dispatcher.share.set_tunnel("0.0.0.0");
        assert_eq!(dial(&dispatcher, TARGET, 22).recv().await.unwrap()["error"], "no_tunnel");
        assert_eq!(parse_request("7|vps.example|22"), Some((7, "vps.example".to_owned(), 22)));
        for bad in ["", "7|vps.example", "7||22", "7|vps.example|0", "x|vps.example|22", "7|vps.example|22|1"] {
            assert_eq!(parse_request(bad), None, "{bad}");
        }
    }

    #[test]
    fn no_more_waits_for_the_targets_word_than_the_link_carries() {
        let start = Instant::now();
        let at = |ms: u64| start + Duration::from_millis(ms);
        let mut pace = Pace::new();
        // 80 ms to the word and the window full each time: it doubles
        assert_eq!(pace.room(0), 16_384);
        pace.gave(16_384, at(0));
        assert_eq!(pace.room(16_384), 0);
        pace.heard(16_384, at(40));
        assert_eq!(pace.window, 16_384, "nothing was heard yet");
        pace.heard(0, at(80));
        assert_eq!(pace.window, 32_768);
        // a window that held nothing back says nothing: it stays
        pace.gave(100, at(100));
        pace.heard(0, at(180));
        assert_eq!(pace.window, 32_768);
        // 420 ms: half of it is what the link carries in the 210 ms allowed
        pace.gave(32_768, at(200));
        pace.room(32_768);
        pace.heard(0, at(620));
        assert_eq!(pace.window, 16_384);
        // from there on in small steps
        pace.gave(16_384, at(640));
        pace.room(16_384);
        pace.heard(0, at(690));
        assert_eq!(pace.window, 20_480);
        // never below the first, never above the buffer
        pace.gave(16_384, at(700));
        pace.heard(0, at(9_000));
        assert_eq!(pace.window, Pace::FIRST);
        for round in 0..70 {
            pace.gave(1_000, at(10_000 + round * 100));
            pace.room(usize::MAX);
            pace.heard(0, at(10_080 + round * 100));
        }
        assert_eq!(pace.window, SEND_BUFFER);
    }

    #[tokio::test]
    async fn the_phones_own_packets_pass() {
        let dispatcher = dispatcher();
        let packet = |from: &str, to: u16| {
            let mut packet = dispatcher.pool().acquire();
            let (from, to) = (from.parse().unwrap(), std::net::SocketAddr::new(TUNNEL.parse().unwrap(), to));
            assert!(crate::direct_relay::craft_tcp_packet_into(from, to, 1, 1, 0x10, &[], packet.read_area()));
            packet.set_read_len(40).unwrap();
            packet
        };
        dispatcher.return_packet(packet("203.0.113.7:22", FIRST_PORT));
        assert!(dispatcher.pop_inbound().is_some(), "nothing is dialled");
        let (port, mut answers) = dispatcher.dials.register("203.0.113.7:22".parse().unwrap()).unwrap();
        for (from, to) in [("203.0.113.7:22", 40_000), ("203.0.113.7:23", port), ("203.0.113.8:22", port)] {
            dispatcher.return_packet(packet(from, to));
            assert!(dispatcher.pop_inbound().is_some(), "{from} to {to} was taken from the phone");
        }
        dispatcher.return_packet(packet("203.0.113.7:22", port));
        assert!(dispatcher.pop_inbound().is_none());
        assert_eq!(answers.try_recv().unwrap().len(), 40);
        // the table is bounded
        for _ in 1..MAX_DIALS {
            assert!(dispatcher.dials.register("203.0.113.7:22".parse().unwrap()).is_some());
        }
        assert!(dispatcher.dials.register("203.0.113.7:22".parse().unwrap()).is_none());
    }
}
