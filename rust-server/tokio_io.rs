use crate::packet::{
    PACKET_CAPACITY, PacketBuf, PacketBuffer, PacketPool, TUN_MTU, TUN_TX_SLOTS, UDP_TX_SLOTS,
    packet_pool_size, socket_addr_to_storage, storage_to_socket_addr,
};
use anyhow::{Context, Result};
use socket2::{Domain, Protocol, Socket, Type};
use std::{
    collections::VecDeque,
    io,
    net::{IpAddr, Ipv4Addr, SocketAddr},
    os::fd::{AsRawFd, RawFd},
    time::Duration,
};
use tokio::io::{Interest, unix::AsyncFd};
use tokio::net::UdpSocket;

pub const TICK_INTERVAL_MS: u64 = 100;
pub const MAX_DATAGRAMS: usize = 32;
pub const MAX_RX_PER_PASS: usize = 32;
pub const TUN_RX_DRAIN_BATCH: usize = 32;
const UDP_CONTROL_BYTES: usize = 128;
const URGENCY_FLUSH_SYSCALLS: usize = 1;
pub const UDP_RECV_BUFFER_BYTES: usize = 512 * 1024;
pub const UDP_SEND_BUFFER_BYTES: usize = 64 * 1024;
pub const RESERVED_CONTROL_SLOTS: usize = 32;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum UdpDatagramMode {
    #[default]
    Batch,
}

impl UdpDatagramMode {
    pub const fn label(self) -> &'static str {
        "recvmmsg/sendmmsg"
    }
}

fn configured_udp_datagram_mode() -> UdpDatagramMode {
    UdpDatagramMode::Batch
}

#[derive(Clone, Copy, Debug, Default)]
pub struct IoCounters {
    pub udp_datagram_mode: UdpDatagramMode,
    pub udp_rx_packets: u64,
    pub udp_rx_bytes: u64,
    pub udp_rx_errors: u64,
    pub udp_rx_eagain: u64,
    pub udp_rx_enobufs: u64,
    pub udp_recv_syscalls: u64,
    pub udp_tx_packets: u64,
    pub udp_tx_bytes: u64,
    pub udp_tx_errors: u64,
    pub udp_tx_drops: u64,
    pub udp_tx_eagain: u64,
    pub udp_tx_enobufs: u64,
    pub udp_send_syscalls: u64,
    pub tun_rx_packets: u64,
    pub tun_rx_bytes: u64,
    pub tun_rx_errors: u64,
    pub tun_tx_packets: u64,
    pub tun_tx_bytes: u64,
    pub tun_tx_errors: u64,
    pub tun_tx_drops: u64,
    pub readiness_wakeups: u64,
    pub free_udp_tx_slots: u64,
    pub free_tun_tx_slots: u64,
    pub packet_pool_capacity: u64,
    pub packet_pool_allocated: u64,
    pub packet_pool_retained: u64,
}

#[repr(align(8))]
struct ControlBuffer([u8; UDP_CONTROL_BYTES]);

impl ControlBuffer {
    const fn new() -> Self {
        Self([0; UDP_CONTROL_BYTES])
    }

    fn as_mut_ptr(&mut self) -> *mut u8 {
        self.0.as_mut_ptr()
    }

    fn len(&self) -> usize {
        self.0.len()
    }
}

pub struct UdpTxSlot {
    buffer: Option<PacketBuf>,
    peer: libc::sockaddr_storage,
    peer_len: libc::socklen_t,
    control: ControlBuffer,
    control_len: usize,
    owner_key: u8,
}

impl UdpTxSlot {
    fn new() -> Self {
        Self {
            buffer: None,
            peer: unsafe { std::mem::zeroed() },
            peer_len: 0,
            control: ControlBuffer::new(),
            control_len: 0,
            owner_key: 0,
        }
    }

    fn prepare_current(&mut self, peer: SocketAddr, source_ip: Option<IpAddr>) {
        self.peer_len = socket_addr_to_storage(peer, &mut self.peer);
        self.control_len = match (peer, source_ip) {
            (SocketAddr::V4(_), Some(IpAddr::V4(ip))) => {
                write_ipv4_pktinfo_control(ip, &mut self.control)
            }
            _ => 0,
        };
    }
}

struct TunTxSlot {
    buffer: Option<PacketBuf>,
}

impl TunTxSlot {
    fn new() -> Self {
        Self { buffer: None }
    }
}

pub struct TunDevice(tun::Device);

impl AsRawFd for TunDevice {
    fn as_raw_fd(&self) -> RawFd {
        self.0.as_raw_fd()
    }
}

pub struct TokioIo {
    pub(crate) udp: UdpSocket,
    pub(crate) tun: AsyncFd<TunDevice>,
    udp_tx: Vec<UdpTxSlot>,
    packet_pool: PacketPool,
    free_udp_tx: VecDeque<usize>,
    pending_udp_tx: VecDeque<usize>,
    tun_rx: PacketBuffer,
    tun_tx: Vec<TunTxSlot>,
    free_tun_tx: VecDeque<usize>,
    pending_tun_tx: VecDeque<usize>,
    rx_batch: [PacketBuffer; MAX_DATAGRAMS],
    rx_peers: [libc::sockaddr_storage; MAX_DATAGRAMS],
    rx_controls: [ControlBuffer; MAX_DATAGRAMS],
    rx_iovecs: [libc::iovec; MAX_DATAGRAMS],
    rx_msgs: [libc::mmsghdr; MAX_DATAGRAMS],
    tx_iovecs: [libc::iovec; MAX_DATAGRAMS],
    tx_msgs: [libc::mmsghdr; MAX_DATAGRAMS],
    udp_datagram_mode: UdpDatagramMode,
    counters: IoCounters,
    tun_fatal: bool,
    _kernel_networking: KernelNetworking,
    client_in_flight: [u16; 256],
}

pub struct PacketSink<'a> {
    tun_fd: RawFd,
    packet_pool: &'a mut PacketPool,
    udp_tx: &'a mut [UdpTxSlot],
    tun_tx: &'a mut [TunTxSlot],
    free_udp_tx: &'a mut VecDeque<usize>,
    pending_udp_tx: &'a mut VecDeque<usize>,
    free_tun_tx: &'a mut VecDeque<usize>,
    pending_tun_tx: &'a mut VecDeque<usize>,
    counters: &'a mut IoCounters,
    tun_fatal: &'a mut bool,
    urgent_udp_flush: &'a mut bool,
    client_in_flight: &'a mut [u16; 256],
}

pub trait PacketOutput {
    fn client_data_headroom(
        &self,
        client_key: usize,
        active_clients: usize,
        active_streams: usize,
    ) -> usize;

    fn send_udp_prioritized<F>(
        &mut self,
        peer: SocketAddr,
        source_ip: Option<IpAddr>,
        duplicate: bool,
        priority: bool,
        build: F,
    ) -> bool
    where
        F: FnOnce(&mut PacketBuf) -> bool;

    #[allow(clippy::too_many_arguments)]
    fn send_udp_client_with_headroom<F>(
        &mut self,
        client_key: usize,
        peer: SocketAddr,
        source_ip: Option<IpAddr>,
        duplicate: bool,
        priority: bool,
        headroom: usize,
        build: F,
    ) -> bool
    where
        F: FnOnce(&mut PacketBuf) -> bool;

    fn request_udp_flush(&mut self);

    fn write_tun(&mut self, payload: &[u8]) -> bool;
}

impl PacketSink<'_> {
    #[inline(always)]
    pub fn client_data_headroom(
        &self,
        client_key: usize,
        active_clients: usize,
        active_streams: usize,
    ) -> usize {
        if self.free_udp_tx.len() <= RESERVED_CONTROL_SLOTS {
            return 0;
        }
        let available = UDP_TX_SLOTS.saturating_sub(RESERVED_CONTROL_SLOTS);
        let active_n = active_clients.max(1);
        let fair_share = (available / active_n).max(8);
        // Each allocation is rate-limited to ~2 Mbit (client token bucket:
        // 247_000 B/s). To hold that rate the path needs ~2 Mbit * RTT worth of
        // packets in flight; at ~40 ms that is ~10 packets per stream. So the
        // per-client window scales linearly with the stream count (10 st -> ~20
        // Mbit, 50 -> ~100, 100 -> ~200), and fair_share is the real ceiling.
        let stream_limit = (active_streams.max(1) * 10).clamp(64, available);
        let client_quota = fair_share.min(stream_limit);
        let in_flight = self.client_in_flight[client_key.min(254)] as usize;
        client_quota.saturating_sub(in_flight)
    }

    #[cfg(test)]
    #[inline(always)]
    pub fn has_client_data_slot(
        &self,
        client_key: usize,
        active_clients: usize,
        active_streams: usize,
    ) -> bool {
        self.client_data_headroom(client_key, active_clients, active_streams) > 0
    }

    #[inline]
    #[allow(clippy::too_many_arguments)]
    pub fn send_udp_client_with_headroom<F>(
        &mut self,
        client_key: usize,
        peer: SocketAddr,
        source_ip: Option<IpAddr>,
        _duplicate: bool,
        priority: bool,
        headroom: usize,
        build: F,
    ) -> bool
    where
        F: FnOnce(&mut PacketBuf) -> bool,
    {
        if !priority && headroom == 0 {
            self.counters.udp_tx_drops = self.counters.udp_tx_drops.saturating_add(1);
            return false;
        }
        if self.free_udp_tx.is_empty() {
            self.counters.udp_tx_drops = self.counters.udp_tx_drops.saturating_add(1);
            return false;
        }
        let Some(slot_id) = self.free_udp_tx.pop_front() else {
            self.counters.udp_tx_drops = self.counters.udp_tx_drops.saturating_add(1);
            return false;
        };
        let Some(mut buffer) = self.packet_pool.try_acquire() else {
            self.free_udp_tx.push_front(slot_id);
            self.counters.udp_tx_drops = self.counters.udp_tx_drops.saturating_add(1);
            return false;
        };
        if !build(&mut buffer) {
            self.packet_pool.recycle(buffer);
            self.free_udp_tx.push_front(slot_id);
            self.counters.udp_tx_drops = self.counters.udp_tx_drops.saturating_add(1);
            return false;
        }
        let owner = if priority {
            255
        } else {
            client_key.min(254) as u8
        };
        let slot = &mut self.udp_tx[slot_id];
        slot.buffer = Some(buffer);
        slot.owner_key = owner;
        slot.prepare_current(peer, source_ip);
        if !priority {
            self.client_in_flight[owner as usize] =
                self.client_in_flight[owner as usize].saturating_add(1);
        }
        if priority {
            let insert_pos = self
                .pending_udp_tx
                .iter()
                .position(|&id| self.udp_tx[id].owner_key != 255)
                .unwrap_or(self.pending_udp_tx.len());
            self.pending_udp_tx.insert(insert_pos, slot_id);
            *self.urgent_udp_flush = true;
        } else {
            self.pending_udp_tx.push_back(slot_id);
        }
        true
    }

    #[inline]
    pub fn send_udp_prioritized<F>(
        &mut self,
        peer: SocketAddr,
        source_ip: Option<IpAddr>,
        duplicate: bool,
        priority: bool,
        build: F,
    ) -> bool
    where
        F: FnOnce(&mut PacketBuf) -> bool,
    {
        let headroom = self.client_data_headroom(0, 1, 1);
        self.send_udp_client_with_headroom(0, peer, source_ip, duplicate, priority, headroom, build)
    }

    #[inline(always)]
    pub fn request_udp_flush(&mut self) {
        *self.urgent_udp_flush = true;
    }

    /// Card p3-server-mss-in-code: every packet from a client reaches the TUN here (protocol.rs's whole and reassembled
    /// paths and InjectTun; flush_tun_tx writes only what this queued), so a SYN of a client that does not clamp itself
    /// is lowered to the client's own MSS before the kernel sees it, whatever it is bound for: forwarded, the box's own
    /// address, the transparent proxy. Any other packet costs the test's first compares, no copy.
    #[inline]
    pub fn write_tun(&mut self, payload: &[u8]) -> bool {
        if crate::mss_clamp::needs_mss_clamp(payload, crate::wire_protocol::TUNNEL_TCP_MSS) {
            return self.write_tun_clamped(payload);
        }
        self.write_tun_as_is(payload)
    }

    /// A SYN to lower: the packet is borrowed, so the copy is lowered. Once a connection, from old clients only.
    #[cold]
    #[inline(never)]
    fn write_tun_clamped(&mut self, payload: &[u8]) -> bool {
        let mut storage = [0u8; PACKET_CAPACITY];
        // longer than any packet the TUN takes (its MTU is 1 500): written as it is, as before
        let Some(copy) = storage.get_mut(..payload.len()) else {
            return self.write_tun_as_is(payload);
        };
        copy.copy_from_slice(payload);
        crate::mss_clamp::clamp_tcp_mss(copy, crate::wire_protocol::TUNNEL_TCP_MSS);
        self.write_tun_as_is(copy)
    }

    #[inline]
    fn write_tun_as_is(&mut self, payload: &[u8]) -> bool {
        if self.pending_tun_tx.is_empty() {
            match write_tun_packet(self.tun_fd, payload) {
                Ok(()) => {
                    self.counters.tun_tx_packets = self.counters.tun_tx_packets.saturating_add(1);
                    self.counters.tun_tx_bytes = self
                        .counters
                        .tun_tx_bytes
                        .saturating_add(payload.len() as u64);
                    return true;
                }
                Err(error)
                    if error.kind() == io::ErrorKind::WouldBlock
                        || error.raw_os_error() == Some(libc::ENOBUFS) => {}
                Err(error) if is_fatal_tun_write_error(&error) => {
                    eprintln!(
                        "[TUN] packet write failed (fatal): {error}; len={} head={:02x?}",
                        payload.len(),
                        &payload[..payload.len().min(8)]
                    );
                    self.counters.tun_tx_errors = self.counters.tun_tx_errors.saturating_add(1);
                    self.counters.tun_tx_drops = self.counters.tun_tx_drops.saturating_add(1);
                    *self.tun_fatal = true;
                    return false;
                }
                Err(_) => {
                    self.counters.tun_tx_errors = self.counters.tun_tx_errors.saturating_add(1);
                    self.counters.tun_tx_drops = self.counters.tun_tx_drops.saturating_add(1);
                    return false;
                }
            }
        }
        let Some(slot_id) = self.free_tun_tx.pop_front() else {
            self.counters.tun_tx_drops = self.counters.tun_tx_drops.saturating_add(1);
            return false;
        };
        let Some(mut buffer) = self.packet_pool.try_acquire() else {
            self.free_tun_tx.push_front(slot_id);
            self.counters.tun_tx_drops = self.counters.tun_tx_drops.saturating_add(1);
            return false;
        };
        if !buffer.copy_from(payload) {
            self.packet_pool.recycle(buffer);
            self.free_tun_tx.push_front(slot_id);
            self.counters.tun_tx_drops = self.counters.tun_tx_drops.saturating_add(1);
            return false;
        }
        self.tun_tx[slot_id].buffer = Some(buffer);
        self.pending_tun_tx.push_back(slot_id);
        true
    }
}

impl PacketOutput for PacketSink<'_> {
    #[inline(always)]
    fn client_data_headroom(
        &self,
        client_key: usize,
        active_clients: usize,
        active_streams: usize,
    ) -> usize {
        PacketSink::client_data_headroom(self, client_key, active_clients, active_streams)
    }

    #[inline]
    fn send_udp_prioritized<F>(
        &mut self,
        peer: SocketAddr,
        source_ip: Option<IpAddr>,
        duplicate: bool,
        priority: bool,
        build: F,
    ) -> bool
    where
        F: FnOnce(&mut PacketBuf) -> bool,
    {
        PacketSink::send_udp_prioritized(self, peer, source_ip, duplicate, priority, build)
    }

    #[inline]
    fn send_udp_client_with_headroom<F>(
        &mut self,
        client_key: usize,
        peer: SocketAddr,
        source_ip: Option<IpAddr>,
        duplicate: bool,
        priority: bool,
        headroom: usize,
        build: F,
    ) -> bool
    where
        F: FnOnce(&mut PacketBuf) -> bool,
    {
        PacketSink::send_udp_client_with_headroom(
            self, client_key, peer, source_ip, duplicate, priority, headroom, build,
        )
    }

    #[inline(always)]
    fn request_udp_flush(&mut self) {
        PacketSink::request_udp_flush(self)
    }

    #[inline]
    fn write_tun(&mut self, payload: &[u8]) -> bool {
        PacketSink::write_tun(self, payload)
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum RxOutcome {
    Batch(usize),
    Drained,
}

/// How long a start waits for the server before it to let its port go.
const UDP_PORT_WAIT: Duration = Duration::from_secs(3);

/// The server's UDP socket, bound alone (card p3-move-twice). With SO_REUSEADDR on both, Linux gives every packet to the
/// newest socket: a second server on the port took the first one's clients before its panel's port stopped it, at each of its
/// restarts. Without it on either of them the second bind fails, an older server's too. The option is set where the port is
/// shared by address: beside a socket at a more exact one (systemd-resolved's 127.0.0.53:53), which takes none of ours, and
/// for a server at one address of several or on port 53, where another program may come later to the other addresses.
/// Under swgPanel nothing is waited for: its node waits for the old server itself, and looks early whether this one runs.
async fn bind_server_udp(domain: Domain, listen: SocketAddr) -> Result<Socket> {
    let wait = if crate::swgpanel::run_by_swg() { Duration::ZERO } else { UDP_PORT_WAIT };
    let deadline = tokio::time::Instant::now() + wait;
    loop {
        let socket = Socket::new(domain, Type::DGRAM, Some(Protocol::UDP)).context("create UDP socket")?;
        match socket.bind(&listen.into()) {
            Ok(()) => {
                if !listen.ip().is_unspecified() || listen.port() == 53 {
                    socket.set_reuse_address(true)?;
                }
                return Ok(socket);
            }
            Err(error) if error.kind() == std::io::ErrorKind::AddrInUse => {
                if !udp_port_held(listen) {
                    socket.set_reuse_address(true)?;
                    match socket.bind(&listen.into()) {
                        Ok(()) => return Ok(socket),
                        Err(error) if error.kind() != std::io::ErrorKind::AddrInUse => return Err(error).with_context(|| format!("bind {listen}")),
                        Err(_) => {}
                    }
                }
                if tokio::time::Instant::now() >= deadline {
                    anyhow::bail!("UDP {} is held by another server", listen.port());
                }
                tokio::time::sleep(Duration::from_millis(100)).await;
            }
            Err(error) => return Err(error).with_context(|| format!("bind {listen}")),
        }
    }
}

/// Another socket has [listen]'s port for the same addresses. Tables that cannot be read count as held: the port is in use.
fn udp_port_held(listen: SocketAddr) -> bool {
    let tables: Vec<String> = ["/proc/net/udp", "/proc/net/udp6"].iter().filter_map(|path| std::fs::read_to_string(path).ok()).collect();
    tables.is_empty() || tables.iter().any(|table| holds_udp(table, listen))
}

/// A row of /proc/net/udp[6] on [listen]'s port at the same address, or for a server on every address at any wildcard. One at
/// a more exact address keeps its own packets and takes none of ours; one on every address loses none but ours.
fn holds_udp(table: &str, listen: SocketAddr) -> bool {
    table.lines().skip(1).filter_map(|line| line.split_whitespace().nth(1)?.split_once(':')).any(|(address, port)| {
        u16::from_str_radix(port, 16).ok() == Some(listen.port())
            && ((listen.ip().is_unspecified() && address.bytes().all(|byte| byte == b'0')) || Some(address.to_ascii_uppercase()) == proc_address(listen.ip()))
    })
}

/// An address as the kernel prints it there: its 32-bit words, each in the machine's own byte order.
fn proc_address(ip: IpAddr) -> Option<String> {
    let bytes = match ip {
        IpAddr::V4(ip) => ip.octets().to_vec(),
        IpAddr::V6(ip) => ip.octets().to_vec(),
    };
    bytes.chunks(4).map(|word| Some(format!("{:08X}", u32::from_ne_bytes(word.try_into().ok()?)))).collect()
}

impl TokioIo {
    pub async fn new(listen: SocketAddr, tun_iface: &str, tun_addr: &str) -> Result<Self> {
        let udp_datagram_mode = configured_udp_datagram_mode();
        eprintln!("[DATAPLANE] UDP I/O mode: {}", udp_datagram_mode.label());
        let domain = if listen.is_ipv4() {
            Domain::IPV4
        } else {
            Domain::IPV6
        };
        let raw_socket = bind_server_udp(domain, listen).await?;
        raw_socket.set_recv_buffer_size(UDP_RECV_BUFFER_BYTES)?;
        raw_socket.set_send_buffer_size(UDP_SEND_BUFFER_BYTES)?;
        let ipv4_pktinfo_enabled = listen.is_ipv4()
            && set_socket_int(
                raw_socket.as_raw_fd(),
                libc::IPPROTO_IP,
                libc::IP_PKTINFO,
                1,
            )
            .is_ok();
        if listen.is_ipv4() && !ipv4_pktinfo_enabled {
            eprintln!("[DATAPLANE] IP_PKTINFO unavailable; UDP source address symmetry disabled");
        }
        raw_socket
            .set_nonblocking(true)
            .context("set UDP nonblocking mode")?;
        let std_socket = std::net::UdpSocket::from(raw_socket);
        let udp = UdpSocket::from_std(std_socket).context("register UDP socket in tokio")?;

        let address = tun_addr
            .parse::<Ipv4Addr>()
            .with_context(|| format!("invalid TUN address {tun_addr}"))?;
        let tun_name = tun_iface.to_owned();
        let (device, kernel_networking) = tokio::task::spawn_blocking(move || -> Result<_> {
            let mut config = tun::Configuration::default();
            config
                .tun_name(tun_name.as_str())
                .address(address)
                .netmask((255, 255, 255, 0))
                .mtu(TUN_MTU)
                .up();
            let device = create_tun_device(&config, &tun_name)?;
            device.set_nonblock().context("set TUN nonblocking mode")?;
            set_tun_txqueuelen(&tun_name);
            let kernel_networking = KernelNetworking::install(&tun_name);
            Ok((device, kernel_networking))
        })
        .await
        .context("join TUN setup task")??;
        let tun = AsyncFd::new(TunDevice(device)).context("register TUN in tokio")?;

        Ok(Self {
            udp,
            tun,
            udp_tx: (0..UDP_TX_SLOTS).map(|_| UdpTxSlot::new()).collect(),
            packet_pool: PacketPool::new(packet_pool_size()),
            free_udp_tx: (0..UDP_TX_SLOTS).collect(),
            pending_udp_tx: VecDeque::with_capacity(UDP_TX_SLOTS),
            tun_rx: PacketBuffer::new(),
            tun_tx: (0..TUN_TX_SLOTS).map(|_| TunTxSlot::new()).collect(),
            free_tun_tx: (0..TUN_TX_SLOTS).collect(),
            pending_tun_tx: VecDeque::with_capacity(TUN_TX_SLOTS),
            rx_batch: std::array::from_fn(|_| PacketBuffer::new()),
            rx_peers: [unsafe { std::mem::zeroed() }; MAX_DATAGRAMS],
            rx_controls: std::array::from_fn(|_| ControlBuffer::new()),
            rx_iovecs: [libc::iovec {
                iov_base: std::ptr::null_mut(),
                iov_len: 0,
            }; MAX_DATAGRAMS],
            rx_msgs: std::array::from_fn(|_| unsafe { std::mem::zeroed() }),
            tx_iovecs: [libc::iovec {
                iov_base: std::ptr::null_mut(),
                iov_len: 0,
            }; MAX_DATAGRAMS],
            tx_msgs: std::array::from_fn(|_| unsafe { std::mem::zeroed() }),
            udp_datagram_mode,
            counters: IoCounters {
                udp_datagram_mode,
                ..IoCounters::default()
            },
            tun_fatal: false,
            _kernel_networking: kernel_networking,
            client_in_flight: [0; 256],
        })
    }

    pub fn with_sink<R>(&mut self, process: impl FnOnce(&mut PacketSink<'_>) -> R) -> R {
        let mut urgent_udp_flush = false;
        let output = {
            let tun_fd = self.tun.as_raw_fd();
            let Self {
                udp_tx,
                packet_pool,
                tun_tx,
                free_udp_tx,
                pending_udp_tx,
                free_tun_tx,
                pending_tun_tx,
                counters,
                tun_fatal,
                client_in_flight,
                ..
            } = self;
            let mut sink = PacketSink {
                tun_fd,
                packet_pool,
                udp_tx,
                tun_tx,
                free_udp_tx,
                pending_udp_tx,
                free_tun_tx,
                pending_tun_tx,
                counters,
                tun_fatal,
                urgent_udp_flush: &mut urgent_udp_flush,
                client_in_flight,
            };
            process(&mut sink)
        };
        if urgent_udp_flush {
            self.flush_udp_tx(URGENCY_FLUSH_SYSCALLS);
        }
        output
    }

    pub fn dispatch_udp_rx<L>(&mut self, budget: usize, logic: &mut L) -> RxOutcome
    where
        L: FnMut(SocketAddr, Option<IpAddr>, &mut [u8], &mut PacketSink<'_>),
    {
        let packet_limit = budget.min(MAX_DATAGRAMS);
        if packet_limit == 0 {
            return RxOutcome::Drained;
        }
        let udp_fd = self.udp.as_raw_fd();
        let tun_fd = self.tun.as_raw_fd();
        for index in 0..packet_limit {
            self.rx_iovecs[index] = libc::iovec {
                iov_base: self.rx_batch[index].as_mut_ptr().cast(),
                iov_len: PACKET_CAPACITY,
            };
            self.rx_msgs[index] = unsafe { std::mem::zeroed() };
            let msg = &mut self.rx_msgs[index].msg_hdr;
            msg.msg_name = (&mut self.rx_peers[index] as *mut libc::sockaddr_storage).cast();
            msg.msg_namelen = std::mem::size_of::<libc::sockaddr_storage>() as libc::socklen_t;
            msg.msg_iov = &mut self.rx_iovecs[index];
            msg.msg_iovlen = 1;
            msg.msg_control = self.rx_controls[index].as_mut_ptr().cast();
            msg.msg_controllen = UDP_CONTROL_BYTES as _;
        }
        let received = self.udp.try_io(Interest::READABLE, || {
            loop {
                let result = unsafe {
                    libc::recvmmsg(
                        udp_fd,
                        self.rx_msgs.as_mut_ptr(),
                        packet_limit as _,
                        libc::MSG_DONTWAIT as _,
                        std::ptr::null_mut(),
                    )
                };
                if result < 0 {
                    let error = io::Error::last_os_error();
                    if error.kind() == io::ErrorKind::Interrupted {
                        continue;
                    }
                    return Err(error);
                }
                return Ok(result as usize);
            }
        });
        let received = match received {
            Err(error) if error.kind() == io::ErrorKind::WouldBlock => {
                self.counters.udp_rx_eagain = self.counters.udp_rx_eagain.saturating_add(1);
                return RxOutcome::Drained;
            }
            Err(error) => {
                self.counters.udp_rx_errors = self.counters.udp_rx_errors.saturating_add(1);
                if error.raw_os_error() == Some(libc::ENOBUFS) {
                    self.counters.udp_rx_enobufs = self.counters.udp_rx_enobufs.saturating_add(1);
                }
                return RxOutcome::Drained;
            }
            Ok(0) => return RxOutcome::Drained,
            Ok(count) => count.min(packet_limit),
        };
        self.counters.udp_recv_syscalls = self.counters.udp_recv_syscalls.saturating_add(1);
        let mut urgent_udp_flush = false;
        for index in 0..received {
            let msg = &self.rx_msgs[index].msg_hdr;
            let len = self.rx_msgs[index].msg_len as usize;
            if msg.msg_flags & libc::MSG_TRUNC != 0 || len > PACKET_CAPACITY {
                self.counters.udp_rx_errors = self.counters.udp_rx_errors.saturating_add(1);
                continue;
            }
            if !self.rx_batch[index].set_len(len) {
                self.counters.udp_rx_errors = self.counters.udp_rx_errors.saturating_add(1);
                continue;
            }
            let Some(peer) = storage_to_socket_addr(&self.rx_peers[index], msg.msg_namelen) else {
                self.counters.udp_rx_errors = self.counters.udp_rx_errors.saturating_add(1);
                continue;
            };
            let control_len = (msg.msg_controllen as usize).min(self.rx_controls[index].len());
            let local_ip = parse_ipv4_pktinfo_destination(unsafe {
                std::slice::from_raw_parts(
                    self.rx_controls[index].0.as_ptr().cast::<u8>(),
                    control_len,
                )
            })
            .map(IpAddr::V4);
            self.counters.udp_rx_packets = self.counters.udp_rx_packets.saturating_add(1);
            self.counters.udp_rx_bytes = self.counters.udp_rx_bytes.saturating_add(len as u64);
            {
                let Self {
                    udp_tx,
                    packet_pool,
                    tun_tx,
                    free_udp_tx,
                    pending_udp_tx,
                    free_tun_tx,
                    pending_tun_tx,
                    counters,
                    tun_fatal,
                    client_in_flight,
                    ..
                } = self;
                let packet = self.rx_batch[index].as_mut_slice();
                let mut sink = PacketSink {
                    tun_fd,
                    packet_pool,
                    udp_tx,
                    tun_tx,
                    free_udp_tx,
                    pending_udp_tx,
                    free_tun_tx,
                    pending_tun_tx,
                    counters,
                    tun_fatal,
                    urgent_udp_flush: &mut urgent_udp_flush,
                    client_in_flight,
                };
                logic(peer, local_ip, packet, &mut sink);
            }
        }
        if urgent_udp_flush {
            self.flush_udp_tx(URGENCY_FLUSH_SYSCALLS);
        }
        RxOutcome::Batch(received)
    }

    pub fn read_tun_rx<L>(&mut self, max_packets: usize, logic: &mut L) -> io::Result<RxOutcome>
    where
        L: FnMut(&mut [u8], &mut PacketSink<'_>),
    {
        let tun_fd = self.tun.as_raw_fd();
        let mut processed = 0usize;
        let mut urgent_udp_flush = false;
        let mut drained = false;
        while processed < max_packets {
            let buffer = &mut self.tun_rx;
            let read = self.tun.try_io(Interest::READABLE, |_| {
                loop {
                    let result = unsafe {
                        libc::read(tun_fd, buffer.as_mut_ptr().cast(), buffer.capacity())
                    };
                    if result < 0 {
                        let error = io::Error::last_os_error();
                        if error.kind() == io::ErrorKind::Interrupted {
                            continue;
                        }
                        return Err(error);
                    }
                    return Ok(result as usize);
                }
            });
            let len = match read {
                Err(error) if error.kind() == io::ErrorKind::WouldBlock => {
                    drained = true;
                    break;
                }
                Err(error) => {
                    self.counters.tun_rx_errors = self.counters.tun_rx_errors.saturating_add(1);
                    return Err(error);
                }
                Ok(0) => {
                    self.counters.tun_rx_errors = self.counters.tun_rx_errors.saturating_add(1);
                    return Err(io::Error::new(
                        io::ErrorKind::UnexpectedEof,
                        "TUN packet reader returned EOF",
                    ));
                }
                Ok(len) => len,
            };
            if !self.tun_rx.set_len(len) {
                self.counters.tun_rx_errors = self.counters.tun_rx_errors.saturating_add(1);
                continue;
            }
            self.counters.tun_rx_packets = self.counters.tun_rx_packets.saturating_add(1);
            self.counters.tun_rx_bytes = self.counters.tun_rx_bytes.saturating_add(len as u64);
            {
                let Self {
                    udp_tx,
                    packet_pool,
                    tun_tx,
                    free_udp_tx,
                    pending_udp_tx,
                    free_tun_tx,
                    pending_tun_tx,
                    counters,
                    tun_fatal,
                    client_in_flight,
                    ..
                } = self;
                let packet = self.tun_rx.as_mut_slice();
                // card p3-server-mss-in-code: a SYN-ACK (or SYN) to a client, from a site through the box or from the
                // box itself, asks it for segments no larger than its own clamp would; in place, the buffer is ours
                crate::mss_clamp::clamp_tcp_mss(packet, crate::wire_protocol::TUNNEL_TCP_MSS);
                let mut sink = PacketSink {
                    tun_fd,
                    packet_pool,
                    udp_tx,
                    tun_tx,
                    free_udp_tx,
                    pending_udp_tx,
                    free_tun_tx,
                    pending_tun_tx,
                    counters,
                    tun_fatal,
                    urgent_udp_flush: &mut urgent_udp_flush,
                    client_in_flight,
                };
                logic(packet, &mut sink);
            }
            processed += 1;
        }
        if urgent_udp_flush {
            self.flush_udp_tx(URGENCY_FLUSH_SYSCALLS);
        }
        if drained {
            Ok(RxOutcome::Drained)
        } else {
            Ok(RxOutcome::Batch(processed))
        }
    }

    pub fn flush_udp_tx(&mut self, max_syscalls: usize) {
        let udp_fd = self.udp.as_raw_fd();
        let mut syscalls = 0usize;
        while self.pending_udp_tx_len() != 0 && syscalls < max_syscalls {
            let Some(slot_id) = self.front_pending_udp_tx() else {
                return;
            };
            if self.udp_tx[slot_id].buffer.is_none() {
                if let Some(slot_id) = self.pop_pending_udp_tx() {
                    let owner = self.udp_tx[slot_id].owner_key as usize;
                    if owner < 255 {
                        self.client_in_flight[owner] =
                            self.client_in_flight[owner].saturating_sub(1);
                    }
                    self.counters.udp_tx_errors = self.counters.udp_tx_errors.saturating_add(1);
                    self.counters.udp_tx_drops = self.counters.udp_tx_drops.saturating_add(1);
                    self.free_udp_tx.push_back(slot_id);
                }
                continue;
            }
            let mut packet_count = 0usize;
            for queued_slot in self.pending_udp_tx.iter().copied().take(MAX_DATAGRAMS) {
                let Some(buffer) = self.udp_tx[queued_slot].buffer.as_mut() else {
                    break;
                };
                self.tx_iovecs[packet_count] = libc::iovec {
                    iov_base: buffer.as_mut_ptr().cast(),
                    iov_len: buffer.len(),
                };
                let slot = &mut self.udp_tx[queued_slot];
                self.tx_msgs[packet_count] = unsafe { std::mem::zeroed() };
                let msg = &mut self.tx_msgs[packet_count].msg_hdr;
                msg.msg_name = (&mut slot.peer as *mut libc::sockaddr_storage).cast();
                msg.msg_namelen = slot.peer_len;
                msg.msg_iov = &mut self.tx_iovecs[packet_count];
                msg.msg_iovlen = 1;
                msg.msg_control = if slot.control_len > 0 {
                    slot.control.as_mut_ptr().cast()
                } else {
                    std::ptr::null_mut()
                };
                msg.msg_controllen = slot.control_len as _;
                packet_count += 1;
            }
            if packet_count == 0 {
                return;
            }
            syscalls += 1;
            let mut tx_enobufs = false;
            let sent = self.udp.try_io(Interest::WRITABLE, || {
                loop {
                    let result = unsafe {
                        libc::sendmmsg(
                            udp_fd,
                            self.tx_msgs.as_mut_ptr(),
                            packet_count as _,
                            libc::MSG_DONTWAIT as _,
                        )
                    };
                    if result < 0 {
                        let error = io::Error::last_os_error();
                        if error.kind() == io::ErrorKind::Interrupted {
                            continue;
                        }
                        if error.raw_os_error() == Some(libc::ENOBUFS) {
                            tx_enobufs = true;
                            return Err(io::Error::from(io::ErrorKind::WouldBlock));
                        }
                        let mut has_control = false;
                        for i in 0..packet_count {
                            if !self.tx_msgs[i].msg_hdr.msg_control.is_null() {
                                self.tx_msgs[i].msg_hdr.msg_control = std::ptr::null_mut();
                                self.tx_msgs[i].msg_hdr.msg_controllen = 0;
                                has_control = true;
                            }
                        }
                        if has_control {
                            let retry = unsafe {
                                libc::sendmmsg(
                                    udp_fd,
                                    self.tx_msgs.as_mut_ptr(),
                                    packet_count as _,
                                    libc::MSG_DONTWAIT as _,
                                )
                            };
                            if retry >= 0 {
                                return Ok(retry as usize);
                            }
                        }
                        return Err(error);
                    }
                    return Ok(result as usize);
                }
            });
            match sent {
                Err(error) if error.kind() == io::ErrorKind::WouldBlock => {
                    if tx_enobufs {
                        self.counters.udp_tx_enobufs =
                            self.counters.udp_tx_enobufs.saturating_add(1);
                    } else {
                        self.counters.udp_tx_eagain = self.counters.udp_tx_eagain.saturating_add(1);
                    }
                    return;
                }
                Err(_) => {
                    self.counters.udp_tx_errors = self.counters.udp_tx_errors.saturating_add(1);
                    self.counters.udp_tx_drops = self
                        .counters
                        .udp_tx_drops
                        .saturating_add(packet_count as u64);
                    for _ in 0..packet_count {
                        if let Some(slot_id) = self.pop_pending_udp_tx() {
                            let owner = self.udp_tx[slot_id].owner_key as usize;
                            if owner < 255 {
                                self.client_in_flight[owner] =
                                    self.client_in_flight[owner].saturating_sub(1);
                            }
                            if let Some(buffer) = self.udp_tx[slot_id].buffer.take() {
                                self.packet_pool.recycle(buffer);
                            }
                            self.free_udp_tx.push_back(slot_id);
                        }
                    }
                }
                Ok(0) => {
                    self.counters.udp_tx_eagain = self.counters.udp_tx_eagain.saturating_add(1);
                    return;
                }
                Ok(sent) => {
                    let sent = sent.min(packet_count);
                    self.counters.udp_send_syscalls =
                        self.counters.udp_send_syscalls.saturating_add(1);
                    for _ in 0..sent {
                        let Some(slot_id) = self.pop_pending_udp_tx() else {
                            return;
                        };
                        let owner = self.udp_tx[slot_id].owner_key as usize;
                        if owner < 255 {
                            self.client_in_flight[owner] =
                                self.client_in_flight[owner].saturating_sub(1);
                        }
                        let length = self.udp_tx[slot_id]
                            .buffer
                            .as_ref()
                            .map_or(0, PacketBuf::len);
                        self.counters.udp_tx_packets =
                            self.counters.udp_tx_packets.saturating_add(1);
                        self.counters.udp_tx_bytes =
                            self.counters.udp_tx_bytes.saturating_add(length as u64);
                        if let Some(buffer) = self.udp_tx[slot_id].buffer.take() {
                            self.packet_pool.recycle(buffer);
                        }
                        self.free_udp_tx.push_back(slot_id);
                    }
                    if sent < packet_count {
                        return;
                    }
                }
            }
        }
    }

    pub fn flush_tun_tx(&mut self) {
        let tun_fd = self.tun.as_raw_fd();
        while let Some(slot_id) = self.front_pending_tun_tx() {
            if self.tun_tx[slot_id].buffer.is_none() {
                self.pop_pending_tun_tx();
                self.counters.tun_tx_errors = self.counters.tun_tx_errors.saturating_add(1);
                self.counters.tun_tx_drops = self.counters.tun_tx_drops.saturating_add(1);
                self.free_tun_tx.push_back(slot_id);
                continue;
            }
            let written = {
                let payload = self.tun_tx[slot_id]
                    .buffer
                    .as_ref()
                    .map(PacketBuf::as_slice)
                    .unwrap_or_default();
                self.tun
                    .try_io(Interest::WRITABLE, |_| write_tun_packet(tun_fd, payload))
            };
            match written {
                Err(error) if error.kind() == io::ErrorKind::WouldBlock => return,
                Err(error) if is_fatal_tun_write_error(&error) => {
                    eprintln!("[TUN] queued packet write failed (fatal): {error}");
                    self.counters.tun_tx_errors = self.counters.tun_tx_errors.saturating_add(1);
                    self.counters.tun_tx_drops = self.counters.tun_tx_drops.saturating_add(1);
                    self.tun_fatal = true;
                    if let Some(slot_id) = self.pop_pending_tun_tx() {
                        if let Some(buffer) = self.tun_tx[slot_id].buffer.take() {
                            self.packet_pool.recycle(buffer);
                        }
                        self.free_tun_tx.push_back(slot_id);
                    }
                    return;
                }
                Err(_) => {
                    self.counters.tun_tx_errors = self.counters.tun_tx_errors.saturating_add(1);
                    self.counters.tun_tx_drops = self.counters.tun_tx_drops.saturating_add(1);
                    if let Some(slot_id) = self.pop_pending_tun_tx() {
                        if let Some(buffer) = self.tun_tx[slot_id].buffer.take() {
                            self.packet_pool.recycle(buffer);
                        }
                        self.free_tun_tx.push_back(slot_id);
                    }
                    continue;
                }
                Ok(()) => {
                    let payload_len = self.tun_tx[slot_id]
                        .buffer
                        .as_ref()
                        .map(PacketBuf::len)
                        .unwrap_or(0);
                    self.counters.tun_tx_packets = self.counters.tun_tx_packets.saturating_add(1);
                    self.counters.tun_tx_bytes = self
                        .counters
                        .tun_tx_bytes
                        .saturating_add(payload_len as u64);
                    self.pop_pending_tun_tx();
                    if let Some(buffer) = self.tun_tx[slot_id].buffer.take() {
                        self.packet_pool.recycle(buffer);
                    }
                    self.free_tun_tx.push_back(slot_id);
                }
            }
        }
    }

    #[inline(always)]
    pub fn pending_udp_tx_len(&self) -> usize {
        self.pending_udp_tx.len()
    }

    #[inline(always)]
    pub fn pending_tun_tx_len(&self) -> usize {
        self.pending_tun_tx.len()
    }

    #[inline(always)]
    fn front_pending_udp_tx(&self) -> Option<usize> {
        self.pending_udp_tx.front().copied()
    }

    #[inline(always)]
    fn front_pending_tun_tx(&self) -> Option<usize> {
        self.pending_tun_tx.front().copied()
    }

    #[inline(always)]
    fn pop_pending_udp_tx(&mut self) -> Option<usize> {
        self.pending_udp_tx.pop_front()
    }

    #[inline(always)]
    fn pop_pending_tun_tx(&mut self) -> Option<usize> {
        self.pending_tun_tx.pop_front()
    }

    pub fn take_tun_fatal(&mut self) -> bool {
        std::mem::take(&mut self.tun_fatal)
    }

    #[inline]
    pub fn note_readiness_wakeup(&mut self) {
        self.counters.readiness_wakeups = self.counters.readiness_wakeups.saturating_add(1);
    }

    pub fn counters_snapshot(&self) -> IoCounters {
        let mut snapshot = self.counters;
        snapshot.udp_datagram_mode = self.udp_datagram_mode;
        snapshot.free_udp_tx_slots = self.free_udp_tx.len() as u64;
        snapshot.free_tun_tx_slots = self.free_tun_tx.len() as u64;
        let pool = self.packet_pool.snapshot();
        snapshot.packet_pool_capacity = pool.capacity as u64;
        snapshot.packet_pool_allocated = pool.allocated as u64;
        snapshot.packet_pool_retained = pool.retained as u64;
        snapshot
    }
}

const FIREWALL_REMOVE_PASSES: usize = 4;
// S5 / M-5: what `--host-tuning=auto` sets host-wide. 2.5.3 also set ipv6/conf/all/forwarding=1, which on a SLAAC host
// stops the kernel taking router advertisements, so the host's own IPv6 route expires. The server serves no IPv6 (its
// TUN has no IPv6 address and it runs no IPv6 NAT), so nothing here needs it.
const KERNEL_PARAMETERS: &[(&str, &str)] = &[
    ("/proc/sys/net/ipv4/ip_forward", "1"),
    ("/proc/sys/net/ipv4/conf/all/rp_filter", "2"),
    ("/proc/sys/net/ipv4/conf/default/rp_filter", "2"),
    ("/proc/sys/net/core/default_qdisc", "fq"),
    ("/proc/sys/net/ipv4/tcp_congestion_control", "bbr"),
    ("/proc/sys/net/ipv4/tcp_sack", "1"),
    ("/proc/sys/net/ipv4/tcp_dsack", "1"),
    ("/proc/sys/net/ipv4/tcp_reordering", "15"),
    ("/proc/sys/net/ipv4/tcp_window_scaling", "1"),
    ("/proc/sys/net/ipv4/tcp_fastopen", "3"),
    ("/proc/sys/net/ipv4/tcp_slow_start_after_idle", "0"),
];

fn set_kernel_parameter(path: &str, value: &str) {
    if let Err(error) = std::fs::write(path, value) {
        eprintln!("[NET] {path} = {value} failed: {error}");
    }
}

/// How many packets wait for this program on the way to the phones. Linux's own default for a TUN device: a short queue (48
/// until 2.6.1) drops packets whenever the program does not get to run in time, and the site's sender slows down for each loss.
const TUN_QUEUE_PACKETS: &str = "500";

fn tun_queue_args(tun_iface: &str) -> [&str; 6] {
    ["link", "set", "dev", tun_iface, "txqueuelen", TUN_QUEUE_PACKETS]
}

fn set_tun_txqueuelen(tun_iface: &str) {
    match std::process::Command::new("ip")
        .args(tun_queue_args(tun_iface))
        .output()
    {
        Ok(output) if output.status.success() => {}
        Ok(output) => eprintln!(
            "[TUN] set txqueuelen on {tun_iface} failed: {}",
            String::from_utf8_lossy(&output.stderr).trim()
        ),
        Err(error) => eprintln!("[TUN] set txqueuelen on {tun_iface} failed: {error}"),
    }
}

/// Port 53 of `own` let in (card p3-dns-question): the listener's, for as long as it holds the port. The instance's tag is on it,
/// so its removal sweeps one a killed server left. Neither under `--no-nat`: the firewall is the node's there.
pub(crate) fn dns_opening(own: Ipv4Addr) -> Option<FirewallRule> {
    let own = own.to_string();
    (!crate::swgpanel::no_nat())
        .then(|| FirewallRule::new("iptables", None, "INPUT", &["-d", &own, "-p", "udp", "--dport", "53"], &["-j", "ACCEPT"]))
}

pub(crate) struct FirewallRule {
    program: &'static str,
    table: Option<&'static str>,
    chain: &'static str,
    spec: Vec<String>,
}

impl FirewallRule {
    fn new(
        program: &'static str,
        table: Option<&'static str>,
        chain: &'static str,
        matches: &[&str],
        target: &[&str],
    ) -> Self {
        let spec = matches
            .iter()
            .copied()
            .chain(["-m", "comment", "--comment", crate::swgpanel::managed_tag()])
            .chain(target.iter().copied())
            .map(str::to_owned)
            .collect();
        Self {
            program,
            table,
            chain,
            spec,
        }
    }

    fn invoke(&self, action: &str, position: &[&str]) -> io::Result<std::process::Output> {
        let mut command = std::process::Command::new(self.program);
        command.args(["-w", "2"]);
        if let Some(table) = self.table {
            command.args(["-t", table]);
        }
        command
            .arg(action)
            .arg(self.chain)
            .args(position)
            .args(&self.spec)
            .output()
    }

    fn is_present(&self) -> bool {
        self.invoke("-C", &[])
            .is_ok_and(|output| output.status.success())
    }

    pub(crate) fn install(&self) -> Result<()> {
        if self.is_present() {
            return Ok(());
        }
        let output = self
            .invoke("-I", &["1"])
            .with_context(|| format!("run {}", self.program))?;
        if !output.status.success() {
            anyhow::bail!(
                "{} -I {} failed: {}",
                self.program,
                self.chain,
                String::from_utf8_lossy(&output.stderr).trim()
            );
        }
        Ok(())
    }

    pub(crate) fn remove(&self) {
        for _ in 0..FIREWALL_REMOVE_PASSES {
            if !self.is_present() {
                return;
            }
            if self.invoke("-D", &[]).is_err() {
                return;
            }
        }
    }
}

/// Every MSS an earlier server's mangle FORWARD pair set, the last (1 116) included: the start removes each pair, so an
/// update drops the pair an older server left. Card p3-server-mss-in-code: the server clamps in its own code
/// (PacketSink::write_tun, read_tun_rx) and installs no pair; one left behind would only lower to the same MSS or above
/// it, at a cost on every forwarded packet.
const PURGED_MSS_VALUES: [&str; 9] = [
    "1116", "1120", "1160", "1200", "1240", "1280", "1360", "1400", "1460",
];

fn purge_legacy_mss_clamp() {
    let subnet = crate::swgpanel::subnet_cidr();
    let mss_source = [
        "-s",
        subnet,
        "-p",
        "tcp",
        "-m",
        "tcp",
        "--tcp-flags",
        "SYN,RST",
        "SYN",
    ];
    let mss_destination = [
        "-d",
        subnet,
        "-p",
        "tcp",
        "-m",
        "tcp",
        "--tcp-flags",
        "SYN,RST",
        "SYN",
    ];
    for mss in PURGED_MSS_VALUES {
        let mss_target = ["-j", "TCPMSS", "--set-mss", mss];
        FirewallRule::new(
            "iptables",
            Some("mangle"),
            "FORWARD",
            &mss_source,
            &mss_target,
        )
        .remove();
        FirewallRule::new(
            "iptables",
            Some("mangle"),
            "FORWARD",
            &mss_destination,
            &mss_target,
        )
        .remove();
    }
}

fn managed_firewall_rules(tun_iface: &str) -> Vec<FirewallRule> {
    let subnet = crate::swgpanel::subnet_cidr();
    vec![
        // P2 Bsrv (DE-F5): the accept for packets from the tunnel sat ahead of Docker's own chains, so a VPN client reached
        // every container port, published or not. Now a flow's first packet enters ForwardScope's chain, which hands what
        // is bound for Docker's bridges back to FORWARD and Docker's rules; the rest of the flow is accepted here as
        // ESTABLISHED. Each rule is inserted at position 1, so the order becomes -o, established, new: downlink packets
        // meet one rule and established uplink ones two, as before, and only a flow's first packet walks the chain.
        FirewallRule::new(
            "iptables",
            None,
            "FORWARD",
            &["-i", tun_iface],
            &["-j", crate::swgpanel::forward_chain()],
        ),
        FirewallRule::new(
            "iptables",
            None,
            "FORWARD",
            &["-i", tun_iface, "-m", "conntrack", "--ctstate", "RELATED,ESTABLISHED"],
            &["-j", "ACCEPT"],
        ),
        FirewallRule::new(
            "iptables",
            None,
            "FORWARD",
            &["-o", tun_iface],
            &["-j", "ACCEPT"],
        ),
        FirewallRule::new(
            "iptables",
            Some("nat"),
            "POSTROUTING",
            &["-s", subnet, "!", "-o", tun_iface],
            &["-j", "MASQUERADE"],
        ),
        FirewallRule::new(
            "ip6tables",
            None,
            "FORWARD",
            &["-i", tun_iface],
            &["-j", "ACCEPT"],
        ),
        FirewallRule::new(
            "ip6tables",
            None,
            "FORWARD",
            &["-o", tun_iface],
            &["-j", "ACCEPT"],
        ),
    ]
}

/// P2 Bsrv: the chain a flow from the tunnel enters with its first packet (managed_firewall_rules jumps here). A packet bound
/// for one of Docker's bridges (`docker0`, `docker_gwbridge`, a user network's `br-…`) that Docker did not DNAT is for an
/// unpublished container port: it is dropped. A DNATed one is a published port: it RETURNs to FORWARD, where Docker's own
/// rules (DOCKER-USER first) decide it as for any other source. Everything else is accepted, as the old blanket rule did.
/// Docker's rules alone do not close unpublished ports: up to Docker 27 they carry no DROP of their own, and FORWARD's policy
/// is DROP only when dockerd turned ip_forward on itself, which a host that already forwards (our sysctl drop-in, any VPN)
/// never lets it do. The chain is flushed and refilled at every start, so it always holds exactly these rules in this order,
/// each tagged so a sweep by the instance's tag finds it.
struct ForwardScope {
    chain: &'static str,
}

impl ForwardScope {
    const RULES: [&'static [&'static str]; 5] = [
        &["-o", "docker+", "-m", "conntrack", "!", "--ctstate", "DNAT", "-j", "DROP"],
        &["-o", "br-+", "-m", "conntrack", "!", "--ctstate", "DNAT", "-j", "DROP"],
        &["-o", "docker+", "-j", "RETURN"],
        &["-o", "br-+", "-j", "RETURN"],
        &["-j", "ACCEPT"],
    ];

    fn iptables(args: &[&str]) -> io::Result<std::process::Output> {
        std::process::Command::new("iptables").args(["-w", "2"]).args(args).output()
    }

    fn rule(&self, rule: &[&'static str]) -> Vec<&str> {
        let (matches, target) = rule.split_at(rule.len() - 2);
        let mut args = vec!["-A", self.chain];
        args.extend_from_slice(matches);
        args.extend_from_slice(&["-m", "comment", "--comment", crate::swgpanel::managed_tag()]);
        args.extend_from_slice(target);
        args
    }

    fn install(&self) -> Result<()> {
        let exists = Self::iptables(&["-S", self.chain]).is_ok_and(|output| output.status.success());
        let mut steps = vec![vec![if exists { "-F" } else { "-N" }, self.chain]];
        steps.extend(Self::RULES.iter().map(|rule| self.rule(rule)));
        for step in steps {
            let output = Self::iptables(&step).context("run iptables")?;
            if !output.status.success() {
                anyhow::bail!(
                    "iptables {} failed: {}",
                    step.join(" "),
                    String::from_utf8_lossy(&output.stderr).trim()
                );
            }
        }
        Ok(())
    }

    /// After the jump into it is gone: a chain still referenced stays, empty (the next start refills it).
    fn remove(&self) {
        let _ = Self::iptables(&["-F", self.chain]);
        let _ = Self::iptables(&["-X", self.chain]);
    }
}

/// The blanket accept every earlier server installed, which a killed one (no Drop) leaves behind. Left in place it would
/// accept, a few rules down, what ForwardScope hands back to Docker.
fn purge_unscoped_forward_accept(tun_iface: &str) {
    FirewallRule::new("iptables", None, "FORWARD", &["-i", tun_iface], &["-j", "ACCEPT"]).remove();
}

struct KernelNetworking {
    rules: Vec<FirewallRule>,
    scope: Option<ForwardScope>,
}

/// S5: the sysctls the server writes at start, and whether it loads tcp_bbr. A pure function, so the plan is tested
/// without root. `Auto` is 2.5.3's host-wide set without IPv6 forwarding; `Off`, and `--no-nat`, which implies it, write
/// only the reverse-path filter of the TUN this process creates.
fn host_sysctls(
    tuning: crate::swgpanel::HostTuning,
    no_nat: bool,
    tun_iface: &str,
) -> (Vec<(String, &'static str)>, bool) {
    let own_tun = (format!("/proc/sys/net/ipv4/conf/{tun_iface}/rp_filter"), "2");
    if !crate::swgpanel::tunes_host_for(tuning, no_nat) {
        return (vec![own_tun], false);
    }
    let mut plan: Vec<(String, &'static str)> =
        KERNEL_PARAMETERS.iter().map(|(path, value)| ((*path).to_owned(), *value)).collect();
    plan.push(own_tun);
    (plan, true)
}

impl KernelNetworking {
    fn install(tun_iface: &str) -> Self {
        let (sysctls, load_bbr) =
            host_sysctls(crate::swgpanel::host_tuning(), crate::swgpanel::no_nat(), tun_iface);
        if load_bbr {
            let _ = std::process::Command::new("modprobe")
                .arg("tcp_bbr")
                .output();
        }
        for (path, value) in &sysctls {
            set_kernel_parameter(path, value);
        }
        // swg-panel: under --no-nat the node owns forwarding, NAT and the firewall (2.5 adds FORWARD ACCEPT +
        // MASQUERADE and deletes TCPMSS rules on the subnet). The firewall is --no-nat's; --host-tuning=off keeps it.
        if crate::swgpanel::no_nat() {
            return Self { rules: Vec::new(), scope: None };
        }
        purge_legacy_mss_clamp();
        purge_unscoped_forward_accept(tun_iface);
        // the chain first: a jump to a chain that does not exist is refused
        let scope = ForwardScope { chain: crate::swgpanel::forward_chain() };
        if let Err(error) = scope.install() {
            eprintln!("[NET] {error:#}");
        }
        let rules = managed_firewall_rules(tun_iface);
        for rule in &rules {
            if let Err(error) = rule.install() {
                eprintln!("[NET] {error:#}");
            }
        }
        Self { rules, scope: Some(scope) }
    }
}

impl Drop for KernelNetworking {
    fn drop(&mut self) {
        for rule in &self.rules {
            rule.remove();
        }
        if let Some(scope) = &self.scope {
            scope.remove();
        }
    }
}

fn create_tun_device(config: &tun::Configuration, tun_iface: &str) -> Result<tun::Device> {
    let mut last_error = None;
    for attempt in 0..8 {
        match tun::create(config) {
            Ok(device) => return Ok(device),
            Err(error) if is_tun_create_retryable(&error) => {
                eprintln!(
                    "[TUN] create {tun_iface} attempt {} failed ({error}), retrying",
                    attempt + 1
                );
                last_error = Some(error);
                std::thread::sleep(Duration::from_millis(40 + attempt * 40));
            }
            Err(error) => {
                return Err(error).with_context(|| format!("create TUN device {tun_iface}"));
            }
        }
    }
    Err(last_error.unwrap_or_else(|| tun::Error::String("TUN create retry exhausted".to_owned())))
        .with_context(|| format!("create TUN device {tun_iface}"))
}

fn is_tun_create_retryable(error: &tun::Error) -> bool {
    match error {
        tun::Error::Io(error) => matches!(
            error.raw_os_error(),
            Some(
                libc::EEXIST
                    | libc::EBUSY
                    | libc::EADDRINUSE
                    | libc::ENOENT
                    | libc::ENODEV
                    | libc::EAGAIN
                    | libc::EINTR
            )
        ),
        _ => false,
    }
}

fn set_socket_int(
    fd: RawFd,
    level: libc::c_int,
    name: libc::c_int,
    value: libc::c_int,
) -> io::Result<()> {
    let result = unsafe {
        libc::setsockopt(
            fd,
            level,
            name,
            (&value as *const libc::c_int).cast(),
            std::mem::size_of::<libc::c_int>() as libc::socklen_t,
        )
    };
    if result == 0 {
        Ok(())
    } else {
        Err(io::Error::last_os_error())
    }
}

fn cmsg_align(length: usize) -> usize {
    let align = std::mem::size_of::<usize>();
    (length + align - 1) & !(align - 1)
}

fn parse_ipv4_pktinfo_destination(mut control: &[u8]) -> Option<Ipv4Addr> {
    while control.len() >= std::mem::size_of::<libc::cmsghdr>() {
        let header = unsafe { &*(control.as_ptr().cast::<libc::cmsghdr>()) };
        let length = header.cmsg_len as usize;
        if length < std::mem::size_of::<libc::cmsghdr>() || length > control.len() {
            break;
        }
        if header.cmsg_level == libc::IPPROTO_IP && header.cmsg_type == libc::IP_PKTINFO {
            let data_offset = cmsg_align(std::mem::size_of::<libc::cmsghdr>());
            if length >= data_offset + std::mem::size_of::<libc::in_pktinfo>() {
                let pktinfo = unsafe {
                    std::ptr::read_unaligned(
                        control[data_offset..].as_ptr().cast::<libc::in_pktinfo>(),
                    )
                };
                let spec = Ipv4Addr::from(pktinfo.ipi_spec_dst.s_addr.to_ne_bytes());
                if !spec.is_unspecified() {
                    return Some(spec);
                }
                let destination = Ipv4Addr::from(pktinfo.ipi_addr.s_addr.to_ne_bytes());
                if !destination.is_unspecified() {
                    return Some(destination);
                }
            }
        }
        let advance = cmsg_align(length);
        if advance == 0 {
            break;
        }
        control = &control[advance.min(control.len())..];
    }
    None
}

fn write_ipv4_pktinfo_control(source: Ipv4Addr, control: &mut ControlBuffer) -> usize {
    if source.is_unspecified() {
        return 0;
    }
    let data_len = std::mem::size_of::<libc::in_pktinfo>();
    let space = unsafe { libc::CMSG_SPACE(data_len as libc::c_uint) as usize };
    let length = unsafe { libc::CMSG_LEN(data_len as libc::c_uint) as usize };
    if space > control.len() {
        return 0;
    }
    unsafe {
        std::ptr::write_bytes(control.as_mut_ptr(), 0, control.len());
        let header = control.as_mut_ptr().cast::<libc::cmsghdr>();
        (*header).cmsg_len = length as _;
        (*header).cmsg_level = libc::IPPROTO_IP;
        (*header).cmsg_type = libc::IP_PKTINFO;
        let pktinfo = libc::in_pktinfo {
            ipi_ifindex: 0,
            ipi_spec_dst: libc::in_addr {
                s_addr: u32::from_ne_bytes(source.octets()),
            },
            ipi_addr: libc::in_addr { s_addr: 0 },
        };
        std::ptr::copy_nonoverlapping(
            (&pktinfo as *const libc::in_pktinfo).cast::<u8>(),
            libc::CMSG_DATA(header),
            data_len,
        );
    }
    space
}

fn is_fatal_tun_write_error(error: &io::Error) -> bool {
    matches!(
        error.raw_os_error(),
        Some(code) if code == libc::ENODEV || code == libc::ENXIO || code == libc::EBADF
    )
}

fn write_tun_packet(fd: RawFd, payload: &[u8]) -> io::Result<()> {
    loop {
        let result = unsafe { libc::write(fd, payload.as_ptr().cast(), payload.len()) };
        if result == payload.len() as isize {
            return Ok(());
        }
        if result >= 0 {
            return Err(io::Error::new(
                io::ErrorKind::WriteZero,
                "short TUN packet write",
            ));
        }
        let error = io::Error::last_os_error();
        if error.kind() == io::ErrorKind::Interrupted {
            continue;
        }
        if error.kind() == io::ErrorKind::WouldBlock || error.raw_os_error() == Some(libc::ENOBUFS)
        {
            return Err(io::Error::new(
                io::ErrorKind::WouldBlock,
                "TUN write would block",
            ));
        }
        return Err(error);
    }
}

const _: () = {
    assert!(PACKET_CAPACITY >= TUN_MTU as usize);
    assert!(UDP_TX_SLOTS <= 4096);
    assert!(TUN_TX_SLOTS <= 4096);
};

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_tun_queue_holds_five_hundred_packets() {
        // card p3-last-fixes: with 48 the server dropped packets towards the phones and downloads were slower
        assert_eq!(tun_queue_args("csqtt0"), ["link", "set", "dev", "csqtt0", "txqueuelen", "500"]);
    }

    #[test]
    fn the_managed_rules_hold_no_mss_clamp_and_the_start_purges_the_last_pair() {
        // card p3-server-mss-in-code: the server clamps in its own code (write_tun, read_tun_rx), so it installs no mangle
        // rule; the pair dev servers installed at the client's MSS stays on the purge list, so their box drops it
        let rules = managed_firewall_rules("csqtt0");
        assert!(rules.iter().all(|rule| rule.table != Some("mangle")));
        assert!(rules.iter().all(|rule| !rule.spec.iter().any(|word| word == "TCPMSS")));
        // the literal, not the constant: the pairs were set at 1 116, whatever TUNNEL_TCP_MSS becomes
        assert!(PURGED_MSS_VALUES.contains(&"1116"));
    }

    /// A PacketSink whose TUN is a pipe: what write_tun writes at once is read back from the other end.
    struct PipeTun {
        read_end: RawFd,
        write_end: RawFd,
        packet_pool: PacketPool,
        udp_tx: Vec<UdpTxSlot>,
        tun_tx: Vec<TunTxSlot>,
        free_udp_tx: VecDeque<usize>,
        pending_udp_tx: VecDeque<usize>,
        free_tun_tx: VecDeque<usize>,
        pending_tun_tx: VecDeque<usize>,
        counters: IoCounters,
        tun_fatal: bool,
        urgent_udp_flush: bool,
        client_in_flight: [u16; 256],
    }

    impl PipeTun {
        fn new() -> Self {
            let mut ends = [0 as RawFd; 2];
            assert_eq!(unsafe { libc::pipe2(ends.as_mut_ptr(), libc::O_NONBLOCK) }, 0);
            Self {
                read_end: ends[0],
                write_end: ends[1],
                packet_pool: PacketPool::new(4),
                udp_tx: Vec::new(),
                tun_tx: (0..4).map(|_| TunTxSlot::new()).collect(),
                free_udp_tx: VecDeque::new(),
                pending_udp_tx: VecDeque::new(),
                free_tun_tx: (0..4).collect(),
                pending_tun_tx: VecDeque::new(),
                counters: IoCounters::default(),
                tun_fatal: false,
                urgent_udp_flush: false,
                client_in_flight: [0; 256],
            }
        }

        fn write(&mut self, packet: &[u8]) -> bool {
            let mut sink = PacketSink {
                tun_fd: self.write_end,
                packet_pool: &mut self.packet_pool,
                udp_tx: &mut self.udp_tx,
                tun_tx: &mut self.tun_tx,
                free_udp_tx: &mut self.free_udp_tx,
                pending_udp_tx: &mut self.pending_udp_tx,
                free_tun_tx: &mut self.free_tun_tx,
                pending_tun_tx: &mut self.pending_tun_tx,
                counters: &mut self.counters,
                tun_fatal: &mut self.tun_fatal,
                urgent_udp_flush: &mut self.urgent_udp_flush,
                client_in_flight: &mut self.client_in_flight,
            };
            sink.write_tun(packet)
        }

        fn written(&self) -> Vec<u8> {
            let mut buffer = [0u8; PACKET_CAPACITY];
            let read = unsafe { libc::read(self.read_end, buffer.as_mut_ptr().cast(), buffer.len()) };
            buffer[..usize::try_from(read).unwrap_or(0)].to_vec()
        }
    }

    impl Drop for PipeTun {
        fn drop(&mut self) {
            unsafe {
                libc::close(self.read_end);
                libc::close(self.write_end);
            }
        }
    }

    /// An IPv4 TCP packet from a client (10.66.67.5) to the box (10.66.67.1): the given flags, MSS option (if any) and
    /// payload, its checksum valid.
    fn client_segment(flags: u8, mss: Option<u16>, payload: &[u8]) -> Vec<u8> {
        let mut options = Vec::new();
        if let Some(mss) = mss {
            options.extend_from_slice(&[2, 4]);
            options.extend_from_slice(&mss.to_be_bytes());
            options.extend_from_slice(&[4, 2, 1, 3, 3, 7, 1, 1]);
        }
        let total = 40 + options.len() + payload.len();
        let mut p = vec![0u8; total];
        p[0] = 0x45;
        p[2..4].copy_from_slice(&(total as u16).to_be_bytes());
        p[6] = 0x40;
        p[8] = 64;
        p[9] = 6;
        p[12..16].copy_from_slice(&[10, 66, 67, 5]);
        p[16..20].copy_from_slice(&[10, 66, 67, 1]);
        p[20..22].copy_from_slice(&51_000u16.to_be_bytes());
        p[22..24].copy_from_slice(&46_002u16.to_be_bytes());
        p[32] = (((20 + options.len()) / 4) << 4) as u8;
        p[33] = flags;
        p[34..36].copy_from_slice(&64_240u16.to_be_bytes());
        p[40..40 + options.len()].copy_from_slice(&options);
        p[40 + options.len()..].copy_from_slice(payload);
        let checksum = !tcp_sum(&p);
        p[36..38].copy_from_slice(&checksum.to_be_bytes());
        p
    }

    /// The ones' complement sum over the IPv4 pseudo-header and the segment, its checksum field included: 0xffff for a
    /// valid one (written apart from mss_clamp's, so the clamp is not checked against itself).
    fn tcp_sum(p: &[u8]) -> u16 {
        let segment = &p[20..];
        let mut words: Vec<u8> = p[12..20].to_vec();
        words.extend_from_slice(&[0, 6]);
        words.extend_from_slice(&(segment.len() as u16).to_be_bytes());
        words.extend_from_slice(segment);
        if words.len() % 2 == 1 {
            words.push(0);
        }
        let mut sum: u64 = words.chunks(2).map(|w| u64::from(u16::from_be_bytes([w[0], w[1]]))).sum();
        while sum > 0xffff {
            sum = (sum & 0xffff) + (sum >> 16);
        }
        sum as u16
    }

    #[test]
    fn a_clients_syn_reaches_the_tun_at_the_tunnel_mss_and_nothing_else_is_changed() {
        // card p3-server-mss-in-code: a core that does not clamp itself (2.5.x apps, csq-socks' core, iOS) asks 1 460;
        // the box sees 1 116, whatever the SYN is bound for — here its own address, which crosses no FORWARD rule
        let mut tun = PipeTun::new();
        let syn = client_segment(0x02, Some(1460), &[]);
        assert!(tun.write(&syn));
        let written = tun.written();
        assert_eq!(written.len(), syn.len());
        assert_eq!(written[42..44], crate::wire_protocol::TUNNEL_TCP_MSS.to_be_bytes());
        assert_eq!(tcp_sum(&written), 0xffff);
        // only the MSS and the checksum changed
        assert_eq!(written[..36], syn[..36]);
        assert_eq!(written[38..42], syn[38..42]);
        assert_eq!(written[44..], syn[44..]);
        // a SYN that already asks for no more, a data segment and a UDP datagram go byte for byte
        let mut udp = client_segment(0x02, Some(1460), &[9; 30]);
        udp[9] = 17;
        for packet in [client_segment(0x02, Some(1116), &[]), client_segment(0x10, None, &[7; 1300]), udp] {
            assert!(tun.write(&packet));
            assert_eq!(tun.written(), packet);
        }
        assert_eq!(tun.counters.tun_tx_packets, 4);
    }

    #[test]
    fn a_syn_queued_behind_a_full_tun_is_queued_lowered() {
        // what write_tun queues, flush_tun_tx writes later as it is: the queued copy must be the lowered one
        let mut tun = PipeTun::new();
        tun.pending_tun_tx.push_back(tun.free_tun_tx.pop_front().unwrap());
        let syn = client_segment(0x12, Some(1400), &[]);
        assert!(tun.write(&syn));
        let slot = *tun.pending_tun_tx.back().unwrap();
        let queued = tun.tun_tx[slot].buffer.as_ref().unwrap().as_slice().to_vec();
        assert_eq!(queued[42..44], crate::wire_protocol::TUNNEL_TCP_MSS.to_be_bytes());
        assert_eq!(tcp_sum(&queued), 0xffff);
        assert!(tun.written().is_empty());
    }

    #[test]
    fn the_tunnels_forward_accept_leaves_dockers_bridges_to_docker() {
        // P2 Bsrv: each FORWARD rule is inserted at position 1 in this order, so the chain reads -o, established, new
        let rules = managed_firewall_rules("sqc0");
        let forward: Vec<&FirewallRule> = rules
            .iter()
            .filter(|rule| rule.program == "iptables" && rule.table.is_none() && rule.chain == "FORWARD")
            .collect();
        let tag = crate::swgpanel::managed_tag();
        let chain = crate::swgpanel::forward_chain();
        assert_eq!(forward.len(), 3);
        assert_eq!(forward[0].spec, ["-i", "sqc0", "-m", "comment", "--comment", tag, "-j", chain]);
        assert_eq!(
            forward[1].spec,
            ["-i", "sqc0", "-m", "conntrack", "--ctstate", "RELATED,ESTABLISHED", "-m", "comment", "--comment", tag, "-j", "ACCEPT"]
        );
        assert_eq!(forward[2].spec, ["-o", "sqc0", "-m", "comment", "--comment", tag, "-j", "ACCEPT"]);
        // the old blanket accept is gone from the plan (purge_unscoped_forward_accept removes a leftover one)
        let blanket = ["-i", "sqc0", "-m", "comment", "--comment", tag, "-j", "ACCEPT"];
        assert!(!forward.iter().any(|rule| rule.spec == blanket));
        // a new flow: an unpublished container port (no DNAT) is dropped, a published one goes back to Docker's rules,
        // anything else is accepted
        let scope = ForwardScope { chain };
        let planned: Vec<Vec<&str>> = ForwardScope::RULES.iter().map(|rule| scope.rule(rule)).collect();
        let comment = ["-m", "comment", "--comment", tag];
        let unpublished = ["-m", "conntrack", "!", "--ctstate", "DNAT"];
        assert_eq!(planned.len(), 5);
        for (i, bridge) in ["docker+", "br-+"].into_iter().enumerate() {
            assert_eq!(planned[i], [&["-A", chain, "-o", bridge][..], &unpublished, &comment, &["-j", "DROP"]].concat());
            assert_eq!(planned[i + 2], [&["-A", chain, "-o", bridge][..], &comment, &["-j", "RETURN"]].concat());
        }
        assert_eq!(planned[4], [&["-A", chain][..], &comment, &["-j", "ACCEPT"]].concat());
    }

    #[test]
    fn every_instances_forward_chain_name_fits_iptables() {
        // the longest name --instance takes (15 of a-z, 0-9, '-'), through the same build as the server's own config;
        // iptables takes a chain name of at most 28 characters
        let cfg = crate::swgpanel::build(None, None, false, false, None, Some("a".repeat(15)), None, crate::swgpanel::HostTuning::Auto)
            .unwrap();
        let chain = crate::swgpanel::forward_chain_for(&cfg.managed_tag);
        assert_eq!(chain, "AAAAAAAAAAAAAAA_MANAGED_FWD");
        assert!(chain.len() <= 28, "{chain}");
        assert_eq!(crate::swgpanel::forward_chain(), crate::swgpanel::forward_chain_for(crate::swgpanel::managed_tag()));
    }

    #[test]
    fn host_tuning_auto_matches_253_minus_ipv6() {
        use crate::swgpanel::HostTuning;
        // 2.5.3's list (KERNEL_PARAMETERS at 0188606, the 2.5.3 build), in its order
        let shipped_253: [(&str, &str); 12] = [
            ("/proc/sys/net/ipv4/ip_forward", "1"),
            ("/proc/sys/net/ipv6/conf/all/forwarding", "1"),
            ("/proc/sys/net/ipv4/conf/all/rp_filter", "2"),
            ("/proc/sys/net/ipv4/conf/default/rp_filter", "2"),
            ("/proc/sys/net/core/default_qdisc", "fq"),
            ("/proc/sys/net/ipv4/tcp_congestion_control", "bbr"),
            ("/proc/sys/net/ipv4/tcp_sack", "1"),
            ("/proc/sys/net/ipv4/tcp_dsack", "1"),
            ("/proc/sys/net/ipv4/tcp_reordering", "15"),
            ("/proc/sys/net/ipv4/tcp_window_scaling", "1"),
            ("/proc/sys/net/ipv4/tcp_fastopen", "3"),
            ("/proc/sys/net/ipv4/tcp_slow_start_after_idle", "0"),
        ];
        let mut expected: Vec<(String, &str)> = shipped_253
            .iter()
            .filter(|(path, _)| !path.contains("ipv6"))
            .map(|(path, value)| ((*path).to_owned(), *value))
            .collect();
        expected.push(("/proc/sys/net/ipv4/conf/csqtt1/rp_filter".to_owned(), "2"));
        let (plan, bbr) = host_sysctls(HostTuning::Auto, false, "csqtt1");
        assert_eq!(plan, expected);
        assert!(bbr);
        assert!(plan.iter().all(|(path, _)| !path.contains("ipv6")));
    }

    #[test]
    fn host_tuning_off_touches_own_tun_only() {
        use crate::swgpanel::HostTuning;
        let own = vec![("/proc/sys/net/ipv4/conf/sqc4/rp_filter".to_owned(), "2")];
        assert_eq!(host_sysctls(HostTuning::Off, false, "sqc4"), (own.clone(), false));
        // --no-nat implies off, whatever --host-tuning says (2.5.3's --no-nat behaviour)
        assert_eq!(host_sysctls(HostTuning::Auto, true, "sqc4"), (own.clone(), false));
        assert_eq!(host_sysctls(HostTuning::Off, true, "sqc4"), (own, false));
        // an exit coming up writes the same: host-wide only under auto without --no-nat (review F1)
        let own_exit = vec!["net.ipv4.conf.sqc4.rp_filter=2".to_owned()];
        for (tuning, no_nat) in [(HostTuning::Off, false), (HostTuning::Auto, true), (HostTuning::Off, true)] {
            assert_eq!(crate::proxy_route::tproxy_sysctls(tuning, no_nat, "sqc4"), own_exit, "{tuning:?} {no_nat}");
        }
        let auto = crate::proxy_route::tproxy_sysctls(HostTuning::Auto, false, "sqc4");
        assert_eq!(
            auto,
            ["net.ipv4.ip_forward=1", "net.ipv4.conf.all.rp_filter=2", "net.ipv4.conf.default.rp_filter=2", "net.ipv4.conf.sqc4.rp_filter=2"]
        );
    }

    #[test]
    fn datagram_mode_labels_identify_active_syscalls() {
        assert_eq!(UdpDatagramMode::Batch.label(), "recvmmsg/sendmmsg");
    }

    #[test]
    fn fatal_tun_write_errors_are_classified_narrowly() {
        for code in [libc::ENODEV, libc::ENXIO, libc::EBADF] {
            assert!(
                is_fatal_tun_write_error(&io::Error::from_raw_os_error(code)),
                "expected fatal for errno {code}"
            );
        }
        for code in [
            libc::EAGAIN,
            libc::ENOBUFS,
            libc::EMSGSIZE,
            libc::EINVAL,
            libc::EIO,
        ] {
            assert!(
                !is_fatal_tun_write_error(&io::Error::from_raw_os_error(code)),
                "expected non-fatal for errno {code}"
            );
        }
    }

    #[test]
    fn fair_share_allocation_and_control_slot_reservation() {
        let mut pool = PacketPool::new(10);
        let mut udp_tx: Vec<UdpTxSlot> = (0..UDP_TX_SLOTS).map(|_| UdpTxSlot::new()).collect();
        let mut tun_tx: Vec<TunTxSlot> = (0..TUN_TX_SLOTS).map(|_| TunTxSlot::new()).collect();
        let mut free_udp_tx: VecDeque<usize> = (0..UDP_TX_SLOTS).collect();
        let mut pending_udp_tx = VecDeque::new();
        let mut free_tun_tx = VecDeque::new();
        let mut pending_tun_tx = VecDeque::new();
        let mut counters = IoCounters::default();
        let mut tun_fatal = false;
        let mut urgent_udp_flush = false;
        let mut client_in_flight = [0u16; 256];

        let sink = PacketSink {
            tun_fd: -1,
            packet_pool: &mut pool,
            udp_tx: &mut udp_tx,
            tun_tx: &mut tun_tx,
            free_udp_tx: &mut free_udp_tx,
            pending_udp_tx: &mut pending_udp_tx,
            free_tun_tx: &mut free_tun_tx,
            pending_tun_tx: &mut pending_tun_tx,
            counters: &mut counters,
            tun_fatal: &mut tun_fatal,
            urgent_udp_flush: &mut urgent_udp_flush,
            client_in_flight: &mut client_in_flight,
        };

        assert!(sink.has_client_data_slot(1, 1, 36));
        assert!(sink.has_client_data_slot(2, 2, 36));

        sink.client_in_flight[1] = 864;
        assert!(!sink.has_client_data_slot(1, 1, 36));

        // A low stream count must still allow a full TUN receive batch in
        // flight; the old floor of 16 dropped the tail of every burst.
        sink.client_in_flight[3] = TUN_RX_DRAIN_BATCH as u16;
        assert!(sink.has_client_data_slot(3, 1, 1));

        sink.free_udp_tx.truncate(RESERVED_CONTROL_SLOTS);
        assert!(!sink.has_client_data_slot(2, 1, 36));
        assert_eq!(sink.free_udp_tx.len(), RESERVED_CONTROL_SLOTS);
    }

    #[test]
    fn packet_queues_and_socket_buffers_have_bounded_latency_budgets() {
        const TUN_MTU: u128 = 1_280;
        const BITS_PER_SECOND: u128 = 2_000_000;
        let queue_us = UDP_TX_SLOTS as u128 * TUN_MTU * 8 * 1_000_000 / BITS_PER_SECOND;
        let kernel_us = UDP_SEND_BUFFER_BYTES as u128 * 8 * 1_000_000 / BITS_PER_SECOND;
        assert!(queue_us <= 5_300_000);
        assert!(kernel_us <= 8_500_000);
    }

    fn bind_reusing(at: SocketAddr) -> io::Result<Socket> {
        let socket = Socket::new(Domain::IPV4, Type::DGRAM, Some(Protocol::UDP))?;
        socket.set_reuse_address(true)?;
        socket.bind(&at.into())?;
        Ok(socket)
    }

    fn port_of(socket: &Socket) -> u16 {
        socket.local_addr().unwrap().as_socket().unwrap().port()
    }

    #[tokio::test]
    async fn a_second_server_on_the_port_takes_nothing_from_the_first() {
        let any = |port| SocketAddr::from(([0, 0, 0, 0], port));
        let first = bind_server_udp(Domain::IPV4, any(0)).await.unwrap();
        let port = port_of(&first);
        let refused = bind_server_udp(Domain::IPV4, any(port)).await.unwrap_err().to_string();
        assert_eq!(refused, format!("UDP {port} is held by another server"));
        // one built before this card asks for SO_REUSEADDR: it does not get in either
        assert_eq!(bind_reusing(any(port)).unwrap_err().kind(), io::ErrorKind::AddrInUse);
        // an older server that has the port keeps it
        drop(first);
        let old = bind_reusing(any(port)).unwrap();
        assert!(bind_server_udp(Domain::IPV4, any(port)).await.is_err());
        // one that is closing is waited for
        let waiting = tokio::spawn(async move { bind_server_udp(Domain::IPV4, any(port)).await });
        tokio::time::sleep(Duration::from_millis(400)).await;
        drop(old);
        assert!(waiting.await.unwrap().is_ok());
    }

    #[tokio::test]
    async fn a_server_on_every_address_starts_beside_a_more_exact_socket() {
        // port 53 beside systemd-resolved's 127.0.0.53, which asks for SO_REUSEADDR as well
        let resolved = bind_reusing(SocketAddr::from(([127, 0, 0, 53], 0))).unwrap();
        let port = port_of(&resolved);
        bind_server_udp(Domain::IPV4, SocketAddr::from(([0, 0, 0, 0], port))).await.unwrap();
        // at that same address it is the other's
        assert!(bind_server_udp(Domain::IPV4, SocketAddr::from(([127, 0, 0, 53], port))).await.is_err());
    }

    #[tokio::test]
    async fn a_server_at_one_address_shares_the_port_with_a_program_on_all() {
        // a web server's QUIC on every address and this one at the second address, whichever starts first
        let web = bind_reusing(SocketAddr::from(([0, 0, 0, 0], 0))).unwrap();
        let port = port_of(&web);
        let second = SocketAddr::from(([127, 0, 0, 2], port));
        let ours = bind_server_udp(Domain::IPV4, second).await.unwrap();
        drop(web);
        bind_reusing(SocketAddr::from(([0, 0, 0, 0], port))).unwrap();
        // another of ours at that address is refused
        assert!(bind_server_udp(Domain::IPV4, second).await.is_err());
        drop(ours);
    }

    #[tokio::test]
    async fn recvmsg_preserves_udp_payload_and_peer_address() {
        let receiver = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let sender = std::net::UdpSocket::bind("127.0.0.1:0").unwrap();
        let peer = sender.local_addr().unwrap();
        sender
            .send_to(b"csqtt-udp-receive", receiver.local_addr().unwrap())
            .unwrap();
        receiver.readable().await.unwrap();

        let mut packet = PacketBuffer::new();
        let mut address: libc::sockaddr_storage = unsafe { std::mem::zeroed() };
        let mut control = ControlBuffer::new();
        let mut iovec = libc::iovec {
            iov_base: packet.as_mut_ptr().cast(),
            iov_len: PACKET_CAPACITY,
        };
        let mut header: libc::msghdr = unsafe { std::mem::zeroed() };
        header.msg_name = (&mut address as *mut libc::sockaddr_storage).cast();
        header.msg_namelen = std::mem::size_of::<libc::sockaddr_storage>() as libc::socklen_t;
        header.msg_iov = &mut iovec;
        header.msg_iovlen = 1;
        header.msg_control = control.as_mut_ptr().cast();
        header.msg_controllen = control.len() as _;

        let received = receiver
            .try_io(Interest::READABLE, || {
                let value = unsafe {
                    libc::recvmsg(
                        receiver.as_raw_fd(),
                        &mut header,
                        libc::MSG_DONTWAIT as libc::c_int,
                    )
                };
                if value < 0 {
                    Err(io::Error::last_os_error())
                } else {
                    Ok(value as usize)
                }
            })
            .unwrap();
        assert!(packet.set_len(received));
        assert_eq!(packet.as_slice(), b"csqtt-udp-receive");
        assert_eq!(
            storage_to_socket_addr(&address, header.msg_namelen),
            Some(peer)
        );
    }

    #[tokio::test]
    #[ignore = "requires CAP_NET_ADMIN and a Linux TUN device"]
    async fn tun_sink_accepts_a_valid_ipv4_packet() {
        let interface = "csqttdiag0";
        let _ = std::process::Command::new("ip")
            .args(["link", "del", interface])
            .output();
        let mut io = TokioIo::new("127.0.0.1:0".parse().unwrap(), interface, "10.66.68.1")
            .await
            .unwrap();
        let mut packet = [0u8; 44];
        packet[0] = 0x45;
        packet[2..4].copy_from_slice(&44u16.to_be_bytes());
        packet[8] = 64;
        packet[9] = 17;
        packet[12..16].copy_from_slice(&[10, 66, 68, 2]);
        packet[16..20].copy_from_slice(&[10, 66, 68, 1]);
        packet[20..22].copy_from_slice(&47_214u16.to_be_bytes());
        packet[22..24].copy_from_slice(&47_231u16.to_be_bytes());
        packet[24..26].copy_from_slice(&24u16.to_be_bytes());
        let mut checksum = 0u32;
        for word in packet[..20].chunks_exact(2) {
            checksum = checksum.saturating_add(u16::from_be_bytes([word[0], word[1]]) as u32);
        }
        while checksum >> 16 != 0 {
            checksum = (checksum & 0xffff) + (checksum >> 16);
        }
        packet[10..12].copy_from_slice(&(!(checksum as u16)).to_be_bytes());
        assert!(io.with_sink(|sink| sink.write_tun(&packet)));
        drop(io);
        let _ = std::process::Command::new("ip")
            .args(["link", "del", interface])
            .output();
    }
}
