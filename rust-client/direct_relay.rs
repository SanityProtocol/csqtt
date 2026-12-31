use crate::{
    packet::{PacketBuf, PacketPool},
    seats::{Seat, Seated, Seats, given_away},
};
use arc_swap::ArcSwap;
use socket2::SockRef;
use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::sync::{Arc, Mutex, OnceLock, RwLock};
use std::time::Duration;
use tokio::sync::{Semaphore, mpsc};
use tokio_util::sync::CancellationToken;

const MAX_CONCURRENT_DNS_QUERIES: usize = 256;

/// What the relay may hold. A TCP connection has four buffers of `tcp_buffer` in the stack and two of `copy_buffer` between the
/// stack and its socket; its packets wait in `queue`, then in the stack's own `stack_queue` (into it, before its device, out of it).
struct Limits {
    tcp_buffer: u32,
    copy_buffer: usize,
    queue: usize,
    stack_queue: Option<usize>,
    /// None: as many as come.
    tcp_connections: Option<usize>,
    udp_sessions: usize,
    udp_buffer: usize,
    /// Past the bound the session silent for longest is closed; else a new one goes through the tunnel.
    udp_closes_oldest: bool,
}

#[cfg(not(feature = "ios"))]
const LIMITS: Limits = Limits {
    tcp_buffer: 65536,
    copy_buffer: 65536,
    queue: 10000,
    stack_queue: None,
    tcp_connections: None,
    udp_sessions: 4096,
    udp_buffer: 65536,
    udp_closes_oldest: false,
};

/// iOS ends a packet tunnel past about 50 MB, all its memory counted.
#[cfg(feature = "ios")]
const LIMITS: Limits = Limits {
    tcp_buffer: 16 * 1024,
    copy_buffer: 8 * 1024,
    queue: 512,
    stack_queue: Some(256),
    tcp_connections: Some(200),
    udp_sessions: 256,
    // a longer datagram fits no packet of the pool and is lost with a larger buffer too
    udp_buffer: crate::packet::PACKET_CAPACITY,
    udp_closes_oldest: true,
};

struct UdpSession {
    socket: Arc<tokio::net::UdpSocket>,
    seat: Option<Arc<Seat>>,
}

/// Bounded capacity of the direct-relay → TUN inbound hand-off. Keeps a slow
/// TUN writer from letting smoltcp/DNS egress grow without limit and starve the
/// shared packet pool.
pub const DIRECT_RELAY_INBOUND_CAPACITY: usize = 128;

fn dns_query_slots() -> &'static Arc<Semaphore> {
    static SLOTS: OnceLock<Arc<Semaphore>> = OnceLock::new();
    SLOTS.get_or_init(|| Arc::new(Semaphore::new(MAX_CONCURRENT_DNS_QUERIES)))
}

pub static PRERESOLVE_DOMAINS: &[&str] = &[
    "2gis.com",
    "2gis.ru",
    "47news.ru",
    "alfabank.ru",
    "avito.ru",
    "avito.st",
    "cikrf.ru",
    "digital.gov.ru",
    "dobro.ru",
    "duma.gov.ru",
    "dzen.ru",
    "evotor.ru",
    "gazeta.ru",
    "genproc.gov.ru",
    "gosuslugi.ru",
    "government.ru",
    "gu-st.ru",
    "hrlink.ru",
    "izbirkom.ru",
    "kinopoisk.ru",
    "kp.ru",
    "kremlin.ru",
    "lemanapro.ru",
    "lenta.ru",
    "lizaalert.org",
    "lmru.tech",
    "mail.ru",
    "max.ru",
    "mradx.net",
    "ofd.ru",
    "ok.ru",
    "okcdn.ru",
    "oneme.ru",
    "onf.ru",
    "ozon.ru",
    "ozone.ru",
    "pochta.ru",
    "rambler.ru",
    "rbc.ru",
    "roskachestvo.gov.ru",
    "rutube.ru",
    "rutubelist.ru",
    "rzd.ru",
    "sber.ru",
    "sberbank.ru",
    "sirius.online",
    "sochisirius.ru",
    "sportmail.ru",
    "t2.ru",
    "taximaxim.ru",
    "tbank.ru",
    "tinkoff.ru",
    "tutu.ru",
    "userapi.com",
    "vk-portal.net",
    "vk.com",
    "vk.ru",
    "vtb.ru",
    "wb.ru",
    "wildberries.ru",
    "speedtest.yandex.ru",
    "speedtest.yandex.net",
    "xn--80ajghhoc2aj1c8b.xn--p1ai",
    "ya.ru",
    "yandex.com",
    "yandex.net",
    "yandex.ru",
    "yastatic.net",
];

async fn resolve_direct_domain(domain: &str) -> Vec<IpAddr> {
    // on iOS the core's own DNS alone (dns.rs, system_lookup)
    if !cfg!(feature = "ios")
        && let Ok(addrs) = tokio::net::lookup_host((domain, 443)).await
    {
        let list: Vec<IpAddr> = addrs.map(|sa| sa.ip()).collect();
        if !list.is_empty() {
            return list;
        }
    }
    crate::dns::global()
        .lookup(domain)
        .await
        .unwrap_or_default()
}

/// The names of a rule asked of DNS ahead of time: as many as a run kept before card p3-core-words, so a longer rule asks DNS no more
/// than it did; the rest is learnt from the phone's own DNS answers and from SNI.
const PRERESOLVE_MAX: usize = 1024;

async fn run_full_preresolve_task(
    direct_ips: Arc<ArcSwap<std::collections::HashSet<IpAddr>>>,
    dns_domain_map: Arc<crate::sni::DnsDomainMap>,
    domain_routing: Arc<ArcSwap<crate::dispatcher::DomainRoutingConfig>>,
    generation: u64,
    current_generation: Arc<std::sync::atomic::AtomicU64>,
    include_template: bool,
    custom_domains: Vec<String>,
) {
    let mut domains_to_resolve = Vec::new();
    if include_template {
        for &d in PRERESOLVE_DOMAINS {
            domains_to_resolve.push(d.to_string());
        }
    }
    for d in custom_domains {
        let trimmed = d.trim().to_lowercase();
        if !trimmed.is_empty() && !domains_to_resolve.contains(&trimmed) {
            domains_to_resolve.push(trimmed);
        }
    }
    if domains_to_resolve.is_empty() {
        if current_generation.load(std::sync::atomic::Ordering::SeqCst) == generation
            && domain_routing.load().is_whitelist
        {
            direct_ips.store(Arc::new(std::collections::HashSet::new()));
        }
        return;
    }

    let sem = Arc::new(tokio::sync::Semaphore::new(12));
    let mut handles = Vec::with_capacity(domains_to_resolve.len());
    for domain in domains_to_resolve {
        let permit = match sem.clone().acquire_owned().await {
            Ok(p) => p,
            Err(_) => return,
        };
        let d = domain.clone();
        handles.push(tokio::spawn(async move {
            let _permit = permit;
            let ips = resolve_direct_domain(&d).await;
            (d, ips)
        }));
    }

    let mut collected = std::collections::HashSet::new();
    for handle in handles {
        if let Ok((domain_name, ips)) = handle.await {
            dns_domain_map.insert_multiple(&ips, &domain_name);
            for ip in ips {
                collected.insert(ip);
            }
        }
    }

    if current_generation.load(std::sync::atomic::Ordering::SeqCst) != generation {
        return;
    }
    let config = domain_routing.load();
    if !config.enabled {
        return;
    }

    let count = collected.len();
    if !config.is_whitelist {
        direct_ips.rcu(|current| {
            let mut updated = (**current).clone();
            for ip in &collected {
                updated.insert(*ip);
            }
            Arc::new(updated)
        });
        crate::log_error!(
            "[ДОМЕНЫ] Разрешено прямых IP (ЧС): {}",
            direct_ips.load().len()
        );
    } else {
        direct_ips.store(Arc::new(std::collections::HashSet::new()));
        crate::log_error!(
            "[ДОМЕНЫ] Предрезолвлен список БС для туннеля (доменов: {})",
            count
        );
    }
}

pub(crate) fn is_local_or_private_ip(ip: &IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            let octets = v4.octets();
            v4.is_private()
                || v4.is_loopback()
                || v4.is_link_local()
                || (octets[0] == 100 && (octets[1] & 0xc0) == 64)
        }
        IpAddr::V6(v6) => {
            v6.is_loopback()
                || v6.is_unspecified()
                || v6.is_unique_local()
                || v6.is_unicast_link_local()
                || v6.is_multicast()
                || v6
                    .to_ipv4_mapped()
                    .is_some_and(|v4| is_local_or_private_ip(&IpAddr::V4(v4)))
        }
    }
}

pub struct DirectRelay {
    domain_routing: Arc<ArcSwap<crate::dispatcher::DomainRoutingConfig>>,
    direct_ips: Arc<ArcSwap<std::collections::HashSet<IpAddr>>>,
    dns_domain_map: Arc<crate::sni::DnsDomainMap>,
    pool: Arc<PacketPool>,
    inbound_tx: mpsc::Sender<PacketBuf>,
    direct_pkt_tx: tokio::sync::mpsc::Sender<Vec<u8>>,
    active_tcp: Arc<RwLock<HashMap<(SocketAddr, SocketAddr), std::time::Instant>>>,
    udp_sessions: Arc<RwLock<HashMap<SocketAddr, Arc<UdpSession>>>>,
    udp_seats: Option<Arc<Seats>>,
    /// When no DNS server answered a question past the tunnel.
    dns_silent: Arc<Mutex<Option<std::time::Instant>>>,
    preresolve_generation: Arc<std::sync::atomic::AtomicU64>,
    shutdown: CancellationToken,
}

impl Drop for DirectRelay {
    fn drop(&mut self) {
        self.shutdown.cancel();
    }
}

impl DirectRelay {
    pub fn new(
        domain_routing: Arc<ArcSwap<crate::dispatcher::DomainRoutingConfig>>,
        direct_ips: Arc<ArcSwap<std::collections::HashSet<IpAddr>>>,
        dns_domain_map: Arc<crate::sni::DnsDomainMap>,
        pool: Arc<PacketPool>,
        inbound_tx: mpsc::Sender<PacketBuf>,
    ) -> std::io::Result<Self> {
        let shutdown = CancellationToken::new();
        let preresolve_generation = Arc::new(std::sync::atomic::AtomicU64::new(0));
        let config = domain_routing.load();
        if config.enabled
            && let Ok(handle) = tokio::runtime::Handle::try_current()
        {
            let generation_id = preresolve_generation.load(std::sync::atomic::Ordering::SeqCst);
            let ips_clone = direct_ips.clone();
            let dns_map_clone = dns_domain_map.clone();
            let routing_clone = domain_routing.clone();
            let generation_clone = preresolve_generation.clone();
            let include_template = config.template_domains;
            let custom_domains = config.direct_domains.iter().take(PRERESOLVE_MAX).cloned().collect();
            handle.spawn(async move {
                run_full_preresolve_task(
                    ips_clone,
                    dns_map_clone,
                    routing_clone,
                    generation_id,
                    generation_clone,
                    include_template,
                    custom_domains,
                )
                .await;
            });
        }

        let mut stack = netstack_smoltcp::StackBuilder::default()
            .enable_tcp(true)
            .enable_udp(false)
            .enable_icmp(false)
            .mtu(1500)
            .tcp_recv_buffer_size(LIMITS.tcp_buffer)
            .tcp_send_buffer_size(LIMITS.tcp_buffer)
            .stack_buffer_size(LIMITS.stack_queue.unwrap_or(4096))
            .tcp_buffer_size(LIMITS.stack_queue.unwrap_or(4096));
        if let Some(size) = LIMITS.stack_queue {
            stack = stack.device_buffer_size(size);
        }
        let (stack_res, runner, _udp_sock, tcp_listener) = stack.build()?;

        if let Some(runner) = runner {
            let shutdown = shutdown.clone();
            tokio::spawn(async move {
                tokio::select! {
                    result = runner => {
                        if let Err(e) = result {
                            crate::log_error!("[SMOLTCP] Runner error: {e}");
                        }
                    }
                    _ = shutdown.cancelled() => {}
                }
            });
        }

        let (mut stack_sink, mut stack_stream) = futures::StreamExt::split(stack_res);
        let (direct_pkt_tx, mut direct_pkt_rx) = tokio::sync::mpsc::channel::<Vec<u8>>(LIMITS.queue);

        let shutdown_ingress = shutdown.clone();
        tokio::spawn(async move {
            use futures::SinkExt;
            loop {
                tokio::select! {
                    _ = shutdown_ingress.cancelled() => break,
                    pkt = direct_pkt_rx.recv() => {
                        let Some(pkt) = pkt else {
                            break;
                        };
                        if let Err(e) = stack_sink.send(pkt).await {
                            crate::log_error!("[SMOLTCP] Ingress packet delivery error: {e}");
                            break;
                        }
                    }
                }
            }
        });

        let pool_egress = pool.clone();
        let inbound_tx_egress = inbound_tx.clone();
        let shutdown_egress = shutdown.clone();
        tokio::spawn(async move {
            use futures::StreamExt;
            loop {
                let next = tokio::select! {
                    _ = shutdown_egress.cancelled() => break,
                    next = stack_stream.next() => next,
                };
                let Some(res) = next else {
                    break;
                };
                let frame = match res {
                    Ok(v) => v,
                    Err(e) => {
                        crate::log_error!("[SMOLTCP] Egress stream error: {e}");
                        continue;
                    }
                };
                let Some(mut pkt) = pool_egress.try_acquire() else {
                    continue;
                };
                if let Ok(dest) = pkt.extend_tail(frame.len()) {
                    dest.copy_from_slice(&frame);
                    if inbound_tx_egress.send(pkt).await.is_err() {
                        break;
                    }
                }
            }
        });

        let active_tcp = Arc::new(RwLock::new(HashMap::new()));
        let active_tcp_c = active_tcp.clone();

        if let Some(mut listener) = tcp_listener {
            let shutdown_listener = shutdown.clone();
            let seats = LIMITS.tcp_connections.map(Seats::new);
            tokio::spawn(async move {
                use futures::StreamExt;
                loop {
                    let accepted = tokio::select! {
                        _ = shutdown_listener.cancelled() => break,
                        accepted = listener.next() => accepted,
                    };
                    let Some((client_stream, local_addr, remote_addr)) = accepted else {
                        break;
                    };
                    let key = (local_addr, remote_addr);
                    if let Ok(mut guard) = active_tcp_c.write() {
                        guard.insert(key, std::time::Instant::now());
                    }
                    let active_tcp_conn = active_tcp_c.clone();
                    let seats = seats.clone();
                    let seat = seats.as_ref().map(|seats| seats.take());
                    let mut client_stream = Seated { stream: client_stream, seat: seat.clone() };

                    let relayed = async move {
                        let connect_res = tokio::time::timeout(
                            Duration::from_secs(5),
                            tokio::net::TcpStream::connect(remote_addr),
                        )
                        .await;

                        if let Ok(Ok(mut server_stream)) = connect_res {
                            let _ = server_stream.set_nodelay(true);
                            let sock_ref = SockRef::from(&server_stream);
                            let keepalive = socket2::TcpKeepalive::new()
                                .with_time(Duration::from_secs(30))
                                .with_interval(Duration::from_secs(10));
                            let _ = sock_ref.set_tcp_keepalive(&keepalive);
                            let _ = sock_ref.set_recv_buffer_size(262144);
                            let _ = sock_ref.set_send_buffer_size(262144);

                            let _ = tokio::io::copy_bidirectional_with_sizes(
                                &mut client_stream,
                                &mut server_stream,
                                LIMITS.copy_buffer,
                                LIMITS.copy_buffer,
                            )
                            .await;

                            use tokio::io::AsyncWriteExt;
                            let _ = tokio::time::timeout(
                                Duration::from_millis(300),
                                client_stream.shutdown(),
                            )
                            .await;
                            let _ = tokio::time::timeout(
                                Duration::from_millis(300),
                                server_stream.shutdown(),
                            )
                            .await;
                            drop(server_stream);
                        }

                        drop(client_stream);
                    };
                    tokio::spawn(async move {
                        // given away: both ends drop, and the stack resets the app's connection
                        tokio::select! {
                            _ = given_away(seat.as_ref()) => {}
                            _ = relayed => {}
                        }
                        if let (Some(seats), Some(seat)) = (&seats, &seat) {
                            seats.leave(seat);
                        }
                        if let Ok(mut guard) = active_tcp_conn.write() {
                            guard.remove(&key);
                        }
                    });
                }
            });
        }

        let active_tcp_cleanup = active_tcp.clone();
        let shutdown_cleanup = shutdown.clone();
        tokio::spawn(async move {
            let mut interval = tokio::time::interval(Duration::from_secs(30));
            loop {
                tokio::select! {
                    _ = shutdown_cleanup.cancelled() => break,
                    _ = interval.tick() => {}
                }
                let now = std::time::Instant::now();
                if let Ok(mut guard) = active_tcp_cleanup.write() {
                    guard.retain(|_, last_seen| {
                        now.duration_since(*last_seen) < Duration::from_secs(120)
                    });
                }
            }
        });

        Ok(Self {
            domain_routing,
            direct_ips,
            dns_domain_map,
            pool,
            inbound_tx,
            direct_pkt_tx,
            active_tcp,
            udp_sessions: Arc::new(RwLock::new(HashMap::new())),
            udp_seats: LIMITS.udp_closes_oldest.then(|| Seats::new(LIMITS.udp_sessions)),
            dns_silent: Arc::default(),
            preresolve_generation,
            shutdown,
        })
    }

    pub fn sync_domain_routing(&self, config: &crate::dispatcher::DomainRoutingConfig) {
        let generation_id = self
            .preresolve_generation
            .fetch_add(1, std::sync::atomic::Ordering::SeqCst)
            + 1;
        if !config.enabled {
            if !config.ip_routing_enabled {
                self.direct_ips
                    .store(Arc::new(std::collections::HashSet::new()));
            }
            self.dns_domain_map.clear();
            if crate::sni::CALL_SERVICES_DIRECT {
                // a call may be open: what goes direct ends direct
                return;
            }
            if let Ok(mut guard) = self.active_tcp.write() {
                guard.clear();
            }
            if let Ok(mut guard) = self.udp_sessions.write() {
                guard.clear();
            }
            return;
        }
        if let Ok(handle) = tokio::runtime::Handle::try_current() {
            let ips_clone = self.direct_ips.clone();
            let dns_map_clone = self.dns_domain_map.clone();
            let routing_clone = self.domain_routing.clone();
            let generation_clone = self.preresolve_generation.clone();
            let include_template = config.template_domains;
            let custom_domains = config.direct_domains.iter().take(PRERESOLVE_MAX).cloned().collect();
            handle.spawn(async move {
                run_full_preresolve_task(
                    ips_clone,
                    dns_map_clone,
                    routing_clone,
                    generation_id,
                    generation_clone,
                    include_template,
                    custom_domains,
                )
                .await;
            });
        }
    }

    pub fn preresolve_domains(&self, domains: Vec<String>) {
        if let Ok(handle) = tokio::runtime::Handle::try_current() {
            let generation_id = self
                .preresolve_generation
                .fetch_add(1, std::sync::atomic::Ordering::SeqCst)
                + 1;
            let ips_clone = self.direct_ips.clone();
            let dns_map_clone = self.dns_domain_map.clone();
            let routing_clone = self.domain_routing.clone();
            let generation_clone = self.preresolve_generation.clone();
            let include_template = self.domain_routing.load().template_domains;
            handle.spawn(async move {
                run_full_preresolve_task(
                    ips_clone,
                    dns_map_clone,
                    routing_clone,
                    generation_id,
                    generation_clone,
                    include_template,
                    domains,
                )
                .await;
            });
        }
    }

    pub fn is_direct_ip(&self, ip: &IpAddr) -> bool {
        self.direct_ips.load().contains(ip)
    }

    /// No stream is up: a name's question has no other way, whoever was silent before.
    #[cfg(feature = "ios")]
    pub fn ask_past_the_tunnel(&self) {
        if let Ok(mut silent) = self.dns_silent.lock() {
            *silent = None;
        }
    }

    fn forward_direct_packet(&self, slice: &[u8]) -> bool {
        self.direct_pkt_tx.try_send(slice.to_vec()).is_ok()
    }

    pub async fn try_handle(&self, packet: &PacketBuf) -> bool {
        let config = self.domain_routing.load();
        if !config.enabled && !config.ip_routing_enabled && !crate::sni::CALL_SERVICES_DIRECT {
            return false;
        }
        let slice = packet.as_slice();

        if let Some((domain, is_resp, _)) = crate::sni::parse_ip_packet_dns(slice)
            && !is_resp
        {
            // asked past the tunnel: answered near the phone, and while no stream is up
            // where nobody answers there, through the tunnel for a while
            if crate::sni::is_call_service(&domain)
                && self.dns_silent.lock().is_ok_and(|since| since.is_none_or(|since| since.elapsed() > Duration::from_secs(300)))
            {
                self.handle_dns_query(slice, &domain, true);
                return true;
            }
            let is_local_dns = crate::sni::extract_dst_addr(slice)
                .map(|a| is_local_or_private_ip(&a.ip()))
                .unwrap_or(false)
                || crate::sni::extract_src_addr(slice)
                    .map(|a| is_local_or_private_ip(&a.ip()))
                    .unwrap_or(false);
            if !is_local_dns {
                if config.enabled {
                    let is_direct = crate::sni::is_direct_domain_mode(
                        &domain,
                        config.is_whitelist,
                        config.template_domains,
                        &config.direct_domains,
                        &config.forced_domains,
                    );
                    if is_direct {
                        self.handle_dns_query(slice, &domain, true);
                        return true;
                    }
                } else if config.ip_routing_enabled {
                    let is_tunnel_dns = if let Some(dst_addr) = crate::sni::extract_dst_addr(slice)
                    {
                        let dst_ip = dst_addr.ip();
                        if config.ip_is_whitelist {
                            config.ip_rules.iter().any(|r| r.matches(&dst_ip))
                        } else {
                            !config.ip_rules.iter().any(|r| r.matches(&dst_ip))
                        }
                    } else {
                        false
                    };
                    if !is_tunnel_dns {
                        self.handle_dns_query(slice, &domain, true);
                        return true;
                    }
                }
            }
            return false;
        }

        let Some(src_addr) = crate::sni::extract_src_addr(slice) else {
            return false;
        };
        let Some(dst_addr) = crate::sni::extract_dst_addr(slice) else {
            return false;
        };
        let dst_ip = dst_addr.ip();
        if dst_ip.is_unspecified()
            || dst_ip.is_loopback()
            || dst_ip.is_multicast()
            || is_local_or_private_ip(&dst_ip)
        {
            return false;
        }
        if let std::net::IpAddr::V4(v4) = dst_ip {
            let octets = v4.octets();
            if octets[0] == 0
                || octets[0] == 127
                || octets[0] >= 224
                || (octets[0] == 10 && octets[1] == 66 && octets[2] == 67)
            {
                return false;
            }
        }

        if slice.len() < 20 {
            return false;
        }
        let version = slice[0] >> 4;
        let protocol = match version {
            4 => slice[9],
            6 => {
                if slice.len() < 40 {
                    return false;
                }
                slice[6]
            }
            _ => return false,
        };

        if version == 4 && slice.len() >= 8 {
            let fragment_offset = (u16::from_be_bytes([slice[6], slice[7]]) & 0x1fff) * 8;
            if fragment_offset != 0 {
                return false;
            }
        }

        let key = (src_addr, dst_addr);

        if protocol == 6 {
            if self.direct_pkt_tx.is_closed() {
                return false;
            }
            let tcp_slice = match version {
                4 => {
                    let ihl = (slice[0] & 0x0f) as usize * 4;
                    if slice.len() < ihl + 14 {
                        return false;
                    }
                    &slice[ihl..]
                }
                6 => {
                    if slice.len() < 54 {
                        return false;
                    }
                    &slice[40..]
                }
                _ => return false,
            };
            let tcp_flags = tcp_slice[13];
            let is_tcp_syn = (tcp_flags & 0x02 != 0) && (tcp_flags & 0x10 == 0);
            if !is_tcp_syn {
                let is_active = if let Ok(guard) = self.active_tcp.read() {
                    guard.contains_key(&key)
                } else {
                    false
                };
                if is_active {
                    if self.direct_pkt_tx.is_closed() {
                        return false;
                    }
                    if let Ok(mut guard) = self.active_tcp.write() {
                        guard.insert(key, std::time::Instant::now());
                    }
                    self.forward_direct_packet(slice);
                    return true;
                }
                return false;
            }
        }

        // a SYN sent again: the stack holds its connection and answers by itself. A second one with the same ends would take the
        // first one's place in `active_tcp` with it when it is closed
        // later than that it is a new connection, whose ports an old one had
        #[cfg(feature = "ios")]
        if protocol == 6
            && self.active_tcp.read().is_ok_and(|active| active.get(&key).is_some_and(|last| last.elapsed() < Duration::from_secs(10)))
        {
            return true;
        }

        let domain = self.dns_domain_map.get(&dst_ip);
        let verdict = crate::sni::evaluate_route(
            &dst_ip,
            domain.as_deref(),
            config.enabled,
            config.is_whitelist,
            config.template_domains,
            &config.direct_domains,
            &config.forced_domains,
            config.ip_routing_enabled,
            config.ip_is_whitelist,
            &config.ip_rules,
        );

        // A `!domain` wins over an IP cached as direct earlier, and over a direct name seen later on the
        // same IP (M-31). The call services' names are no `!domain`; a site that shares their address may be one.
        let call_service = domain.as_deref().is_some_and(crate::sni::is_call_service);
        let forced = config.enabled
            && !config.forced_domains.is_empty()
            && (self.dns_domain_map.is_forced(&dst_ip)
                || !call_service && domain
                    .as_deref()
                    .is_some_and(|d| crate::sni::is_domain_in_list(d, &config.forced_domains)));
        let is_candidate_direct = if forced {
            false
        } else if call_service {
            true
        } else if self.is_direct_ip(&dst_ip) {
            if config.ip_routing_enabled && config.ip_is_whitelist && !config.ip_rules.is_empty() {
                !config.ip_rules.iter().any(|r| r.matches(&dst_ip))
            } else {
                true
            }
        } else {
            matches!(verdict, crate::sni::RouteVerdict::Direct)
        };

        if protocol == 17 {
            if !is_candidate_direct {
                return false;
            }
            return self
                .handle_direct_udp_packet(slice, src_addr, dst_addr)
                .await;
        }

        if protocol != 6 {
            return false;
        }

        if is_candidate_direct {
            if let Ok(mut guard) = self.active_tcp.write() {
                guard.insert(key, std::time::Instant::now());
            }
            if !self.forward_direct_packet(slice) {
                // the queue is full: the SYN's next try starts anew
                if let Ok(mut guard) = self.active_tcp.write() {
                    guard.remove(&key);
                }
            }
            return true;
        }

        false
    }

    async fn handle_direct_udp_packet(
        &self,
        slice: &[u8],
        src_addr: SocketAddr,
        dst_addr: SocketAddr,
    ) -> bool {
        let version = slice[0] >> 4;
        let ihl = match version {
            4 => (slice[0] & 0x0f) as usize * 4,
            6 => 40,
            _ => return false,
        };
        if slice.len() < ihl + 8 {
            return false;
        }
        let udp_slice = &slice[ihl..];
        let udp_len = u16::from_be_bytes([udp_slice[4], udp_slice[5]]) as usize;
        if udp_len < 8 || udp_slice.len() < udp_len {
            return false;
        }
        let payload = &udp_slice[8..udp_len];

        let existing = {
            if let Ok(guard) = self.udp_sessions.read() {
                guard.get(&src_addr).cloned()
            } else {
                None
            }
        };

        let session = if let Some(session) = existing {
            session
        } else {
            let bind_addr = if dst_addr.is_ipv6() {
                "[::]:0"
            } else {
                "0.0.0.0:0"
            };
            let Ok(new_sock) = tokio::net::UdpSocket::bind(bind_addr).await else {
                return false;
            };
            let socket_ref = socket2::SockRef::from(&new_sock);
            let _ = socket_ref.set_recv_buffer_size(262144);
            let _ = socket_ref.set_send_buffer_size(262144);

            let mut guard = match self.udp_sessions.write() {
                Ok(guard) => guard,
                Err(poisoned) => poisoned.into_inner(),
            };
            let registered = if let Some(existing) = guard.get(&src_addr).cloned() {
                Some(existing)
            } else if self.udp_seats.is_none() && guard.len() >= LIMITS.udp_sessions {
                return false;
            } else {
                None
            };

            match registered {
                Some(existing) => existing,
                None => {
                    let seat = self.udp_seats.as_ref().map(|seats| seats.take());
                    let session = Arc::new(UdpSession { socket: Arc::new(new_sock), seat });
                    guard.insert(src_addr, session.clone());
                    drop(guard);
                    let session_clone = session.clone();
                    let seats = self.udp_seats.clone();
                    let inbound_tx = self.inbound_tx.clone();
                    let pool = self.pool.clone();
                    let sessions = self.udp_sessions.clone();
                    let dns_map_clone = self.dns_domain_map.clone();
                    let client_addr = src_addr;
                    let shutdown = self.shutdown.clone();

                    tokio::spawn(async move {
                        let mut buf = vec![0u8; LIMITS.udp_buffer];
                        loop {
                            let recv_res = tokio::select! {
                                _ = shutdown.cancelled() => break,
                                _ = given_away(session_clone.seat.as_ref()) => break,
                                recv_res = tokio::time::timeout(
                                    Duration::from_secs(120),
                                    session_clone.socket.recv_from(&mut buf),
                                ) => recv_res,
                            };
                            if let (Some(seat), Ok(Ok(_))) = (&session_clone.seat, &recv_res) {
                                seat.used();
                            }

                            match recv_res {
                                Ok(Ok((len, remote_addr))) => {
                                    if remote_addr.port() == 53
                                        && let Some((domain, _, ips)) =
                                            crate::sni::extract_dns_info(&buf[..len])
                                        && !ips.is_empty()
                                    {
                                        dns_map_clone.insert_multiple(&ips, &domain);
                                    }
                                    let udp_len = 8 + len;
                                    let ip_header_len = if remote_addr.is_ipv6() { 40 } else { 20 };
                                    let total_len = ip_header_len + udp_len;
                                    let Some(mut pkt) = pool.try_acquire() else {
                                        continue;
                                    };
                                    if let Ok(dest) = pkt.extend_tail(total_len)
                                        && craft_udp_packet_into(
                                            remote_addr,
                                            client_addr,
                                            &buf[..len],
                                            dest,
                                        )
                                    {
                                        let _ = inbound_tx.send(pkt).await;
                                    }
                                }
                                Ok(Err(ref e))
                                    if e.kind() == std::io::ErrorKind::Interrupted
                                        || e.kind() == std::io::ErrorKind::WouldBlock
                                        || e.kind() == std::io::ErrorKind::ConnectionRefused =>
                                {
                                    continue;
                                }
                                _ => break,
                            }
                        }
                        if let (Some(seats), Some(seat)) = (&seats, &session_clone.seat) {
                            seats.leave(seat);
                        }
                        if let Ok(mut guard) = sessions.write() {
                            let is_current = guard
                                .get(&client_addr)
                                .is_some_and(|current| Arc::ptr_eq(current, &session_clone));
                            if is_current {
                                guard.remove(&client_addr);
                            }
                        }
                    });

                    session
                }
            }
        };

        if let Some(seat) = &session.seat {
            seat.used();
        }
        crate::turn::lost_if_full(session.socket.send_to(payload, dst_addr).await).is_ok()
    }

    fn handle_dns_query(&self, slice: &[u8], domain: &str, is_direct: bool) {
        let Some(src_addr) = crate::sni::extract_src_addr(slice) else {
            return;
        };
        let Some(dst_addr) = crate::sni::extract_dst_addr(slice) else {
            return;
        };
        let version = slice[0] >> 4;
        let ihl = match version {
            4 => (slice[0] & 0x0f) as usize * 4,
            6 => 40,
            _ => return,
        };
        if slice.len() < ihl + 8 {
            return;
        }
        let udp_len = u16::from_be_bytes([slice[ihl + 4], slice[ihl + 5]]) as usize;
        let total_end = (ihl + udp_len).min(slice.len());
        if total_end < ihl + 8 {
            return;
        }
        let query_payload = slice[ihl + 8..total_end].to_vec();

        let direct_ips = self.direct_ips.clone();
        let dns_domain_map = self.dns_domain_map.clone();
        let inbound_tx = self.inbound_tx.clone();
        let pool = self.pool.clone();
        let domain_name = domain.to_string();
        let dns_silent = self.dns_silent.clone();

        let Ok(permit) = dns_query_slots().clone().try_acquire_owned() else {
            return;
        };

        tokio::spawn(async move {
            let _permit = permit;
            let socket = match tokio::net::UdpSocket::bind("0.0.0.0:0").await {
                Ok(s) => s,
                Err(_) => return,
            };
            let upstreams = [
                SocketAddr::new(IpAddr::V4(Ipv4Addr::new(77, 88, 8, 8)), 53),
                SocketAddr::new(IpAddr::V4(Ipv4Addr::new(77, 88, 8, 1)), 53),
            ];
            // a network that lets no other DNS through
            #[cfg(feature = "ios")]
            let upstreams = upstreams.iter().chain(crate::dns_ask::network());
            #[cfg(not(feature = "ios"))]
            let upstreams = upstreams.iter();
            let upstreams = upstreams.copied().chain([
                SocketAddr::new(IpAddr::V4(Ipv4Addr::new(1, 1, 1, 1)), 53),
                SocketAddr::new(IpAddr::V4(Ipv4Addr::new(8, 8, 8, 8)), 53),
            ]);
            let mut resp_buf = [0u8; 4096];
            let mut resp_len = 0;
            let mut asked = false;
            #[cfg(feature = "ios")]
            let socket6 = tokio::net::UdpSocket::bind("[::]:0").await.ok();

            for upstream in upstreams {
                #[cfg(feature = "ios")]
                let Some(socket) = (if upstream.is_ipv6() { socket6.as_ref() } else { Some(&socket) }) else {
                    continue;
                };
                let sent = socket.send_to(&query_payload, upstream).await.is_ok();
                asked |= sent;
                if sent
                    && let Ok(Ok((n, _))) = tokio::time::timeout(
                        Duration::from_millis(600),
                        socket.recv_from(&mut resp_buf),
                    )
                    .await
                {
                    resp_len = n;
                    break;
                }
            }

            if let Ok(mut silent) = dns_silent.lock() {
                // with no network nobody was asked
                *silent = (asked && resp_len == 0).then(std::time::Instant::now);
            }
            if resp_len == 0 {
                return;
            }

            let resp_slice = &resp_buf[..resp_len];
            if let Some((_, _, ips)) = crate::sni::extract_dns_info(resp_slice)
                && !ips.is_empty()
            {
                dns_domain_map.insert_multiple(&ips, &domain_name);
                if is_direct {
                    direct_ips.rcu(|current| {
                        let mut updated = (**current).clone();
                        updated.extend(ips.iter().copied());
                        Arc::new(updated)
                    });
                }
            }

            let udp_len = 8 + resp_len;
            let ip_header_len = if dst_addr.is_ipv6() { 40 } else { 20 };
            let total_len = ip_header_len + udp_len;
            let Some(mut pkt) = pool.try_acquire() else {
                return;
            };
            if let Ok(dest_slice) = pkt.extend_tail(total_len)
                && craft_udp_packet_into(dst_addr, src_addr, resp_slice, dest_slice)
            {
                let _ = inbound_tx.send(pkt).await;
            }
        });
    }
}

pub fn craft_tcp_packet_into(
    src: SocketAddr,
    dst: SocketAddr,
    seq: u32,
    ack: u32,
    flags: u8,
    payload: &[u8],
    buf: &mut [u8],
) -> bool {
    let has_syn = (flags & 0x02) != 0;
    let tcp_header_len = if has_syn { 24 } else { 20 };
    match (src, dst) {
        (SocketAddr::V4(src_v4), SocketAddr::V4(dst_v4)) => {
            let total_len = 20 + tcp_header_len + payload.len();
            if buf.len() < total_len {
                return false;
            }
            buf[0] = 0x45;
            buf[1] = 0x00;
            buf[2..4].copy_from_slice(&(total_len as u16).to_be_bytes());
            buf[4..6].copy_from_slice(&0x1234u16.to_be_bytes());
            buf[6..8].copy_from_slice(&0x4000u16.to_be_bytes());
            buf[8] = 64;
            buf[9] = 6;
            buf[10..12].copy_from_slice(&[0, 0]);
            buf[12..16].copy_from_slice(&src_v4.ip().octets());
            buf[16..20].copy_from_slice(&dst_v4.ip().octets());
            let ip_csum = ip_checksum(&buf[..20]);
            buf[10..12].copy_from_slice(&ip_csum.to_be_bytes());

            let tcp_start = 20;
            buf[tcp_start..tcp_start + 2].copy_from_slice(&src_v4.port().to_be_bytes());
            buf[tcp_start + 2..tcp_start + 4].copy_from_slice(&dst_v4.port().to_be_bytes());
            buf[tcp_start + 4..tcp_start + 8].copy_from_slice(&seq.to_be_bytes());
            buf[tcp_start + 8..tcp_start + 12].copy_from_slice(&ack.to_be_bytes());
            buf[tcp_start + 12] = if has_syn { 0x60 } else { 0x50 };
            buf[tcp_start + 13] = flags;
            buf[tcp_start + 14..tcp_start + 16].copy_from_slice(&65535u16.to_be_bytes());
            buf[tcp_start + 16..tcp_start + 18].copy_from_slice(&[0, 0]);
            buf[tcp_start + 18..tcp_start + 20].copy_from_slice(&[0, 0]);
            if has_syn {
                buf[tcp_start + 20..tcp_start + 24].copy_from_slice(&[0x02, 0x04, 0x04, 0x00]);
            }
            if !payload.is_empty() {
                buf[tcp_start + tcp_header_len..total_len].copy_from_slice(payload);
            }
            let tcp_csum = tcp_checksum_v4(*src_v4.ip(), *dst_v4.ip(), &buf[tcp_start..total_len]);
            buf[tcp_start + 16..tcp_start + 18].copy_from_slice(&tcp_csum.to_be_bytes());
            true
        }
        (SocketAddr::V6(src_v6), SocketAddr::V6(dst_v6)) => {
            let payload_len = tcp_header_len + payload.len();
            let total_len = 40 + payload_len;
            if buf.len() < total_len {
                return false;
            }
            buf[0] = 0x60;
            buf[1..4].copy_from_slice(&[0, 0, 0]);
            buf[4..6].copy_from_slice(&(payload_len as u16).to_be_bytes());
            buf[6] = 6;
            buf[7] = 64;
            buf[8..24].copy_from_slice(&src_v6.ip().octets());
            buf[24..40].copy_from_slice(&dst_v6.ip().octets());

            let tcp_start = 40;
            buf[tcp_start..tcp_start + 2].copy_from_slice(&src_v6.port().to_be_bytes());
            buf[tcp_start + 2..tcp_start + 4].copy_from_slice(&dst_v6.port().to_be_bytes());
            buf[tcp_start + 4..tcp_start + 8].copy_from_slice(&seq.to_be_bytes());
            buf[tcp_start + 8..tcp_start + 12].copy_from_slice(&ack.to_be_bytes());
            buf[tcp_start + 12] = if has_syn { 0x60 } else { 0x50 };
            buf[tcp_start + 13] = flags;
            buf[tcp_start + 14..tcp_start + 16].copy_from_slice(&65535u16.to_be_bytes());
            buf[tcp_start + 16..tcp_start + 18].copy_from_slice(&[0, 0]);
            buf[tcp_start + 18..tcp_start + 20].copy_from_slice(&[0, 0]);
            if has_syn {
                buf[tcp_start + 20..tcp_start + 24].copy_from_slice(&[0x02, 0x04, 0x04, 0x00]);
            }
            if !payload.is_empty() {
                buf[tcp_start + tcp_header_len..total_len].copy_from_slice(payload);
            }
            let tcp_csum = tcp_checksum_v6(*src_v6.ip(), *dst_v6.ip(), &buf[tcp_start..total_len]);
            buf[tcp_start + 16..tcp_start + 18].copy_from_slice(&tcp_csum.to_be_bytes());
            true
        }
        _ => false,
    }
}

pub fn craft_udp_packet_into(
    src: SocketAddr,
    dst: SocketAddr,
    payload: &[u8],
    buf: &mut [u8],
) -> bool {
    match (src, dst) {
        (SocketAddr::V4(src_v4), SocketAddr::V4(dst_v4)) => {
            let udp_len = 8 + payload.len();
            let total_len = 20 + udp_len;
            if buf.len() < total_len {
                return false;
            }
            buf[0] = 0x45;
            buf[1] = 0x00;
            buf[2..4].copy_from_slice(&(total_len as u16).to_be_bytes());
            buf[4..6].copy_from_slice(&0x2345u16.to_be_bytes());
            buf[6..8].copy_from_slice(&0x4000u16.to_be_bytes());
            buf[8] = 64;
            buf[9] = 17;
            buf[10..12].copy_from_slice(&[0, 0]);
            buf[12..16].copy_from_slice(&src_v4.ip().octets());
            buf[16..20].copy_from_slice(&dst_v4.ip().octets());
            let ip_csum = ip_checksum(&buf[..20]);
            buf[10..12].copy_from_slice(&ip_csum.to_be_bytes());

            let udp_start = 20;
            buf[udp_start..udp_start + 2].copy_from_slice(&src_v4.port().to_be_bytes());
            buf[udp_start + 2..udp_start + 4].copy_from_slice(&dst_v4.port().to_be_bytes());
            buf[udp_start + 4..udp_start + 6].copy_from_slice(&(udp_len as u16).to_be_bytes());
            buf[udp_start + 6..udp_start + 8].copy_from_slice(&[0, 0]);
            buf[udp_start + 8..total_len].copy_from_slice(payload);
            let udp_csum = udp_checksum_v4(*src_v4.ip(), *dst_v4.ip(), &buf[udp_start..total_len]);
            buf[udp_start + 6..udp_start + 8].copy_from_slice(&udp_csum.to_be_bytes());
            true
        }
        (SocketAddr::V6(src_v6), SocketAddr::V6(dst_v6)) => {
            let udp_len = 8 + payload.len();
            let total_len = 40 + udp_len;
            if buf.len() < total_len {
                return false;
            }
            buf[0] = 0x60;
            buf[1..4].copy_from_slice(&[0, 0, 0]);
            buf[4..6].copy_from_slice(&(udp_len as u16).to_be_bytes());
            buf[6] = 17;
            buf[7] = 64;
            buf[8..24].copy_from_slice(&src_v6.ip().octets());
            buf[24..40].copy_from_slice(&dst_v6.ip().octets());

            let udp_start = 40;
            buf[udp_start..udp_start + 2].copy_from_slice(&src_v6.port().to_be_bytes());
            buf[udp_start + 2..udp_start + 4].copy_from_slice(&dst_v6.port().to_be_bytes());
            buf[udp_start + 4..udp_start + 6].copy_from_slice(&(udp_len as u16).to_be_bytes());
            buf[udp_start + 6..udp_start + 8].copy_from_slice(&[0, 0]);
            buf[udp_start + 8..total_len].copy_from_slice(payload);
            let udp_csum = udp_checksum_v6(*src_v6.ip(), *dst_v6.ip(), &buf[udp_start..total_len]);
            buf[udp_start + 6..udp_start + 8].copy_from_slice(&udp_csum.to_be_bytes());
            true
        }
        _ => false,
    }
}

pub fn build_tcp_packet(
    src: SocketAddr,
    dst: SocketAddr,
    seq: u32,
    ack: u32,
    flags: u8,
    payload: &[u8],
) -> Option<Vec<u8>> {
    let has_syn = (flags & 0x02) != 0;
    let tcp_header_len = if has_syn { 24 } else { 20 };
    let ip_header_len = if src.is_ipv6() { 40 } else { 20 };
    let total_len = ip_header_len + tcp_header_len + payload.len();
    let mut buf = vec![0u8; total_len];
    if craft_tcp_packet_into(src, dst, seq, ack, flags, payload, &mut buf) {
        Some(buf)
    } else {
        None
    }
}

pub fn build_udp_packet(src: SocketAddr, dst: SocketAddr, payload: &[u8]) -> Option<Vec<u8>> {
    let udp_len = 8 + payload.len();
    let ip_header_len = if src.is_ipv6() { 40 } else { 20 };
    let total_len = ip_header_len + udp_len;
    let mut buf = vec![0u8; total_len];
    if craft_udp_packet_into(src, dst, payload, &mut buf) {
        Some(buf)
    } else {
        None
    }
}

pub fn ip_checksum(header: &[u8]) -> u16 {
    let mut sum = 0u32;
    for chunk in header.chunks_exact(2) {
        sum += u16::from_be_bytes([chunk[0], chunk[1]]) as u32;
    }
    while (sum >> 16) != 0 {
        sum = (sum & 0xffff) + (sum >> 16);
    }
    !(sum as u16)
}

pub fn tcp_checksum_v4(src_ip: Ipv4Addr, dst_ip: Ipv4Addr, tcp_segment: &[u8]) -> u16 {
    let mut sum = 0u32;
    let src_oct = src_ip.octets();
    sum += u16::from_be_bytes([src_oct[0], src_oct[1]]) as u32;
    sum += u16::from_be_bytes([src_oct[2], src_oct[3]]) as u32;
    let dst_oct = dst_ip.octets();
    sum += u16::from_be_bytes([dst_oct[0], dst_oct[1]]) as u32;
    sum += u16::from_be_bytes([dst_oct[2], dst_oct[3]]) as u32;
    sum += 6u32;
    sum += tcp_segment.len() as u32;

    let mut chunks = tcp_segment.chunks_exact(2);
    for chunk in &mut chunks {
        sum += u16::from_be_bytes([chunk[0], chunk[1]]) as u32;
    }
    if let Some(&rem) = chunks.remainder().first() {
        sum += (rem as u32) << 8;
    }
    while (sum >> 16) != 0 {
        sum = (sum & 0xffff) + (sum >> 16);
    }
    !(sum as u16)
}

pub fn tcp_checksum_v6(src_ip: Ipv6Addr, dst_ip: Ipv6Addr, tcp_segment: &[u8]) -> u16 {
    let mut sum = 0u32;
    let src_oct = src_ip.octets();
    for chunk in src_oct.chunks_exact(2) {
        sum += u16::from_be_bytes([chunk[0], chunk[1]]) as u32;
    }
    let dst_oct = dst_ip.octets();
    for chunk in dst_oct.chunks_exact(2) {
        sum += u16::from_be_bytes([chunk[0], chunk[1]]) as u32;
    }
    sum += (tcp_segment.len() as u32) >> 16;
    sum += (tcp_segment.len() as u32) & 0xffff;
    sum += 6u32;

    let mut chunks = tcp_segment.chunks_exact(2);
    for chunk in &mut chunks {
        sum += u16::from_be_bytes([chunk[0], chunk[1]]) as u32;
    }
    if let Some(&rem) = chunks.remainder().first() {
        sum += (rem as u32) << 8;
    }
    while (sum >> 16) != 0 {
        sum = (sum & 0xffff) + (sum >> 16);
    }
    !(sum as u16)
}

pub fn udp_checksum_v4(src_ip: Ipv4Addr, dst_ip: Ipv4Addr, udp_segment: &[u8]) -> u16 {
    let mut sum = 0u32;
    let src_oct = src_ip.octets();
    sum += u16::from_be_bytes([src_oct[0], src_oct[1]]) as u32;
    sum += u16::from_be_bytes([src_oct[2], src_oct[3]]) as u32;
    let dst_oct = dst_ip.octets();
    sum += u16::from_be_bytes([dst_oct[0], dst_oct[1]]) as u32;
    sum += u16::from_be_bytes([dst_oct[2], dst_oct[3]]) as u32;
    sum += 17u32;
    sum += udp_segment.len() as u32;

    let mut chunks = udp_segment.chunks_exact(2);
    for chunk in &mut chunks {
        sum += u16::from_be_bytes([chunk[0], chunk[1]]) as u32;
    }
    if let Some(&rem) = chunks.remainder().first() {
        sum += (rem as u32) << 8;
    }
    while (sum >> 16) != 0 {
        sum = (sum & 0xffff) + (sum >> 16);
    }
    let res = !(sum as u16);
    if res == 0 { 0xffff } else { res }
}

pub fn udp_checksum_v6(src_ip: Ipv6Addr, dst_ip: Ipv6Addr, udp_segment: &[u8]) -> u16 {
    let mut sum = 0u32;
    let src_oct = src_ip.octets();
    for chunk in src_oct.chunks_exact(2) {
        sum += u16::from_be_bytes([chunk[0], chunk[1]]) as u32;
    }
    let dst_oct = dst_ip.octets();
    for chunk in dst_oct.chunks_exact(2) {
        sum += u16::from_be_bytes([chunk[0], chunk[1]]) as u32;
    }
    sum += (udp_segment.len() as u32) >> 16;
    sum += (udp_segment.len() as u32) & 0xffff;
    sum += 17u32;

    let mut chunks = udp_segment.chunks_exact(2);
    for chunk in &mut chunks {
        sum += u16::from_be_bytes([chunk[0], chunk[1]]) as u32;
    }
    if let Some(&rem) = chunks.remainder().first() {
        sum += (rem as u32) << 8;
    }
    while (sum >> 16) != 0 {
        sum = (sum & 0xffff) + (sum >> 16);
    }
    let res = !(sum as u16);
    if res == 0 { 0xffff } else { res }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_ip_checksum_computation() {
        let mut hdr = [
            0x45, 0x00, 0x00, 0x3c, 0x1c, 0x46, 0x40, 0x00, 0x40, 0x06, 0x00, 0x00, 0xac, 0x10,
            0x0a, 0x63, 0xac, 0x10, 0x0a, 0x0c,
        ];
        let csum = ip_checksum(&hdr);
        assert_eq!(csum, 0xb1e6);
        hdr[10..12].copy_from_slice(&csum.to_be_bytes());
        let verified = ip_checksum(&hdr);
        assert_eq!(verified, 0);
    }

    #[test]
    fn test_tcp_packet_construction() {
        let src: SocketAddr = "10.0.0.2:54321".parse().unwrap();
        let dst: SocketAddr = "77.88.55.60:443".parse().unwrap();
        let pkt = build_tcp_packet(src, dst, 1000, 2000, 0x12, b"test").unwrap();
        assert_eq!(pkt[0], 0x45);
        assert_eq!(pkt[9], 6);
        let dst_extracted = crate::sni::extract_dst_addr(&pkt).unwrap();
        assert_eq!(dst_extracted, dst);
        let src_extracted = crate::sni::extract_src_addr(&pkt).unwrap();
        assert_eq!(src_extracted, src);
    }

    #[test]
    fn test_udp_packet_construction() {
        let src: SocketAddr = "77.88.8.8:53".parse().unwrap();
        let dst: SocketAddr = "10.0.0.2:12345".parse().unwrap();
        let pkt = build_udp_packet(src, dst, b"dns_data").unwrap();
        assert_eq!(pkt[0], 0x45);
        assert_eq!(pkt[9], 17);
        let dst_extracted = crate::sni::extract_dst_addr(&pkt).unwrap();
        assert_eq!(dst_extracted, dst);
        let src_extracted = crate::sni::extract_src_addr(&pkt).unwrap();
        assert_eq!(src_extracted, src);
    }

    #[test]
    fn test_preresolve_domains_contains_critical() {
        assert!(PRERESOLVE_DOMAINS.contains(&"yandex.ru"));
        assert!(PRERESOLVE_DOMAINS.contains(&"ya.ru"));
        assert!(PRERESOLVE_DOMAINS.contains(&"speedtest.yandex.ru"));
        assert!(PRERESOLVE_DOMAINS.contains(&"vk.com"));
        assert!(PRERESOLVE_DOMAINS.contains(&"avito.ru"));
        assert!(PRERESOLVE_DOMAINS.contains(&"2gis.ru"));
        assert_eq!(PRERESOLVE_DOMAINS.len(), 68);
    }

    #[tokio::test]
    async fn test_smoltcp_direct_tcp_syn() {
        smoltcp_syn_gets_syn_ack(Duration::ZERO).await;
    }

    // An idle stack with no socket waits only on its notify (no 5 ms re-poll): the first SYN after a quiet spell must
    // still wake it.
    #[tokio::test]
    async fn test_smoltcp_direct_tcp_syn_after_idle() {
        smoltcp_syn_gets_syn_ack(Duration::from_millis(300)).await;
    }

    async fn smoltcp_syn_gets_syn_ack(idle: Duration) {
        let domain_routing = Arc::new(ArcSwap::from_pointee(
            crate::dispatcher::DomainRoutingConfig {
                enabled: true,
                is_whitelist: false,
                template_domains: false,
                direct_domains: vec!["example.com".to_string()].into(),
                forced_domains: vec![].into(),
                ip_routing_enabled: false,
                ip_is_whitelist: false,
                ip_rules: vec![].into(),
            },
        ));
        let direct_ips = Arc::new(ArcSwap::from_pointee(std::collections::HashSet::new()));
        let dns_domain_map = Arc::new(crate::sni::DnsDomainMap::default());
        let pool = PacketPool::new(64);
        let (inbound_tx, mut inbound_rx) = mpsc::channel(64);

        let relay = DirectRelay::new(
            domain_routing,
            direct_ips,
            dns_domain_map,
            pool.clone(),
            inbound_tx,
        )
        .expect("smoltcp test stack must initialize");

        let src: SocketAddr = "10.66.67.2:54321".parse().unwrap();
        let dst: SocketAddr = "93.184.216.34:80".parse().unwrap();
        relay
            .direct_ips
            .store(Arc::new(std::iter::once(dst.ip()).collect()));

        tokio::time::sleep(idle).await;
        let syn_raw = build_tcp_packet(src, dst, 1000, 0, 0x02, &[]).unwrap();
        let mut pkt = pool.try_acquire().unwrap();
        pkt.extend_tail(syn_raw.len())
            .unwrap()
            .copy_from_slice(&syn_raw);

        let handled = relay.try_handle(&pkt).await;
        assert!(handled);

        let resp = tokio::time::timeout(Duration::from_millis(1000), inbound_rx.recv()).await;
        assert!(resp.is_ok(), "Expected SYN-ACK response from smoltcp stack");
        let resp_pkt = resp.unwrap().unwrap();
        let resp_slice = resp_pkt.as_slice();
        assert_eq!(resp_slice[9], 6);
        let flags = resp_slice[33];
        assert_eq!(flags & 0x12, 0x12, "Expected SYN-ACK flags (0x12)");
    }

    #[tokio::test]
    async fn test_direct_relay_active_tcp_cleanup_purge() {
        let domain_routing = Arc::new(ArcSwap::from_pointee(
            crate::dispatcher::DomainRoutingConfig::default(),
        ));
        let direct_ips = Arc::new(ArcSwap::from_pointee(std::collections::HashSet::new()));
        let dns_domain_map = Arc::new(crate::sni::DnsDomainMap::default());
        let pool = PacketPool::new(16);
        let (inbound_tx, _inbound_rx) = mpsc::channel(64);
        let relay = DirectRelay::new(domain_routing, direct_ips, dns_domain_map, pool, inbound_tx)
            .expect("smoltcp test stack must initialize");
        let k1: (SocketAddr, SocketAddr) = (
            "10.0.0.1:1000".parse().unwrap(),
            "1.1.1.1:80".parse().unwrap(),
        );
        let k2: (SocketAddr, SocketAddr) = (
            "10.0.0.2:2000".parse().unwrap(),
            "2.2.2.2:80".parse().unwrap(),
        );
        let now = std::time::Instant::now();
        {
            let mut guard = relay.active_tcp.write().unwrap();
            guard.insert(k1, now - Duration::from_secs(130));
            guard.insert(k2, now - Duration::from_secs(10));
        }
        {
            let mut guard = relay.active_tcp.write().unwrap();
            guard.retain(|_, last_seen| now.duration_since(*last_seen) < Duration::from_secs(120));
        }
        let guard = relay.active_tcp.read().unwrap();
        assert!(!guard.contains_key(&k1));
        assert!(guard.contains_key(&k2));
    }

    #[tokio::test]
    async fn test_direct_relay_malformed_packets_rejected_safely() {
        let domain_routing = Arc::new(ArcSwap::from_pointee(
            crate::dispatcher::DomainRoutingConfig {
                enabled: true,
                is_whitelist: false,
                template_domains: false,
                direct_domains: vec!["example.com".to_string()].into(),
                forced_domains: vec![].into(),
                ip_routing_enabled: false,
                ip_is_whitelist: false,
                ip_rules: vec![].into(),
            },
        ));
        let direct_ips = Arc::new(ArcSwap::from_pointee(std::collections::HashSet::new()));
        let dns_domain_map = Arc::new(crate::sni::DnsDomainMap::default());
        let pool = PacketPool::new(16);
        let (inbound_tx, _inbound_rx) = mpsc::channel(64);
        let relay = DirectRelay::new(
            domain_routing,
            direct_ips,
            dns_domain_map,
            pool.clone(),
            inbound_tx,
        )
        .expect("smoltcp test stack must initialize");

        let empty_pkt = pool.try_acquire().unwrap();
        assert!(!relay.try_handle(&empty_pkt).await);

        for len in 1..20 {
            let mut short_pkt = pool.try_acquire().unwrap();
            let mut buf = vec![0u8; len];
            buf[0] = 0x45;
            short_pkt.extend_tail(len).unwrap().copy_from_slice(&buf);
            assert!(!relay.try_handle(&short_pkt).await);
        }

        let mut bad_ver = pool.try_acquire().unwrap();
        let mut buf = vec![0u8; 40];
        buf[0] = 0x25;
        bad_ver.extend_tail(40).unwrap().copy_from_slice(&buf);
        assert!(!relay.try_handle(&bad_ver).await);
    }

    #[tokio::test]
    async fn vpn_exception_overrides_cached_direct_ip() {
        // The domain resolved direct once (its IP is cached), then the user `!`-listed it: its
        // packets now go to the tunnel (M-31, as csqtt-win).
        let domain_routing = Arc::new(ArcSwap::from_pointee(
            crate::dispatcher::DomainRoutingConfig {
                enabled: true,
                is_whitelist: false,
                template_domains: false,
                direct_domains: vec![].into(),
                forced_domains: vec!["panel.example.com".to_string()].into(),
                ip_routing_enabled: false,
                ip_is_whitelist: false,
                ip_rules: vec![].into(),
            },
        ));
        let target_ip: IpAddr = "192.0.2.10".parse().unwrap();
        let direct_ips = Arc::new(ArcSwap::from_pointee(
            std::iter::once(target_ip).collect::<std::collections::HashSet<IpAddr>>(),
        ));
        let dns_domain_map = Arc::new(crate::sni::DnsDomainMap::default());
        dns_domain_map.insert(target_ip, "www.panel.example.com".to_string());
        let pool = PacketPool::new(16);
        let (inbound_tx, _inbound_rx) = mpsc::channel(64);
        let relay = DirectRelay::new(
            domain_routing,
            direct_ips,
            dns_domain_map,
            pool.clone(),
            inbound_tx,
        )
        .expect("smoltcp test stack must initialize");

        let syn = build_tcp_packet(
            "10.66.67.2:40000".parse().unwrap(),
            SocketAddr::new(target_ip, 443),
            1,
            0,
            0x02,
            b"",
        )
        .unwrap();
        let mut packet = pool.try_acquire().unwrap();
        packet.extend_tail(syn.len()).unwrap().copy_from_slice(&syn);
        assert!(!relay.try_handle(&packet).await);
        assert!(relay.is_direct_ip(&target_ip));
    }

    #[tokio::test]
    async fn forced_ip_holds_when_a_direct_name_shares_it() {
        // `!lk.example.ru` and example.ru (an RU zone, so direct) on one IP: once lk was seen, the
        // IP stays tunnelled even after example.ru became the last name seen for it (review F1).
        let domain_routing = Arc::new(ArcSwap::from_pointee(
            crate::dispatcher::DomainRoutingConfig {
                enabled: true,
                is_whitelist: false,
                template_domains: false,
                direct_domains: vec![].into(),
                forced_domains: vec!["lk.example.ru".to_string()].into(),
                ip_routing_enabled: false,
                ip_is_whitelist: false,
                ip_rules: vec![].into(),
            },
        ));
        let shared_ip: IpAddr = "192.0.2.11".parse().unwrap();
        let direct_ips = Arc::new(ArcSwap::from_pointee(
            std::iter::once(shared_ip).collect::<std::collections::HashSet<IpAddr>>(),
        ));
        let dns_domain_map = Arc::new(crate::sni::DnsDomainMap::default());
        dns_domain_map.learn_forced("lk.example.ru", &[shared_ip], &vec!["lk.example.ru".to_string()].into());
        dns_domain_map.insert(shared_ip, "example.ru".to_string());
        let pool = PacketPool::new(16);
        let (inbound_tx, _inbound_rx) = mpsc::channel(64);
        let relay = DirectRelay::new(
            domain_routing,
            direct_ips,
            dns_domain_map,
            pool.clone(),
            inbound_tx,
        )
        .expect("smoltcp test stack must initialize");
        let syn = build_tcp_packet(
            "10.66.67.2:40001".parse().unwrap(),
            SocketAddr::new(shared_ip, 443),
            1,
            0,
            0x02,
            b"",
        )
        .unwrap();
        let mut packet = pool.try_acquire().unwrap();
        packet.extend_tail(syn.len()).unwrap().copy_from_slice(&syn);
        assert!(!relay.try_handle(&packet).await);
    }

    #[tokio::test]
    async fn test_direct_relay_bypasses_icmp_cleanly() {
        let domain_routing = Arc::new(ArcSwap::from_pointee(
            crate::dispatcher::DomainRoutingConfig {
                enabled: true,
                is_whitelist: false,
                template_domains: false,
                direct_domains: vec!["example.com".to_string()].into(),
                forced_domains: vec![].into(),
                ip_routing_enabled: false,
                ip_is_whitelist: false,
                ip_rules: vec![].into(),
            },
        ));
        let direct_ips = Arc::new(ArcSwap::from_pointee(std::collections::HashSet::new()));
        let dns_domain_map = Arc::new(crate::sni::DnsDomainMap::default());
        let pool = PacketPool::new(16);
        let (inbound_tx, _inbound_rx) = mpsc::channel(64);
        let relay = DirectRelay::new(
            domain_routing,
            direct_ips,
            dns_domain_map,
            pool.clone(),
            inbound_tx,
        )
        .expect("smoltcp test stack must initialize");

        let target_ip: IpAddr = "93.184.216.34".parse().unwrap();
        relay
            .direct_ips
            .store(Arc::new(std::iter::once(target_ip).collect()));

        let mut icmp_pkt = pool.try_acquire().unwrap();
        let mut buf = vec![0u8; 64];
        buf[0] = 0x45;
        buf[2..4].copy_from_slice(&64u16.to_be_bytes());
        buf[8] = 64;
        buf[9] = 1;
        buf[12..16].copy_from_slice(&[10, 66, 67, 2]);
        buf[16..20].copy_from_slice(&[93, 184, 216, 34]);
        buf[20] = 8;
        buf[21] = 0;
        icmp_pkt.extend_tail(64).unwrap().copy_from_slice(&buf);

        let handled = relay.try_handle(&icmp_pkt).await;
        assert!(!handled);
    }

    #[tokio::test]
    async fn test_run_full_preresolve_task_preserves_dynamic_ips() {
        let domain_routing = Arc::new(ArcSwap::from_pointee(
            crate::dispatcher::DomainRoutingConfig {
                enabled: true,
                is_whitelist: false,
                template_domains: false,
                direct_domains: vec![].into(),
                forced_domains: vec![].into(),
                ip_routing_enabled: false,
                ip_is_whitelist: false,
                ip_rules: vec![].into(),
            },
        ));
        let dynamic_ip: IpAddr = "123.45.67.89".parse().unwrap();
        let direct_ips = Arc::new(ArcSwap::from_pointee(
            std::iter::once(dynamic_ip).collect::<std::collections::HashSet<IpAddr>>(),
        ));
        let dns_domain_map = Arc::new(crate::sni::DnsDomainMap::default());
        let current_gen = Arc::new(std::sync::atomic::AtomicU64::new(1));

        run_full_preresolve_task(
            direct_ips.clone(),
            dns_domain_map,
            domain_routing,
            1,
            current_gen,
            false,
            vec![],
        )
        .await;

        let loaded = direct_ips.load();
        assert!(loaded.contains(&dynamic_ip));
    }

    /// The relay with no rule on, its packets to the phone, and a SYN from the phone's `port` to `target`.
    struct Phone {
        relay: DirectRelay,
        pool: Arc<PacketPool>,
        inbound: mpsc::Receiver<PacketBuf>,
    }

    impl Phone {
        fn new(rules: crate::dispatcher::DomainRoutingConfig) -> Self {
            let pool = PacketPool::new(2048);
            let (inbound_tx, inbound) = mpsc::channel(2048);
            let relay = DirectRelay::new(
                Arc::new(ArcSwap::from_pointee(rules)),
                Arc::new(ArcSwap::from_pointee(std::collections::HashSet::new())),
                Arc::new(crate::sni::DnsDomainMap::default()),
                pool.clone(),
                inbound_tx,
            )
            .expect("smoltcp test stack must initialize");
            Self { relay, pool, inbound }
        }

        #[cfg(feature = "ios")]
        async fn syn(&self, port: u16, target: SocketAddr) -> bool {
            let syn = build_tcp_packet(SocketAddr::from(([10, 66, 67, 2], port)), target, 1000, 0, 0x02, &[]).unwrap();
            let mut packet = self.pool.try_acquire().unwrap();
            packet.extend_tail(syn.len()).unwrap().copy_from_slice(&syn);
            self.relay.try_handle(&packet).await
        }

        /// A SYN of a connection the rules sent here already, so `target` may be this machine.
        fn direct_syn(&self, port: u16, target: SocketAddr) {
            let syn = build_tcp_packet(SocketAddr::from(([10, 66, 67, 2], port)), target, 1000, 0, 0x02, &[]).unwrap();
            self.relay.forward_direct_packet(&syn);
        }

        /// The flags of what came for each of the phone's ports, until nothing comes for `quiet`.
        async fn answers(&mut self, quiet: Duration) -> HashMap<u16, Vec<u8>> {
            let mut answers: HashMap<u16, Vec<u8>> = HashMap::new();
            while let Ok(Some(packet)) = tokio::time::timeout(quiet, self.inbound.recv()).await {
                let bytes = packet.as_slice();
                answers.entry(u16::from_be_bytes([bytes[22], bytes[23]])).or_default().push(bytes[33]);
            }
            answers
        }
    }

    #[cfg(feature = "ios")]
    #[tokio::test]
    async fn the_call_services_go_direct_whatever_the_rules_say() {
        use crate::dispatcher::DomainRoutingConfig;
        let service: SocketAddr = "192.0.2.20:443".parse().unwrap();
        let other: SocketAddr = "192.0.2.21:443".parse().unwrap();
        let forced = DomainRoutingConfig {
            enabled: true,
            forced_domains: vec!["vk.com".to_owned(), "site.example".to_owned()].into(),
            ..DomainRoutingConfig::default()
        };
        let only_these = DomainRoutingConfig {
            enabled: true,
            is_whitelist: true,
            direct_domains: vec!["vk.com".to_owned(), "site.example".to_owned()].into(),
            ip_routing_enabled: true,
            ip_is_whitelist: true,
            ip_rules: vec![crate::sni::IpRule::Cidr("192.0.2.0".parse().unwrap(), 24)].into(),
            ..DomainRoutingConfig::default()
        };
        for (name, rules) in [("none", DomainRoutingConfig::default()), ("forced", forced), ("only these", only_these)] {
            let phone = Phone::new(rules);
            phone.relay.dns_domain_map.insert(service.ip(), "Sun9-1.VK.com".to_owned());
            phone.relay.dns_domain_map.insert(other.ip(), "site.example".to_owned());
            assert!(phone.syn(40000, service).await, "{name}");
            assert!(!phone.syn(40001, other).await, "{name}");
            // another name on the same address does not take it
            phone.relay.dns_domain_map.insert(service.ip(), "site.example".to_owned());
            phone.relay.dns_domain_map.insert_multiple(&[service.ip()], "site.example");
            assert!(phone.syn(40003, service).await, "{name}, shared address");
            if name == "forced" {
                // but a site the user keeps in the tunnel does; `!vk.com` does not
                let ip = [service.ip()];
                let rules = ["vk.com".to_owned(), "site.example".to_owned()].to_vec().into();
                phone.relay.dns_domain_map.learn_forced("vk.com", &ip, &rules);
                assert!(phone.syn(40004, service).await);
                phone.relay.dns_domain_map.learn_forced("site.example", &ip, &rules);
                assert!(!phone.syn(40005, service).await);
            }
            // the rules turned off forget the other names, never these, and leave open connections alone
            phone.relay.sync_domain_routing(&DomainRoutingConfig::default());
            assert!(phone.syn(40002, service).await, "{name}, off");
            assert!(phone.relay.dns_domain_map.get(&other.ip()).is_none());
            assert!(phone.relay.active_tcp.read().unwrap().contains_key(&(SocketAddr::from(([10, 66, 67, 2], 40000)), service)), "{name}");
        }
    }

    #[cfg(feature = "ios")]
    #[tokio::test]
    async fn the_phones_question_for_a_call_service_stays_out_of_the_tunnel() {
        let phone = Phone::new(Default::default());
        let ask = async |name: &str| {
            let mut query = vec![0, 7, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0];
            for label in name.split('.') {
                query.push(label.len() as u8);
                query.extend_from_slice(label.as_bytes());
            }
            query.extend_from_slice(&[0, 0, 1, 0, 1]);
            let bytes = build_udp_packet("10.66.67.2:5353".parse().unwrap(), "10.66.67.1:53".parse().unwrap(), &query).unwrap();
            let mut packet = phone.pool.try_acquire().unwrap();
            packet.extend_tail(bytes.len()).unwrap().copy_from_slice(&bytes);
            phone.relay.try_handle(&packet).await
        };
        assert!(ask("login.vk.com").await);
        assert!(!ask("site.example").await);
        // nobody answers there: through the tunnel
        *phone.relay.dns_silent.lock().unwrap() = Some(std::time::Instant::now());
        assert!(!ask("login.vk.com").await);
        phone.relay.ask_past_the_tunnel();
        assert!(ask("login.vk.com").await);
    }

    #[cfg(feature = "ios")]
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_syn_sent_again_makes_no_second_connection() {
        let target: SocketAddr = "192.0.2.25:443".parse().unwrap();
        let mut phone = Phone::new(Default::default());
        phone.relay.dns_domain_map.insert(target.ip(), "vk.com".to_owned());
        assert!(phone.syn(44000, target).await && phone.syn(44000, target).await);
        assert_eq!(phone.answers(Duration::from_millis(200)).await, HashMap::from([(44000, vec![0x12])]));
    }

    #[tokio::test]
    async fn a_site_that_refuses_resets_the_app() {
        let target = std::net::TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap();
        let mut phone = Phone::new(Default::default());
        phone.direct_syn(45000, target);
        let answers = phone.answers(Duration::from_millis(200)).await;
        assert!(answers[&45000].iter().any(|flags| flags & 0x04 != 0), "{answers:?}");
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn no_connection_is_reset_because_its_socket_came_later() {
        let site = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let target = site.local_addr().unwrap();
        // every round's connections keep their files till the test ends
        crate::proxy::more_files();
        for round in 0..15 {
            let mut phone = Phone::new(Default::default());
            for port in 0..100 {
                phone.direct_syn(41000 + port, target);
            }
            let answers = phone.answers(Duration::from_millis(100)).await;
            let reset = answers.values().filter(|flags| flags.iter().any(|flags| flags & 0x04 != 0)).count();
            assert_eq!((answers.len(), reset), (100, 0), "round {round}");
        }
    }

    #[cfg(feature = "ios")]
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn one_connection_too_many_resets_the_one_silent_for_longest() {
        let most = LIMITS.tcp_connections.unwrap() as u16;
        let site = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let target = site.local_addr().unwrap();
        let mut phone = Phone::new(Default::default());
        phone.direct_syn(42000, target);
        tokio::time::sleep(Duration::from_millis(50)).await;
        for port in 1..most {
            phone.direct_syn(42000 + port, target);
        }
        let reset = |answers: HashMap<u16, Vec<u8>>| -> Vec<u16> {
            answers.into_iter().filter(|(_, flags)| flags.iter().any(|flags| flags & 0x04 != 0)).map(|(port, _)| port).collect()
        };
        assert_eq!(reset(phone.answers(Duration::from_millis(200)).await), Vec::<u16>::new());
        phone.direct_syn(42000 + most, target);
        assert_eq!(reset(phone.answers(Duration::from_millis(300)).await), [42000]);
    }

    #[cfg(feature = "ios")]
    #[tokio::test]
    async fn one_exchange_too_many_closes_the_one_silent_for_longest() {
        let phone = Phone::new(Default::default());
        // nobody listens there: the answers do not matter, the sessions do
        let target: SocketAddr = "192.0.2.24:9".parse().unwrap();
        let from = |port: u16| SocketAddr::from(([10, 66, 67, 2], port));
        let send = async |port: u16| {
            let packet = build_udp_packet(from(port), target, b"x").unwrap();
            phone.relay.handle_direct_udp_packet(&packet, from(port), target).await;
        };
        send(43000).await;
        send(43001).await;
        tokio::time::sleep(Duration::from_millis(5)).await;
        send(43000).await;
        for port in 2..=LIMITS.udp_sessions as u16 {
            send(43000 + port).await;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
        let sessions = phone.relay.udp_sessions.read().unwrap();
        assert_eq!(sessions.len(), LIMITS.udp_sessions);
        assert!(sessions.contains_key(&from(43000)) && !sessions.contains_key(&from(43001)));
    }
}
