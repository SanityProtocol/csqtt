//! One TCP connection of the core's own with the session's tunnel address: a small stack (smoltcp) for itself alone, whose
//! packets go the way its owner names ([Road]). The app's own connections (dial.rs) and the proxy's (proxy.rs) stand on it.
use smoltcp::{
    iface::{Config, Interface, SocketHandle, SocketSet},
    phy::{Device, DeviceCapabilities, Medium, RxToken, TxToken},
    socket::tcp,
    time::Instant as StackInstant,
    wire::{HardwareAddress, IpAddress, IpCidr},
};
use std::{
    collections::VecDeque,
    io::ErrorKind,
    net::{Ipv4Addr, SocketAddrV4},
    time::{Duration, Instant},
};
use tokio::{net::TcpStream, sync::mpsc};

/// Nothing heard from the target for this long, while something is owed to it, ends the connection.
const SILENCE: u64 = 60;
/// What is under way from the target at most.
pub(crate) const RECEIVE_BUFFER: usize = 256 * 1024;
/// The local connection's, on the core's side: what waits here waits unseen by the app (the kernel's default takes
/// megabytes).
pub(crate) const LOCAL_BUFFER: usize = 64 * 1024;
/// Packets waiting for a connection's task; one more is lost, as on any full queue, and sent again by the target.
pub(crate) const QUEUE: usize = 512;
pub(crate) const HEADERS: usize = 40;
const MTU: usize = crate::wire_protocol::TUNNEL_TCP_MSS as usize + HEADERS;
/// Packets made before what arrives waits until they are sent on.
pub(crate) const BURST: usize = 16;

/// An IPv4 TCP packet's sender and the port it came to; None for anything else, a later fragment among it.
pub(crate) fn tcp_ends(packet: &[u8]) -> Option<(SocketAddrV4, u16)> {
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
pub(crate) struct Wire {
    pub(crate) arrived: VecDeque<Vec<u8>>,
    pub(crate) leaving: Vec<Vec<u8>>,
}

pub(crate) struct Arrived(Vec<u8>);
pub(crate) struct Leaving<'a>(&'a mut Vec<Vec<u8>>);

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
        // (the send buffer, resent or not) and an answer to each of [BURST] arrivals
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
pub(crate) struct Pace {
    pub(crate) window: usize,
    /// The send buffer: more than that cannot wait.
    most: usize,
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
    pub(crate) const FIRST: usize = 16 * 1024;
    const STEP: usize = 4 * 1024;
    const SLACK: Duration = Duration::from_millis(50);

    pub(crate) fn new(most: usize) -> Self {
        Self { window: Self::FIRST, most, least: Duration::MAX, given: 0, timed: None, full: false, cut: false }
    }

    /// How many bytes may be given with `waiting` without the target's word yet.
    pub(crate) fn room(&mut self, waiting: usize) -> usize {
        let room = self.window.saturating_sub(waiting);
        self.full |= room == 0;
        room
    }

    pub(crate) fn gave(&mut self, bytes: usize, now: Instant) {
        self.given += bytes as u64;
        self.timed.get_or_insert((self.given, now));
    }

    pub(crate) fn heard(&mut self, waiting: usize, now: Instant) {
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
            self.window = (self.window + more).min(self.most);
        }
        self.full = false;
        self.timed = None;
    }
}

/// The way of a stack's packets into the tunnel.
pub(crate) trait Road {
    /// Takes all of `packets`, in their order.
    async fn send(&self, packets: &mut Vec<Vec<u8>>);
    /// False when the tunnel the connection was opened in is gone.
    fn stands(&self) -> bool;
}

/// What becomes of a connection that carries nothing.
#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) enum Quiet {
    /// It ends: an idle one after [SILENCE], one the app has closed after this long.
    Ends(Duration),
    /// An idle one stays, with no timer of its own; one that a side has closed ends after this long with no byte.
    Stays(Duration),
}

pub(crate) struct Stack<R> {
    road: R,
    quiet: Quiet,
    started: Instant,
    wire: Wire,
    interface: Interface,
    sockets: SocketSet<'static>,
    handle: SocketHandle,
    answers: mpsc::Receiver<Vec<u8>>,
}

impl<R: Road> Stack<R> {
    pub(crate) fn new(
        road: R,
        quiet: Quiet,
        own: SocketAddrV4,
        target: SocketAddrV4,
        send_buffer: usize,
        answers: mpsc::Receiver<Vec<u8>>,
    ) -> Option<Self> {
        let started = Instant::now();
        let mut wire = Wire::default();
        let mut config = Config::new(HardwareAddress::Ip);
        config.random_seed = rand::random();
        let mut interface = Interface::new(config, &mut wire, StackInstant::ZERO);
        interface.update_ip_addrs(|addresses| {
            let _ = addresses.push(IpCidr::new(IpAddress::Ipv4(*own.ip()), 32));
        });
        interface.routes_mut().add_default_ipv4_route(*own.ip()).ok()?;
        let mut socket = tcp::Socket::new(
            tcp::SocketBuffer::new(vec![0; RECEIVE_BUFFER]),
            tcp::SocketBuffer::new(vec![0; send_buffer]),
        );
        socket.set_timeout(Some(smoltcp::time::Duration::from_secs(SILENCE)));
        // the app's own writes are whole messages already, and an SSH keystroke must not wait for an answer
        socket.set_nagle_enabled(false);
        let to = (IpAddress::Ipv4(*target.ip()), target.port());
        socket.connect(interface.context(), to, (*own.ip(), own.port())).ok()?;
        let mut sockets = SocketSet::new(Vec::with_capacity(1));
        let handle = sockets.add(socket);
        Some(Self { road, quiet, started, wire, interface, sockets, handle, answers })
    }

    fn now(&self) -> StackInstant {
        StackInstant::from_micros(self.started.elapsed().as_micros() as i64)
    }

    fn socket(&mut self) -> &mut tcp::Socket<'static> {
        self.sockets.get_mut(self.handle)
    }

    /// Everything the stack has to say now, on its way.
    pub(crate) async fn flush(&mut self) {
        loop {
            let now = self.now();
            self.interface.poll(now, &mut self.wire, &mut self.sockets);
            if self.wire.leaving.is_empty() {
                return;
            }
            self.road.send(&mut self.wire.leaving).await;
        }
    }

    /// Until a packet came or the stack's own timer is due; false when the tunnel this was opened in is gone.
    pub(crate) async fn wait(&mut self) -> bool {
        let now = self.now();
        let mut delay = self
            .interface
            .poll_delay(now, &self.sockets)
            .map(|delay| Duration::from_micros(delay.total_micros()));
        if matches!(self.quiet, Quiet::Ends(_)) {
            delay = delay.or(Some(Duration::from_secs(5)));
        }
        tokio::select! {
            packet = self.answers.recv() => match packet {
                Some(packet) => self.arrive(packet),
                None => return false,
            },
            _ = tokio::time::sleep(delay.unwrap_or_default()), if delay.is_some() => {}
        }
        self.road.stands()
    }

    fn arrive(&mut self, packet: Vec<u8>) {
        self.wire.arrived.push_back(packet);
        while let Ok(packet) = self.answers.try_recv() {
            self.wire.arrived.push_back(packet);
        }
    }

    /// The target answered: Ok; or why not.
    pub(crate) async fn connect(&mut self) -> Result<(), &'static str> {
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
    pub(crate) async fn abort(&mut self) {
        self.socket().abort();
        self.flush().await;
    }

    /// Bytes both ways until both sides are done.
    pub(crate) async fn carry(&mut self, local: TcpStream) {
        let quiet = self.quiet;
        let (mut heard_out, mut said_all) = (false, false);
        let mut linger = None;
        let mut pace = Pace::new(self.socket().send_capacity());
        loop {
            self.flush().await;
            // to the app
            let socket = self.socket();
            let (mut stuck, mut moved) = (false, false);
            while socket.can_recv() {
                match socket.recv(|bytes| match local.try_write(bytes) {
                    Ok(written) => (written, Ok(written)),
                    Err(error) => (0, Err(error)),
                }) {
                    Ok(Ok(0)) => return self.abort().await,
                    Ok(Ok(_)) => moved = true,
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
                        if let Quiet::Ends(after) = quiet {
                            linger = Some(tokio::time::Instant::now() + after);
                        }
                    }
                    Ok(Ok(read)) => {
                        moved = true;
                        pace.gave(read, Instant::now());
                    }
                    Ok(Err(error)) if error.kind() == ErrorKind::WouldBlock => break,
                    _ => return self.abort().await,
                }
            }
            match socket.state() {
                tcp::State::Closed | tcp::State::TimeWait if !socket.can_recv() => return self.flush().await,
                _ => {}
            }
            if let Quiet::Stays(after) = quiet {
                // the stack's own timer runs for an idle connection too: it is set only while bytes wait for the target's word
                let owed = socket.send_queue() > 0;
                socket.set_timeout(owed.then_some(smoltcp::time::Duration::from_secs(SILENCE)));
                if (heard_out || said_all) && (moved || linger.is_none()) {
                    linger = Some(tokio::time::Instant::now() + after);
                }
            }
            let more = !heard_out && !held && socket.can_send();
            self.flush().await;
            let end = linger.unwrap_or_else(tokio::time::Instant::now);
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

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use crate::{dispatcher::Dispatcher, packet::PacketPool};
    use std::sync::Arc;
    use tokio::{
        io::{AsyncReadExt, AsyncWriteExt},
        net::TcpListener,
    };

    pub(crate) const TARGET: &str = "203.0.113.7";

    /// A server behind the tunnel on port 22, for `connections` at once: it greets first, as SSH does, and with `echoes`
    /// sends back what it hears. One packet in `loses` is lost each way (0: none).
    pub(crate) fn serve(
        dispatcher: &Arc<Dispatcher>,
        loses: usize,
        mut packets: mpsc::UnboundedReceiver<Vec<u8>>,
        echoes: bool,
        connections: usize,
    ) {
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
            let mut sockets = SocketSet::new(Vec::new());
            let mut served: Vec<_> = (0..connections)
                .map(|_| {
                    let mut socket = tcp::Socket::new(buffer(), buffer());
                    socket.listen(22).unwrap();
                    (sockets.add(socket), false, VecDeque::new())
                })
                .collect();
            let mut count = 0usize;
            let mut lost = || {
                count += 1;
                loses != 0 && count % loses == 0
            };
            loop {
                interface.poll(now(), &mut wire, &mut sockets);
                for (handle, greeted, heard) in &mut served {
                    let socket = sockets.get_mut::<tcp::Socket>(*handle);
                    if socket.can_send() && !*greeted {
                        *greeted = true;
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

    struct Tap(mpsc::UnboundedSender<Vec<u8>>);

    impl Road for Tap {
        async fn send(&self, packets: &mut Vec<Vec<u8>>) {
            for packet in packets.drain(..) {
                let _ = self.0.send(packet);
            }
        }

        fn stands(&self) -> bool {
            true
        }
    }

    /// A stack connected to [serve], and what comes out of the tunnel handed to it.
    async fn connected(quiet: Quiet) -> Stack<Tap> {
        let dispatcher = Arc::new(Dispatcher::for_test(PacketPool::new(1024), 512));
        let (tap, packets) = mpsc::unbounded_channel();
        serve(&dispatcher, 0, packets, true, 1);
        let (answers, receiver) = mpsc::channel(QUEUE);
        tokio::spawn(async move {
            loop {
                while let Some(packet) = dispatcher.pop_inbound() {
                    if answers.send(packet.as_slice().to_vec()).await.is_err() {
                        return;
                    }
                }
                dispatcher.inbound_ready().await;
            }
        });
        let (own, target) = ("10.66.67.2:2000".parse().unwrap(), format!("{TARGET}:22").parse().unwrap());
        let mut stack = Stack::new(Tap(tap), quiet, own, target, 65_536, receiver).unwrap();
        tokio::time::timeout(Duration::from_secs(5), stack.connect()).await.unwrap().unwrap();
        stack
    }

    async fn pair() -> (TcpStream, TcpStream) {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let app = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        (app, listener.accept().await.unwrap().0)
    }

    /// A phone at rest is not woken by the connections it holds; a dial, which ends by itself, has its timer.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn an_idle_connection_that_stays_has_no_timer() {
        for (quiet, timer) in [(Quiet::Stays(Duration::from_secs(1)), false), (Quiet::Ends(Duration::from_secs(1)), true)] {
            let mut stack = connected(quiet).await;
            let (mut app, local) = pair().await;
            app.write_all(b"hello").await.unwrap();
            let carrying = tokio::spawn(async move {
                let _ = tokio::time::timeout(Duration::from_secs(1), stack.carry(local)).await;
                stack
            });
            let mut heard = [0; 19];
            app.read_exact(&mut heard).await.unwrap();
            assert_eq!(&heard, b"SSH-2.0-test\r\nhello");
            let mut stack = carrying.await.unwrap();
            let now = stack.now();
            assert_eq!(stack.interface.poll_delay(now, &stack.sockets).is_some(), timer);
        }
    }

    /// One side has said all it had: the other's bytes still come, and with none the connection ends after its time.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_half_closed_connection_ends_after_its_silence() {
        let mut stack = connected(Quiet::Stays(Duration::from_millis(600))).await;
        // the target hears the goodbye and never says its own
        let (mut app, local) = pair().await;
        stack.road.0 = mpsc::unbounded_channel().0;
        let started = Instant::now();
        app.shutdown().await.unwrap();
        tokio::time::timeout(Duration::from_secs(5), stack.carry(local)).await.expect("it never ended");
        assert!(started.elapsed() >= Duration::from_millis(600), "{:?}", started.elapsed());
    }
}
