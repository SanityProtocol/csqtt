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
/// A connection that carried this much since the last time gives its buffers' pages back once they are empty: their place moves
/// on with every byte, so without that each connection would hold all of them after a while, 384 KB and more.
const GIVE_BACK: usize = 64 * 1024;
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

/// What a connection's owner asks of its stack.
#[derive(Clone, Copy)]
pub(crate) struct Rules {
    pub(crate) quiet: Quiet,
    /// The buffers: what is under way from the target at most, and what waits for its word.
    pub(crate) receive: usize,
    pub(crate) send: usize,
    /// Lost packets go again by what the target says it has, not by three equal answers and a timer of a second.
    pub(crate) mends: bool,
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
    /// The stack's count of losses at the last look, if it mends them: each cuts the window, and it may become smaller than
    /// the first, so that many connections share a narrow link.
    losses: Option<u32>,
}

impl Pace {
    pub(crate) const FIRST: usize = 16 * 1024;
    const LEAST: usize = 4 * 1024;
    const STEP: usize = 4 * 1024;
    const TURN: Duration = Duration::from_millis(25);
    const SLACK: Duration = Duration::from_millis(50);

    pub(crate) fn new(most: usize, losses: Option<u32>) -> Self {
        Self { window: Self::FIRST, most, least: Duration::MAX, given: 0, timed: None, full: false, cut: false, losses }
    }

    fn floor(&self) -> usize {
        if self.losses.is_some() { Self::LEAST } else { Self::FIRST }
    }

    /// With the losses mended the window grows as fast on a long way as on a short one: a step for each [Self::TURN], not for
    /// each answer. Else one upload over 150 ms with a packet in 200 lost takes longer than without the mending.
    fn step(&self) -> usize {
        let turns = self.least.as_secs_f64() / Self::TURN.as_secs_f64();
        if self.losses.is_some() { (Self::STEP as f64 * turns.max(1.0)) as usize } else { Self::STEP }
    }

    /// The stack's count of losses now. What was being timed says nothing any more: a loss was in it.
    pub(crate) fn lost(&mut self, losses: u32) {
        if self.losses.is_some_and(|before| before != losses) {
            (self.losses, self.cut, self.timed) = (Some(losses), true, None);
            self.window = (self.window * 85 / 100).max(Self::LEAST);
        }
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
        // so few bytes make no queue that long: the way itself is longer now
        let longer = self.losses.is_some() && self.window == Self::LEAST && took > self.least * 2 + Self::SLACK;
        self.least = if longer { took } else { self.least.min(took) };
        let allowed = self.least * 2 + Self::SLACK;
        if took > allowed {
            let fits = self.window as f64 * allowed.as_secs_f64() / took.as_secs_f64();
            self.window = (fits as usize).max(self.floor());
            self.cut = true;
        } else if self.full {
            let more = if self.cut { self.step() } else { self.window };
            self.window = (self.window + more).min(self.most);
        }
        self.full = false;
        self.timed = None;
    }
}

/// The memory of a connection's two buffers, apart from the process's allocator: what was never written takes none, and what
/// was goes back to the system by [Mapping::give_back] and at the end. The only one that touches the pointer.
#[cfg(unix)]
struct Mapping {
    at: *mut libc::c_void,
    length: usize,
}

// the memory is this value's alone
#[cfg(unix)]
unsafe impl Send for Mapping {}

#[cfg(unix)]
impl Mapping {
    /// With its two parts for the socket, which must be gone before it is. None: the system gives no such memory.
    fn new(receive: usize, send: usize) -> Option<(Self, tcp::SocketBuffer<'static>, tcp::SocketBuffer<'static>)> {
        let length = receive + send;
        let (access, kind) = (libc::PROT_READ | libc::PROT_WRITE, libc::MAP_PRIVATE | libc::MAP_ANONYMOUS);
        unsafe {
            let at = libc::mmap(std::ptr::null_mut(), length, access, kind, -1, 0);
            if at == libc::MAP_FAILED {
                return None;
            }
            let (receive, send) = std::slice::from_raw_parts_mut(at.cast::<u8>(), length).split_at_mut(receive);
            Some((Self { at, length }, tcp::SocketBuffer::new(receive), tcp::SocketBuffer::new(send)))
        }
    }

    /// Only with nothing in either buffer: what was in them is gone after it. Refused, the memory stays, no more.
    fn give_back(&self) {
        unsafe { libc::madvise(self.at, self.length, libc::MADV_DONTNEED) };
    }

    /// Shows a read of what was given back.
    #[cfg(test)]
    fn spoil(&self) {
        unsafe { std::ptr::write_bytes(self.at.cast::<u8>(), 0xee, self.length) };
    }

    /// Bytes of it that are there now.
    #[cfg(all(test, target_os = "linux"))]
    fn there(&self) -> usize {
        let page = unsafe { libc::sysconf(libc::_SC_PAGESIZE) } as usize;
        let mut seen = vec![0u8; self.length.div_ceil(page)];
        assert_eq!(unsafe { libc::mincore(self.at, self.length, seen.as_mut_ptr()) }, 0);
        seen.iter().filter(|seen| **seen & 1 != 0).count() * page
    }
}

#[cfg(unix)]
impl Drop for Mapping {
    fn drop(&mut self) {
        unsafe { libc::munmap(self.at, self.length) };
    }
}

/// Whether bytes lie in the receive buffer ahead of a hole. The socket does not say so: its own count is of those before the
/// hole.
#[derive(Default)]
struct Holes {
    /// The end of the furthest bytes that arrived.
    arrived: Option<u32>,
    /// The last word to the target: it has all before this.
    told: Option<u32>,
}

impl Holes {
    fn arrive(&mut self, packet: &[u8]) {
        let Some(tcp) = tcp_ends(packet).and_then(|_| packet.get(usize::from(packet[0] & 0x0f) * 4..)) else {
            return;
        };
        let total = usize::from(u16::from_be_bytes([packet[2], packet[3]]));
        let headers = packet.len() - tcp.len() + usize::from(tcp[12] >> 4) * 4;
        let end = u32::from_be_bytes([tcp[4], tcp[5], tcp[6], tcp[7]]).wrapping_add(total.saturating_sub(headers) as u32);
        if self.arrived.is_none_or(|arrived| (end.wrapping_sub(arrived) as i32) > 0) {
            self.arrived = Some(end);
        }
    }

    /// A packet of the stack's own, whose IPv4 header is 20 bytes.
    fn leave(&mut self, packet: &[u8]) {
        if packet.len() >= HEADERS && packet[33] & 0x10 != 0 {
            self.told = Some(u32::from_be_bytes([packet[28], packet[29], packet[30], packet[31]]));
        }
    }

    fn none(&self) -> bool {
        self.arrived.zip(self.told).is_some_and(|(arrived, told)| (told.wrapping_sub(arrived) as i32) >= 0)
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
    rules: Rules,
    started: Instant,
    wire: Wire,
    interface: Interface,
    sockets: SocketSet<'static>,
    handle: SocketHandle,
    answers: mpsc::Receiver<Vec<u8>>,
    holes: Holes,
    /// Bytes carried since the buffers' memory was given back.
    carried: usize,
    /// After `sockets`, which hold its parts. None: they are the allocator's, and nothing is given back.
    #[cfg(unix)]
    memory: Option<Mapping>,
    /// tests: at every moment it may, with what it gave back spoiled
    #[cfg(test)]
    always: bool,
}

impl<R: Road> Stack<R> {
    pub(crate) fn new(
        road: R,
        rules: Rules,
        own: SocketAddrV4,
        target: SocketAddrV4,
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
        let plain = |size: usize| tcp::SocketBuffer::new(vec![0; size]);
        #[cfg(unix)]
        let (memory, receive, send) = match Mapping::new(rules.receive, rules.send) {
            Some((memory, receive, send)) => (Some(memory), receive, send),
            None => (None, plain(rules.receive), plain(rules.send)),
        };
        #[cfg(not(unix))]
        let (receive, send) = (plain(rules.receive), plain(rules.send));
        let mut socket = tcp::Socket::new(receive, send);
        socket.set_timeout(Some(smoltcp::time::Duration::from_secs(SILENCE)));
        // the app's own writes are whole messages already, and an SSH keystroke must not wait for an answer
        socket.set_nagle_enabled(false);
        socket.set_loss_recovery(rules.mends);
        let to = (IpAddress::Ipv4(*target.ip()), target.port());
        socket.connect(interface.context(), to, (*own.ip(), own.port())).ok()?;
        let mut sockets = SocketSet::new(Vec::with_capacity(1));
        let handle = sockets.add(socket);
        Some(Self {
            road,
            rules,
            started,
            wire,
            interface,
            sockets,
            handle,
            answers,
            holes: Holes::default(),
            carried: 0,
            #[cfg(unix)]
            memory,
            #[cfg(test)]
            always: false,
        })
    }

    fn now(&self) -> StackInstant {
        StackInstant::from_micros(self.started.elapsed().as_micros() as i64)
    }

    fn socket(&mut self) -> &mut tcp::Socket<'static> {
        self.sockets.get_mut(self.handle)
    }

    /// What arrived is taken in, and what there is to say is made.
    fn poll(&mut self, now: StackInstant) {
        self.interface.poll(now, &mut self.wire, &mut self.sockets);
        self.wire.leaving.iter().for_each(|packet| self.holes.leave(packet));
    }

    /// Everything the stack has to say now, on its way.
    pub(crate) async fn flush(&mut self) {
        loop {
            self.poll(self.now());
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
        if matches!(self.rules.quiet, Quiet::Ends(_)) {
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
        let mut next = Some(packet);
        while let Some(packet) = next {
            self.holes.arrive(&packet);
            self.wire.arrived.push_back(packet);
            next = self.answers.try_recv().ok();
        }
    }

    /// The buffers' memory goes back to the system when enough was carried and nothing is in them.
    fn give_back(&mut self) {
        let enough = self.carried >= GIVE_BACK;
        #[cfg(test)]
        let enough = enough || self.always;
        let socket = self.sockets.get::<tcp::Socket>(self.handle);
        let empty = socket.recv_queue() == 0 && socket.send_queue() == 0 && self.wire.arrived.is_empty();
        if !enough || !empty || !self.holes.none() {
            return;
        }
        self.carried = 0;
        #[cfg(unix)]
        if let Some(memory) = &self.memory {
            memory.give_back();
            #[cfg(test)]
            if self.always {
                memory.spoil();
            }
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
        let Rules { quiet, mends, .. } = self.rules;
        let (mut heard_out, mut said_all) = (false, false);
        let mut linger = None;
        let socket = self.socket();
        // the connect's own losses are none of its bytes'
        let mut pace = Pace::new(socket.send_capacity(), mends.then_some(socket.losses()));
        loop {
            self.flush().await;
            // to the app
            let socket = self.socket();
            let (mut stuck, mut moved) = (false, 0);
            while socket.can_recv() {
                match socket.recv(|bytes| match local.try_write(bytes) {
                    Ok(written) => (written, Ok(written)),
                    Err(error) => (0, Err(error)),
                }) {
                    Ok(Ok(0)) => return self.abort().await,
                    Ok(Ok(written)) => moved += written,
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
            pace.lost(socket.losses());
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
                        moved += read;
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
                if (heard_out || said_all) && (moved > 0 || linger.is_none()) {
                    linger = Some(tokio::time::Instant::now() + after);
                }
            }
            let more = !heard_out && !held && socket.can_send();
            self.carried += moved;
            self.flush().await;
            self.give_back();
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
        let rules = Rules { quiet, receive: RECEIVE_BUFFER, send: 65_536, mends: matches!(quiet, Quiet::Stays(_)) };
        let mut stack = Stack::new(Tap(tap), rules, own, target, receiver).unwrap();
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

    /// 1 MB each way touches every page of both buffers; none stays with a connection that is idle again, and what comes
    /// after is whole.
    #[cfg(target_os = "linux")]
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn an_idle_connection_holds_little_memory() {
        let mut stack = connected(Quiet::Stays(Duration::from_secs(1))).await;
        let (app, local) = pair().await;
        let (mut reader, mut writer) = app.into_split();
        let talk = tokio::spawn(async move {
            reader.read_exact(&mut [0; 14]).await.unwrap();
            for round in 0..3u8 {
                let sent: Vec<u8> = (0..1_000_000u32).map(|i| (i.wrapping_mul(2_654_435_761) >> 24) as u8 ^ round).collect();
                let mut back = vec![0; sent.len()];
                let (wrote, read) = tokio::join!(writer.write_all(&sent), reader.read_exact(&mut back));
                (wrote.unwrap(), read.unwrap());
                assert!(back == sent, "round {round}");
            }
            (reader, writer)
        });
        let ends = tokio::select! {
            _ = stack.carry(local) => panic!("it ended"),
            ends = talk => ends.unwrap(),
        };
        let there = stack.memory.as_ref().unwrap().there();
        assert!(there <= 2 * GIVE_BACK, "{there} bytes held of {}", RECEIVE_BUFFER + 65_536);
        drop(ends);
    }

    /// Numbers that are the same in every run of a seed.
    struct Dice(u64);

    impl Dice {
        fn below(&mut self, most: u64) -> u64 {
            self.0 ^= self.0 << 13;
            self.0 ^= self.0 >> 7;
            self.0 ^= self.0 << 17;
            self.0 % most
        }
    }

    /// The byte at `at` of a stream: no two places near each other look alike, and it is never what [Mapping::spoil] writes
    /// for long.
    fn byte(at: usize, way: u32) -> u8 {
        ((at as u32 ^ way).wrapping_mul(2_654_435_761) >> 24) as u8
    }

    /// Adds `by` to a sequence number of the far end in a packet: its own (`own`), or the word to it.
    fn shift(packet: &mut [u8], own: bool, by: u32) {
        let at = if own { 24 } else { 28 };
        if !own && packet[33] & 0x10 == 0 {
            return;
        }
        let number = u32::from_be_bytes(packet[at..at + 4].try_into().unwrap()).wrapping_add(by);
        packet[at..at + 4].copy_from_slice(&number.to_be_bytes());
        packet[36..38].fill(0);
        let address = |at: usize| Ipv4Addr::new(packet[at], packet[at + 1], packet[at + 2], packet[at + 3]);
        let sum = crate::direct_relay::tcp_checksum_v4(address(12), address(16), &packet[20..]);
        packet[36..38].copy_from_slice(&sum.to_be_bytes());
    }

    /// One connection over a link that loses, reorders and repeats, on a clock of its own: every byte is checked on both
    /// sides, and the memory is given back, and spoiled, at every moment it may be. The far end's numbers begin just below
    /// 2^32. Returns how often it was given back, and how often only a hole forbade it.
    fn stream(seed: u64, mends: bool) -> (usize, usize) {
        let mut dice = Dice(seed.wrapping_mul(0x9e37_79b9_7f4a_7c15) | 1);
        let (own, target): (SocketAddrV4, SocketAddrV4) =
            ("10.66.67.2:2000".parse().unwrap(), format!("{TARGET}:22").parse().unwrap());
        let (tap, _never) = mpsc::unbounded_channel();
        let (_answers, receiver) = mpsc::channel(1);
        let rules = Rules { quiet: Quiet::Stays(HOUR), receive: RECEIVE_BUFFER, send: 32_768, mends };
        let mut stack = Stack::new(Tap(tap), rules, own, target, receiver).unwrap();
        stack.always = true;
        let mut wire = Wire::default();
        let mut config = Config::new(HardwareAddress::Ip);
        config.random_seed = seed;
        let mut interface = Interface::new(config, &mut wire, StackInstant::ZERO);
        interface.update_ip_addrs(|a| a.push(IpCidr::new(IpAddress::Ipv4(*target.ip()), 32)).unwrap());
        interface.routes_mut().add_default_ipv4_route(*target.ip()).unwrap();
        let buffer = || tcp::SocketBuffer::new(vec![0; 65_536]);
        let mut sockets = SocketSet::new(Vec::new());
        let mut far = tcp::Socket::new(buffer(), buffer());
        far.listen(22).unwrap();
        let far = sockets.add(far);

        let down = 20_000 + dice.below(400_000) as usize;
        let up = dice.below(60_000) as usize;
        let (loses, repeats, jitter) = (dice.below(8), dice.below(5), 1 + dice.below(30_000));
        let (mut sent, mut heard) = ([0usize; 2], [0usize; 2]);
        let (mut given, mut forbidden) = (0, 0);
        let mut by = None;
        // what is under way: when it arrives, in what order it left, whether to the stack
        let mut link = std::collections::BTreeMap::<(i64, usize, bool), Vec<u8>>::new();
        let (mut now, mut order) = (0i64, 0usize);
        while heard != [down, up] {
            assert!(now < 3_600_000_000, "seed {seed}: it stands still at {heard:?} of {down} and {up}");
            let mut look = |stack: &mut Stack<Tap>| {
                let socket = stack.sockets.get::<tcp::Socket>(stack.handle);
                let empty = socket.recv_queue() == 0 && socket.send_queue() == 0 && stack.wire.arrived.is_empty();
                given += usize::from(empty && stack.holes.none());
                forbidden += usize::from(empty && !stack.holes.none());
                stack.give_back();
            };
            while link.first_key_value().is_some_and(|(key, _)| key.0 <= now) {
                let ((_, _, here), packet) = link.pop_first().unwrap();
                if here { stack.arrive(packet) } else { wire.arrived.push_back(packet) }
                look(&mut stack);
            }
            let at = StackInstant::from_micros(now);
            stack.poll(at);
            look(&mut stack);
            interface.poll(at, &mut wire, &mut sockets);
            let near = stack.socket();
            while near.can_recv() && dice.below(4) != 0 {
                let most = 1 + dice.below(5_000) as usize;
                let from = heard[0];
                heard[0] += near
                    .recv(|bytes| {
                        let taken = bytes.len().min(most);
                        for (index, got) in bytes[..taken].iter().enumerate() {
                            assert!(*got == byte(from + index, 1), "seed {seed}: byte {} of the download is wrong", from + index);
                        }
                        (taken, taken)
                    })
                    .unwrap();
            }
            look(&mut stack);
            let near = stack.socket();
            // as carry() has it: after a run of losses the far end waits a minute with a resend
            let owed = near.send_queue() > 0;
            near.set_timeout(owed.then_some(smoltcp::time::Duration::from_secs(SILENCE)));
            if near.can_send() && sent[1] < up {
                let end = up.min(sent[1] + 1 + dice.below(4_000) as usize);
                sent[1] += near.send_slice(&(sent[1]..end).map(|at| byte(at, 2)).collect::<Vec<_>>()).unwrap();
            }
            look(&mut stack);
            let there = sockets.get_mut::<tcp::Socket>(far);
            if there.can_send() && sent[0] < down {
                let end = down.min(sent[0] + 1 + dice.below(30_000) as usize);
                sent[0] += there.send_slice(&(sent[0]..end).map(|at| byte(at, 1)).collect::<Vec<_>>()).unwrap();
            }
            while there.can_recv() {
                let from = heard[1];
                heard[1] += there
                    .recv(|bytes| {
                        let right = bytes.iter().enumerate().all(|(index, got)| *got == byte(from + index, 2));
                        assert!(right, "seed {seed}: the upload is wrong after byte {from}");
                        (bytes.len(), bytes.len())
                    })
                    .unwrap();
            }
            stack.poll(at);
            interface.poll(at, &mut wire, &mut sockets);
            look(&mut stack);
            for (here, leaving) in [(false, &mut stack.wire.leaving), (true, &mut wire.leaving)] {
                for mut packet in leaving.drain(..) {
                    if here {
                        let isn = || u32::from_be_bytes(packet[24..28].try_into().unwrap());
                        let by = *by.get_or_insert_with(|| (u32::MAX - dice.below(down as u64) as u32).wrapping_sub(isn()));
                        shift(&mut packet, true, by);
                    } else {
                        shift(&mut packet, false, by.unwrap_or(0).wrapping_neg());
                    }
                    for _ in 0..1 + usize::from(dice.below(100) < repeats) {
                        order += 1;
                        if dice.below(100) >= loses {
                            link.insert((now + 10_000 + dice.below(jitter) as i64, order, here), packet.clone());
                        }
                    }
                }
            }
            let mut delays = [stack.interface.poll_delay(at, &stack.sockets), interface.poll_delay(at, &sockets)]
                .into_iter()
                .flatten()
                .map(|delay| now + delay.total_micros() as i64)
                .chain(link.first_key_value().map(|(key, _)| key.0))
                .min()
                .unwrap_or(now);
            if sent != [down, up] || stack.socket().can_recv() {
                // the two ends go on by themselves
                delays = delays.min(now + 5_000);
            }
            now = delays.max(now + 100);
        }
        (given, forbidden)
    }

    const HOUR: Duration = Duration::from_secs(3600);

    /// The proof that nothing is in the buffers holds at every moment, over loss, reordering, repeats and the numbers' wrap,
    /// whichever way lost packets go again.
    #[test]
    fn no_byte_is_lost_with_the_memory_given_back() {
        let runs: u64 = std::env::var("CSQTT_STREAMS").ok().and_then(|runs| runs.parse().ok()).unwrap_or(400);
        let next = std::sync::atomic::AtomicU64::new(1);
        let sums = [const { std::sync::atomic::AtomicUsize::new(0) }; 2];
        let relaxed = std::sync::atomic::Ordering::Relaxed;
        std::thread::scope(|scope| {
            for _ in 0..4 {
                scope.spawn(|| {
                    loop {
                        let seed = next.fetch_add(1, relaxed);
                        if seed > 2 * runs {
                            return;
                        }
                        let (given, forbidden) = stream(1 + seed / 2, seed % 2 == 0);
                        sums[0].fetch_add(given, relaxed);
                        sums[1].fetch_add(forbidden, relaxed);
                    }
                });
            }
        });
        let [given, forbidden] = sums.map(|sum| sum.into_inner());
        println!("{runs} streams: given back {given} times, {forbidden} times only a hole forbade it");
        assert!(given > 50 * runs as usize && forbidden > 10 * runs as usize, "{given} and {forbidden}: too few to say anything");
    }

    /// A line up to a target that takes everything at once: 20 Mbit/s, 5 ms of jitter.
    #[derive(Clone, Copy)]
    struct Line {
        /// There and back, in ms.
        way: i64,
        /// Of 1,000 packets, each way.
        loses: u64,
        /// So many ms more, every other half second, with the order kept.
        swings: i64,
        /// So many ms more from the first second on.
        longer: i64,
        /// Words of 500 bytes, so many ms apart, 60 of them; 0: 3 MB at once.
        apart: i64,
    }

    impl Line {
        const CLEAN: Self = Self { way: 50, loses: 0, swings: 0, longer: 0, apart: 0 };
    }

    /// An upload as [Stack::carry] sends it, on a clock of its own: how long it took in ms, and how many segments carried
    /// nothing new.
    fn upload(seed: u64, line: Line, mends: bool) -> (i64, usize) {
        let size = if line.apart > 0 { 60 * 500 } else { 3_000_000 };
        let mut dice = Dice(seed.wrapping_mul(0x9e37_79b9_7f4a_7c15) | 1);
        let (own, target): (SocketAddrV4, SocketAddrV4) =
            ("10.66.67.2:2000".parse().unwrap(), format!("{TARGET}:22").parse().unwrap());
        let (tap, _never) = mpsc::unbounded_channel();
        let (_answers, receiver) = mpsc::channel(1);
        let rules = Rules { quiet: Quiet::Stays(HOUR), receive: RECEIVE_BUFFER, send: 128 * 1024, mends };
        let mut stack = Stack::new(Tap(tap), rules, own, target, receiver).unwrap();
        let mut wire = Wire::default();
        let mut interface = Interface::new(Config::new(HardwareAddress::Ip), &mut wire, StackInstant::ZERO);
        interface.update_ip_addrs(|a| a.push(IpCidr::new(IpAddress::Ipv4(*target.ip()), 32)).unwrap());
        interface.routes_mut().add_default_ipv4_route(*target.ip()).unwrap();
        let mut sockets = SocketSet::new(Vec::new());
        let mut far = tcp::Socket::new(tcp::SocketBuffer::new(vec![0; 1 << 20]), tcp::SocketBuffer::new(vec![0; 4096]));
        far.listen(22).unwrap();
        let far = sockets.add(far);
        let (mut pace, start) = (None, Instant::now());
        let (mut given, mut heard, mut again) = (0, 0, 0);
        let mut top = None::<u32>;
        let mut link = std::collections::BTreeMap::<(i64, usize, bool), Vec<u8>>::new();
        let (mut now, mut order, mut free, mut before) = (0i64, 0usize, 0i64, [0i64; 2]);
        while heard < size {
            assert!(now < 600_000_000, "seed {seed}: it stands still at {heard}");
            let (at, moment) = (StackInstant::from_micros(now), start + Duration::from_micros(now as u64));
            while link.first_key_value().is_some_and(|(key, _)| key.0 <= now) {
                let ((_, _, here), packet) = link.pop_first().unwrap();
                if here { stack.arrive(packet) } else { wire.arrived.push_back(packet) }
                // each for itself: a target answers every segment past a hole
                stack.poll(at);
                interface.poll(at, &mut wire, &mut sockets);
            }
            let near = stack.socket();
            if near.may_send() {
                let pace = pace.get_or_insert_with(|| Pace::new(near.send_capacity(), mends.then_some(near.losses())));
                pace.lost(near.losses());
                pace.heard(near.send_queue(), moment);
                let said = if line.apart > 0 { size.min((now / 1000 / line.apart + 1) as usize * 500) } else { size };
                while near.can_send() && given < said {
                    let allowed = pace.room(near.send_queue()).min(said - given);
                    if allowed == 0 {
                        break;
                    }
                    let took = near.send(|room| { let took = room.len().min(allowed); (took, took) }).unwrap();
                    pace.gave(took, moment);
                    given += took;
                }
            }
            let there = sockets.get_mut::<tcp::Socket>(far);
            while there.can_recv() {
                heard += there.recv(|bytes| (bytes.len(), bytes.len())).unwrap();
            }
            stack.poll(at);
            interface.poll(at, &mut wire, &mut sockets);
            for (here, leaving) in [(false, &mut stack.wire.leaving), (true, &mut wire.leaving)] {
                for packet in leaving.drain(..) {
                    let mut out = now;
                    if !here {
                        let headers = 20 + usize::from(packet[32] >> 4) * 4;
                        let end = u32::from_be_bytes(packet[24..28].try_into().unwrap()).wrapping_add((packet.len() - headers) as u32);
                        let new = top.is_none_or(|top| (end.wrapping_sub(top) as i32) > 0);
                        again += usize::from(!new && packet.len() > headers);
                        if new {
                            top = Some(end);
                        }
                        free = free.max(now) + packet.len() as i64 * 8 / 20;
                        out = free;
                    }
                    if dice.below(1000) >= line.loses {
                        order += 1;
                        let longer = if out >= 1_000_000 { line.longer * 500 } else { 0 };
                        let mut comes = out + line.way * 500 + longer + dice.below(5_000) as i64;
                        if line.swings > 0 {
                            comes += if out / 500_000 % 2 == 1 { line.swings * 1000 } else { 0 };
                            comes = comes.max(before[usize::from(here)]);
                            before[usize::from(here)] = comes;
                        }
                        link.insert((comes, order, here), packet);
                    }
                }
            }
            now = [stack.interface.poll_delay(at, &stack.sockets), interface.poll_delay(at, &sockets)]
                .into_iter()
                .flatten()
                .map(|delay| now + delay.total_micros() as i64)
                .chain(link.first_key_value().map(|(key, _)| key.0))
                .chain((line.apart > 0).then(|| (now / 1000 / line.apart + 1) * line.apart * 1000))
                .min()
                .expect("something is always to come")
                .max(now + 1);
        }
        (now / 1000, again)
    }

    /// An upload that mends its losses is the faster one on a short way and on a long one, with one packet in 200 lost and with
    /// two, and no more than one in 25 goes again.
    #[test]
    fn a_mending_upload_does_not_wait_for_its_losses() {
        const RUNS: usize = 24;
        for (way, loses) in [(40, 5), (40, 10), (150, 5), (150, 10)] {
            let sum = |mends| {
                let one = |seed| upload(seed, Line { way, loses, ..Line::CLEAN }, mends);
                (1..=RUNS as u64).map(one).fold((0, 0), |sum, one| (sum.0 + one.0, sum.1 + one.1))
            };
            let (mending, waiting) = (sum(true), sum(false));
            let what = format!("{way} ms, {loses} of 1,000 lost: {mending:?} against {waiting:?} ms and packets again");
            println!("{what}");
            assert!(mending.0 * 100 < waiting.0 * 95, "{what}");
            assert!(mending.1 * 25 < RUNS * 3_000_000 / usize::from(crate::wire_protocol::TUNNEL_TCP_MSS), "{what}");
        }
    }

    /// The way becomes 300 ms longer for good, as when the phone moves to a slower network: an upload finds its speed again, and
    /// words a second apart do not each go twice.
    #[test]
    fn a_way_that_became_longer_is_learned() {
        for seed in 1..=6 {
            for way in [20, 50] {
                let (took, _) = upload(seed, Line { way, longer: 300, ..Line::CLEAN }, true);
                assert!(took < 10_000, "seed {seed}, {way} ms: 3 MB took {took} ms");
            }
            let (_, again) = upload(seed, Line { longer: 300, apart: 1000, ..Line::CLEAN }, true);
            assert!(again < 6, "seed {seed}: {again} of 60 words went again");
        }
    }

    /// Nothing is lost, and the line's delay jumps by 100 ms and back: nothing goes again.
    #[test]
    fn what_is_only_late_does_not_go_again() {
        for (seed, mends) in [(1, true), (2, true), (3, true), (1, false)] {
            assert_eq!(upload(seed, Line { swings: 100, ..Line::CLEAN }, mends).1, 0, "seed {seed}, mends {mends}");
        }
    }

    #[test]
    fn each_loss_makes_the_window_smaller() {
        // the connect lost a packet: none of these bytes
        let mut pace = Pace::new(128 * 1024, Some(1));
        pace.lost(1);
        assert_eq!((pace.window, pace.cut), (Pace::FIRST, false));
        pace.lost(2);
        assert_eq!((pace.window, pace.cut), (13_926, true));
        pace.lost(2);
        assert_eq!(pace.window, 13_926, "one loss counts once");
        for losses in 3..20 {
            pace.lost(losses);
        }
        assert_eq!(pace.window, Pace::LEAST);
    }

    /// Bytes ahead of a hole are in the buffer though the socket counts none: the pages stay until the hole is filled.
    #[test]
    fn bytes_ahead_of_a_hole_keep_the_memory() {
        let (own, target) = ("10.66.67.2:2000".parse().unwrap(), format!("{TARGET}:22").parse().unwrap());
        let arrives = |seq: u32, payload: &[u8]| {
            let mut bytes = vec![0; HEADERS + payload.len()];
            assert!(crate::direct_relay::craft_tcp_packet_into(target, own, seq, 1, 0x10, payload, &mut bytes));
            bytes
        };
        let leaves = |ack: u32| {
            let mut bytes = vec![0; HEADERS];
            assert!(crate::direct_relay::craft_tcp_packet_into(own, target, 1, ack, 0x10, &[], &mut bytes));
            bytes
        };
        // the numbers pass their end on the way
        let start = u32::MAX - 150;
        let mut holes = Holes::default();
        assert!(!holes.none(), "nothing is known yet");
        holes.arrive(&arrives(start, &[1; 100]));
        assert!(!holes.none(), "arrived and not told of yet");
        holes.leave(&leaves(start.wrapping_add(100)));
        assert!(holes.none());
        holes.arrive(&arrives(start.wrapping_add(200), &[3; 100]));
        holes.leave(&leaves(start.wrapping_add(100)));
        assert!(!holes.none(), "a hole of 100 bytes");
        holes.arrive(&arrives(start.wrapping_add(100), &[2; 100]));
        assert!(!holes.none());
        holes.leave(&leaves(start.wrapping_add(300)));
        assert!(holes.none());
        // an old one again changes nothing
        holes.arrive(&arrives(start, &[1; 100]));
        assert!(holes.none());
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
