use crate::{
    App,
    dataplane::{self, DataplaneConfig, DataplaneLogic},
    lock_unpoison, log_event,
    model::{
        Database, TrafficCounters, TrafficSnapshot, cached_now, derive_wrap_key, get_next_ip,
        is_expired, is_overdue, now, resolve_session_ip, secret_eq, secret_tag,
    },
    packet::{PACKET_CAPACITY, PacketBuf, PacketBuffer},
    tokio_io::{IoCounters, PacketOutput},
    tun_device::RouteTable,
};
use anyhow::{Context, Result, anyhow, bail};
use ctr::cipher::{InnerIvInit, KeyInit, StreamCipher};
use hmac::{Hmac, Mac};
use rand::{Rng, RngCore, SeedableRng, rngs::SmallRng};
use sha1::Sha1;
use std::{
    collections::{HashMap, HashSet, VecDeque},
    net::{IpAddr, Ipv4Addr, SocketAddr},
    sync::{
        Arc, RwLock,
        atomic::{AtomicBool, AtomicU64, Ordering},
    },
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};
use tokio::sync::{
    Mutex, OwnedMutexGuard, RwLockReadGuard, RwLockWriteGuard, Semaphore, mpsc, oneshot,
};
use tokio_util::sync::CancellationToken;

type Aes128Ctr128BE = ctr::Ctr128BE<aes::Aes128>;
type Aes128CtrCore = ctr::CtrCore<aes::Aes128, ctr::flavors::Ctr128BE>;

pub(crate) const MAX_ACTIVE_SESSIONS: usize = 3072;
const CONTROL_EVENT_CAPACITY: usize = 1024;
const CONTROL_TASK_CAPACITY: usize = 128;
/// [`send_chunked`]'s pace: the client's queue of a stream takes 16 packets (rust-client turn.rs) and VK's relay about 2 Mbit/s
/// a stream; a GETCONF goes out twice, so two copies of a set come at once: 8 pieces each 30 ms, 1.6 Mbit/s. The messages go
/// beside a long rule for a moment; what is lost then, the client asks for again.
const CHUNKS_AT_ONCE: usize = 4;
const CHUNKS_PAUSE: Duration = Duration::from_millis(30);
const DB_LOCK_TIMEOUT: Duration = Duration::from_secs(5);
const TRAFFIC_FLUSH_INTERVAL: Duration = Duration::from_secs(30);
const SESSION_SETUP_IDLE_MS: u64 = 15_000;
const SESSION_AUTH_IDLE_MS: u64 = 10 * 60 * 60 * 1_000;
const PUBLIC_SETUP_GHOST_IDLE_SECS: u64 = 30;
const PUBLIC_AUTH_GHOST_IDLE_SECS: u64 = 2 * 60;
const PUBLIC_SESSION_LIMIT: usize = MAX_ACTIVE_SESSIONS + 256;
const DIAGNOSTIC_CLIENT_LIMIT: usize = 8;
const DIAGNOSTIC_REQUEST_MAX_BYTES: usize = 128;
const DIAGNOSTIC_HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(3);
const DIAGNOSTIC_WRITE_TIMEOUT: Duration = Duration::from_secs(5);
const DIAGNOSTIC_LEASE: Duration = Duration::from_secs(5 * 60);
const SESSION_LEASE: &[u8] = b"\xffCSQTT_LEASE";
/// The client's 10-s lease (its writer loop), and the one RTP no call packet answers.
const CLIENT_LEASE: &[u8] = &[0xff; 4];
pub const PANEL_RESTART_NOTICE: &[u8] = b"\xffCSQTT_PANEL_RESTART_V1\x00\x91\x7d\x03\xa8";
const STREAM_REPAIR_PREFIX: &[u8] = b"\xffCSQTT_STREAM_REPAIR_V1";
const STREAM_ALIVE_PREFIX: &[u8] = b"\xffCSQTT_STREAM_ALIVE_V1";
pub(crate) const MAX_STREAM_WORKERS: usize = 100;
const MAX_STREAM_WORKERS_U16: u16 = MAX_STREAM_WORKERS as u16;
const STREAM_RECONCILE_INTERVAL_MS: u64 = 3_000;
const STREAM_REPAIR_GRACE_MS: u64 = 30_000;
const STREAM_REPAIR_ESCALATE_MS: u64 = 60_000;
const STREAM_ALIVE_INTERVAL_MS: u64 = 10_000;
const STREAM_ALIVE_REPEAT: u8 = 2;
const STREAM_CONTROL_CARRIERS: usize = 3;
const STREAM_ROUND_ORPHAN_TTL_MS: u64 = 60_000;
const STREAM_INVENTORY_RESYNC_MS: u64 = 60_000;
const EPOCH_SWEEP_INTERVAL_MS: u64 = 5 * 60_000;
const EPOCH_IDLE_TTL_MS: u64 = 60 * 60_000;
const HOT_TABLE_RESERVE: usize = 128;
const MEMORY_COMPACT_INTERVAL_MS: u64 = 5_000;
const SESSION_MAINTENANCE_INTERVAL_MS: u64 = 1_000;
const SETUP_BUDGET_PER_TICK: usize = 1024;
/// «С сервера»: the first-logins requests a tick hands to the control loop at most — a flood of request-shaped datagrams
/// never fills the channel the sessions' own events go through (the analysis round of card p3-vk-server-calls) — and one
/// address at most one of them a tick, so one flooding address never takes the others' share (the review's F21)
const TURN_REQUESTS_PER_TICK: usize = 8;
const DTLS_TABLE_LIMIT: usize = 1024;
/// Card p3-ice-in-channel (plan §3b.2): how long an address a check opened may start a handshake, and how long an
/// unknown address is remembered so it counts once
const ICE_OPENED_MS: u64 = 30_000;
/// The most addresses either map keeps: past it a new opening is not kept (its hello waits for a later check) and a new
/// unknown address is not counted — the count is a floor under a flood
const ICE_ADDRESS_LIMIT: usize = 65_536;
/// How long an opening check's id is kept (twice the 10-minute freshness window), and the most kept: a server opening more
/// than ~110 streams a second for 20 minutes shortens its own replay guard
const ICE_ID_SECS: u64 = 1_200;
const ICE_ID_LIMIT: usize = 1 << 17;
/// How often the unknown count goes to the store while it moves
const ICE_UNKNOWN_PUBLISH_MS: u64 = 60_000;
/// The most «clock off» and WRAP keys a tick sends the control thread (card 6 review's F3; card p3-server-panel-fixes): a
/// flood of stale checks or of refused WRAP starts must not crowd the channel the sessions' events share; the control
/// thread writes a key once an hour anyway (F22's 8 a tick)
const ICE_KEY_EVENTS_PER_TICK: usize = 8;
const UNAUTHENTICATED_SETUP_LOG_INTERVAL_MS: u64 = 10_000;
pub(crate) static SESSION_ID_COUNTER: AtomicU64 = AtomicU64::new(1);
static ROUTE_REGISTRATION_COUNTER: AtomicU64 = AtomicU64::new(1);
static CACHED_MONOTONIC_MS: AtomicU64 = AtomicU64::new(0);

#[derive(Clone, Debug, serde::Serialize, serde::Deserialize)]
pub struct DpiFrame {
    pub timestamp_ms: u64,
    pub direction: String,
    pub src: String,
    pub dst: String,
    pub proto: String,
    pub pt: u8,
    pub seq: u64,
    pub len: usize,
    pub wire_len: usize,
    pub password: String,
    pub gen_id: u64,
    pub salt: String,
    pub detail: String,
    pub hex_preview: String,
}

pub static DPI_RING: std::sync::LazyLock<RwLock<VecDeque<DpiFrame>>> =
    std::sync::LazyLock::new(|| RwLock::new(VecDeque::with_capacity(100)));

pub static DPI_BROADCAST: std::sync::LazyLock<tokio::sync::broadcast::Sender<DpiFrame>> =
    std::sync::LazyLock::new(|| {
        let (tx, _) = tokio::sync::broadcast::channel(64);
        tx
    });

pub fn record_dpi(frame: DpiFrame) {
    if let Ok(mut ring) = DPI_RING.try_write() {
        if ring.len() >= 100 {
            ring.pop_front();
        }
        ring.push_back(frame.clone());
    }
    let _ = DPI_BROADCAST.send(frame);
}

pub fn epoch_snapshot_len() -> usize {
    ENGINE_EPOCHS_GAUGE.load(Ordering::Relaxed) as usize
}

pub fn dpi_ring_len() -> usize {
    DPI_RING.read().map(|ring| ring.len()).unwrap_or(0)
}

pub fn hex_and_ascii_dump(data: &[u8]) -> String {
    let limit = data.len().min(64);
    let mut out = String::with_capacity(limit * 4);
    for chunk in data.get(..limit).unwrap_or_default().chunks(16) {
        for byte in chunk {
            use std::fmt::Write;
            let _ = write!(out, "{byte:02x} ");
        }
        if chunk.len() < 16 {
            for _ in 0..16 - chunk.len() {
                out.push_str("   ");
            }
        }
        out.push_str(" | ");
        for byte in chunk {
            if (32..=126).contains(byte) {
                out.push(*byte as char);
            } else {
                out.push('.');
            }
        }
        out.push('\n');
    }
    if data.len() > limit {
        use std::fmt::Write;
        let _ = writeln!(out, "... (+{} more bytes)", data.len() - limit);
    }
    out
}

#[inline(always)]
fn is_dpi_control(plain: &[u8]) -> bool {
    plain.starts_with(b"GETCONF:")
        || plain.starts_with(b"TUNCONF:")
        || plain.starts_with(b"ROUTING:")
        || plain.starts_with(b"HASHES:")
        || plain.starts_with(b"NOTICE:")
        || plain.starts_with(b"NETWORKS:")
        || plain.starts_with(NOTICE_ACK)
        || plain.starts_with(b"WORKERS:")
        || plain.starts_with(b"GETWORKERS:")
        || plain.starts_with(b"TUNWORKERS:")
        || plain == PANEL_RESTART_NOTICE
        || plain.starts_with(b"DENIED:")
        || plain.starts_with(b"DISCONNECT:")
        || plain.starts_with(STREAM_KEEP)
        || (plain.len() >= 5 && matches!(plain.first(), Some(20..=22)))
}

/// Card p3-dynamic-streams: `KEEP:<gen>:<mask>`, a client's word on one of its live streams of the streams its run keeps
/// («Динамически» after a load, a dead link's streams): bit *i* of the hex u128 is worker id *i*. The server drops every
/// other session of that device's run ([`keep_streams`]) — a stream the run let go of would otherwise get its downstream
/// for hours — and answers `KEPT:<gen>`. A client sends it only to a server whose connect line said `keep-v1`
/// ([`connect_tunconf`]); an older server never gets it.
const STREAM_KEEP: &[u8] = b"KEEP:";
const STREAM_KEPT: &[u8] = b"KEPT:";
const STREAM_KEEP_MAX_LEN: usize = 50;

/// `KEEP:<gen>:<mask>` → (gen, mask); a mask that keeps nothing, or anything malformed, is no KEEP.
fn parse_stream_keep(payload: &[u8]) -> Option<(u32, u128)> {
    if payload.len() > STREAM_KEEP_MAX_LEN {
        return None;
    }
    let text = std::str::from_utf8(payload.strip_prefix(STREAM_KEEP)?).ok()?;
    let (generation, mask) = text.split_once(':')?;
    if mask.is_empty() || mask.len() > 32 || !mask.bytes().all(|byte| byte.is_ascii_hexdigit()) {
        return None;
    }
    let generation = generation.parse::<u32>().ok()?;
    let mask = u128::from_str_radix(mask, 16).ok()?;
    (mask != 0).then_some((generation, mask))
}

fn keeps_worker(mask: u128, worker_id: u64) -> bool {
    worker_id < 128 && mask & (1u128 << worker_id) != 0
}

/// The connect line a GETCONF is answered with. `keep-v1` goes after `workers=`: every app reads the fifth field as a
/// base64 routing rule unless it begins with `pad=` or `workers=` (the app's TunnelManager), so a flag before it would be
/// read as a rule; the hot DNS line, which has no `workers=`, carries no flag. `call-v1` (card p3-rtcp-idle-like-call):
/// this server answers a client that sent `c1` with call packets, so the client may send them. `rtp-v1` (card
/// p3-rtp-header-like-vk): this server keeps a replay window a kind for a client that sent `r1`, so the client may number
/// its voice and video apart. `ice-v1` (card p3-ice-in-channel): this server answers ICE checks and checks a client that
/// checks, so the client waits for its checks' answers and keeps consent going.
/// Each word goes only to a client that says its own in `caps=`: other apps (Rawline) refuse a line with anything after
/// `workers=`, and to a client with no `caps=` the line is 2.5's to the byte. `keep-v1` has no word of its own there and
/// goes with `c1`: `c1` is younger than KEEP, so every client that says it can read `keep-v1` (`h1` is older).
/// To a client that says `o1`, on the stream they go to: `says-set` and `says-rule` ([`says`]).
fn connect_tunconf(ip: &str, dns: &str, port: impl std::fmt::Display, workers: u16, caps: &ClientCaps, says: &str) -> String {
    let mut line = format!("TUNCONF:{ip}:{dns}:{port}:stream-v1:workers={workers}");
    for (said, word) in [(caps.call, ":keep-v1:call-v1"), (caps.rtp, ":rtp-v1"), (caps.ice, ":ice-v1")] {
        if said {
            line.push_str(word);
        }
    }
    line.push_str(says);
    pad_tunconf(&line)
}

/// Card p3-core-words: the connect line comes for sure (the GETCONF is repeated until it does), what is sent after it may be
/// lost whole. So it says that the client settings follow, and whether a rule does: a client that gets none of a rule that
/// was announced asks again, and takes its loss for no «the server has no rule».
fn says(rule: bool) -> &'static str {
    if rule { ":says-set:says-rule" } else { ":says-set" }
}

#[inline(always)]
#[cfg(feature = "diagnostics")]
fn should_record_dpi(
    enabled: bool,
    now_ms: u64,
    payload_counter: &mut u64,
    last_sample_ms: &mut u64,
    plain: &[u8],
) -> bool {
    if !enabled {
        return false;
    }
    if !is_dpi_control(plain) {
        *payload_counter = payload_counter.wrapping_add(1);
        if *payload_counter & 511 != 0 {
            return false;
        }
    }
    if now_ms.saturating_sub(*last_sample_ms) < 200 {
        return false;
    }
    *last_sample_ms = now_ms;
    true
}

#[inline(always)]
#[cfg(not(feature = "diagnostics"))]
fn should_record_dpi(
    enabled: bool,
    now_ms: u64,
    payload_counter: &mut u64,
    last_sample_ms: &mut u64,
    plain: &[u8],
) -> bool {
    let _ = (enabled, now_ms, payload_counter, last_sample_ms, plain);
    false
}

pub fn pad_tunconf(base: &str) -> String {
    base.to_owned()
}

fn display_control_payload(plain: &[u8]) -> String {
    let text = String::from_utf8_lossy(plain);
    let Some(payload) = text.strip_prefix("GETCONF:") else {
        return text.into_owned();
    };
    let parts = payload.split('|').collect::<Vec<_>>();
    if parts.len() < 3 {
        return "GETCONF:[REDACTED]".to_owned();
    }
    let first = parts[0];
    let rest = parts[2..].join("|");
    if rest.is_empty() {
        format!("GETCONF:{first}|[REDACTED]")
    } else {
        format!("GETCONF:{first}|[REDACTED]|{rest}")
    }
}

#[allow(clippy::too_many_arguments)]
pub fn record_packet_dpi(
    direction: &'static str,
    src: &str,
    dst: &str,
    pt: u8,
    seq: u64,
    plain: &[u8],
    wire_len: usize,
    password: &str,
    gen_id: u64,
    salt: &str,
) {
    let control = is_dpi_control(plain);
    let proto = match pt {
        111 => "RTP-OBFS Audio (PT=111)",
        96 => "RTP-OBFS Video (PT=96)",
        _ => "RTP-OBFS (Custom)",
    };
    let detail = if [
        b"GETCONF:".as_slice(),
        b"TUNCONF:".as_slice(),
        b"ROUTING:".as_slice(),
        b"HASHES:".as_slice(),
        b"NOTICE:".as_slice(),
        b"NETWORKS:".as_slice(),
        NOTICE_ACK,
        b"WORKERS:".as_slice(),
        b"GETWORKERS:".as_slice(),
        b"TUNWORKERS:".as_slice(),
        b"DENIED:".as_slice(),
        b"DISCONNECT:".as_slice(),
    ]
    .iter()
    .any(|prefix| plain.starts_with(prefix))
    {
        display_control_payload(plain)
    } else if plain.iter().all(|byte| *byte == 0xff) {
        format!("KeepAlive Ping ({} bytes)", plain.len())
    } else {
        format!("Payload ({} bytes)", plain.len())
    };
    let timestamp_ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64;
    let hex_preview = if control {
        hex_and_ascii_dump(detail.as_bytes())
    } else {
        String::new()
    };
    record_dpi(DpiFrame {
        timestamp_ms,
        direction: direction.to_owned(),
        src: src.to_owned(),
        dst: dst.to_owned(),
        proto: proto.to_owned(),
        pt,
        seq,
        len: plain.len(),
        wire_len,
        password: password.to_owned(),
        gen_id,
        salt: salt.to_owned(),
        detail,
        hex_preview,
    });
}

pub async fn run_dpi_server() -> Result<()> {
    if !cfg!(feature = "diagnostics") {
        return Ok(());
    }
    let listener = tokio::net::TcpListener::bind("127.0.0.1:46003").await?;
    let clients = Arc::new(Semaphore::new(DIAGNOSTIC_CLIENT_LIMIT));
    loop {
        let Ok((socket, _)) = listener.accept().await else {
            continue;
        };
        let Ok(permit) = clients.clone().try_acquire_owned() else {
            continue;
        };
        tokio::spawn(async move {
            let _permit = permit;
            serve_dpi_client(socket).await;
        });
    }
}

async fn serve_dpi_client(socket: tokio::net::TcpStream) {
    let (mut reader, mut writer) = tokio::io::split(socket);
    let request = match tokio::time::timeout(
        DIAGNOSTIC_HANDSHAKE_TIMEOUT,
        read_diagnostic_request(&mut reader),
    )
    .await
    {
        Ok(Ok(Some(request))) => request,
        _ => return,
    };
    let requested = if request.starts_with("GET_DPI:") {
        request
            .strip_prefix("GET_DPI:")
            .unwrap_or("0")
            .parse::<usize>()
            .unwrap_or(0)
    } else {
        0
    };
    let samples = if requested > 0 {
        if let Ok(ring) = DPI_RING.try_read() {
            let count = requested.min(ring.len());
            ring.iter()
                .skip(ring.len() - count)
                .cloned()
                .collect::<Vec<_>>()
        } else {
            Vec::new()
        }
    } else {
        Vec::new()
    };
    for frame in samples {
        if let Ok(json) = serde_json::to_string(&frame)
            && !write_diagnostic_line(&mut writer, &json).await
        {
            return;
        }
    }
    if requested > 0 {
        return;
    }
    let mut rx = DPI_BROADCAST.subscribe();
    let mut control = [0_u8; 64];
    let lease = tokio::time::sleep(DIAGNOSTIC_LEASE);
    tokio::pin!(lease);
    loop {
        tokio::select! {
            received = tokio::io::AsyncReadExt::read(&mut reader, &mut control) => {
                match received {
                    Ok(0) | Err(_) => break,
                    Ok(_) => lease.as_mut().reset(tokio::time::Instant::now() + DIAGNOSTIC_LEASE),
                }
            }
            _ = &mut lease => break,
            frame = rx.recv() => match frame {
                Ok(frame) => {
                    if let Ok(json) = serde_json::to_string(&frame)
                        && !write_diagnostic_line(&mut writer, &json).await
                    {
                        break;
                    }
                }
                Err(tokio::sync::broadcast::error::RecvError::Lagged(_)) => {}
                Err(tokio::sync::broadcast::error::RecvError::Closed) => break,
            }
        }
    }
    drop(rx);
    if DPI_BROADCAST.receiver_count() == 0
        && let Ok(mut ring) = DPI_RING.write()
    {
        ring.clear();
        ring.shrink_to_fit();
    }
}

async fn read_diagnostic_request<R>(reader: &mut R) -> std::io::Result<Option<String>>
where
    R: tokio::io::AsyncRead + Unpin,
{
    use tokio::io::AsyncReadExt;

    let mut bytes = [0u8; DIAGNOSTIC_REQUEST_MAX_BYTES + 1];
    let mut length = 0usize;
    loop {
        let read = reader.read(&mut bytes[length..]).await?;
        if read == 0 {
            if length == 0 {
                return Ok(None);
            }
            break;
        }
        let end = length + read;
        if let Some(newline) = bytes[length..end].iter().position(|byte| *byte == b'\n') {
            length += newline;
            break;
        }
        length = end;
        if length == bytes.len() {
            return Err(std::io::Error::new(
                std::io::ErrorKind::InvalidData,
                "diagnostic request exceeds maximum length",
            ));
        }
    }
    let request = std::str::from_utf8(&bytes[..length]).map_err(|_| {
        std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "diagnostic request is not UTF-8",
        )
    })?;
    Ok(Some(request.trim().to_owned()))
}

async fn write_diagnostic_line<W>(writer: &mut W, line: &str) -> bool
where
    W: tokio::io::AsyncWrite + Unpin,
{
    use tokio::io::AsyncWriteExt;

    matches!(
        tokio::time::timeout(DIAGNOSTIC_WRITE_TIMEOUT, async {
            writer.write_all(line.as_bytes()).await?;
            writer.write_all(b"\n").await
        })
        .await,
        Ok(Ok(()))
    )
}

#[derive(Clone, Debug, serde::Serialize, serde::Deserialize)]
pub struct ThreadCpuFrame {
    pub tid: u32,
    pub name: String,
    pub user_cpu_ns: u64,
    pub system_cpu_ns: u64,
}

#[derive(Clone, Debug, serde::Serialize, serde::Deserialize)]
pub struct SyscallsFrame {
    pub timestamp_ms: u64,
    #[serde(default)]
    pub sample_window_ns: u64,
    #[serde(default)]
    pub process_cpu_ns: u64,
    #[serde(default)]
    pub process_user_cpu_ns: u64,
    #[serde(default)]
    pub process_system_cpu_ns: u64,
    #[serde(default)]
    pub dataplane_cpu_ns: u64,
    #[serde(default)]
    pub dataplane_tid: u32,
    #[serde(default)]
    pub threads: Vec<ThreadCpuFrame>,
    pub udp_rx_pps: u64,
    pub udp_rx_bps: u64,
    pub udp_rx_errors_s: u64,
    pub udp_tx_pps: u64,
    pub udp_tx_bps: u64,
    pub udp_tx_errors_s: u64,
    pub udp_tx_drops_s: u64,
    pub tun_rx_pps: u64,
    pub tun_rx_bps: u64,
    pub tun_rx_errors_s: u64,
    pub tun_tx_pps: u64,
    pub tun_tx_bps: u64,
    pub tun_tx_errors_s: u64,
    pub tun_tx_drops_s: u64,
    pub readiness_wakeups_s: u64,
    pub recv_syscalls_s: u64,
    pub send_syscalls_s: u64,
    pub rx_eagain_s: u64,
    pub tx_eagain_s: u64,
    pub crypto_ops_s: u64,
    pub active_sessions: u64,
    pub free_udp_tx_slots: u64,
    pub free_tun_tx_slots: u64,
    #[serde(default)]
    pub udp_rx_enobufs_s: u64,
    #[serde(default)]
    pub udp_tx_enobufs_s: u64,
    pub total_udp_rx_packets: u64,
    pub total_udp_tx_packets: u64,
    pub total_tun_rx_packets: u64,
    pub total_tun_tx_packets: u64,
}

pub static SYSCALLS_BROADCAST: std::sync::LazyLock<tokio::sync::broadcast::Sender<SyscallsFrame>> =
    std::sync::LazyLock::new(|| {
        let (tx, _) = tokio::sync::broadcast::channel(16);
        tx
    });

pub static GLOBAL_IO_COUNTERS: std::sync::LazyLock<std::sync::RwLock<crate::tokio_io::IoCounters>> =
    std::sync::LazyLock::new(|| std::sync::RwLock::new(crate::tokio_io::IoCounters::default()));

#[allow(dead_code)]
pub static CRYPTO_OPS_COUNTER: AtomicU64 = AtomicU64::new(0);
pub static ACTIVE_SESSIONS_GAUGE: AtomicU64 = AtomicU64::new(0);
pub static HOT_SESSION_CAPACITY_GAUGE: AtomicU64 = AtomicU64::new(0);
pub static ENGINE_EPOCHS_GAUGE: AtomicU64 = AtomicU64::new(0);
pub static STREAM_REPAIRS_GAUGE: AtomicU64 = AtomicU64::new(0);
pub static STREAM_INVENTORY_GAUGE: AtomicU64 = AtomicU64::new(0);
pub static SYSCALLS_CLIENTS: AtomicU64 = AtomicU64::new(0);

#[inline(always)]
fn record_crypto_op(enabled: bool) {
    #[cfg(feature = "diagnostics")]
    {
        if enabled {
            CRYPTO_OPS_COUNTER.fetch_add(1, Ordering::Relaxed);
        }
    }
    #[cfg(not(feature = "diagnostics"))]
    {
        let _ = enabled;
    }
}

pub async fn run_syscalls_server(app: Arc<App>) -> Result<()> {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:46004").await?;
    let clients = Arc::new(Semaphore::new(DIAGNOSTIC_CLIENT_LIMIT));
    loop {
        let Ok((socket, _)) = listener.accept().await else {
            continue;
        };
        let Ok(permit) = clients.clone().try_acquire_owned() else {
            continue;
        };
        let app = app.clone();
        tokio::spawn(async move {
            let _permit = permit;
            serve_syscalls_client(socket, app).await;
        });
    }
}

async fn serve_syscalls_client(socket: tokio::net::TcpStream, _app: Arc<App>) {
    let (mut reader, mut writer) = tokio::io::split(socket);
    let _request = match tokio::time::timeout(
        DIAGNOSTIC_HANDSHAKE_TIMEOUT,
        read_diagnostic_request(&mut reader),
    )
    .await
    {
        Ok(Ok(Some(request))) => request,
        _ => return,
    };
    if !cfg!(feature = "diagnostics") {
        return;
    }
    let _syscalls = SyscallsClient::new();
    let mut rx = SYSCALLS_BROADCAST.subscribe();
    let mut control = [0_u8; 64];
    let lease = tokio::time::sleep(DIAGNOSTIC_LEASE);
    tokio::pin!(lease);
    loop {
        tokio::select! {
            received = tokio::io::AsyncReadExt::read(&mut reader, &mut control) => {
                match received {
                    Ok(0) | Err(_) => break,
                    Ok(_) => lease.as_mut().reset(tokio::time::Instant::now() + DIAGNOSTIC_LEASE),
                }
            }
            _ = &mut lease => break,
            frame = rx.recv() => match frame {
                Ok(frame) => {
                    if let Ok(json) = serde_json::to_string(&frame)
                        && !write_diagnostic_line(&mut writer, &json).await
                    {
                        break;
                    }
                }
                Err(tokio::sync::broadcast::error::RecvError::Lagged(_)) => {}
                Err(tokio::sync::broadcast::error::RecvError::Closed) => break,
            }
        }
    }
}

struct SyscallsClient;

impl SyscallsClient {
    fn new() -> Self {
        SYSCALLS_CLIENTS.fetch_add(1, Ordering::AcqRel);
        Self
    }
}

impl Drop for SyscallsClient {
    fn drop(&mut self) {
        SYSCALLS_CLIENTS.fetch_sub(1, Ordering::AcqRel);
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum PasswordEpochDecision {
    Current,
    Replaced,
}

pub struct PasswordEpochSlot {
    pub epoch: Arc<Mutex<PasswordEpochState>>,
    pub last_used_ms: AtomicU64,
}

impl PasswordEpochSlot {
    pub fn new(epoch: PasswordEpochState, now_ms: u64) -> Self {
        Self {
            epoch: Arc::new(Mutex::new(epoch)),
            last_used_ms: AtomicU64::new(now_ms),
        }
    }
}

/// A password's current runs: one per device (B6), each its generation and salt. A device's new run replaces only its
/// own entry; a password with only the legacy device has the one entry every password had before B6.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct PasswordEpochState {
    devices: Vec<(DeviceKey, u64, String)>,
    /// B6: the address each device had last. An in-run restart stops the old core (DISCONNECT) before the new one
    /// connects, so the next run finds no session of its device: it takes this address again while it is free, and
    /// the phone keeps its VPN interface and its connections. Kept across a stop; gone with the password's slot.
    addresses: Vec<(DeviceKey, [u8; 4])>,
}

impl PasswordEpochState {
    fn admit(&mut self, device: DeviceKey, generation_id: u64, session_salt: &str) -> PasswordEpochDecision {
        match self.devices.iter_mut().find(|(known, ..)| *known == device) {
            Some((_, generation, salt)) if *generation == generation_id && salt == session_salt => {
                PasswordEpochDecision::Current
            }
            Some((_, generation, salt)) => {
                *generation = generation_id;
                *salt = session_salt.to_owned();
                PasswordEpochDecision::Replaced
            }
            None => {
                self.devices.push((device, generation_id, session_salt.to_owned()));
                PasswordEpochDecision::Replaced
            }
        }
    }

    fn matches(&self, device: DeviceKey, generation_id: u64, session_salt: &str) -> bool {
        self.devices.iter().any(|(known, generation, salt)| {
            *known == device && *generation == generation_id && salt == session_salt
        })
    }

    /// B6: the device stopped (DISCONNECT): its run is no longer current (its address stays remembered)
    fn forget(&mut self, device: DeviceKey) {
        self.devices.retain(|(known, ..)| *known != device);
    }

    fn address_of(&self, device: DeviceKey) -> Option<[u8; 4]> {
        self.addresses
            .iter()
            .find_map(|(known, address)| (*known == device).then_some(*address))
    }

    fn remember(&mut self, device: DeviceKey, address: [u8; 4]) {
        match self.addresses.iter_mut().find(|(known, _)| *known == device) {
            Some((_, known_address)) => *known_address = address,
            None => self.addresses.push((device, address)),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
enum CredentialAccess {
    Main,
    Slot(String),
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct SessionEpochIdentity {
    password: String,
    device: DeviceKey,
    generation_id: u64,
    session_salt: String,
}

pub struct StreamDebugMetrics {
    active: Arc<AtomicBool>,
    generation: AtomicU64,
    started_at: AtomicU64,
    up_bytes: AtomicU64,
    down_bytes: AtomicU64,
    up_packets: AtomicU64,
    down_packets: AtomicU64,
}

impl StreamDebugMetrics {
    pub fn new(active: Arc<AtomicBool>) -> Self {
        let started_at = if active.load(Ordering::Relaxed) {
            cached_now()
        } else {
            0
        };
        Self {
            active,
            generation: AtomicU64::new(1),
            started_at: AtomicU64::new(started_at),
            up_bytes: AtomicU64::new(0),
            down_bytes: AtomicU64::new(0),
            up_packets: AtomicU64::new(0),
            down_packets: AtomicU64::new(0),
        }
    }

    pub fn reset(&self) {
        self.generation.fetch_add(1, Ordering::AcqRel);
        self.started_at.store(cached_now(), Ordering::Relaxed);
        self.up_bytes.store(0, Ordering::Relaxed);
        self.down_bytes.store(0, Ordering::Relaxed);
        self.up_packets.store(0, Ordering::Relaxed);
        self.down_packets.store(0, Ordering::Relaxed);
    }

    #[cfg(feature = "diagnostics")]
    fn generation(&self) -> u64 {
        self.generation.load(Ordering::Acquire)
    }

    #[cfg(feature = "diagnostics")]
    fn publish(&self, up_bytes: u64, down_bytes: u64, up_packets: u64, down_packets: u64) {
        if !self.active.load(Ordering::Acquire) {
            return;
        }
        self.up_bytes.store(up_bytes, Ordering::Relaxed);
        self.down_bytes.store(down_bytes, Ordering::Relaxed);
        self.up_packets.store(up_packets, Ordering::Relaxed);
        self.down_packets.store(down_packets, Ordering::Relaxed);
    }

    pub fn snapshot(&self) -> StreamDebugSnapshot {
        let active = self.active.load(Ordering::Acquire);
        let mut started_at = self.started_at.load(Ordering::Relaxed);
        if active && started_at == 0 {
            let current = cached_now();
            let _ =
                self.started_at
                    .compare_exchange(0, current, Ordering::Relaxed, Ordering::Relaxed);
            started_at = self.started_at.load(Ordering::Relaxed);
        }
        StreamDebugSnapshot {
            active,
            started_at,
            up_bytes: self.up_bytes.load(Ordering::Relaxed),
            down_bytes: self.down_bytes.load(Ordering::Relaxed),
            up_packets: self.up_packets.load(Ordering::Relaxed),
            down_packets: self.down_packets.load(Ordering::Relaxed),
        }
    }
}

pub struct StreamDebugSnapshot {
    pub active: bool,
    pub started_at: u64,
    pub up_bytes: u64,
    pub down_bytes: u64,
    pub up_packets: u64,
    pub down_packets: u64,
}

/// What sessions carried after the last [flush_traffic] and before their end, up and down by password: the engine adds, the next flush takes.
/// Everything here and there moves by swap, so no byte is counted twice whoever comes first.
#[derive(Default)]
pub struct EndedTraffic(std::sync::Mutex<HashMap<String, (u64, u64)>>);

impl EndedTraffic {
    fn add(&self, session: &Session) {
        let (up, down) = (session.up_bytes.swap(0, Ordering::Relaxed), session.down_bytes.swap(0, Ordering::Relaxed));
        if up != 0 || down != 0 {
            let mut ended = lock_unpoison(&self.0);
            let sum = ended.entry(session.password.clone()).or_default();
            *sum = (sum.0.saturating_add(up), sum.1.saturating_add(down));
        }
    }
}

/// The password's counters were set to zero: what was carried and not saved yet goes with them.
pub fn zero_unsaved_traffic(app: &App, password: &str) {
    lock_unpoison(&app.ended_traffic.0).remove(password);
    for session in app.sessions.iter().filter(|session| session.password == password) {
        session.up_bytes.store(0, Ordering::Relaxed);
        session.down_bytes.store(0, Ordering::Relaxed);
    }
}

pub struct Session {
    pub id: u64,
    pub address: SocketAddr,
    pub password: String,
    /// B6: the device of the password this session belongs to, from the GETCONF that created it
    pub device: DeviceKey,
    pub generation_id: AtomicU64,
    pub session_salt: std::sync::Mutex<String>,
    pub worker_id: AtomicU64,
    pub desired_stream_count: AtomicU64,
    pub tunnel_ip: std::sync::Mutex<Option<[u8; 4]>>,
    pub last_seen: AtomicU64,
    /// B6b: when (wall seconds) the client last sent a packet — a keepalive at least every 10 s while it runs
    pub last_inbound: AtomicU64,
    pub up_bytes: AtomicU64,
    pub down_bytes: AtomicU64,
    pub created_at: u64,
    pub is_srtp: bool,
    pub handshake_done: AtomicBool,
    pub has_tunnel: AtomicBool,
    /// S9 (card p3-b8-notices): this session said `n1` on worker ≤ 1 and was accepted — it gets its password's messages
    /// now and at every change
    pub reads_notices: AtomicBool,
    /// Its NOTICE sends, a connection's and a push's, one at a time: two would interleave their chunks. `reads_notices` is set
    /// and the messages are read under it, so a change between the two reaches this phone
    notice_send: tokio::sync::Mutex<()>,
    /// Card p3-controls-server: its client said `o1` (set at admission, under the db lock): the sessions that did not end when
    /// «only apps that follow the restrictions» goes on
    pub follows: AtomicBool,
    /// Card p3-networks: its client said `w1` and was accepted: it can carry the home networks of its password
    pub carries: AtomicBool,
    pub networks_told: crate::networks::Told,
    pub stream_debug: StreamDebugMetrics,
    pub cancel_token: CancellationToken,
}

impl Session {
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        id: u64,
        address: SocketAddr,
        password: &str,
        device: DeviceKey,
        generation_id: u64,
        session_salt: &str,
        is_srtp: bool,
        stream_debug_active: Arc<AtomicBool>,
        wall_now: u64,
    ) -> Arc<Self> {
        Arc::new(Self {
            id,
            address,
            password: password.to_owned(),
            device,
            generation_id: AtomicU64::new(generation_id),
            session_salt: std::sync::Mutex::new(session_salt.to_owned()),
            worker_id: AtomicU64::new(u64::MAX),
            desired_stream_count: AtomicU64::new(0),
            tunnel_ip: std::sync::Mutex::new(None),
            last_seen: AtomicU64::new(wall_now),
            last_inbound: AtomicU64::new(wall_now),
            up_bytes: AtomicU64::new(0),
            down_bytes: AtomicU64::new(0),
            created_at: wall_now,
            is_srtp,
            handshake_done: AtomicBool::new(true),
            has_tunnel: AtomicBool::new(false),
            reads_notices: AtomicBool::new(false),
            notice_send: tokio::sync::Mutex::new(()),
            follows: AtomicBool::new(false),
            carries: AtomicBool::new(false),
            networks_told: Default::default(),
            stream_debug: StreamDebugMetrics::new(stream_debug_active),
            cancel_token: CancellationToken::new(),
        })
    }
}

struct Credential {
    password: Arc<str>,
    key: [u8; 32],
    aes: aes::Aes128,
    hmac: Hmac<Sha1>,
    dtls_client_cipher_key: [u8; 32],
    dtls_client_aes: aes::Aes128,
    dtls_client_hmac: Hmac<Sha1>,
    dtls_server_cipher_key: [u8; 32],
    /// D2: this password's keyed HMAC, to bind a handshake's keys to it (`dtls::PasswordBinding`)
    binding: crate::dtls::PasswordBinding,
    /// «С сервера»: the key this password's direct requests are sealed with, tried on a datagram that may be one (F22)
    turn: crate::turn_logins::RequestKey,
    /// Card p3-ice-in-channel: the password's ICE key — its checks' ufrags and pwds (`crate::ice`)
    ice: crate::ice::IceKey,
}

#[derive(Default)]
pub struct CredentialSet {
    entries: Vec<Credential>,
}

impl CredentialSet {
    fn contains_password(&self, password: &str) -> bool {
        self.entries
            .iter()
            .any(|credential| credential.password.as_ref() == password)
    }
}

#[derive(Clone)]
struct EpochValue {
    last_seen_ms: u64,
}

#[derive(Clone, Copy, Debug, Eq, Hash, PartialEq)]
struct EndpointKey {
    peer: SocketAddr,
    local_ip: Option<IpAddr>,
}

impl EndpointKey {
    #[inline(always)]
    fn new(peer: SocketAddr, local_ip: Option<IpAddr>) -> Self {
        Self { peer, local_ip }
    }
}

/// D2: which keys a session after a DTLS handshake runs on, in the server's log (the operator, 2026-12-05: both are
/// accepted and the log says which). An old client's are the handshake's own: a man-in-the-middle on the relay path could
/// have read its GETCONF, the password with it.
fn log_session_keys(peer: SocketAddr, bound: bool) {
    if bound {
        eprintln!("[CSQTT] DTLS: сессия {peer} — ключи привязаны к паролю");
    } else {
        eprintln!(
            "[CSQTT] DTLS: сессия {peer} — ключи без привязки к паролю (старый клиент: перехват на пути открыл бы пароль)"
        );
    }
}

fn dtls_state_label(state: crate::dtls::DtlsHandshakeState) -> &'static str {
    match state {
        crate::dtls::DtlsHandshakeState::Idle => "Idle",
        crate::dtls::DtlsHandshakeState::AwaitingServerFlight => "ждём полёт сервера",
        crate::dtls::DtlsHandshakeState::AwaitingServerFinished => "ждём Finished сервера",
        crate::dtls::DtlsHandshakeState::AwaitingClientFlight => "ждём полёт клиента",
        crate::dtls::DtlsHandshakeState::Connected => "Connected",
        crate::dtls::DtlsHandshakeState::Failed => "Failed",
    }
}

/// A handshake that ended, kept with its last flight for the client's first packet (10 s): its keys, and what tells its
/// client's datagrams sent again from anything else on the endpoint — its hello's random and its ClientKeyExchange.
#[derive(Clone)]
struct NegotiatedHandshake {
    keys: crate::dtls::DtlsSrtpKeys,
    client_random: [u8; 32],
    client_key_exchange: Vec<u8>,
}

fn insert_bounded_endpoint<T>(
    map: &mut HashMap<EndpointKey, (T, Vec<u8>, u64)>,
    key: EndpointKey,
    value: (T, Vec<u8>, u64),
) {
    if !map.contains_key(&key) && map.len() >= DTLS_TABLE_LIMIT {
        let oldest = map
            .iter()
            .min_by_key(|(_, entry)| entry.2)
            .map(|(oldest, _)| *oldest);
        if let Some(oldest) = oldest {
            map.remove(&oldest);
        }
    }
    map.insert(key, value);
}

fn uplink_source_matches(packet: &[u8], tunnel_ip: Option<[u8; 4]>) -> bool {
    if packet.first().map(|version| *version >> 4) != Some(4) {
        // swg-panel: under --desired a non-IPv4 uplink packet has no address of its sender to prove — dropped
        // (stock passes it unchecked).
        return !crate::swgpanel::ipv4_only_uplink();
    }
    match tunnel_ip {
        Some(ip) => packet.get(12..16) == Some(&ip[..]),
        None => false,
    }
}

/// The session's downlink RTP (card p3-rtp-header-like-vk: [`crate::rtp_shape`]): its two SSRCs, the shape that numbers
/// and clocks its packets, and the last packet's PT and sequence (the DPI sampler's).
#[derive(Clone)]
struct OutState {
    ssrc: u32,
    video_ssrc: u32,
    started: Instant,
    shape: crate::rtp_shape::RtpShape,
    payload_type: u8,
    seq: u16,
}

impl crate::call_shape::Draw for SmallRng {
    fn draw(&mut self, lo: u32, hi: u32) -> u32 {
        self.gen_range(lo..=hi)
    }

    fn fill(&mut self, bytes: &mut [u8]) {
        self.fill_bytes(bytes);
    }
}

impl OutState {
    fn new(payload_type: u8) -> Self {
        let mut rng = SmallRng::from_entropy();
        let ssrc = rng.next_u32();
        let mut video_ssrc = rng.next_u32();
        while video_ssrc == ssrc {
            video_ssrc = rng.next_u32();
        }
        let wall_ms = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_millis() as u64;
        Self {
            ssrc,
            video_ssrc,
            started: Instant::now(),
            shape: crate::rtp_shape::RtpShape::new(wall_ms, &mut rng),
            payload_type,
            seq: 0,
        }
    }
}

pub struct ReplayState {
    initialized: bool,
    highest: u16,
    bitmap: Option<Box<[u64; 256]>>,
}

const REPLAY_WINDOW_BITS: usize = 16_384;
const REPLAY_WORD_BITS: usize = 64;

impl ReplayState {
    pub(crate) fn new() -> Self {
        Self {
            initialized: false,
            highest: 0,
            bitmap: None,
        }
    }

    fn accept(&mut self, seq: u16) -> bool {
        self.bitmap.get_or_insert_with(|| Box::new([0; 256]));
        if !self.initialized {
            self.initialized = true;
            self.highest = seq;
            self.set_srtp_bit(seq);
            return true;
        }
        let forward = seq.wrapping_sub(self.highest);
        if forward != 0 && forward < 32768 {
            if forward as usize >= REPLAY_WINDOW_BITS {
                if let Some(bitmap) = self.bitmap.as_mut() {
                    bitmap.fill(0);
                }
            } else {
                self.clear_advanced(self.highest.wrapping_add(1), forward as usize);
            }
            self.highest = seq;
            self.set_srtp_bit(seq);
            return true;
        }
        let behind = self.highest.wrapping_sub(seq);
        if behind as usize >= REPLAY_WINDOW_BITS || self.test_srtp_bit(seq) {
            return false;
        }
        self.set_srtp_bit(seq);
        true
    }

    /// R3 (card p3-rtcp-idle-like-call): whether `seq`, not yet accepted, jumps past the highest seen + 1.
    fn jumps(&self, seq: u16) -> bool {
        let forward = seq.wrapping_sub(self.highest);
        self.initialized && forward > 1 && forward < 32768
    }

    fn set_srtp_bit(&mut self, counter: u16) {
        let index = usize::from(counter) % REPLAY_WINDOW_BITS;
        if let Some(bitmap) = self.bitmap.as_mut() {
            bitmap[index / REPLAY_WORD_BITS] |= 1 << (index % REPLAY_WORD_BITS);
        }
    }

    fn clear_advanced(&mut self, first: u16, count: usize) {
        let mut bit = usize::from(first) % REPLAY_WINDOW_BITS;
        let mut remaining = count;
        if let Some(bitmap) = self.bitmap.as_mut() {
            while remaining != 0 {
                let offset = bit % REPLAY_WORD_BITS;
                let width = remaining.min(REPLAY_WORD_BITS - offset);
                let mask = if width == REPLAY_WORD_BITS {
                    u64::MAX
                } else {
                    ((1u64 << width) - 1) << offset
                };
                bitmap[bit / REPLAY_WORD_BITS] &= !mask;
                bit = (bit + width) % REPLAY_WINDOW_BITS;
                remaining -= width;
            }
        }
    }

    fn test_srtp_bit(&self, counter: u16) -> bool {
        let index = usize::from(counter) % REPLAY_WINDOW_BITS;
        self.bitmap.as_ref().is_some_and(|bitmap| {
            bitmap[index / REPLAY_WORD_BITS] & (1 << (index % REPLAY_WORD_BITS)) != 0
        })
    }
}

#[cfg(feature = "diagnostics")]
struct HotDebug {
    generation: u64,
    up_bytes: u64,
    down_bytes: u64,
    up_packets: u64,
    down_packets: u64,
}

#[cfg(feature = "diagnostics")]
impl HotDebug {
    fn new(generation: u64) -> Self {
        Self {
            generation,
            up_bytes: 0,
            down_bytes: 0,
            up_packets: 0,
            down_packets: 0,
        }
    }

    fn reset(&mut self, generation: u64) {
        self.generation = generation;
        self.up_bytes = 0;
        self.down_bytes = 0;
        self.up_packets = 0;
        self.down_packets = 0;
    }
}

struct HotSessionCold {
    password: Arc<str>,
    generation_id: u64,
    session_salt: String,
    key: [u8; 32],
    public: Arc<Session>,
    out_key: Option<[u8; 32]>,
}

/// Card p3-ice-in-channel (plan §3.5–§3.6): what the server keeps of a session whose client checks — the run's pair, the
/// look of its checks (the call's other end the server plays), when its last valid check came, when the server's own is
/// due.
struct SessionIce {
    pair: crate::ice::Pair,
    look: crate::ice::Look,
    client_ms: u64,
    own_due_ms: u64,
}

/// The server checks a session only while its client checked within this long (its checks stop at screen off; the
/// server's stop with them, within 6 s).
const CONSENT_HEARD_MS: u64 = 6_000;

/// Card p3-ice-in-channel: a check or an answer to `peer`, as it is (the relay puts it in the client's channel).
fn send_stun(sink: &mut impl PacketOutput, peer: SocketAddr, local_ip: Option<IpAddr>, message: &[u8]) {
    sink.send_udp_prioritized(peer, local_ip, false, true, |output| output.copy_from(message));
    sink.request_udp_flush();
}

pub(crate) struct HotSession {
    id: u64,
    peer: SocketAddr,
    local_ip: Option<IpAddr>,
    aes: aes::Aes128,
    hmac: Hmac<Sha1>,
    out_aes: aes::Aes128,
    out_hmac: Hmac<Sha1>,
    output: OutState,
    /// Card p3-rtp-header-like-vk: a window an SSRC — the first for the session's first SSRC, the second for any other.
    /// A sender that numbers voice and video on one counter (every 2.5 client, a new one before it hears `rtp-v1`) sends
    /// on one SSRC and so is checked in one window, as before; one that numbers them apart on their own SSRCs gets a
    /// window each. The second allocates its bitmap only when used.
    replay: [ReplayState; 2],
    first_ssrc: Option<u32>,
    tunnel_ip: Option<[u8; 4]>,
    registration_id: Option<u64>,
    worker_id: u16,
    desired_stream_count: u16,
    last_inbound_ms: u64,
    up_total: u64,
    down_total: u64,
    reported_up: u64,
    reported_down: u64,
    is_srtp: bool,
    pending_tunnel: bool,
    /// Card p3-rtcp-idle-like-call: the feedback state of a session whose GETCONF said `c1`; `None`: the client takes no
    /// call packets, and none go to it.
    call: Option<crate::call_shape::CallState>,
    /// Card p3-rtp-header-like-vk: the client said `r1` — it numbers voice and video apart, and takes them so.
    apart: bool,
    /// Card p3-ice-in-channel: set by the session's first valid check; `None` for a client that never checked.
    ice: Option<Box<SessionIce>>,
    cold: Box<HotSessionCold>,
    #[cfg(feature = "diagnostics")]
    debug: HotDebug,
}

impl HotSession {
    /// The replay window a received packet from `ssrc` is checked in.
    #[inline(always)]
    fn window(&mut self, ssrc: u32) -> &mut ReplayState {
        let first = *self.first_ssrc.get_or_insert(ssrc);
        &mut self.replay[usize::from(ssrc != first)]
    }

    #[allow(clippy::too_many_arguments)]
    fn legacy(
        id: u64,
        peer: SocketAddr,
        local_ip: Option<IpAddr>,
        password: Arc<str>,
        device: DeviceKey,
        key: [u8; 32],
        payload_type: u8,
        is_srtp: bool,
        generation_id: u64,
        session_salt: &str,
        stream_debug_active: Arc<AtomicBool>,
        monotonic_ms: u64,
        wall_now: u64,
        out_key: Option<[u8; 32]>,
    ) -> Self {
        let public = Session::new(
            id,
            peer,
            &password,
            device,
            generation_id,
            session_salt,
            is_srtp,
            stream_debug_active,
            wall_now,
        );
        #[cfg(feature = "diagnostics")]
        let debug_generation = public.stream_debug.generation();
        Self {
            id,
            peer,
            local_ip,
            aes: make_aes_key(&key),
            hmac: make_hmac_key(&key),
            out_aes: out_key
                .as_ref()
                .map(make_aes_key)
                .unwrap_or_else(|| make_aes_key(&key)),
            out_hmac: out_key
                .as_ref()
                .map(make_hmac_key)
                .unwrap_or_else(|| make_hmac_key(&key)),
            output: OutState::new(payload_type),
            replay: [ReplayState::new(), ReplayState::new()],
            first_ssrc: None,
            tunnel_ip: None,
            registration_id: None,
            worker_id: 0,
            desired_stream_count: 0,
            last_inbound_ms: monotonic_ms,
            up_total: 0,
            down_total: 0,
            reported_up: 0,
            reported_down: 0,
            is_srtp,
            pending_tunnel: false,
            call: None,
            apart: false,
            ice: None,
            cold: Box::new(HotSessionCold {
                password,
                generation_id,
                session_salt: session_salt.to_owned(),
                key,
                public,
                out_key,
            }),
            #[cfg(feature = "diagnostics")]
            debug: HotDebug::new(debug_generation),
        }
    }

    #[inline(always)]
    fn record_debug_up(&mut self, bytes: u64, enabled: bool) {
        #[cfg(feature = "diagnostics")]
        {
            if enabled {
                self.debug.up_bytes = self.debug.up_bytes.saturating_add(bytes);
                self.debug.up_packets = self.debug.up_packets.saturating_add(1);
            }
        }
        #[cfg(not(feature = "diagnostics"))]
        {
            let _ = (bytes, enabled);
        }
    }

    #[inline(always)]
    fn record_debug_down(&mut self, bytes: u64, enabled: bool) {
        #[cfg(feature = "diagnostics")]
        {
            if enabled {
                self.debug.down_bytes = self.debug.down_bytes.saturating_add(bytes);
                self.debug.down_packets = self.debug.down_packets.saturating_add(1);
            }
        }
        #[cfg(not(feature = "diagnostics"))]
        {
            let _ = (bytes, enabled);
        }
    }

    fn publish_counters(
        &mut self,
        global_up: &AtomicU64,
        global_down: &AtomicU64,
        wall_now: u64,
        debug_enabled: bool,
    ) {
        let up_delta = self.up_total.saturating_sub(self.reported_up);
        let down_delta = self.down_total.saturating_sub(self.reported_down);
        if up_delta != 0 {
            self.cold
                .public
                .up_bytes
                .fetch_add(up_delta, Ordering::Relaxed);
            global_up.fetch_add(up_delta, Ordering::Relaxed);
            self.reported_up = self.up_total;
        }
        if down_delta != 0 {
            self.cold
                .public
                .down_bytes
                .fetch_add(down_delta, Ordering::Relaxed);
            global_down.fetch_add(down_delta, Ordering::Relaxed);
            self.reported_down = self.down_total;
        }
        self.cold
            .public
            .last_seen
            .store(wall_now, Ordering::Relaxed);
        #[cfg(feature = "diagnostics")]
        {
            let generation = self.cold.public.stream_debug.generation();
            if generation != self.debug.generation {
                self.debug.reset(generation);
            }
            if debug_enabled {
                self.cold.public.stream_debug.publish(
                    self.debug.up_bytes,
                    self.debug.down_bytes,
                    self.debug.up_packets,
                    self.debug.down_packets,
                );
            }
        }
        #[cfg(not(feature = "diagnostics"))]
        {
            let _ = debug_enabled;
        }
    }
}

#[derive(Clone, Copy)]
struct DecodedPacket {
    range: RangePair,
    ssrc: u32,
    seq: u16,
    payload_type: u8,
    is_srtp: bool,
}

#[derive(Clone, Copy)]
struct RangePair {
    start: usize,
    end: usize,
}

impl RangePair {
    fn get<'a>(&self, packet: &'a [u8]) -> &'a [u8] {
        &packet[self.start..self.end]
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum GetconfReconnectAction {
    Process,
    Replace,
}

#[derive(Clone, Debug, PartialEq, Eq, Hash)]
struct StreamIdentity {
    password: String,
    generation_id: u64,
    session_salt: String,
}

struct StreamInventory {
    desired_count: u16,
    desired_session_id: u64,
    present: [bool; MAX_STREAM_WORKERS + 1],
    carriers: Vec<usize>,
    seen: bool,
}

impl StreamInventory {
    fn new() -> Self {
        Self {
            desired_count: 0,
            desired_session_id: 0,
            present: [false; MAX_STREAM_WORKERS + 1],
            carriers: Vec::with_capacity(STREAM_CONTROL_CARRIERS),
            seen: false,
        }
    }

    fn reset(&mut self) {
        self.desired_count = 0;
        self.desired_session_id = 0;
        self.present.fill(false);
        self.carriers.clear();
        self.seen = false;
    }

    fn observe(&mut self, slot: usize, session: &HotSession, worker_id: usize) {
        if session.id >= self.desired_session_id {
            self.desired_count = session.desired_stream_count;
            self.desired_session_id = session.id;
        }
        self.present[worker_id] = true;
        self.seen = true;
        if self.carriers.len() < STREAM_CONTROL_CARRIERS {
            self.carriers.push(slot);
        }
    }

    fn present_outside(&self, mask: u128) -> bool {
        self.present
            .iter()
            .enumerate()
            .any(|(worker, present)| *present && !keeps_worker(mask, worker as u64))
    }

    fn fill_missing(&self, out: &mut Vec<u16>) {
        let desired = usize::from(self.desired_count).min(MAX_STREAM_WORKERS);
        for worker in 1..=desired {
            if !self.present[worker] {
                out.push(worker as u16);
            }
        }
    }
}

#[derive(Default)]
struct StreamRepairRound {
    sequence: u64,
    last_missing: Vec<u16>,
    first_missing_ms: u64,
    last_sent_ms: u64,
    alive_ids: Vec<u16>,
    alive_desired_count: u16,
    alive_sent_ms: u64,
    alive_sent: u8,
    last_seen_ms: u64,
    /// the ids the run's last KEEP keeps (card p3-dynamic-streams): no other id is missing until one registers
    kept: Option<u128>,
}

impl StreamRepairRound {
    /// A KEEP: the ids outside `mask` are not missing, and nothing missing before it is announced alive.
    fn keep(&mut self, mask: u128) {
        self.kept = Some(mask);
        self.last_missing.clear();
        self.alive_ids.clear();
        self.alive_sent = 0;
    }

    /// The missing ids the run still wants: a stream registered outside its last KEEP means it grew, and the mask goes.
    fn wanted_missing(&mut self, streams: &StreamInventory, missing: &mut Vec<u16>) {
        let Some(mask) = self.kept else {
            return;
        };
        if streams.present_outside(mask) {
            self.kept = None;
        } else {
            missing.retain(|worker| keeps_worker(mask, u64::from(*worker)));
        }
    }

    fn repair_payload(
        &mut self,
        missing: &[u16],
        desired_count: u16,
        now_ms: u64,
    ) -> Option<Vec<u8>> {
        if missing != self.last_missing.as_slice() {
            self.sequence = self.sequence.wrapping_add(1).max(1);
            self.last_missing.clear();
            self.last_missing.extend_from_slice(missing);
            self.first_missing_ms = now_ms;
            self.last_sent_ms = 0;
            self.alive_ids.clear();
            self.alive_sent = 0;
        }
        if now_ms.saturating_sub(self.first_missing_ms) < STREAM_REPAIR_GRACE_MS {
            return None;
        }
        if self.last_sent_ms != 0
            && now_ms.saturating_sub(self.last_sent_ms) < STREAM_REPAIR_ESCALATE_MS
        {
            return None;
        }
        if self.last_sent_ms != 0 {
            self.sequence = self.sequence.wrapping_add(1).max(1);
        }
        self.last_sent_ms = now_ms;
        Some(stream_control_payload(
            STREAM_REPAIR_PREFIX,
            self.sequence,
            desired_count,
            &self.last_missing,
        ))
    }

    fn recovered(&mut self, desired_count: u16, now_ms: u64) {
        if self.last_missing.is_empty() {
            return;
        }
        self.alive_ids = std::mem::take(&mut self.last_missing);
        self.alive_desired_count = desired_count;
        self.alive_sent_ms = 0;
        self.alive_sent = 0;
        self.first_missing_ms = now_ms;
        self.last_sent_ms = 0;
    }

    fn alive_payload(&mut self, now_ms: u64) -> Option<Vec<u8>> {
        if self.alive_ids.is_empty()
            || self.alive_sent >= STREAM_ALIVE_REPEAT
            || (self.alive_sent_ms != 0
                && now_ms.saturating_sub(self.alive_sent_ms) < STREAM_ALIVE_INTERVAL_MS)
        {
            return None;
        }
        self.alive_sent = self.alive_sent.saturating_add(1);
        self.alive_sent_ms = now_ms;
        Some(stream_control_payload(
            STREAM_ALIVE_PREFIX,
            self.sequence,
            self.alive_desired_count,
            &self.alive_ids,
        ))
    }

    fn active(&self) -> bool {
        !self.last_missing.is_empty()
            || (!self.alive_ids.is_empty() && self.alive_sent < STREAM_ALIVE_REPEAT)
    }

    /// Whether the round stays: while its run has streams here; an active one a minute after the last, an inactive one an
    /// hour ([`EPOCH_IDLE_TTL_MS`]) — kept so a run that comes back goes on with its sequence (the client skips an ask
    /// at or below the last it took), then gone: it was kept for good, one a run, until a restart (the verify's B6; a quiet
    /// «Динамически» run's round is inactive since its KEEP).
    fn outlives(&self, in_inventory: bool, now_ms: u64) -> bool {
        let ttl = if self.active() { STREAM_ROUND_ORPHAN_TTL_MS } else { EPOCH_IDLE_TTL_MS };
        in_inventory || now_ms.saturating_sub(self.last_seen_ms) < ttl
    }
}

pub(crate) enum ProtocolCommand {
    SendPlain {
        session_id: u64,
        payload: Vec<u8>,
    },
    BroadcastPlain {
        payload: Vec<u8>,
        /// card p3-server-gone: told once every session's copy is queued (a stop waits for it before the dataplane ends)
        sent: Option<oneshot::Sender<()>>,
    },
    ActivateTunnel {
        session_id: u64,
        ip: [u8; 4],
        registration_id: u64,
        worker_id: u16,
        desired_count: u16,
    },
    /// The datagram that asked for the tunnel, once it is there
    InjectTun {
        session_id: u64,
        payload: Vec<u8>,
    },
    UpdateEpoch {
        session_id: u64,
        password: String,
        generation_id: u64,
        session_salt: String,
    },
    SetAuthoritativeEpoch {
        password: String,
        device: DeviceKey,
        generation_id: u64,
        session_salt: String,
    },
    DisconnectPassword {
        password: String,
        device: DeviceKey,
        requester_session_id: u64,
    },
    ReplaceCredentials(Arc<CredentialSet>),
    /// Card p3-networks: the home networks and the device each is given to, whole
    SetNetworks(crate::networks::Table),
    DropSession {
        session_id: u64,
    },
    /// Card p3-dynamic-streams: a run's KEEP — its repair round asks only for the ids in `mask` until one outside registers
    KeepStreams {
        password: String,
        generation_id: u64,
        session_salt: String,
        mask: u128,
    },
    DropPassword {
        password: String,
    },
    UpdateDesiredStreams {
        password: String,
        device: DeviceKey,
        generation_id: u64,
        desired_count: u16,
    },
    CompactMemory {
        completed: oneshot::Sender<bool>,
    },
    /// «С сервера»: one datagram straight to `peer` (a direct request's answer, vk_server.rs), not to a session.
    SendRaw {
        peer: SocketAddr,
        local_ip: Option<IpAddr>,
        payload: Vec<u8>,
    },
}

/// Card p3-ice-in-channel: why a key goes into the lock's list.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum IceSeen {
    /// a session made by a GETCONF without `i1` — DTLS (card 6), or WRAP made or refused (card p3-server-panel-fixes): an
    /// app that sends no checks
    OldApp,
    /// a valid opening check whose minute is more than 10 from the server's
    ClockOff,
    /// card p3-server-panel-fixes: a WRAP-SRTP GETCONF (no handshake behind it), refused or not
    Wrap,
}

enum ControlEvent {
    SessionCreated(Arc<Session>),
    SessionClosed {
        address: SocketAddr,
        session_id: u64,
        reason: &'static str,
    },
    Payload {
        address: SocketAddr,
        session_id: u64,
        payload: Vec<u8>,
    },
    IngressBeforeTunnel {
        address: SocketAddr,
        session_id: u64,
        payload: Vec<u8>,
    },
    StreamRepair {
        password: String,
        generation_id: u64,
        desired_count: u16,
        sequence: u64,
        missing: Vec<u16>,
        selected_carriers: usize,
        sent_carriers: usize,
    },
    IoCounters(IoCounters),
    /// Card p3-ice-in-channel (plan §3b.2): a key seen on an app that sends no checks, or with its phone's clock off
    IceKey { password: Arc<str>, seen: IceSeen },
    /// Card p3-ice-in-channel: the unknown addresses since the server started, once a minute while the count moves
    IceUnknown(u64),
    /// «С сервера»: a client with no tunnel yet asks the tunnel port for its first TURN logins (Q30), its request opened
    /// by its password's key.
    TurnRequest {
        peer: SocketAddr,
        local_ip: Option<IpAddr>,
        password: Arc<str>,
        request: crate::turn_logins::Request,
        /// It came in the short form, through a DNS question (card p3-dns-question): so does its answer go.
        short: bool,
    },
}

pub struct ProtocolRuntime {
    dataplane: Option<dataplane::DataplaneRuntime<ProtocolCommand>>,
    control_task: tokio::task::JoinHandle<()>,
    status: tokio::sync::watch::Receiver<Option<String>>,
}

impl ProtocolRuntime {
    pub fn status_receiver(&self) -> tokio::sync::watch::Receiver<Option<String>> {
        self.status.clone()
    }

    pub async fn shutdown(mut self) -> Result<()> {
        self.control_task.abort();
        let _ = tokio::time::timeout(Duration::from_millis(500), &mut self.control_task).await;
        if let Some(runtime) = self.dataplane.take() {
            runtime.shutdown()?;
        }
        Ok(())
    }
}

static CREDENTIALS_SNAPSHOT: std::sync::OnceLock<std::sync::Mutex<Arc<CredentialSet>>> =
    std::sync::OnceLock::new();
static EPOCHS_SNAPSHOT: std::sync::OnceLock<std::sync::Mutex<HashMap<String, EpochValue>>> =
    std::sync::OnceLock::new();

fn publish_credentials_snapshot(credentials: &Arc<CredentialSet>) {
    match CREDENTIALS_SNAPSHOT.get() {
        Some(snapshot) => *lock_unpoison(snapshot) = credentials.clone(),
        None => {
            let _ = CREDENTIALS_SNAPSHOT.set(std::sync::Mutex::new(credentials.clone()));
        }
    }
}

fn publish_epochs_snapshot(epochs: HashMap<String, EpochValue>) {
    match EPOCHS_SNAPSHOT.get() {
        Some(snapshot) => *lock_unpoison(snapshot) = epochs,
        None => {
            let _ = EPOCHS_SNAPSHOT.set(std::sync::Mutex::new(epochs));
        }
    }
}

fn latest_engine_state() -> (Arc<CredentialSet>, HashMap<String, EpochValue>) {
    let credentials = CREDENTIALS_SNAPSHOT
        .get()
        .map(|snapshot| lock_unpoison(snapshot).clone())
        .unwrap_or_default();
    let epochs = EPOCHS_SNAPSHOT
        .get()
        .map(|snapshot| lock_unpoison(snapshot).clone())
        .unwrap_or_default();
    (credentials, epochs)
}

pub async fn start(app: Arc<App>) -> Result<ProtocolRuntime> {
    let credentials = build_credentials(&app).await?;
    publish_credentials_snapshot(&credentials);
    publish_epochs_snapshot(HashMap::new());
    let (control_tx, control_rx) = mpsc::channel(CONTROL_EVENT_CAPACITY);
    let engine_factory = {
        let control_tx = control_tx.clone();
        let stream_debug_active = app.stream_debug_active.clone();
        let shared = EngineShared {
            global_up: app.bytes_from_client.clone(),
            global_down: app.bytes_to_client.clone(),
            ended_traffic: app.ended_traffic.clone(),
            ice_lock: app.ice_lock.clone(),
            dtls_only: app.dtls_only.clone(),
            ice_unknown: app.ice_unknown.clone(),
            networks: app.networks.clone(),
        };
        move || {
            let (credentials, epochs) = latest_engine_state();
            ProtocolEngine::new(
                credentials,
                epochs,
                control_tx.clone(),
                stream_debug_active.clone(),
                shared.clone(),
            )
        }
    };
    let runtime = dataplane::spawn(DataplaneConfig::new(app.listen), engine_factory)
        .context("start tokio protocol dataplane")?;
    let status = runtime.status_receiver();
    app.dataplane
        .set(runtime.handle())
        .map_err(|_| anyhow!("dataplane handle already initialized"))?;
    let control_app = app.clone();
    let control_task = tokio::spawn(async move {
        control_loop(control_app, control_rx).await;
    });
    Ok(ProtocolRuntime {
        dataplane: Some(runtime),
        control_task,
        status,
    })
}

pub async fn refresh_credentials(app: &Arc<App>) -> Result<()> {
    let credentials = build_credentials(app).await?;
    publish_credentials_snapshot(&credentials);
    command(app, ProtocolCommand::ReplaceCredentials(credentials))
}

pub const FALLBACK_DNS: &str = "77.88.8.8,77.88.8.1";

pub async fn effective_dns(app: &Arc<App>) -> String {
    let configured = app.dns.read().await.clone();
    let configured_clean = configured.trim();
    if configured_clean.is_empty() {
        FALLBACK_DNS.to_string()
    } else {
        configured_clean.to_string()
    }
}

pub async fn broadcast_tunnel_configuration(app: &Arc<App>) -> Result<usize> {
    let dns = effective_dns(app).await;
    let sessions = app
        .sessions
        .iter()
        .map(|entry| entry.value().clone())
        .collect::<Vec<_>>();
    let mut delivered = 0usize;
    let mut first_error = None;
    for session in sessions {
        let tunnel_ip = *lock_unpoison(&session.tunnel_ip);
        let Some(tunnel_ip) = tunnel_ip else {
            continue;
        };
        let payload = pad_tunconf(&format!(
            "TUNCONF:{}:{}:0:stream-v1",
            Ipv4Addr::from(tunnel_ip),
            dns
        ))
        .into_bytes();
        match command(
            app,
            ProtocolCommand::SendPlain {
                session_id: session.id,
                payload,
            },
        ) {
            Ok(()) => delivered = delivered.saturating_add(1),
            Err(error) => {
                if first_error.is_none() {
                    first_error = Some(error);
                }
            }
        }
    }
    if let Some(error) = first_error {
        return Err(error.context("queue hot tunnel configuration"));
    }
    Ok(delivered)
}

pub fn forget_idle_password_epoch(app: &Arc<App>, password: &str) {
    app.password_epochs.remove_if(password, |_, _| {
        !app.sessions
            .iter()
            .any(|session| session.password == password)
    });
}

pub fn drop_password_sessions(app: &Arc<App>, password: &str) {
    let _ = command(
        app,
        ProtocolCommand::DropPassword {
            password: password.to_owned(),
        },
    );
    let candidates = app
        .sessions
        .iter()
        .filter(|entry| entry.value().password == password)
        .map(|entry| *entry.key())
        .collect::<Vec<_>>();
    for session_id in candidates {
        if let Some((_, session)) = app
            .sessions
            .remove_if(&session_id, |_, current| current.id == session_id)
        {
            session.cancel_token.cancel();
        }
    }
}

/// Card p3-controls-server: «only apps that follow the restrictions» went on: the sessions admitted without the word end, but for the
/// owner's main password's. One whose GETCONF is still being handled (no address yet) is judged there.
pub async fn drop_unfollowing_sessions(app: &Arc<App>) {
    let main = app.db.read().await.main_password.clone();
    let ids: Vec<u64> = app
        .sessions
        .iter()
        .filter(|session| {
            session.password != main && !session.follows.load(Ordering::Acquire) && lock_unpoison(&session.tunnel_ip).is_some()
        })
        .map(|session| session.id)
        .collect();
    for session_id in ids {
        let _ = command(app, ProtocolCommand::DropSession { session_id });
        if let Some((_, removed)) = app.sessions.remove_if(&session_id, |_, current| current.id == session_id) {
            removed.cancel_token.cancel();
        }
    }
}

/// Card p3-controls-server: the owner takes one binding of a key away (the store's change is the caller's, under the db lock): the
/// device's sessions end, and its app, connecting again, is refused for a while (`UNBOUND_REST_SECS`).
pub fn cut_unbound_device(app: &Arc<App>, password: &str, device: u128) {
    evict_device(app, password, DeviceKey::Id(device), "the owner unbound it");
}

/// Card p3-controls-server: [cut_unbound_device] and the store's change with it, for the panels. False: the key has no such binding.
pub async fn unbind_device(app: &Arc<App>, password: &str, device: u128, bound_at: i64) -> bool {
    {
        let mut db = app.db.write().await;
        if !db.unbind_device(password, device, bound_at, now()) {
            return false;
        }
        app.db_persistence.submit(db.clone());
    }
    cut_unbound_device(app, password, device);
    true
}

pub fn drop_all_sessions(app: &Arc<App>) {
    let ids = app
        .sessions
        .iter()
        .map(|entry| entry.value().id)
        .collect::<Vec<_>>();
    for session_id in ids {
        let _ = command(app, ProtocolCommand::DropSession { session_id });
    }
    for entry in app.sessions.iter() {
        entry.value().cancel_token.cancel();
    }
    app.sessions.clear();
}

pub fn notify_panel_restart(app: &Arc<App>) -> Result<()> {
    command(
        app,
        ProtocolCommand::BroadcastPlain {
            payload: PANEL_RESTART_NOTICE.to_vec(),
            sent: None,
        },
    )
}

/// Card p3-server-gone: the server stops (SIGTERM or Ctrl-C: the app's «Перезапустить», an update, `systemctl stop` or
/// `restart`, a clean reboot) — every session hears the restart notice before the dataplane ends, as a restart from the
/// panel says it, so a phone waits for the server at once instead of finding it silent seconds later. Waited for at most
/// [`STOP_NOTICE_WAIT`]; the notice is a priority send, flushed right after its command.
pub async fn notify_stop(app: &Arc<App>) {
    let (sent, queued) = oneshot::channel();
    let payload = PANEL_RESTART_NOTICE.to_vec();
    if command(app, ProtocolCommand::BroadcastPlain { payload, sent: Some(sent) }).is_err() {
        return;
    }
    if tokio::time::timeout(STOP_NOTICE_WAIT, queued).await.is_ok() {
        // the command's flush is a sendmmsg right after the queueing: a moment for it before the dataplane is stopped
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
}

const STOP_NOTICE_WAIT: Duration = Duration::from_millis(500);

pub async fn compact_memory(app: &Arc<App>) -> Result<bool> {
    let (completed, confirmation) = oneshot::channel();
    command(app, ProtocolCommand::CompactMemory { completed })?;
    tokio::time::timeout(Duration::from_secs(3), confirmation)
        .await
        .map_err(|_| anyhow!("dataplane memory compaction timed out"))?
        .map_err(|_| anyhow!("dataplane stopped before memory compaction"))
}

pub(crate) fn command(app: &Arc<App>, command_value: ProtocolCommand) -> Result<()> {
    app.dataplane
        .get()
        .ok_or_else(|| anyhow!("dataplane is not initialized"))?
        .try_send(command_value)
}

async fn db_read<'a>(app: &'a Arc<App>) -> Result<RwLockReadGuard<'a, Database>> {
    tokio::time::timeout(DB_LOCK_TIMEOUT, app.db.read())
        .await
        .map_err(|_| anyhow!("database read lock timed out"))
}

async fn db_write<'a>(app: &'a Arc<App>) -> Result<RwLockWriteGuard<'a, Database>> {
    tokio::time::timeout(DB_LOCK_TIMEOUT, app.db.write())
        .await
        .map_err(|_| anyhow!("database write lock timed out"))
}

async fn build_credentials(app: &Arc<App>) -> Result<Arc<CredentialSet>> {
    let keys_to_derive = {
        let db = db_read(app).await?;
        let mut keys = Vec::new();
        if !db.main_password.is_empty() {
            keys.push(db.main_password.clone());
        }
        for pass in db.passwords.keys() {
            if !pass.is_empty() {
                keys.push(pass.clone());
            }
        }
        keys
    };
    let active_keys: HashSet<&str> = keys_to_derive.iter().map(String::as_str).collect();
    app.derived_keys
        .retain(|k, _| active_keys.contains(k.as_str()));
    let mut entries = Vec::with_capacity(keys_to_derive.len());
    let mut seen = HashSet::new();
    for key_source in keys_to_derive {
        if !seen.insert(key_source.clone()) {
            continue;
        }
        let key = if let Some(existing) = app.derived_keys.get(&key_source) {
            *existing.value()
        } else {
            let key = derive_wrap_key(&key_source)?;
            app.derived_keys.insert(key_source.clone(), key);
            key
        };
        let dtls_keys = crate::dtls::derive_dtls_srtp_deterministic(&key);
        let turn = crate::turn_logins::RequestKey::of(&key_source);
        entries.push(Credential {
            password: Arc::<str>::from(key_source),
            key,
            aes: make_aes_key(&key),
            hmac: make_hmac_key(&key),
            dtls_client_cipher_key: dtls_keys.client_cipher_key,
            dtls_client_aes: make_aes_key(&dtls_keys.client_cipher_key),
            dtls_client_hmac: make_hmac_key(&dtls_keys.client_cipher_key),
            dtls_server_cipher_key: dtls_keys.server_cipher_key,
            binding: crate::dtls::PasswordBinding::new(&key),
            turn,
            ice: crate::ice::IceKey::of(&key),
        });
    }
    Ok(Arc::new(CredentialSet { entries }))
}

struct ProtocolEngine {
    credentials: Arc<CredentialSet>,
    epochs: HashMap<String, EpochValue>,
    sessions: slab::Slab<HotSession>,
    by_peer: HashMap<EndpointKey, usize>,
    by_id: HashMap<u64, usize>,
    routes: RouteTable,
    /// Card p3-networks: read only for a packet to or from an address outside the /24
    networks: crate::networks::Table,
    control_tx: mpsc::Sender<ControlEvent>,
    stream_debug_active: Arc<AtomicBool>,
    global_up: Arc<AtomicU64>,
    global_down: Arc<AtomicU64>,
    ended_traffic: Arc<EndedTraffic>,
    rng: SmallRng,
    setup_scratch: PacketBuffer,
    stale_slots: Vec<usize>,
    started: Instant,
    monotonic_ms: u64,
    wall_now: u64,
    debug_enabled: bool,
    dpi_enabled: bool,
    dpi_sample_counter: u64,
    dpi_last_sample_ms: u64,
    syscalls_enabled: bool,
    io_metrics_enabled: bool,
    setup_budget: usize,
    turn_budget: usize,
    turn_sources: Vec<IpAddr>,
    unauthenticated_setup_logged: bool,
    last_unauthenticated_setup_log_ms: u64,
    uplink_source_drops: u64,
    last_uplink_source_log_ms: u64,
    last_io_counters: IoCounters,
    memory_compact_pending: bool,
    last_memory_compact_ms: u64,
    last_stream_reconcile_ms: u64,
    last_stream_inventory_resync_ms: u64,
    last_session_maintenance_ms: u64,
    stream_inventory_dirty: bool,
    stream_repairs: HashMap<StreamIdentity, StreamRepairRound>,
    stream_inventory: HashMap<StreamIdentity, StreamInventory>,
    stream_actions: Vec<StreamControlAction>,
    stream_missing_scratch: Vec<u16>,
    epoch_sweep_active: HashSet<String>,
    last_epoch_sweep_ms: u64,
    batch_now: Instant,
    dtls_handshakes: HashMap<EndpointKey, (crate::dtls::DtlsServerHandshake, Vec<u8>, u64)>,
    dtls_negotiated: HashMap<EndpointKey, (NegotiatedHandshake, Vec<u8>, u64)>,
    reassembler: crate::wire_protocol::Reassembler,
    next_frag_packet_id: u16,
    /// Card p3-ice-in-channel: the server's own checks' tie-breaker and network id, drawn once a start
    ice_tie_breaker: [u8; 8],
    ice_network_id: u16,
    /// Card p3-ice-in-channel (plan §3b.2): the lock's switch, and its value as the last tick read it
    ice_lock: Arc<AtomicBool>,
    ice_locked: bool,
    /// Card p3-server-panel-fixes: «Только DTLS», and its value as the last tick read it
    dtls_only: Arc<AtomicBool>,
    wrap_refused: bool,
    /// addresses a valid opening check opened, and when (ms) — kept with the lock on or off
    ice_opened: HashMap<SocketAddr, u64>,
    /// the ids of the checks that opened, with when (wall s), oldest first, and the same as a set
    ice_ids: VecDeque<([u8; 12], u64)>,
    ice_id_set: HashSet<[u8; 12]>,
    /// unknown addresses of the last 30 s (each counted once), the count since the server started (outlives a
    /// dataplane restart), and what of it went to the store last
    ice_unknown_seen: HashMap<SocketAddr, u64>,
    ice_unknown: Arc<AtomicU64>,
    ice_unknown_published: u64,
    last_ice_unknown_publish_ms: u64,
    ice_ended: Vec<EndpointKey>,
    /// «clock off» and WRAP events this tick may still send (ICE_KEY_EVENTS_PER_TICK)
    ice_key_budget: usize,
}

struct StreamControlAction {
    carriers: Vec<usize>,
    payload: Vec<u8>,
    repair: Option<StreamRepairLog>,
}

struct StreamRepairLog {
    password: String,
    generation_id: u64,
    desired_count: u16,
    sequence: u64,
    missing: Vec<u16>,
}

#[derive(Clone)]
struct EngineShared {
    global_up: Arc<AtomicU64>,
    global_down: Arc<AtomicU64>,
    ended_traffic: Arc<EndedTraffic>,
    /// Card p3-ice-in-channel: the lock's switch and the unknown count (App's); card p3-server-panel-fixes: «Только DTLS»
    ice_lock: Arc<AtomicBool>,
    dtls_only: Arc<AtomicBool>,
    ice_unknown: Arc<AtomicU64>,
    /// Card p3-networks: what a dataplane made anew starts with
    networks: Arc<crate::networks::Networks>,
}

impl ProtocolEngine {
    fn new(
        credentials: Arc<CredentialSet>,
        epochs: HashMap<String, EpochValue>,
        control_tx: mpsc::Sender<ControlEvent>,
        stream_debug_active: Arc<AtomicBool>,
        shared: EngineShared,
    ) -> Self {
        let wall_now = wall_clock();
        let mut rng = SmallRng::from_entropy();
        let ice_tie_breaker = rng.r#gen::<[u8; 8]>();
        let ice_network_id = rng.gen_range(1..=5);
        let engine = Self {
            credentials,
            epochs,
            sessions: slab::Slab::with_capacity(HOT_TABLE_RESERVE),
            by_peer: HashMap::with_capacity(HOT_TABLE_RESERVE),
            by_id: HashMap::with_capacity(HOT_TABLE_RESERVE),
            routes: RouteTable::new(),
            networks: shared.networks.table(),
            control_tx,
            stream_debug_active,
            global_up: shared.global_up,
            global_down: shared.global_down,
            ended_traffic: shared.ended_traffic,
            rng,
            setup_scratch: PacketBuffer::new(),
            stale_slots: Vec::with_capacity(256),
            started: Instant::now(),
            monotonic_ms: 1,
            wall_now,
            debug_enabled: false,
            dpi_enabled: false,
            dpi_sample_counter: 0,
            dpi_last_sample_ms: 0,
            syscalls_enabled: false,
            io_metrics_enabled: false,
            setup_budget: SETUP_BUDGET_PER_TICK * 2,
            turn_budget: TURN_REQUESTS_PER_TICK,
            turn_sources: Vec::with_capacity(TURN_REQUESTS_PER_TICK),
            unauthenticated_setup_logged: false,
            last_unauthenticated_setup_log_ms: 0,
            uplink_source_drops: 0,
            last_uplink_source_log_ms: 0,
            last_io_counters: IoCounters::default(),
            memory_compact_pending: false,
            last_memory_compact_ms: 0,
            last_stream_reconcile_ms: 0,
            last_stream_inventory_resync_ms: 0,
            last_session_maintenance_ms: 0,
            stream_inventory_dirty: true,
            stream_repairs: HashMap::new(),
            stream_inventory: HashMap::new(),
            stream_actions: Vec::new(),
            stream_missing_scratch: Vec::new(),
            epoch_sweep_active: HashSet::new(),
            last_epoch_sweep_ms: 0,
            batch_now: Instant::now(),
            dtls_handshakes: HashMap::new(),
            dtls_negotiated: HashMap::new(),
            reassembler: crate::wire_protocol::Reassembler::new(),
            next_frag_packet_id: 1,
            ice_tie_breaker,
            ice_network_id,
            ice_locked: shared.ice_lock.load(Ordering::Relaxed),
            ice_lock: shared.ice_lock,
            wrap_refused: shared.dtls_only.load(Ordering::Relaxed),
            dtls_only: shared.dtls_only,
            ice_opened: HashMap::new(),
            ice_ids: VecDeque::new(),
            ice_id_set: HashSet::new(),
            ice_unknown_seen: HashMap::new(),
            ice_unknown: shared.ice_unknown,
            ice_unknown_published: 0,
            last_ice_unknown_publish_ms: 0,
            ice_ended: Vec::new(),
            ice_key_budget: ICE_KEY_EVENTS_PER_TICK,
        };
        engine.publish_session_gauges();
        engine.publish_memory_gauges();
        engine
    }

    fn publish_session_gauges(&self) {
        HOT_SESSION_CAPACITY_GAUGE.fetch_max(self.sessions.capacity() as u64, Ordering::Relaxed);
    }

    fn session_added(&self) {
        ACTIVE_SESSIONS_GAUGE.fetch_add(1, Ordering::Relaxed);
        self.publish_session_gauges();
    }

    fn session_removed(&self) {
        let _ = ACTIVE_SESSIONS_GAUGE.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |value| {
            value.checked_sub(1)
        });
        self.publish_session_gauges();
    }

    fn publish_memory_gauges(&self) {
        ENGINE_EPOCHS_GAUGE.store(self.epochs.len() as u64, Ordering::Relaxed);
        STREAM_REPAIRS_GAUGE.store(self.stream_repairs.len() as u64, Ordering::Relaxed);
        STREAM_INVENTORY_GAUGE.store(self.stream_inventory.len() as u64, Ordering::Relaxed);
    }

    fn publish_epoch_state(&self) {
        publish_epochs_snapshot(self.epochs.clone());
        self.publish_memory_gauges();
    }

    fn compact_memory(&mut self, force: bool) {
        let session_count = self.sessions.len();
        let session_capacity = self.sessions.capacity();
        if !force
            && (session_capacity <= HOT_TABLE_RESERVE
                || session_count.saturating_mul(2) > session_capacity)
        {
            self.memory_compact_pending = false;
            return;
        }
        self.stream_inventory_dirty = true;
        let by_peer = &mut self.by_peer;
        let by_id = &mut self.by_id;
        let routes = &mut self.routes;
        self.sessions.compact(|session, _, new_slot| {
            by_peer.insert(EndpointKey::new(session.peer, session.local_ip), new_slot);
            by_id.insert(session.id, new_slot);
            if let (Some(ip), Some(registration_id)) = (session.tunnel_ip, session.registration_id)
            {
                routes.update_slot(ip, session.id, registration_id, new_slot);
            }
            true
        });
        self.sessions.shrink_to_fit();
        if self.sessions.capacity() < HOT_TABLE_RESERVE {
            self.sessions
                .reserve(HOT_TABLE_RESERVE.saturating_sub(self.sessions.len()));
        }
        self.by_peer.shrink_to(HOT_TABLE_RESERVE.max(session_count));
        self.by_id.shrink_to(HOT_TABLE_RESERVE.max(session_count));
        self.epochs.shrink_to_fit();
        self.stream_repairs.shrink_to_fit();
        self.stream_inventory.shrink_to_fit();
        self.stale_slots.shrink_to(256);
        self.memory_compact_pending = false;
        self.last_memory_compact_ms = self.monotonic_ms;
        self.publish_session_gauges();
        self.publish_memory_gauges();
    }

    fn shrink_stream_bookkeeping(&mut self) {
        const RETAINED_CAPACITY: usize = 32;
        if self.stream_repairs.capacity() > RETAINED_CAPACITY
            && self.stream_repairs.len().saturating_mul(4) < self.stream_repairs.capacity()
        {
            self.stream_repairs
                .shrink_to(RETAINED_CAPACITY.max(self.stream_repairs.len()));
        }
        if self.stream_inventory.capacity() > RETAINED_CAPACITY
            && self.stream_inventory.len().saturating_mul(4) < self.stream_inventory.capacity()
        {
            self.stream_inventory
                .shrink_to(RETAINED_CAPACITY.max(self.stream_inventory.len()));
        }
        if self.stream_actions.capacity() > RETAINED_CAPACITY
            && self.stream_actions.len().saturating_mul(4) < self.stream_actions.capacity()
        {
            self.stream_actions
                .shrink_to(RETAINED_CAPACITY.max(self.stream_actions.len()));
        }
    }

    fn shrink_epoch_bookkeeping(&mut self) {
        const RETAINED_CAPACITY: usize = 32;
        if self.epochs.capacity() > RETAINED_CAPACITY
            && self.epochs.len().saturating_mul(4) < self.epochs.capacity()
        {
            self.epochs
                .shrink_to(RETAINED_CAPACITY.max(self.epochs.len()));
        }
        if self.epoch_sweep_active.capacity() > RETAINED_CAPACITY
            && self.epoch_sweep_active.len().saturating_mul(4) < self.epoch_sweep_active.capacity()
        {
            self.epoch_sweep_active
                .shrink_to(RETAINED_CAPACITY.max(self.epoch_sweep_active.len()));
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn create_legacy_session(
        &mut self,
        peer: SocketAddr,
        local_ip: Option<IpAddr>,
        password: Arc<str>,
        device: DeviceKey,
        key: [u8; 32],
        payload_type: u8,
        is_srtp: bool,
        generation_id: u64,
        session_salt: &str,
        replay_first: Option<(u32, u16)>,
        out_key: Option<[u8; 32]>,
        words: GetconfWords,
    ) -> usize {
        let endpoint_key = EndpointKey::new(peer, local_ip);
        if let Some(old_slot) = self.by_peer.get(&endpoint_key).copied() {
            self.remove_slot_with_reason(old_slot, "peer-replaced");
        }
        let id = SESSION_ID_COUNTER.fetch_add(1, Ordering::Relaxed);
        let mut session = HotSession::legacy(
            id,
            peer,
            local_ip,
            password,
            device,
            key,
            payload_type,
            is_srtp,
            generation_id,
            session_salt,
            self.stream_debug_active.clone(),
            self.monotonic_ms,
            self.wall_now,
            out_key,
        );
        session.apart = words.rtp;
        if let Some((ssrc, seq)) = replay_first {
            let _ = session.window(ssrc).accept(seq);
        }
        session.call = words.call.then(crate::call_shape::CallState::new);
        let slot = self.sessions.insert(session);
        self.by_peer.insert(endpoint_key, slot);
        self.by_id.insert(id, slot);
        self.stream_inventory_dirty = true;
        self.session_added();
        slot
    }

    fn publish_created_session(&self, session: &HotSession, payload: Vec<u8>) {
        let _ = self
            .control_tx
            .try_send(ControlEvent::SessionCreated(session.cold.public.clone()));
        let _ = self.control_tx.try_send(ControlEvent::Payload {
            address: session.peer,
            session_id: session.id,
            payload,
        });
    }

    fn place_new_session(&mut self, slot: usize, payload: Vec<u8>) {
        let Some(session) = self.sessions.get(slot) else {
            return;
        };
        self.publish_created_session(session, payload);
    }

    fn remove_slot_with_reason(&mut self, slot: usize, reason: &'static str) {
        if !self.sessions.contains(slot) {
            return;
        }
        let mut session = self.sessions.remove(slot);
        self.memory_compact_pending = true;
        self.stream_inventory_dirty = true;
        self.session_removed();
        session.publish_counters(
            &self.global_up,
            &self.global_down,
            self.wall_now,
            self.debug_enabled,
        );
        self.ended_traffic.add(&session.cold.public);
        self.by_peer
            .remove(&EndpointKey::new(session.peer, session.local_ip));
        self.by_id.remove(&session.id);
        if let (Some(ip), Some(registration_id)) = (session.tunnel_ip, session.registration_id) {
            let removed_active_route = self.routes.unregister(ip, registration_id);
            if removed_active_route {
                let worker_id = session.cold.public.worker_id.load(Ordering::Acquire);
                let fallback = self
                    .sessions
                    .iter()
                    .filter(|(_, candidate)| {
                        candidate.tunnel_ip == Some(ip)
                            && candidate.registration_id.is_some()
                            && candidate.cold.password == session.cold.password
                            && candidate.cold.generation_id == session.cold.generation_id
                            && candidate.cold.session_salt == session.cold.session_salt
                            && candidate.cold.public.worker_id.load(Ordering::Acquire) == worker_id
                    })
                    .max_by_key(|(_, candidate)| candidate.id)
                    .map(|(candidate_slot, candidate)| {
                        (
                            candidate_slot,
                            candidate.id,
                            candidate.registration_id.unwrap_or_default(),
                            candidate.cold.public.clone(),
                        )
                    });
                if let Some((fallback_slot, fallback_id, fallback_registration, public)) = fallback
                    && let Ok(worker_id) = u16::try_from(worker_id)
                {
                    self.routes.register(
                        ip,
                        fallback_id,
                        fallback_registration,
                        worker_id,
                        fallback_slot,
                    );
                    public.has_tunnel.store(true, Ordering::Release);
                }
            }
        }
        session
            .cold
            .public
            .has_tunnel
            .store(false, Ordering::Release);
        session.cold.public.cancel_token.cancel();
        let _ = self.control_tx.try_send(ControlEvent::SessionClosed {
            address: session.peer,
            session_id: session.id,
            reason,
        });
    }

    /// The password whose request key opens `packet`, and the request, if it is one made within its window.
    fn open_turn_request(&self, packet: &[u8]) -> Option<(Arc<str>, crate::turn_logins::Request)> {
        self.credentials.entries.iter().find_map(|credential| {
            crate::turn_logins::open_request(packet, &credential.turn, self.wall_now)
                .map(|request| (credential.password.clone(), request))
        })
    }

    /// [`Self::open_turn_request`] of the short form.
    fn open_short_turn_request(&self, packet: &[u8]) -> Option<(Arc<str>, crate::turn_logins::Request)> {
        self.credentials.entries.iter().find_map(|credential| {
            crate::turn_logins::open_short_request(packet, &credential.turn, self.wall_now)
                .map(|request| (credential.password.clone(), request))
        })
    }

    fn handle_unknown_legacy(&mut self, peer: SocketAddr, local_ip: Option<IpAddr>, wire: &[u8]) {
        if self.sessions.len() >= MAX_ACTIVE_SESSIONS
            || wire.len() > PACKET_CAPACITY
            || self.setup_budget == 0
        {
            return;
        }
        self.setup_budget -= 1;
        let mut found = None;
        let endpoint_key = EndpointKey::new(peer, local_ip);
        let dtls_entry = self
            .dtls_negotiated
            .get(&endpoint_key)
            .or_else(|| {
                if local_ip.is_some() {
                    self.dtls_negotiated.get(&EndpointKey::new(peer, None))
                } else {
                    None
                }
            })
            .map(|(negotiated, _, ms)| (negotiated.keys, *ms));
        // D2: how the session's keys came — Some(true) bound to its password, Some(false) the handshake's own (an old
        // client), None with no handshake (WRAP)
        let mut bound = None;
        // an old client (2.5.x, csq-socks's 2.5.3 core) sends under the handshake's own keys: one try, first
        if let Some((dtls_keys, _)) = dtls_entry
            && self.setup_scratch.copy_from(wire)
        {
            let aes = make_aes_key(&dtls_keys.client_cipher_key);
            let hmac = make_hmac_key(&dtls_keys.client_cipher_key);
            let decoded = {
                let packet = self.setup_scratch.as_mut_slice();
                unwrap_legacy_in_place(&aes, &hmac, packet, None, self.syscalls_enabled)
            };
            if let Ok(decoded) = decoded {
                let plain = decoded.range.get(self.setup_scratch.as_slice());
                if let Some((password, generation_id, session_salt, device)) = parse_getconf_identity(plain)
                {
                    let matched = self
                        .credentials
                        .entries
                        .iter()
                        .find(|c| c.password.as_ref() == password);
                    if let Some(credential) = matched {
                        found = Some((
                            credential.password.clone(),
                            dtls_keys.client_cipher_key,
                            decoded,
                            generation_id,
                            session_salt.to_owned(),
                            device,
                            plain.to_vec(),
                            Some(dtls_keys.server_cipher_key),
                        ));
                        bound = Some(false);
                    }
                }
            }
        }
        // a new client sends under its password's keys bound to this handshake (dtls::PasswordBinding): the server does
        // not know the password before GETCONF, so each password's are tried, as the WRAP keys below are
        if found.is_none()
            && let Some((dtls_keys, _)) = dtls_entry
        {
            for credential in &self.credentials.entries {
                if !self.setup_scratch.copy_from(wire) {
                    return;
                }
                let client_key = credential.binding.client_key(&dtls_keys);
                let decoded = {
                    let packet = self.setup_scratch.as_mut_slice();
                    unwrap_legacy_in_place(
                        &make_aes_key(&client_key),
                        &make_hmac_key(&client_key),
                        packet,
                        None,
                        self.syscalls_enabled,
                    )
                };
                let Ok(decoded) = decoded else {
                    continue;
                };
                let plain = decoded.range.get(self.setup_scratch.as_slice());
                let Some((password, generation_id, session_salt, device)) = parse_getconf_identity(plain)
                else {
                    continue;
                };
                if credential.password.as_ref() != password {
                    continue;
                }
                found = Some((
                    credential.password.clone(),
                    client_key,
                    decoded,
                    generation_id,
                    session_salt.to_owned(),
                    device,
                    plain.to_vec(),
                    Some(credential.binding.server_key(&dtls_keys)),
                ));
                bound = Some(true);
                break;
            }
        }
        if found.is_none() {
            for credential in &self.credentials.entries {
                if !self.setup_scratch.copy_from(wire) {
                    return;
                }
                let decoded = {
                    let packet = self.setup_scratch.as_mut_slice();
                    unwrap_legacy_in_place(
                        &credential.dtls_client_aes,
                        &credential.dtls_client_hmac,
                        packet,
                        None,
                        self.syscalls_enabled,
                    )
                };
                let Ok(decoded) = decoded else {
                    continue;
                };
                let plain = decoded.range.get(self.setup_scratch.as_slice());
                let Some((password, generation_id, session_salt, device)) = parse_getconf_identity(plain)
                else {
                    continue;
                };
                if credential.password.as_ref() != password {
                    continue;
                }
                found = Some((
                    credential.password.clone(),
                    credential.dtls_client_cipher_key,
                    decoded,
                    generation_id,
                    session_salt.to_owned(),
                    device,
                    plain.to_vec(),
                    Some(credential.dtls_server_cipher_key),
                ));
                break;
            }
        }
        if found.is_none() {
            for credential in &self.credentials.entries {
                if !self.setup_scratch.copy_from(wire) {
                    return;
                }
                let decoded = {
                    let packet = self.setup_scratch.as_mut_slice();
                    unwrap_legacy_in_place(
                        &credential.aes,
                        &credential.hmac,
                        packet,
                        None,
                        self.syscalls_enabled,
                    )
                };
                let Ok(decoded) = decoded else {
                    continue;
                };
                let plain = decoded.range.get(self.setup_scratch.as_slice());
                let Some((password, generation_id, session_salt, device)) = parse_getconf_identity(plain)
                else {
                    continue;
                };
                if credential.password.as_ref() != password {
                    continue;
                }
                found = Some((
                    credential.password.clone(),
                    credential.key,
                    decoded,
                    generation_id,
                    session_salt.to_owned(),
                    device,
                    plain.to_vec(),
                    None,
                ));
                break;
            }
        }
        let Some((password, key, decoded, generation_id, session_salt, device, plain, out_key)) = found
        else {
            self.report_unauthenticated_setup(peer, wire.len());
            return;
        };
        // card p3-server-panel-fixes: a WRAP session — no handshake behind its keys — names its key for «Только DTLS»'s
        // list, and for the lock's too when its app sends no checks (it could not pass the lock on DTLS either); while the
        // switch is on it is not made and nothing answers (the operator, 2026-12-15: «Stay silent»: a recorded WRAP start
        // sent again must not show what this server is)
        let wrap = bound.is_none().then(|| (password.clone(), !getconf_ice(&plain)));
        if let Some((password, old_app)) = &wrap
            && self.wrap_refused
        {
            self.note_wrap(password.clone(), *old_app);
            return;
        }
        // card p3-ice-in-channel: a session on a handshake's keys is DTLS's, the one the lock gates
        let old_app = (bound.is_some() && !getconf_ice(&plain)).then(|| password.clone());
        let slot = self.create_legacy_session(
            peer,
            local_ip,
            password,
            device,
            key,
            decoded.payload_type,
            decoded.is_srtp,
            generation_id,
            &session_salt,
            Some((decoded.ssrc, decoded.seq)),
            out_key,
            getconf_words(&plain),
        );
        if let Some(bound) = bound {
            log_session_keys(peer, bound);
        }
        let record_dpi = should_record_dpi(
            self.dpi_enabled,
            self.monotonic_ms,
            &mut self.dpi_sample_counter,
            &mut self.dpi_last_sample_ms,
            &plain,
        );
        let Some(session) = self.sessions.get(slot) else {
            return;
        };
        if record_dpi {
            record_packet_dpi(
                "INBOUND",
                &peer.to_string(),
                "TUN-Server",
                decoded.payload_type,
                decoded.seq as u64,
                &plain,
                wire.len(),
                &session.cold.password,
                session.cold.generation_id,
                &session.cold.session_salt,
            );
        }
        self.place_new_session(slot, plain);
        if let Some(password) = old_app {
            self.note_old_app(password);
        }
        // after the session's own events, as an old app's DTLS session
        if let Some((password, old_app)) = wrap {
            self.note_wrap(password, old_app);
        }
    }

    fn record_uplink_source_drop(&mut self, slot: usize) {
        self.uplink_source_drops = self.uplink_source_drops.saturating_add(1);
        let elapsed = self
            .monotonic_ms
            .saturating_sub(self.last_uplink_source_log_ms);
        if self.uplink_source_drops > 1 && elapsed < UNAUTHENTICATED_SETUP_LOG_INTERVAL_MS {
            return;
        }
        self.last_uplink_source_log_ms = self.monotonic_ms;
        let peer = self
            .sessions
            .get(slot)
            .map(|session| session.peer.to_string())
            .unwrap_or_default();
        eprintln!(
            "[CSQTT] dropped uplink IPv4 packet from {peer}: source address is neither the session tunnel IP nor one of its networks towards the tunnel (total {})",
            self.uplink_source_drops
        );
    }

    fn report_unauthenticated_setup(&mut self, peer: SocketAddr, wire_len: usize) {
        if self.unauthenticated_setup_logged
            && self
                .monotonic_ms
                .saturating_sub(self.last_unauthenticated_setup_log_ms)
                < UNAUTHENTICATED_SETUP_LOG_INTERVAL_MS
        {
            return;
        }
        self.unauthenticated_setup_logged = true;
        self.last_unauthenticated_setup_log_ms = self.monotonic_ms;
        eprintln!(
            "[CSQTT] UDP setup from {peer} rejected ({wire_len} bytes): no active credential could decrypt or accept GETCONF"
        );
    }

    /// Card p3-ice-in-channel (plan §3.6): a client's check. From an address with a session, the session's password is
    /// known: its pair (made at the first valid check, again when the run's ufrag changes) verifies it, it is answered
    /// and counts as the session's inbound, and the server's own check may follow. From a new address — the stream's
    /// opening — [`Self::open_by_check`]. Anything that does not verify gets nothing: a scanner learns nothing, and a
    /// spoofed source draws less than it sends (an answer is 64 bytes, a check 104). The client's answer to the server's
    /// own check needs nothing.
    fn handle_stun(
        &mut self,
        peer: SocketAddr,
        local_ip: Option<IpAddr>,
        packet: &[u8],
        sink: &mut impl PacketOutput,
    ) {
        let Some(slot) = self.session_at(EndpointKey::new(peer, local_ip)) else {
            self.open_by_check(peer, local_ip, packet, sink);
            return;
        };
        let Some(message) = crate::ice::Message::parse(packet) else {
            return;
        };
        if message.kind != crate::ice::BINDING_REQUEST || !message.is_controlling() {
            return;
        }
        let Some((s, c)) = message.ufrags() else {
            return;
        };
        let Ok(c) = <[u8; crate::ice::UFRAG_LEN]>::try_from(c) else {
            return;
        };
        let look = crate::ice::Look::of_check(&message);
        {
            let pair = match self.sessions[slot].ice.as_deref() {
                Some(state) if state.pair.c == c && state.pair.s() == s => Some(state.pair),
                _ => {
                    let password = &self.sessions[slot].cold.password;
                    self.credentials
                        .entries
                        .iter()
                        .find(|credential| credential.password == *password)
                        .and_then(|credential| credential.ice.pair_of(&c, s))
                }
            };
            let Some(pair) = pair.filter(|pair| message.verify(&pair.ps)) else {
                return;
            };
            let now = self.monotonic_ms;
            let session = &mut self.sessions[slot];
            session.last_inbound_ms = now;
            match session.ice.as_deref_mut() {
                Some(state) if state.pair == pair => {
                    state.client_ms = now;
                    // Dion's SFU checks right behind each answer to the browser's check (M1)
                    if state.look == crate::ice::Look::Dion {
                        state.own_due_ms = now;
                    }
                }
                _ => session.ice = Some(Box::new(SessionIce { pair, look, client_ms: now, own_due_ms: now })),
            }
            send_stun(sink, peer, local_ip, &crate::ice::answer(&message.transaction, peer, &pair.ps));
            self.own_check(slot, sink);
        }
    }

    /// The live session at `key`, or at its address with no local address (as `handle_dtls` looks).
    fn session_at(&self, key: EndpointKey) -> Option<usize> {
        self.by_peer
            .get(&key)
            .copied()
            .or_else(|| key.local_ip.and_then(|_| self.by_peer.get(&EndpointKey::new(key.peer, None)).copied()))
            .filter(|slot| self.sessions.contains(*slot))
    }

    /// Card p3-ice-in-channel (plan §3.6, §3b.2): a STUN message from an address with no session — a stream's opening
    /// check. One of the tick's setup slots, as any stranger's datagram, then each password whose ufrag for the check's
    /// `C` is its `S` (one HMAC a password) and its pwd. A valid check opens the address for 30 s: with the lock off on
    /// its MESSAGE-INTEGRITY alone, with it on only when its minute is within 10 of the server's and its id never opened
    /// before; one that opens is answered. A valid check whose minute is stale marks its key «clock off», lock on or
    /// off. Anything that does not open — a stranger's Binding, a check under no password or tampered with, under the
    /// lock a stale or replayed one — gets nothing, and its address counts unknown.
    fn open_by_check(&mut self, peer: SocketAddr, local_ip: Option<IpAddr>, packet: &[u8], sink: &mut impl PacketOutput) {
        if self.setup_budget == 0 {
            return;
        }
        self.setup_budget -= 1;
        match self.opening_answer(peer, packet) {
            Some(answer) => send_stun(sink, peer, local_ip, &answer),
            None => self.note_unknown(peer),
        }
    }

    fn opening_answer(&mut self, peer: SocketAddr, packet: &[u8]) -> Option<Vec<u8>> {
        let message = crate::ice::Message::parse(packet)?;
        if message.kind != crate::ice::BINDING_REQUEST || !message.is_controlling() {
            return None;
        }
        let (s, c) = message.ufrags()?;
        let c = <[u8; crate::ice::UFRAG_LEN]>::try_from(c).ok()?;
        let now_slot = u32::try_from(self.wall_now / 60).unwrap_or(u32::MAX);
        let (password, slot, pair) = self.credentials.entries.iter().find_map(|credential| {
            let pair = credential.ice.pair_of(&c, s).filter(|pair| message.verify(&pair.ps))?;
            Some((credential.password.clone(), credential.ice.slot_of(&message.transaction, now_slot), pair))
        })?;
        let fresh = slot.is_some_and(|slot| crate::ice::fresh(slot, now_slot));
        let reused = self.ice_id_set.contains(&message.transaction);
        // a stale minute names the key «clock off» — not an id that opened before (a capture replayed later, the review's
        // F3), and a few a tick
        if !fresh && !reused && self.ice_key_budget > 0 {
            self.ice_key_budget -= 1;
            let _ = self.control_tx.try_send(ControlEvent::IceKey { password, seen: IceSeen::ClockOff });
        }
        if self.ice_locked && (!fresh || reused) {
            return None;
        }
        if fresh && !reused {
            if self.ice_ids.len() >= ICE_ID_LIMIT
                && let Some((oldest, _)) = self.ice_ids.pop_front()
            {
                self.ice_id_set.remove(&oldest);
            }
            self.ice_ids.push_back((message.transaction, self.wall_now));
            self.ice_id_set.insert(message.transaction);
        }
        if self.ice_opened.len() < ICE_ADDRESS_LIMIT || self.ice_opened.contains_key(&peer) {
            self.ice_opened.insert(peer, self.monotonic_ms);
        }
        Some(crate::ice::answer(&message.transaction, peer, &pair.ps))
    }

    /// Card p3-ice-in-channel (plan §3b.2): an address no key could be tied to, counted once while it is remembered.
    fn note_unknown(&mut self, peer: SocketAddr) {
        if self.ice_unknown_seen.len() >= ICE_ADDRESS_LIMIT || self.ice_unknown_seen.contains_key(&peer) {
            return;
        }
        self.ice_unknown_seen.insert(peer, self.monotonic_ms);
        self.ice_unknown.fetch_add(1, Ordering::Relaxed);
    }

    /// Card p3-ice-in-channel (plan §3b.2), once a second: a handshake that ended with no session from an address no
    /// check opened counts it unknown (a scanner, or an old app's failed start); opened and unknown addresses go after
    /// 30 s, opening ids after 20 minutes; the count goes to the store once a minute while it moves. `ended`: the
    /// handshake entries just pruned — a handshake is kept under its local address and with none, so one address's
    /// entries are taken together, under the key that has one.
    fn ice_maintenance(&mut self, ended: &mut Vec<EndpointKey>) {
        ended.sort_unstable_by_key(|key| key.peer);
        ended.dedup_by(|later, kept| {
            if later.peer != kept.peer {
                return false;
            }
            kept.local_ip = kept.local_ip.or(later.local_ip);
            true
        });
        for key in ended.drain(..) {
            if !self.ice_admits(key) {
                self.note_unknown(key.peer);
            }
        }
        let now = self.monotonic_ms;
        self.ice_opened.retain(|_, at| now.saturating_sub(*at) <= ICE_OPENED_MS);
        self.ice_unknown_seen.retain(|_, at| now.saturating_sub(*at) <= ICE_OPENED_MS);
        while let Some((id, at)) = self.ice_ids.front()
            && self.wall_now.saturating_sub(*at) > ICE_ID_SECS
        {
            self.ice_id_set.remove(id);
            self.ice_ids.pop_front();
        }
        let count = self.ice_unknown.load(Ordering::Relaxed);
        if count != self.ice_unknown_published
            && now.saturating_sub(self.last_ice_unknown_publish_ms) >= ICE_UNKNOWN_PUBLISH_MS
            && self.control_tx.try_send(ControlEvent::IceUnknown(count)).is_ok()
        {
            self.ice_unknown_published = count;
            self.last_ice_unknown_publish_ms = now;
        }
    }

    /// Card p3-ice-in-channel (plan §3b.1): whether a handshake may start from `key` under the lock — its address opened
    /// by a check in the last 30 s, or holding a session (its own relay allocation starting a stream again).
    fn ice_admits(&self, key: EndpointKey) -> bool {
        self.ice_opened.contains_key(&key.peer) || self.session_at(key).is_some()
    }

    /// Card p3-ice-in-channel (plan §3b.2): a DTLS session made by a GETCONF without `i1` — an app that sends no checks,
    /// which the lock would cut — goes to the control thread for the panel's list (it writes a key once an hour).
    fn note_old_app(&self, password: Arc<str>) {
        let _ = self.control_tx.try_send(ControlEvent::IceKey { password, seen: IceSeen::OldApp });
    }

    /// Card p3-server-panel-fixes: a WRAP GETCONF's key (and, from an app without checks, its «old app»), within the tick's
    /// event budget — a refused start comes again at every try of every stream, and makes no session to stop it.
    fn note_wrap(&mut self, password: Arc<str>, old_app: bool) {
        for seen in [Some(IceSeen::Wrap), old_app.then_some(IceSeen::OldApp)].into_iter().flatten() {
            if self.ice_key_budget == 0 {
                return;
            }
            self.ice_key_budget -= 1;
            let _ = self.control_tx.try_send(ControlEvent::IceKey { password: password.clone(), seen });
        }
    }

    /// Card p3-ice-in-channel (plan §3.5): the server's own consent check to a session whose client checked within the
    /// last 6 s, its look's gap after the server's last (VK's app 2.3–2.7 s, a browser 2.62–2.69 s, Dion's SFU ~2 s, and
    /// the SFU's also right behind each answer) — sent on the session's first inbound packet past that time (a valid
    /// check of the client's included), so no timer a session is kept. Its first goes right behind the answer to the
    /// session's first check, as the controlled side's triggered check.
    #[inline]
    fn own_check(&mut self, slot: usize, sink: &mut impl PacketOutput) {
        let now = self.monotonic_ms;
        let Some(session) = self.sessions.get_mut(slot) else {
            return;
        };
        let Some(state) = session.ice.as_deref_mut() else {
            return;
        };
        if now < state.own_due_ms || now.saturating_sub(state.client_ms) > CONSENT_HEARD_MS {
            return;
        }
        let (from, to) = state.look.server_consent_ms();
        state.own_due_ms = now + self.rng.gen_range(from..=to);
        let id = crate::ice::drawn_transaction(&self.rng.r#gen::<[u8; 12]>());
        let check = crate::ice::server_check(&state.pair, &id, &self.ice_tie_breaker, self.ice_network_id, state.look);
        let (peer, local_ip) = (session.peer, session.local_ip);
        send_stun(sink, peer, local_ip, &check);
    }

    fn handle_dtls(
        &mut self,
        peer: SocketAddr,
        local_ip: Option<IpAddr>,
        packet: &[u8],
        sink: &mut impl PacketOutput,
    ) {
        let (is_channel, payload) = if packet.len() >= 4 && packet[0] & 0xc0 == 0x40 {
            let length = u16::from_be_bytes([packet[2], packet[3]]) as usize;
            if length <= packet.len() - 4 {
                (true, &packet[4..4 + length])
            } else {
                (true, &packet[4..])
            }
        } else {
            (false, packet)
        };
        let endpoint_key = EndpointKey::new(peer, local_ip);
        let fallback_key = local_ip.map(|_| EndpointKey::new(peer, None));
        let mut entry_key = None;
        if self.dtls_handshakes.contains_key(&endpoint_key) {
            entry_key = Some(endpoint_key);
        } else if let Some(fb) = fallback_key
            && self.dtls_handshakes.contains_key(&fb)
        {
            entry_key = Some(fb);
        }
        if let Some(key) = entry_key {
            let outcome = match self.dtls_handshakes.get_mut(&key) {
                Some(entry) => {
                    entry.2 = self.monotonic_ms;
                    entry.0.handle_datagram(payload)
                }
                None => return,
            };

            let flight = match outcome {
                Ok(flight) => flight,

                Err(error) => {
                    eprintln!(
                        "[CSQTT] DTLS: рукопожатие с {peer} отклонено ({error}), сбрасываем состояние"
                    );
                    self.dtls_handshakes.remove(&key);
                    return;
                }
            };

            let Some((mut handshake, _, _)) = self.dtls_handshakes.remove(&key) else {
                return;
            };
            let srtp_keys = handshake.srtp_keys().copied();
            let ready = handshake.is_connected() && srtp_keys.is_some();
            let client_app_data = handshake.take_application_data().into_iter().next();

            if let Some(flight) = flight.as_ref() {
                eprintln!(
                    "[CSQTT] DTLS: полёт → {peer} ({} байт, {}), состояние {}",
                    flight.len(),
                    if is_channel { "ChannelData" } else { "UDP" },
                    dtls_state_label(handshake.state())
                );
                self.send_dtls_flight(peer, local_ip, is_channel, flight, sink);
            }

            if !ready {
                insert_bounded_endpoint(
                    &mut self.dtls_handshakes,
                    key,
                    (handshake, flight.unwrap_or_default(), self.monotonic_ms),
                );
                return;
            }

            let client_key_exchange = handshake.client_key_exchange().map(<[u8]>::to_vec);
            let (Some(dtls_keys), Some(client_random), Some(client_key_exchange)) =
                (srtp_keys, handshake.client_random, client_key_exchange)
            else {
                insert_bounded_endpoint(
                    &mut self.dtls_handshakes,
                    key,
                    (handshake, flight.unwrap_or_default(), self.monotonic_ms),
                );
                return;
            };
            let negotiated = NegotiatedHandshake {
                keys: dtls_keys,
                client_random,
                client_key_exchange,
            };
            let flight2 = flight.unwrap_or_default();
            insert_bounded_endpoint(
                &mut self.dtls_negotiated,
                endpoint_key,
                (negotiated.clone(), flight2.clone(), self.monotonic_ms),
            );
            if let Some(fb) = fallback_key {
                insert_bounded_endpoint(
                    &mut self.dtls_negotiated,
                    fb,
                    (negotiated, flight2, self.monotonic_ms),
                );
            }
            if let Some(app_data) = client_app_data {
                match parse_getconf_identity(&app_data) {
                    Some((password, generation_id, session_salt, device))
                        if self.credentials.contains_password(password) =>
                    {
                        eprintln!(
                            "[CSQTT] DTLS: рукопожатие с {peer} завершено, SRTP-ключи согласованы, GETCONF {} байт внутри DTLS",
                            app_data.len()
                        );
                        let password: Arc<str> = Arc::from(password);
                        let old_app = (!getconf_ice(&app_data)).then(|| password.clone());
                        let slot = self.create_legacy_session(
                            peer,
                            local_ip,
                            password,
                            device,
                            dtls_keys.client_cipher_key,
                            111,
                            true,
                            generation_id,
                            session_salt,
                            None,
                            Some(dtls_keys.server_cipher_key),
                            getconf_words(&app_data),
                        );
                        log_session_keys(peer, false);
                        if let Some(session) = self.sessions.get(slot) {
                            self.publish_created_session(session, app_data);
                        }
                        if let Some(password) = old_app {
                            self.note_old_app(password);
                        }
                    }
                    _ => {
                        eprintln!(
                            "[CSQTT] DTLS: рукопожатие с {peer} завершено, но GETCONF не распознан"
                        );
                        self.report_unauthenticated_setup(peer, packet.len());
                    }
                }
            } else if ready {
                eprintln!(
                    "[CSQTT] DTLS: рукопожатие с {peer} завершено, SRTP-ключи согласованы, ожидаем GETCONF по SRTP"
                );
            }
            return;
        }

        let cached_entry = self
            .dtls_negotiated
            .get(&endpoint_key)
            .or_else(|| fallback_key.and_then(|fb| self.dtls_negotiated.get(&fb)));
        if let Some((negotiated, cached_flight2, _)) = cached_entry {
            match crate::dtls::extract_client_hello_random(payload) {
                // the hello of the handshake that ended, again: a resend that crossed the handshake's end (sent before
                // its answer came, or reordered on the way) — the keys stay, where the hello removed them and the
                // stream's GETCONF found none; and nothing is sent: the client had the server's flight, its Finished came
                Some(random) if random == negotiated.client_random => return,
                // another hello: a new handshake on the endpoint (a stream started again on the same relay address)
                Some(_) => {
                    self.dtls_negotiated.remove(&endpoint_key);
                    if let Some(fb) = fallback_key {
                        self.dtls_negotiated.remove(&fb);
                    }
                }
                // the client's flight again (the server's Finished did not reach it) gets the cached answer, nothing else
                // on the endpoint does — one byte of 20–63 drew the ~75-byte answer
                None => {
                    if crate::dtls::carries_handshake_record(payload, &negotiated.client_key_exchange) {
                        self.send_dtls_flight(peer, local_ip, is_channel, cached_flight2, sink);
                    }
                    return;
                }
            }
        }

        // card p3-ice-in-channel (plan §3b.1, the operator's «Stay silent»): under the lock a handshake starts only from an
        // address a fresh check opened, or one holding a session — before the setup budget and the «full» alert, so a
        // scanner's hello gets nothing at all; one map lookup a new hello, nothing on the data path
        if self.ice_locked && !self.ice_admits(endpoint_key) {
            self.note_unknown(peer);
            return;
        }
        let full = self.sessions.len() >= MAX_ACTIVE_SESSIONS;
        if full || self.setup_budget == 0 {
            eprintln!(
                "[CSQTT] DTLS: ClientHello от {peer} отброшен (сессий {}, бюджет настройки {})",
                self.sessions.len(),
                self.setup_budget
            );
        }
        // the tick's setup budget spent: a passing refusal, which the client's next resend gets past — nothing is sent
        if self.setup_budget == 0 {
            return;
        }
        self.setup_budget -= 1;
        if full {
            // a full server refuses for as long as it stays full: a hello gets a fatal alert (15 bytes), so the client
            // ends its handshake at once and waits its long retry, where it heard nothing, gave up after 4 s and took a
            // new allocation every ~8 s; within the tick's setup budget, as any answer on this path
            if crate::dtls::is_client_hello(payload) {
                let alert = crate::dtls::fatal_alert(crate::dtls::ALERT_INTERNAL_ERROR);
                self.send_dtls_flight(peer, local_ip, is_channel, &alert, sink);
            }
            return;
        }

        let Ok(mut handshake) = crate::dtls::DtlsServerHandshake::new() else {
            eprintln!("[CSQTT] DTLS: не удалось создать сертификат для {peer}");
            return;
        };
        match handshake.handle_datagram(payload) {
            Ok(Some(flight)) => {
                self.send_dtls_flight(peer, local_ip, is_channel, &flight, sink);
                insert_bounded_endpoint(
                    &mut self.dtls_handshakes,
                    endpoint_key,
                    (handshake, flight, self.monotonic_ms),
                );
            }
            Ok(None) => eprintln!("[CSQTT] DTLS: ClientHello от {peer} без ответа"),
            Err(error) => {
                eprintln!("[CSQTT] DTLS: ClientHello от {peer} отвергнут ({error})");
                // a hello the server will not take is refused for good: a fatal alert, as for a full server
                if crate::dtls::is_client_hello(payload) {
                    let alert = crate::dtls::fatal_alert(crate::dtls::ALERT_HANDSHAKE_FAILURE);
                    self.send_dtls_flight(peer, local_ip, is_channel, &alert, sink);
                }
            }
        }
    }

    fn send_dtls_flight(
        &self,
        peer: SocketAddr,
        local_ip: Option<IpAddr>,
        is_channel: bool,
        flight: &[u8],
        sink: &mut impl PacketOutput,
    ) {
        sink.send_udp_prioritized(peer, local_ip, false, true, |output| {
            if is_channel {
                let channel = 0x4000u16;
                let payload_len = flight.len();
                let pad = (4 - (payload_len % 4)) % 4;
                let total = 4 + payload_len + pad;
                let storage = output.storage_mut();
                if total > storage.len() {
                    return false;
                }
                storage[..2].copy_from_slice(&channel.to_be_bytes());
                storage[2..4].copy_from_slice(&(payload_len as u16).to_be_bytes());
                storage[4..4 + payload_len].copy_from_slice(flight);
                if pad > 0 {
                    storage[4 + payload_len..total].fill(0);
                }
                output.set_len(total)
            } else {
                output.copy_from(flight)
            }
        });
        sink.request_udp_flush();
    }

    fn handle_existing(
        &mut self,
        slot: usize,
        local_ip: Option<IpAddr>,
        packet: &mut [u8],
        sink: &mut impl PacketOutput,
    ) -> bool {
        if !self.sessions.contains(slot) {
            return false;
        }
        let decoded = {
            let session = &mut self.sessions[slot];
            unwrap_legacy_in_place(
                &session.aes,
                &session.hmac,
                packet,
                Some(session.is_srtp),
                self.syscalls_enabled,
            )
            .ok()
        };
        let Some(decoded) = decoded else {
            return false;
        };
        let plain = decoded.range.get(packet);

        let is_getconf = plain.starts_with(b"GETCONF:");
        if is_getconf {
            let Some((incoming_password, incoming_generation, incoming_salt, incoming_device)) =
                parse_getconf_identity(plain)
            else {
                return true;
            };
            let session = &self.sessions[slot];
            if let Some(epoch) = self.epochs.get_mut(incoming_password) {
                epoch.last_seen_ms = self.monotonic_ms;
            }
            match getconf_reconnect_action_hot(
                (&session.cold.password, session.cold.public.device),
                session.cold.generation_id,
                &session.cold.session_salt,
                (incoming_password, incoming_device),
                incoming_generation,
                incoming_salt,
            ) {
                GetconfReconnectAction::Replace => {
                    let peer = session.peer;
                    let local_ip = local_ip.or(session.local_ip);
                    let password = session.cold.password.clone();
                    let key = session.cold.key;
                    let out_key = session.cold.out_key;
                    let payload_type = decoded.payload_type;
                    let is_srtp = decoded.is_srtp;
                    let payload = plain.to_vec();
                    let session_salt = incoming_salt.to_owned();
                    let words = getconf_words(&payload);
                    self.remove_slot_with_reason(slot, "epoch-replaced");
                    let new_slot = self.create_legacy_session(
                        peer,
                        local_ip,
                        password,
                        incoming_device,
                        key,
                        payload_type,
                        is_srtp,
                        incoming_generation,
                        &session_salt,
                        Some((decoded.ssrc, decoded.seq)),
                        out_key,
                        words,
                    );
                    self.place_new_session(new_slot, payload);
                    return true;
                }
                GetconfReconnectAction::Process => {}
            }
        }
        let (accepted, gap) = {
            let session = &mut self.sessions[slot];
            let window = session.window(decoded.ssrc);
            let gap = window.jumps(decoded.seq);
            (window.accept(decoded.seq), gap)
        };
        if !accepted {
            return true;
        }
        let mut endpoint_key_update = None;
        {
            let session = &mut self.sessions[slot];
            session.last_inbound_ms = self.monotonic_ms;
            if local_ip.is_some() && session.local_ip != local_ip {
                endpoint_key_update = Some((session.peer, session.local_ip, local_ip));
                session.local_ip = local_ip;
            }
        }
        if let Some((peer, old_local_ip, new_local_ip)) = endpoint_key_update {
            self.by_peer.remove(&EndpointKey::new(peer, old_local_ip));
            self.by_peer
                .insert(EndpointKey::new(peer, new_local_ip), slot);
        }
        // card p3-ice-in-channel: one compare a packet of a session whose client checks
        if self.sessions[slot].ice.is_some() {
            self.own_check(slot, sink);
        }
        if plain == SESSION_LEASE {
            return true;
        }
        // S4 (card p3-rtcp-idle-like-call): a client that takes call packets gets transport-wide feedback, reports and
        // NACKs for its RTP (R1–R3) — but for its 10-s lease, the one packet it sends while the phone may sleep — and one
        // silent-audio packet of the same kind back for each of its own (R5), which goes no further: `is_idle_keepalive`
        // below would take it as a keepalive
        if self.sessions[slot].call.is_some() && plain != CLIENT_LEASE {
            self.call_feedback(slot, gap, sink);
            if crate::call_shape::is_silent_audio(plain) {
                let silent = [0xff; crate::call_shape::COMFORT_NOISE_LEN.1 as usize];
                let len = crate::call_shape::silent_answer_len(plain.len(), &mut self.rng);
                let session = &mut self.sessions[slot];
                send_plain(
                    session,
                    &silent[..len],
                    &mut self.rng,
                    sink,
                    self.batch_now,
                    SendObservability {
                        record_dpi: false,
                        count_crypto: self.syscalls_enabled,
                    },
                );
                return true;
            }
        }
        let record_dpi = should_record_dpi(
            self.dpi_enabled,
            self.monotonic_ms,
            &mut self.dpi_sample_counter,
            &mut self.dpi_last_sample_ms,
            plain,
        );
        {
            let session = &mut self.sessions[slot];
            if record_dpi {
                record_packet_dpi(
                    "INBOUND",
                    &session.peer.to_string(),
                    "TUN-Server",
                    decoded.payload_type,
                    decoded.seq as u64,
                    plain,
                    packet.len(),
                    &session.cold.password,
                    session.cold.generation_id,
                    &session.cold.session_salt,
                );
            }
            if plain == b"READY" {
                if self.sessions[slot].tunnel_ip.is_none() {
                    let pass = self.sessions[slot].cold.password.clone();
                    let device = self.sessions[slot].cold.public.device;
                    let existing_tunnel = if !pass.is_empty() {
                        self.sessions.iter().find_map(|(_, s)| {
                            // B6: another device of the password has an address of its own
                            if s.cold.password == pass && s.cold.public.device == device {
                                s.tunnel_ip.map(|ip| (ip, s.desired_stream_count))
                            } else {
                                None
                            }
                        })
                    } else {
                        None
                    };
                    if let Some((ip, desired_count)) = existing_tunnel {
                        let reg_id = ROUTE_REGISTRATION_COUNTER.fetch_add(1, Ordering::Relaxed);
                        let worker_id = self.sessions[slot].worker_id;
                        let session_id = self.sessions[slot].id;
                        self.activate_tunnel(session_id, ip, reg_id, worker_id, desired_count);
                    }
                }
                let session = &mut self.sessions[slot];
                send_plain(
                    session,
                    b"READY_OK",
                    &mut self.rng,
                    sink,
                    self.batch_now,
                    SendObservability {
                        record_dpi,
                        count_crypto: self.syscalls_enabled,
                    },
                );
                return true;
            }
            if is_idle_keepalive(plain) {
                return true;
            }
            if is_control_payload(plain) {
                let event = ControlEvent::Payload {
                    address: session.peer,
                    session_id: session.id,
                    payload: plain.to_vec(),
                };
                let _ = self.control_tx.try_send(event);
                return true;
            }
        }
        let active_tunnel = self.sessions[slot].tunnel_ip.is_some()
            && self.sessions[slot].registration_id.is_some();
        if active_tunnel {
            self.write_ingress_packet(slot, plain, sink);
            return true;
        }
        let session = &mut self.sessions[slot];
        if !session.pending_tunnel {
            session.pending_tunnel = true;
            let event = ControlEvent::IngressBeforeTunnel {
                address: session.peer,
                session_id: session.id,
                payload: plain.to_vec(),
            };
            if self.control_tx.try_send(event).is_err() {
                session.pending_tunnel = false;
            }
        }
        true
    }

    /// R1–R3 for one RTP of a call session: each decoy raw, past the wrap, and not a priority send — the first thing
    /// dropped when the TX headroom is gone, and no user's traffic (`down_total` moves on the TUN path only).
    fn call_feedback(&mut self, slot: usize, gap: bool, sink: &mut impl PacketOutput) {
        let session = &mut self.sessions[slot];
        let Some(call) = session.call.as_mut() else {
            return;
        };
        let due = call.on_rtp(self.monotonic_ms, gap, &mut self.rng);
        for rtcp in due.each() {
            sink.send_udp_prioritized(session.peer, session.local_ip, false, false, |output| {
                let storage = output.storage_mut();
                if storage.len() < crate::call_shape::RTCP_MAX {
                    return false;
                }
                let ssrcs = [session.output.ssrc, session.output.video_ssrc];
                let len = call.write(rtcp, ssrcs, session.apart, storage, &mut self.rng);
                output.set_len(len)
            });
        }
    }

    fn write_ingress_packet(&mut self, slot: usize, packet: &[u8], sink: &mut impl PacketOutput) {
        let tunnel_ip = self
            .sessions
            .get(slot)
            .and_then(|session| session.tunnel_ip);
        let mut offset = 0;
        let p = packet;
        while offset < p.len() {
            let rem = &p[offset..];
            if rem.is_empty() {
                break;
            }
            if rem[0] == crate::wire_protocol::CSQTT_FRAG_MAGIC {
                if rem.len() < crate::wire_protocol::FRAG_HEADER_LEN {
                    break;
                }
                let Some(header) = crate::wire_protocol::FragHeader::decode(rem) else {
                    break;
                };
                let chunk_len = if header.frag_idx + 1 == header.total_frags {
                    (header.total_len as usize).saturating_sub(
                        header.frag_idx as usize * crate::wire_protocol::MAX_FRAG_PAYLOAD,
                    )
                } else {
                    crate::wire_protocol::MAX_FRAG_PAYLOAD
                };
                let frag_total_len = crate::wire_protocol::FRAG_HEADER_LEN + chunk_len;
                if frag_total_len > rem.len() {
                    break;
                }
                let frag_slice = &rem[..frag_total_len];
                let now = self.batch_now;
                let peer = self.sessions[slot]
                    .tunnel_ip
                    .map(|ip| u32::from_be_bytes(ip) as u64)
                    .unwrap_or(self.sessions[slot].id);
                let mut written = false;
                let mut spoofed = false;
                if self
                    .reassembler
                    .process_fragment_from(peer, frag_slice, now, |assembled| {
                        if uplink_source_matches(assembled, tunnel_ip) || self.networks.passes(assembled, tunnel_ip) {
                            written = sink.write_tun(assembled);
                        } else {
                            spoofed = true;
                        }
                    })
                    && written
                    && let Some(session) = self.sessions.get_mut(slot)
                {
                    session.up_total = session.up_total.saturating_add(header.total_len as u64);
                    session.record_debug_up(header.total_len as u64, self.debug_enabled);
                }
                if spoofed {
                    self.record_uplink_source_drop(slot);
                }
                offset += frag_total_len;
                continue;
            }
            if rem.len() < 20 {
                break;
            }
            let version = rem[0] >> 4;
            let pkt_len = if version == 4 {
                u16::from_be_bytes([rem[2], rem[3]]) as usize
            } else if version == 6 && rem.len() >= 40 {
                40 + u16::from_be_bytes([rem[4], rem[5]]) as usize
            } else {
                break;
            };
            if pkt_len < 20 || pkt_len > rem.len() {
                break;
            }
            let slice = &rem[..pkt_len];
            if !uplink_source_matches(slice, tunnel_ip) && !self.networks.passes(slice, tunnel_ip) {
                self.record_uplink_source_drop(slot);
                offset += pkt_len;
                continue;
            }
            let written = sink.write_tun(slice);
            if written && let Some(session) = self.sessions.get_mut(slot) {
                session.up_total = session.up_total.saturating_add(slice.len() as u64);
                session.record_debug_up(slice.len() as u64, self.debug_enabled);
            }
            offset += pkt_len;
        }
    }

    fn activate_tunnel(
        &mut self,
        session_id: u64,
        ip: [u8; 4],
        registration_id: u64,
        worker_id: u16,
        desired_count: u16,
    ) -> bool {
        let Some(slot) = self.by_id.get(&session_id).copied() else {
            return false;
        };
        // B6: one address, one device of one password. A session of another that still holds this address — one a
        // command never reached — is dropped before this route registers, so no downlink reaches the wrong user.
        let owner = (
            self.sessions[slot].cold.password.clone(),
            self.sessions[slot].cold.public.device,
        );
        self.stale_slots.clear();
        for (other_slot, other) in self.sessions.iter() {
            if other_slot != slot
                && other.tunnel_ip == Some(ip)
                && (other.cold.password != owner.0 || other.cold.public.device != owner.1)
            {
                self.stale_slots.push(other_slot);
            }
        }
        while let Some(other_slot) = self.stale_slots.pop() {
            self.remove_slot_with_reason(other_slot, "address-taken");
        }
        let session = &mut self.sessions[slot];
        if let (Some(previous_ip), Some(old_registration)) =
            (session.tunnel_ip, session.registration_id)
        {
            self.routes.unregister(previous_ip, old_registration);
        }
        if self
            .routes
            .register(ip, session_id, registration_id, worker_id, slot)
        {
            session.tunnel_ip = Some(ip);
            session.registration_id = Some(registration_id);
            session.worker_id = worker_id;
            session.desired_stream_count = desired_count;
            session.pending_tunnel = false;
            *lock_unpoison(&session.cold.public.tunnel_ip) = Some(ip);
            session
                .cold
                .public
                .worker_id
                .store(u64::from(worker_id), Ordering::Release);
            session
                .cold
                .public
                .desired_stream_count
                .store(u64::from(desired_count), Ordering::Release);
            session
                .cold
                .public
                .has_tunnel
                .store(true, Ordering::Release);
            self.stream_inventory_dirty = true;
            true
        } else {
            false
        }
    }

    fn update_epoch(
        &mut self,
        session_id: u64,
        password: String,
        generation_id: u64,
        session_salt: String,
    ) {
        let Some(slot) = self.by_id.get(&session_id).copied() else {
            return;
        };
        {
            let session = &mut self.sessions[slot];
            session.cold.password = Arc::from(password.as_str());
            session.cold.generation_id = generation_id;
            session.cold.session_salt = session_salt.clone();
            session
                .cold
                .public
                .generation_id
                .store(generation_id, Ordering::Release);
            *lock_unpoison(&session.cold.public.session_salt) = session_salt;
        }
        self.stream_inventory_dirty = true;
    }

    fn send_down_endpoint(
        &mut self,
        client_key: usize,
        endpoint: crate::tun_device::RouteEndpoint,
        packet: &[u8],
        mut headroom: usize,
        sink: &mut impl PacketOutput,
    ) -> DownlinkSend {
        let Some(session) = self.sessions.get(endpoint.slot) else {
            return DownlinkSend::Stale;
        };
        if session.id != endpoint.session_id
            || session.registration_id != Some(endpoint.registration_id)
        {
            return DownlinkSend::Stale;
        }
        let sent = {
            let Some(session) = self.sessions.get_mut(endpoint.slot) else {
                return DownlinkSend::Stale;
            };
            let record_dpi = should_record_dpi(
                self.dpi_enabled,
                self.monotonic_ms,
                &mut self.dpi_sample_counter,
                &mut self.dpi_last_sample_ms,
                packet,
            );
            if packet.len() <= 1280 {
                let sent = send_data_client(
                    client_key,
                    session,
                    packet,
                    &mut self.rng,
                    sink,
                    self.batch_now,
                    SendObservability {
                        record_dpi,
                        count_crypto: self.syscalls_enabled,
                    },
                    headroom,
                );
                if sent {
                    session.down_total = session.down_total.saturating_add(packet.len() as u64);
                    session.record_debug_down(packet.len() as u64, self.debug_enabled);
                }
                sent
            } else {
                // Reserve the whole in-flight window for every fragment before
                // emitting any of them, so a packet is never torn apart by the
                // per-client window (which would lose all fragments).
                let frag_count = packet
                    .len()
                    .div_ceil(crate::wire_protocol::MAX_FRAG_PAYLOAD);
                if headroom < frag_count {
                    return DownlinkSend::Backpressured;
                }
                let packet_id = self.next_frag_packet_id;
                self.next_frag_packet_id = self.next_frag_packet_id.wrapping_add(1);
                let mut all_sent = true;
                let rng = &mut self.rng;
                let batch_now = self.batch_now;
                let count_crypto = self.syscalls_enabled;
                crate::wire_protocol::fragment_packet(packet_id, packet, |frag| {
                    let sent = send_data_client(
                        client_key,
                        session,
                        frag,
                        rng,
                        sink,
                        batch_now,
                        SendObservability {
                            record_dpi: false,
                            count_crypto,
                        },
                        headroom,
                    );
                    if sent {
                        headroom = headroom.saturating_sub(1);
                    } else {
                        all_sent = false;
                    }
                });
                if all_sent {
                    session.down_total = session.down_total.saturating_add(packet.len() as u64);
                    session.record_debug_down(packet.len() as u64, self.debug_enabled);
                }
                all_sent
            }
        };
        if sent {
            DownlinkSend::Sent
        } else {
            DownlinkSend::Backpressured
        }
    }

    fn send_down_key(
        &mut self,
        key: usize,
        packet: &[u8],
        headroom: usize,
        sink: &mut impl PacketOutput,
    ) -> DownlinkSend {
        let Some(endpoint) = self.routes.select_packet(key, self.batch_now, packet) else {
            return if self.routes.active_path_count(key) == 0 {
                DownlinkSend::Stale
            } else {
                DownlinkSend::Backpressured
            };
        };

        self.send_down_endpoint(key, endpoint, packet, headroom, sink)
    }

    fn send_stream_control(
        &mut self,
        carriers: &[usize],
        payload: &[u8],
        sink: &mut impl PacketOutput,
    ) -> usize {
        let mut sent = 0usize;
        for slot in carriers.iter().copied() {
            if sent >= STREAM_CONTROL_CARRIERS {
                return sent;
            }
            let Some(session) = self.sessions.get_mut(slot) else {
                continue;
            };
            if send_plain(
                session,
                payload,
                &mut self.rng,
                sink,
                self.batch_now,
                SendObservability {
                    record_dpi: false,
                    count_crypto: self.syscalls_enabled,
                },
            ) {
                sent += 1;
            }
        }
        sent
    }

    fn reconcile_streams(&mut self, sink: &mut impl PacketOutput) {
        if self
            .monotonic_ms
            .saturating_sub(self.last_stream_reconcile_ms)
            < STREAM_RECONCILE_INTERVAL_MS
        {
            return;
        }
        self.last_stream_reconcile_ms = self.monotonic_ms;
        let rebuild_inventory = self.stream_inventory_dirty
            || self
                .monotonic_ms
                .saturating_sub(self.last_stream_inventory_resync_ms)
                >= STREAM_INVENTORY_RESYNC_MS;
        let mut inventory = std::mem::take(&mut self.stream_inventory);
        if rebuild_inventory {
            for streams in inventory.values_mut() {
                streams.reset();
            }
            for (slot, session) in self.sessions.iter() {
                let desired_count = usize::from(session.desired_stream_count);
                if desired_count == 0
                    || desired_count > MAX_STREAM_WORKERS
                    || session.registration_id.is_none()
                {
                    continue;
                }
                let worker_id = session.cold.public.worker_id.load(Ordering::Acquire) as usize;
                if worker_id == 0 || worker_id > desired_count || worker_id > MAX_STREAM_WORKERS {
                    continue;
                }
                inventory
                    .entry(StreamIdentity {
                        password: session.cold.password.to_string(),
                        generation_id: session.cold.generation_id,
                        session_salt: session.cold.session_salt.clone(),
                    })
                    .or_insert_with(StreamInventory::new)
                    .observe(slot, session, worker_id);
            }
            inventory.retain(|_, streams| streams.seen);
            self.stream_inventory_dirty = false;
            self.last_stream_inventory_resync_ms = self.monotonic_ms;
        }
        let now_ms = self.monotonic_ms;
        let mut actions = std::mem::take(&mut self.stream_actions);
        for (identity, streams) in inventory.iter() {
            let round = match self.stream_repairs.get_mut(identity) {
                Some(round) => round,
                None => self.stream_repairs.entry(identity.clone()).or_default(),
            };
            round.last_seen_ms = now_ms;
            self.stream_missing_scratch.clear();
            streams.fill_missing(&mut self.stream_missing_scratch);
            round.wanted_missing(streams, &mut self.stream_missing_scratch);
            let missing = self.stream_missing_scratch.as_slice();
            if missing.is_empty() {
                round.recovered(streams.desired_count, now_ms);
                if let Some(payload) = round.alive_payload(now_ms) {
                    actions.push(StreamControlAction {
                        carriers: streams.carriers.clone(),
                        payload,
                        repair: None,
                    });
                }
            } else if let Some(payload) =
                round.repair_payload(missing, streams.desired_count, now_ms)
            {
                actions.push(StreamControlAction {
                    carriers: streams.carriers.clone(),
                    payload,
                    repair: Some(StreamRepairLog {
                        password: identity.password.clone(),
                        generation_id: identity.generation_id,
                        desired_count: streams.desired_count,
                        sequence: round.sequence,
                        missing: missing.to_vec(),
                    }),
                });
            }
        }
        self.stream_repairs
            .retain(|identity, round| round.outlives(inventory.contains_key(identity), now_ms));
        for action in actions.drain(..) {
            let selected_carriers = action.carriers.len();
            let sent_carriers = self.send_stream_control(&action.carriers, &action.payload, sink);
            if let Some(repair) = action.repair {
                let _ = self.control_tx.try_send(ControlEvent::StreamRepair {
                    password: repair.password,
                    generation_id: repair.generation_id,
                    desired_count: repair.desired_count,
                    sequence: repair.sequence,
                    missing: repair.missing,
                    selected_carriers,
                    sent_carriers,
                });
            }
        }
        self.stream_inventory = inventory;
        self.stream_actions = actions;
        self.shrink_stream_bookkeeping();
        self.publish_memory_gauges();
    }

    fn sweep_idle_epochs(&mut self) {
        if self.monotonic_ms.saturating_sub(self.last_epoch_sweep_ms) < EPOCH_SWEEP_INTERVAL_MS {
            return;
        }
        self.last_epoch_sweep_ms = self.monotonic_ms;
        self.epoch_sweep_active.clear();
        for (_, session) in self.sessions.iter() {
            if !session.cold.password.is_empty() {
                self.epoch_sweep_active
                    .insert(session.cold.password.to_string());
            }
        }
        let before = self.epochs.len();
        self.epochs.retain(|password, epoch| {
            self.epoch_sweep_active.contains(password)
                || self.monotonic_ms.saturating_sub(epoch.last_seen_ms) < EPOCH_IDLE_TTL_MS
        });
        self.shrink_epoch_bookkeeping();
        if self.epochs.len() != before {
            self.publish_epoch_state();
        } else {
            self.publish_memory_gauges();
        }
    }

    fn handle_tun_packet(&mut self, packet: &mut [u8], sink: &mut impl PacketOutput) {
        let Some(key) = RouteTable::packet_key(packet).or_else(|| self.networks.key_of(packet)) else {
            return;
        };
        let active_clients = self.routes.active_client_count();
        let active_streams = self.routes.active_path_count(key);
        if active_streams == 0 {
            return;
        }
        let headroom = sink.client_data_headroom(key, active_clients, active_streams);
        if headroom > 0 {
            let _ = self.send_down_key(key, packet, headroom, sink);
        }
    }
}

/// An engine that ends, at a clean stop or to be made anew, puts aside what its sessions carried: the last pass was up to a second ago, and a
/// session of its that leaves the server's list from here on is known to no engine.
impl Drop for ProtocolEngine {
    fn drop(&mut self) {
        for (_, session) in &mut self.sessions {
            session.publish_counters(&self.global_up, &self.global_down, self.wall_now, self.debug_enabled);
            self.ended_traffic.add(&session.cold.public);
        }
    }
}

impl DataplaneLogic for ProtocolEngine {
    type Command = ProtocolCommand;

    fn on_udp<S: PacketOutput>(
        &mut self,
        peer: SocketAddr,
        local_ip: Option<IpAddr>,
        packet: &mut [u8],
        sink: &mut S,
    ) {
        if crate::dtls::is_dtls_packet(packet) {
            self.handle_dtls(peer, local_ip, packet, sink);
            return;
        }
        // S1 (card p3-rtcp-idle-like-call): RTCP is answered by nothing and opens no session; before the lookup it costs
        // two byte tests, where it went on to the setup path (a setup slot and a key trial per password)
        if crate::call_shape::is_rtcp(packet) {
            return;
        }
        // card p3-ice-in-channel (plan §3.6): a STUN message is ICE's and goes nowhere else — one more byte test for a
        // packet that is neither DTLS nor RTCP; data (first byte ≥ 0x80) fails it at once, a «С сервера» request
        // (1 000–1 200 bytes) by its length
        if crate::ice::is_stun(packet) {
            self.handle_stun(peer, local_ip, packet, sink);
            return;
        }
        let key = EndpointKey::new(peer, local_ip);
        if let Some(slot) = self.by_peer.get(&key).copied()
            && self.handle_existing(slot, local_ip, packet, sink)
        {
            return;
        }
        if local_ip.is_some()
            && let Some(slot) = self.by_peer.get(&EndpointKey::new(peer, None)).copied()
            && self.handle_existing(slot, local_ip, packet, sink)
        {
            return;
        }
        // «С сервера»: a first-logins request carries no mark (F22), so a datagram of a request's length is tried with each
        // password's request key — no more of them a tick than TURN_REQUESTS_PER_TICK, one a source; one that opens is
        // answered, or not, off the dataplane, and anything else goes on as any unknown datagram
        if crate::turn_logins::may_be_request(packet)
            && self.turn_budget > 0
            && !self.turn_sources.contains(&peer.ip())
        {
            self.turn_budget -= 1;
            self.turn_sources.push(peer.ip());
            if let Some((password, request)) = self.open_turn_request(packet) {
                let _ = self.control_tx.try_send(ControlEvent::TurnRequest {
                    peer,
                    local_ip,
                    password,
                    request,
                    short: false,
                });
                return;
            }
        }
        // the same request out of a DNS name (card p3-dns-question), handed on by port 53's listener: only from an address
        // of this machine, which no datagram from outside carries. Every such request comes from that one address, so there
        // is no «one a source» here: the listener's own share a second bounds them
        if crate::turn_logins::may_be_short_request(packet)
            && self.turn_budget > 0
            && local_ip == Some(peer.ip())
        {
            self.turn_budget -= 1;
            if let Some((password, request)) = self.open_short_turn_request(packet) {
                let _ = self.control_tx.try_send(ControlEvent::TurnRequest {
                    peer,
                    local_ip,
                    password,
                    request,
                    short: true,
                });
                return;
            }
        }
        self.handle_unknown_legacy(peer, local_ip, packet);
    }

    fn on_tun<S: PacketOutput>(&mut self, packet: &mut [u8], sink: &mut S) {
        self.handle_tun_packet(packet, sink);
    }

    fn on_tun_batch_end<S: PacketOutput>(&mut self, _sink: &mut S) {}

    fn on_udp_batch_end<S: PacketOutput>(&mut self, _sink: &mut S) {}

    fn begin_batch(&mut self, now: Instant) {
        self.batch_now = now;
        self.monotonic_ms = now
            .duration_since(self.started)
            .as_millis()
            .min(u128::from(u64::MAX)) as u64
            + 1;
    }

    fn on_command<S: PacketOutput>(&mut self, command_value: Self::Command, sink: &mut S) {
        match command_value {
            ProtocolCommand::SendPlain {
                session_id,
                payload,
            } => {
                if let Some(slot) = self.by_id.get(&session_id).copied() {
                    let record_dpi = should_record_dpi(
                        self.dpi_enabled,
                        self.monotonic_ms,
                        &mut self.dpi_sample_counter,
                        &mut self.dpi_last_sample_ms,
                        &payload,
                    );
                    let session = &mut self.sessions[slot];
                    let _ = send_plain(
                        session,
                        &payload,
                        &mut self.rng,
                        sink,
                        self.batch_now,
                        SendObservability {
                            record_dpi,
                            count_crypto: self.syscalls_enabled,
                        },
                    );
                }
            }
            ProtocolCommand::BroadcastPlain { payload, sent } => {
                let record_dpi = should_record_dpi(
                    self.dpi_enabled,
                    self.monotonic_ms,
                    &mut self.dpi_sample_counter,
                    &mut self.dpi_last_sample_ms,
                    &payload,
                );
                let rng = &mut self.rng;
                let batch_now = self.batch_now;
                let count_crypto = self.syscalls_enabled;
                for (_, session) in self.sessions.iter_mut() {
                    let _ = send_plain(
                        session,
                        &payload,
                        rng,
                        sink,
                        batch_now,
                        SendObservability {
                            record_dpi,
                            count_crypto,
                        },
                    );
                }
                if let Some(sent) = sent {
                    let _ = sent.send(());
                }
            }
            ProtocolCommand::ActivateTunnel {
                session_id,
                ip,
                registration_id,
                worker_id,
                desired_count,
            } => {
                self.activate_tunnel(session_id, ip, registration_id, worker_id, desired_count);
            }
            ProtocolCommand::InjectTun { session_id, payload } => {
                // ActivateTunnel came before it: the same path and the same source guard as every later datagram
                if let Some(slot) = self.by_id.get(&session_id).copied() {
                    self.write_ingress_packet(slot, &payload, sink);
                }
            }
            ProtocolCommand::UpdateEpoch {
                session_id,
                password,
                generation_id,
                session_salt,
            } => self.update_epoch(session_id, password, generation_id, session_salt),
            ProtocolCommand::SetAuthoritativeEpoch {
                password,
                device,
                generation_id,
                session_salt,
            } => {
                self.stale_slots.clear();
                for (slot, session) in self.sessions.iter() {
                    if session_is_retired_by_epoch(
                        (&session.cold.password, session.cold.public.device),
                        session.cold.generation_id,
                        &session.cold.session_salt,
                        (&password, device),
                        generation_id,
                        &session_salt,
                    ) {
                        self.stale_slots.push(slot);
                    }
                }
                while let Some(slot) = self.stale_slots.pop() {
                    self.remove_slot_with_reason(slot, "authoritative-epoch-replaced");
                }
                self.epochs.insert(
                    password,
                    EpochValue {
                        last_seen_ms: self.monotonic_ms,
                    },
                );
                self.publish_epoch_state();
            }
            ProtocolCommand::DisconnectPassword {
                password,
                device,
                requester_session_id,
            } => {
                if let Some(slot) = self.by_id.get(&requester_session_id).copied() {
                    let payload = b"OK:disconnected";
                    let record_dpi = should_record_dpi(
                        self.dpi_enabled,
                        self.monotonic_ms,
                        &mut self.dpi_sample_counter,
                        &mut self.dpi_last_sample_ms,
                        payload,
                    );
                    let session = &mut self.sessions[slot];
                    let _ = send_plain(
                        session,
                        payload,
                        &mut self.rng,
                        sink,
                        self.batch_now,
                        SendObservability {
                            record_dpi,
                            count_crypto: self.syscalls_enabled,
                        },
                    );
                }
                self.stale_slots.clear();
                for (slot, session) in self.sessions.iter() {
                    if session_is_disconnected_password(
                        session.id,
                        (&session.cold.password, session.cold.public.device),
                        requester_session_id,
                        (&password, device),
                    ) {
                        self.stale_slots.push(slot);
                    }
                }
                while let Some(slot) = self.stale_slots.pop() {
                    self.remove_slot_with_reason(slot, "password-disconnect");
                }
            }
            ProtocolCommand::ReplaceCredentials(credentials) => {
                self.stale_slots.clear();
                for (slot, session) in self.sessions.iter() {
                    if !credentials.contains_password(&session.cold.password) {
                        self.stale_slots.push(slot);
                    }
                }
                while let Some(slot) = self.stale_slots.pop() {
                    self.remove_slot_with_reason(slot, "credential-removed");
                }
                self.credentials = credentials;
            }
            ProtocolCommand::SetNetworks(table) => self.networks = table,
            ProtocolCommand::DropSession { session_id } => {
                if let Some(slot) = self.by_id.get(&session_id).copied() {
                    self.remove_slot_with_reason(slot, "requested-session-drop");
                }
            }
            ProtocolCommand::KeepStreams {
                password,
                generation_id,
                session_salt,
                mask,
            } => {
                let round = self
                    .stream_repairs
                    .entry(StreamIdentity {
                        password,
                        generation_id,
                        session_salt,
                    })
                    .or_default();
                round.keep(mask);
                self.stream_inventory_dirty = true;
            }
            ProtocolCommand::SendRaw { peer, local_ip, payload } => {
                sink.send_udp_prioritized(peer, local_ip, false, true, |output| output.copy_from(&payload));
                sink.request_udp_flush();
            }
            ProtocolCommand::DropPassword { password } => {
                self.stale_slots.clear();
                for (slot, session) in self.sessions.iter() {
                    if session.cold.password.as_ref() == password {
                        self.stale_slots.push(slot);
                    }
                }
                while let Some(slot) = self.stale_slots.pop() {
                    self.remove_slot_with_reason(slot, "credential-removed");
                }
            }
            ProtocolCommand::UpdateDesiredStreams {
                password,
                device,
                generation_id,
                desired_count,
            } => {
                for (_, session) in self.sessions.iter_mut() {
                    if session.cold.password.as_ref() == password
                        && session.cold.public.device == device
                        && session.cold.generation_id == generation_id
                    {
                        session.desired_stream_count = desired_count;
                        session
                            .cold
                            .public
                            .desired_stream_count
                            .store(u64::from(desired_count), Ordering::Release);
                    }
                }
            }
            ProtocolCommand::CompactMemory { completed } => {
                self.compact_memory(true);
                let _ = completed.send(crate::collect_allocator_thread_heap());
            }
        }
    }

    fn on_tick<S: PacketOutput>(&mut self, sink: &mut S) {
        self.monotonic_ms = self.started.elapsed().as_millis().min(u128::from(u64::MAX)) as u64 + 1;
        self.wall_now = wall_clock();
        #[cfg(feature = "diagnostics")]
        {
            self.debug_enabled = self.stream_debug_active.load(Ordering::Acquire);
            self.dpi_enabled = DPI_BROADCAST.receiver_count() != 0;
            self.syscalls_enabled = SYSCALLS_CLIENTS.load(Ordering::Acquire) != 0;
            self.io_metrics_enabled = self.syscalls_enabled;
        }
        #[cfg(not(feature = "diagnostics"))]
        {
            self.debug_enabled = false;
            self.dpi_enabled = false;
            self.syscalls_enabled = false;
            self.io_metrics_enabled = false;
        }
        self.setup_budget = SETUP_BUDGET_PER_TICK;
        self.turn_budget = TURN_REQUESTS_PER_TICK;
        self.ice_locked = self.ice_lock.load(Ordering::Relaxed);
        self.wrap_refused = self.dtls_only.load(Ordering::Relaxed);
        self.ice_key_budget = ICE_KEY_EVENTS_PER_TICK;
        self.turn_sources.clear();
        if self
            .monotonic_ms
            .saturating_sub(self.last_session_maintenance_ms)
            >= SESSION_MAINTENANCE_INTERVAL_MS
        {
            self.last_session_maintenance_ms = self.monotonic_ms;
            self.stale_slots.clear();
            let global_up = &self.global_up;
            let global_down = &self.global_down;
            let monotonic_ms = self.monotonic_ms;
            let wall_now = self.wall_now;
            let debug_enabled = self.debug_enabled;
            for (slot, session) in self.sessions.iter_mut() {
                session.publish_counters(global_up, global_down, wall_now, debug_enabled);
                let idle_ms = monotonic_ms.saturating_sub(session.last_inbound_ms);
                session
                    .cold
                    .public
                    .last_inbound
                    .store(wall_now.saturating_sub(idle_ms / 1_000), Ordering::Relaxed);
                // ended by the server, and the word of it (DropSession, DropPassword) found the queue full
                if session.cold.public.cancel_token.is_cancelled()
                    || (session.registration_id.is_none() && idle_ms >= SESSION_SETUP_IDLE_MS)
                    || (session.registration_id.is_some() && idle_ms >= SESSION_AUTH_IDLE_MS)
                {
                    self.stale_slots.push(slot);
                }
            }
            while let Some(slot) = self.stale_slots.pop() {
                let reason = self.sessions.get(slot).map_or("gone", |session| {
                    if session.cold.public.cancel_token.is_cancelled() {
                        "ended-by-the-server"
                    } else {
                        hot_session_idle_reason(session.registration_id.is_some())
                    }
                });
                self.remove_slot_with_reason(slot, reason);
            }
            let mut ended = std::mem::take(&mut self.ice_ended);
            self.dtls_handshakes.retain(|key, (_, _, created_ms)| {
                let keep = monotonic_ms.saturating_sub(*created_ms) <= 10_000;
                if !keep {
                    ended.push(*key);
                }
                keep
            });
            self.dtls_negotiated.retain(|key, (_, _, created_ms)| {
                let keep = monotonic_ms.saturating_sub(*created_ms) <= 10_000;
                if !keep {
                    ended.push(*key);
                }
                keep
            });
            self.ice_maintenance(&mut ended);
            self.ice_ended = ended;
        }
        self.reconcile_streams(sink);
        self.sweep_idle_epochs();
        if self.memory_compact_pending
            && self
                .monotonic_ms
                .saturating_sub(self.last_memory_compact_ms)
                >= MEMORY_COMPACT_INTERVAL_MS
        {
            self.compact_memory(false);
        }
    }

    fn on_io_counters(&mut self, counters: IoCounters) {
        if let Ok(mut global) = GLOBAL_IO_COUNTERS.write() {
            *global = counters;
        }
        let errors_changed = counters.udp_rx_errors != self.last_io_counters.udp_rx_errors
            || counters.udp_tx_errors != self.last_io_counters.udp_tx_errors
            || counters.tun_rx_errors != self.last_io_counters.tun_rx_errors
            || counters.tun_tx_errors != self.last_io_counters.tun_tx_errors
            || counters.udp_tx_drops != self.last_io_counters.udp_tx_drops
            || counters.tun_tx_drops != self.last_io_counters.tun_tx_drops
            || counters.udp_rx_enobufs != self.last_io_counters.udp_rx_enobufs
            || counters.udp_tx_enobufs != self.last_io_counters.udp_tx_enobufs;
        if errors_changed {
            let _ = self.control_tx.try_send(ControlEvent::IoCounters(counters));
        }
        self.last_io_counters = counters;
    }
}

fn wall_clock() -> u64 {
    let duration = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or(Duration::ZERO);
    duration.as_secs()
}

pub(crate) fn unix_time_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or(Duration::ZERO)
        .as_millis() as u64
}

fn make_aes_key(key: &[u8; 32]) -> aes::Aes128 {
    let mut value = [0u8; 16];
    value.copy_from_slice(&key[..16]);
    aes::Aes128::new(&value.into())
}

fn make_hmac_key(key: &[u8; 32]) -> Hmac<Sha1> {
    <Hmac<Sha1> as hmac::digest::KeyInit>::new_from_slice(&key[16..]).expect("HMAC-SHA1 key")
}

#[inline(always)]
fn aes_ctr(cipher: &aes::Aes128, iv: &[u8; 16]) -> Aes128Ctr128BE {
    Aes128Ctr128BE::from_core(Aes128CtrCore::inner_iv_init(cipher.clone(), iv.into()))
}

fn build_srtp_iv(ssrc: u32, seq: u16, timestamp: u32) -> [u8; 16] {
    let mut iv = [0u8; 16];
    iv[0..4].copy_from_slice(&ssrc.to_be_bytes());
    iv[4..6].copy_from_slice(&seq.to_be_bytes());
    iv[8..12].copy_from_slice(&timestamp.to_be_bytes());
    iv
}

fn rtp_header_len(wire: &[u8]) -> Result<usize> {
    if wire.len() < 13 || wire[0] >> 6 != 2 {
        bail!("invalid RTP packet");
    }
    let mut header_len = 12usize;
    if wire[0] & 0x10 != 0 {
        if wire.len() < 16 {
            bail!("packet too short for extension header");
        }
        let words = u16::from_be_bytes(wire[14..16].try_into()?) as usize;
        header_len = header_len
            .checked_add(4 + words * 4)
            .ok_or_else(|| anyhow!("RTP header length overflow"))?;
    }
    if wire.len() < header_len {
        bail!("packet too short for calculated RTP header");
    }
    Ok(header_len)
}

fn unwrap_legacy_in_place(
    aes: &aes::Aes128,
    hmac: &Hmac<Sha1>,
    wire: &mut [u8],
    _expected_srtp: Option<bool>,
    count_crypto: bool,
) -> Result<DecodedPacket> {
    let header_len = rtp_header_len(wire)?;
    let payload_type = wire[1] & 0x7f;
    if payload_type != 111 && payload_type != 96 && payload_type != 6 {
        bail!("unsupported RTP payload type");
    }
    let seq = u16::from_be_bytes([wire[2], wire[3]]);
    let timestamp = u32::from_be_bytes(wire[4..8].try_into()?);
    let ssrc = u32::from_be_bytes(wire[8..12].try_into()?);
    if wire.len() < header_len + 10 {
        bail!("SRTP packet is too short");
    }
    let message_len = wire.len() - 10;
    let mut mac = hmac.clone();
    mac.update(&wire[..message_len]);
    if mac.verify_truncated_left(&wire[message_len..]).is_err() {
        bail!("SRTP authentication failed");
    }
    let iv = build_srtp_iv(ssrc, seq, timestamp);
    let mut cipher = aes_ctr(aes, &iv);
    cipher.apply_keystream(&mut wire[header_len..message_len]);
    let mut end = message_len;
    if wire[0] & 0x20 != 0 {
        let padding = wire[message_len - 1] as usize;
        if padding == 0 || padding > message_len.saturating_sub(header_len) {
            bail!("invalid RTP padding in SRTP mode");
        }
        end = message_len - padding;
    }
    if end < header_len {
        bail!("invalid SRTP payload bounds");
    }
    if end.saturating_sub(header_len) >= 13 && (20..=23).contains(&wire[header_len]) {
        let mut offset = header_len;
        while offset + 13 <= end {
            if !(20..=23).contains(&wire[offset]) || wire[offset + 1] != 0xfe {
                break;
            }
            let record_len =
                13 + (((wire[offset + 11] as usize) << 8) | wire[offset + 12] as usize);
            if offset + record_len > end {
                break;
            }
            offset += record_len;
        }
        if offset > header_len {
            end = offset;
        }
    }
    record_crypto_op(count_crypto);
    Ok(DecodedPacket {
        range: RangePair {
            start: header_len,
            end,
        },
        ssrc,
        seq,
        payload_type,
        is_srtp: true,
    })
}

#[derive(Clone, Copy)]
struct SendObservability {
    record_dpi: bool,
    count_crypto: bool,
}

enum DownlinkSend {
    Sent,
    Stale,
    Backpressured,
}

fn send_plain<S: PacketOutput>(
    session: &mut HotSession,
    plain: &[u8],
    rng: &mut SmallRng,
    sink: &mut S,
    batch_now: Instant,
    observability: SendObservability,
) -> bool {
    send_legacy_plain(session, plain, rng, sink, batch_now, observability)
}

#[allow(clippy::too_many_arguments)]
fn send_data_client<S: PacketOutput>(
    client_key: usize,
    session: &mut HotSession,
    plain: &[u8],
    rng: &mut SmallRng,
    sink: &mut S,
    batch_now: Instant,
    observability: SendObservability,
    headroom: usize,
) -> bool {
    let peer = session.peer;
    let local_ip = session.local_ip;
    let duplicate = false;
    let mut wire_len = 0usize;
    let is_priority = false;
    let payload = plain;
    let sent = sink.send_udp_client_with_headroom(
        client_key,
        peer,
        local_ip,
        duplicate,
        is_priority,
        headroom,
        |output| match wrap_legacy_into(
            session,
            payload,
            rng,
            output,
            batch_now,
            observability.count_crypto,
        ) {
            Ok(length) => {
                wire_len = length;
                true
            }
            Err(_) => false,
        },
    );
    if sent && observability.record_dpi {
        record_packet_dpi(
            "OUTBOUND",
            "TUN-Server",
            &peer.to_string(),
            session.output.payload_type,
            u64::from(session.output.seq),
            plain,
            wire_len,
            &session.cold.password,
            session.cold.generation_id,
            &session.cold.session_salt,
        );
    }
    sent
}

fn send_legacy_plain<S: PacketOutput>(
    session: &mut HotSession,
    plain: &[u8],
    rng: &mut SmallRng,
    sink: &mut S,
    batch_now: Instant,
    observability: SendObservability,
) -> bool {
    let peer = session.peer;
    let local_ip = session.local_ip;
    let duplicate = false;
    let mut wire_len = 0usize;
    let is_priority = should_flush_udp_immediately(plain);
    let sent = sink.send_udp_prioritized(peer, local_ip, duplicate, is_priority, |output| {
        match wrap_legacy_into(
            session,
            plain,
            rng,
            output,
            batch_now,
            observability.count_crypto,
        ) {
            Ok(length) => {
                wire_len = length;
                true
            }
            Err(_) => false,
        }
    });
    if sent && is_priority {
        sink.request_udp_flush();
    }
    if sent && observability.record_dpi {
        record_packet_dpi(
            "OUTBOUND",
            "TUN-Server",
            &peer.to_string(),
            session.output.payload_type,
            u64::from(session.output.seq),
            plain,
            wire_len,
            &session.cold.password,
            session.cold.generation_id,
            &session.cold.session_salt,
        );
    }
    sent
}

/// Card p3-rtp-header-like-vk: the payload under VK's app's header, no padding ([`crate::rtp_shape`]): audio up to 350
/// bytes and silent audio, video above; video on its own SSRC for a client that said `r1`.
fn wrap_legacy_into(
    session: &mut HotSession,
    plain: &[u8],
    rng: &mut SmallRng,
    output: &mut PacketBuf,
    batch_now: Instant,
    count_crypto: bool,
) -> Result<usize> {
    use crate::rtp_shape::Kind;
    let silent = crate::call_shape::is_silent_audio(plain);
    // R5 (card p3-rtcp-idle-like-call): silent audio goes as VK's app's Opus DTX pair does — 58–80 and 39 bytes
    let kind = if silent || plain.len() <= 350 { Kind::Audio } else { Kind::Video };
    let ssrcs = [session.output.ssrc, session.output.video_ssrc];
    let elapsed = batch_now.saturating_duration_since(session.output.started);
    let header = session.output.shape.next(kind, elapsed, session.apart, silent, plain.len(), ssrcs, rng);
    session.output.payload_type = header.bytes[1] & 0x7f;
    session.output.seq = header.seq;
    let storage = output.storage_mut();
    let total = header
        .len
        .checked_add(plain.len())
        .and_then(|value| value.checked_add(10))
        .ok_or_else(|| anyhow!("SRTP length overflow"))?;
    if total > storage.len() {
        bail!("SRTP output exceeds packet capacity");
    }
    let message_len = header.len + plain.len();
    storage[..header.len].copy_from_slice(header.as_slice());
    storage[header.len..message_len].copy_from_slice(plain);
    let iv = build_srtp_iv(header.ssrc, header.seq, header.ts);
    let mut cipher = aes_ctr(&session.out_aes, &iv);
    cipher.apply_keystream(&mut storage[header.len..message_len]);
    let mut mac = session.out_hmac.clone();
    mac.update(&storage[..message_len]);
    let tag = mac.finalize().into_bytes();
    storage[message_len..total].copy_from_slice(&tag[..10]);
    if !output.set_len(total) {
        bail!("SRTP output length rejected");
    }
    record_crypto_op(count_crypto);
    Ok(total)
}

fn stream_control_payload(
    prefix: &[u8],
    sequence: u64,
    desired_count: u16,
    worker_ids: &[u16],
) -> Vec<u8> {
    let count = worker_ids.len().min(u8::MAX as usize);
    let mut payload = Vec::with_capacity(prefix.len() + 11 + count * 2);
    payload.extend_from_slice(prefix);
    payload.extend_from_slice(&sequence.to_be_bytes());
    payload.extend_from_slice(&desired_count.to_be_bytes());
    payload.push(count as u8);
    for worker_id in worker_ids.iter().take(count) {
        payload.extend_from_slice(&worker_id.to_be_bytes());
    }
    payload
}

fn parse_generation_id(value: &str) -> Option<u64> {
    if value.is_empty() || !value.bytes().all(|byte| byte.is_ascii_digit()) {
        return None;
    }
    value.parse::<u64>().ok()
}

fn parse_getconf_identity(payload: &[u8]) -> Option<(&str, u64, &str, DeviceKey)> {
    let text = std::str::from_utf8(payload).ok()?;
    let content = text.strip_prefix("GETCONF:")?.trim();
    let parts: Vec<&str> = content.split('|').collect();
    if parts.len() < 3 {
        return None;
    }
    if let Some(generation_id) = parts.get(2).and_then(|s| parse_generation_id(s.trim())) {
        let password = parts.get(1)?.trim();
        let session_salt = parts.get(3).unwrap_or(&"").trim();
        if password.is_empty() || password.len() > 128 || session_salt.len() > 128 {
            return None;
        }
        return Some((password, generation_id, session_salt, DeviceKey::from_getconf(&parts)));
    }
    if parts.len() >= 4 {
        let legacy_pass = parts.get(2)?.trim();
        let legacy_fallback = parts.get(1)?.trim();
        let generation_id = parse_generation_id(parts.get(3)?.trim())?;
        let session_salt = parts.get(4).unwrap_or(&"").trim();
        let password = if !legacy_pass.is_empty() {
            legacy_pass
        } else {
            legacy_fallback
        };
        if password.is_empty() || password.len() > 128 || session_salt.len() > 128 {
            return None;
        }
        // the 2.1 format: one device per password, as before B6
        return Some((password, generation_id, session_salt, DeviceKey::Legacy));
    }
    None
}

fn is_control_payload(payload: &[u8]) -> bool {
    payload.starts_with(b"GETCONF:")
        || payload.starts_with(b"GETWORKERS:")
        || payload.starts_with(b"DISCONNECT:")
        || payload.starts_with(STREAM_KEEP)
        || payload == b"READY"
        || payload.first().is_some_and(|byte| *byte == 0xff)
        // S9: `N` could begin an IPv4 header (IHL 14), but its total length would read "TI", 21 577 bytes — no tunnel packet
        || payload.starts_with(NOTICE_ACK)
}

#[inline(always)]
fn is_idle_keepalive(payload: &[u8]) -> bool {
    (!payload.is_empty() && payload.iter().all(|byte| *byte == 0xff))
        || ((4..=9).contains(&payload.len()) && payload.first() == Some(&0xff))
}

#[inline(always)]
fn should_flush_udp_immediately(payload: &[u8]) -> bool {
    // control messages only (send_plain); tunnel data goes through send_data_client. A non-priority control packet is
    // dropped when the TX headroom is gone, and HASHES has no retry, so it is priority like ROUTING; TURNLOGINS and NOTICE (S9)
    // likewise, and NETWORKS, which is said again only a minute later
    payload.starts_with(b"GETCONF:")
        || payload.starts_with(b"TUNCONF:")
        || payload.starts_with(b"ROUTING:")
        || payload.starts_with(b"HASHES:")
        || payload.starts_with(b"TURNLOGINS:")
        || payload.starts_with(b"NOTICE:")
        || payload.starts_with(b"NETWORKS:")
        || payload.starts_with(b"WORKERS:")
        || payload.starts_with(b"GETWORKERS:")
        || payload.starts_with(b"TUNWORKERS:")
        || payload.starts_with(b"DENIED:")
        || payload.starts_with(b"DISCONNECT:")
        || payload.starts_with(STREAM_REPAIR_PREFIX)
        || payload.starts_with(STREAM_ALIVE_PREFIX)
        || payload.starts_with(STREAM_KEPT)
        || payload == b"READY"
        || payload == b"READY_OK"
        || payload == PANEL_RESTART_NOTICE
}

/// A device's new run retires its own older sessions only (B6): other devices of the password keep theirs.
fn session_is_retired_by_epoch(
    session_owner: (&str, DeviceKey),
    session_generation_id: u64,
    session_salt: &str,
    authoritative_owner: (&str, DeviceKey),
    authoritative_generation_id: u64,
    authoritative_salt: &str,
) -> bool {
    session_owner == authoritative_owner
        && (session_generation_id != authoritative_generation_id
            || session_salt != authoritative_salt)
}

/// A stop (DISCONNECT) ends the stopping device's sessions only (B6); an old app's stop ends the legacy device's.
fn session_is_disconnected_password(
    session_id: u64,
    session_owner: (&str, DeviceKey),
    requester_session_id: u64,
    target_owner: (&str, DeviceKey),
) -> bool {
    session_id == requester_session_id || session_owner == target_owner
}

fn getconf_reconnect_action_hot(
    session_owner: (&str, DeviceKey),
    session_generation_id: u64,
    session_salt: &str,
    incoming_owner: (&str, DeviceKey),
    incoming_generation_id: u64,
    incoming_salt: &str,
) -> GetconfReconnectAction {
    if session_owner == incoming_owner
        && session_generation_id == incoming_generation_id
        && session_salt == incoming_salt
    {
        GetconfReconnectAction::Process
    } else {
        GetconfReconnectAction::Replace
    }
}

async fn control_loop(app: Arc<App>, mut receiver: mpsc::Receiver<ControlEvent>) {
    let mut last_io = IoCounters::default();
    let jobs = Arc::new(Semaphore::new(CONTROL_TASK_CAPACITY));
    while let Some(event) = receiver.recv().await {
        match event {
            ControlEvent::SessionCreated(session) => {
                prune_public_sessions(&app, now().max(0) as u64);
                if let Some((_, old)) = app.sessions.remove(&session.id) {
                    old.cancel_token.cancel();
                }
                if app.sessions.len() < PUBLIC_SESSION_LIMIT {
                    app.total_connections.fetch_add(1, Ordering::Relaxed);
                    log_event(
                        &app,
                        "INFO",
                        "SESSION",
                        &format!(
                            "Created {} session for {}",
                            if session.is_srtp { "SRTP" } else { "RTP" },
                            session.address
                        ),
                    );
                    app.sessions.insert(session.id, session);
                }
            }
            ControlEvent::SessionClosed {
                address,
                session_id,
                reason,
            } => {
                if let Some((_, session)) = app
                    .sessions
                    .remove_if(&session_id, |_, current| current.id == session_id)
                {
                    session.cancel_token.cancel();
                    log_event(
                        &app,
                        "INFO",
                        "SESSION",
                        &format!("Closed session for {address}: {reason}"),
                    );
                }
            }
            ControlEvent::Payload {
                address,
                session_id,
                payload,
            } => {
                let Ok(permit) = jobs.clone().acquire_owned().await else {
                    return;
                };
                let app = app.clone();
                tokio::spawn(async move {
                    let _permit = permit;
                    process_control_payload_event(app, address, session_id, payload).await;
                });
            }
            ControlEvent::IngressBeforeTunnel {
                address,
                session_id,
                payload,
            } => {
                let Ok(permit) = jobs.clone().acquire_owned().await else {
                    return;
                };
                let app = app.clone();
                tokio::spawn(async move {
                    let _permit = permit;
                    process_ingress_before_tunnel_event(app, address, session_id, payload).await;
                });
            }
            ControlEvent::StreamRepair {
                password,
                generation_id,
                desired_count,
                sequence,
                missing,
                selected_carriers,
                sent_carriers,
            } => {
                log_event(
                    &app,
                    "WARN",
                    "STREAM",
                    &format!(
                        "Repair requested: pass={} gen={generation_id} missing={missing:?}/{desired_count} sequence={sequence} carriers={sent_carriers}/{selected_carriers}",
                        secret_tag(&password),
                    ),
                );
            }
            ControlEvent::IoCounters(counters) => {
                let delta_errors = counters
                    .udp_rx_errors
                    .saturating_sub(last_io.udp_rx_errors)
                    .saturating_add(counters.udp_tx_errors.saturating_sub(last_io.udp_tx_errors))
                    .saturating_add(counters.tun_rx_errors.saturating_sub(last_io.tun_rx_errors))
                    .saturating_add(counters.tun_tx_errors.saturating_sub(last_io.tun_tx_errors));
                let delta_udp_drops = counters.udp_tx_drops.saturating_sub(last_io.udp_tx_drops);
                let delta_tun_drops = counters.tun_tx_drops.saturating_sub(last_io.tun_tx_drops);
                if delta_errors != 0 || delta_udp_drops != 0 || delta_tun_drops != 0 {
                    log_event(
                        &app,
                        "WARN",
                        "DATAPLANE",
                        &format!(
                            "I/O errors +{delta_errors}, UDP TX drops +{delta_udp_drops}, TUN TX drops +{delta_tun_drops}; udp_rx={}, udp_tx={}, tun_rx={}, tun_tx={}",
                            counters.udp_rx_packets,
                            counters.udp_tx_packets,
                            counters.tun_rx_packets,
                            counters.tun_tx_packets
                        ),
                    );
                }
                last_io = counters;
            }
            ControlEvent::IceKey { password, seen } => note_ice_key(&app, &password, seen, now()).await,
            ControlEvent::IceUnknown(count) => {
                let mut db = app.db.write().await;
                let value = format!("{count} {}", app.started);
                if db.ice_unknown != value {
                    db.ice_unknown = value;
                    app.db_persistence.submit(db.clone());
                }
            }
            ControlEvent::TurnRequest { peer, local_ip, password, request, short } => {
                // not under the job permits: an answer may wait on VK for seconds, and vk_server's limits (a source,
                // a password, one in flight a request) bound what a flood costs before VK is asked
                let app = app.clone();
                tokio::spawn(async move { answer_turn_request(app, peer, local_ip, password, request, short).await });
            }
        }
    }
}

/// Card p3-ice-in-channel (plan §3b.2): how long a key's `old_app_at` / `clock_off_at` stands before it is written again.
const ICE_NOTE_SECS: i64 = 3_600;

/// Card p3-ice-in-channel (plan §3b.2): a key seen on an app that sends no checks, or with its phone's clock off, into
/// the store for the lock's list — at most once an hour a key (the time it holds is the model's), so a run's streams cost
/// one write; the owner's key in its meta rows (a store from before may also hold it as a row, which the panel passes
/// over). A key the store no longer holds is passed over.
pub(crate) async fn note_ice_key(app: &App, password: &str, seen: IceSeen, now: i64) {
    let due = |at: Option<i64>| at.is_none_or(|at| now.saturating_sub(at) >= ICE_NOTE_SECS);
    let mut guard = app.db.write().await;
    let db = &mut *guard;
    let main = secret_eq(password, &db.main_password);
    let at = match (main, db.passwords.get_mut(password), seen) {
        (true, _, IceSeen::OldApp) => &mut db.main_old_app_at,
        (true, _, IceSeen::ClockOff) => &mut db.main_clock_off_at,
        (true, _, IceSeen::Wrap) => &mut db.main_wrap_at,
        (false, Some(entry), IceSeen::OldApp) => &mut entry.old_app_at,
        (false, Some(entry), IceSeen::ClockOff) => &mut entry.clock_off_at,
        (false, Some(entry), IceSeen::Wrap) => &mut entry.wrap_at,
        (false, None, _) => return,
    };
    if !due(*at) {
        return;
    }
    *at = Some(now);
    app.db_persistence.submit(db.clone());
}

/// «С сервера» (Q30): a direct request's answer — the logins of its password and device, or why none, sealed under
/// the password. The dataplane hands on only a request a password's key opened (F22); vk_server::VkServer::take_direct
/// keeps resends, floods and replays to other addresses unanswered.
async fn answer_turn_request(
    app: Arc<App>,
    peer: SocketAddr,
    local_ip: Option<IpAddr>,
    password: Arc<str>,
    request: crate::turn_logins::Request,
    short: bool,
) {
    // a source past its share is dropped before anything else is looked at; through DNS every request has one source, and
    // the listener has counted them
    if !short && !app.vk.admit(peer.ip(), crate::vk_server::now_secs()) {
        return;
    }
    // the owner switched the way off; another server's listener on this machine may still hand its questions on
    if short && dns_way_closed(&*app.db.read().await) {
        return;
    }
    let source = if short { crate::vk_server::Source::Dns } else { crate::vk_server::Source::Address(peer.ip()) };
    let step = app.vk.take_direct(&password, &request, source, crate::vk_server::now_secs());
    let fresh = matches!(step, crate::vk_server::DirectStep::Fresh { .. });
    let logins = match step {
        crate::vk_server::DirectStep::Ignore => return,
        crate::vk_server::DirectStep::Again(logins) => logins,
        crate::vk_server::DirectStep::Fresh { password, request } => {
            let device = request.device.map_or(DeviceKey::Legacy, DeviceKey::Id);
            // the first groups now, the rest through the tunnel at the run's first connect; an answer within the
            // client's wait whatever VK does — «busy» then, and the logins being made kept for its next ask (F3)
            let streams = u32::from(request.streams);
            let made = {
                let (app, password) = (app.clone(), password.clone());
                tokio::spawn(async move { turn_logins_for(&app, &password, device, streams, LoginsFor::Direct).await })
            };
            let logins = match tokio::time::timeout(crate::vk_server::DIRECT_ANSWER_WITHIN, made).await {
                Ok(Ok(logins)) => logins,
                _ => crate::turn_logins::Logins {
                    version: crate::turn_logins::VERSION,
                    refused: crate::turn_logins::refusal::BUSY.to_owned(),
                    ..Default::default()
                },
            };
            log_event(
                &app,
                "INFO",
                "VK",
                &format!(
                    "Логины TURN {}: pass={}{} групп {}{}",
                    if short { "через DNS" } else { "напрямую" },
                    secret_tag(&password),
                    device.log_tag(),
                    logins.groups.len(),
                    if logins.refused.is_empty() { String::new() } else { format!(", отказ {}", logins.refused) }
                ),
            );
            app.vk.answered(&password, &request, source, &logins, crate::vk_server::now_secs());
            logins
        }
    };
    if short {
        let keys = crate::turn_logins::Keys::of(&password);
        // one that does not fit is not answered: a refusal would end the phone's direct tries too
        match crate::turn_logins::seal_short_answer(&keys, request.ask, &logins) {
            Some(payload) => {
                let _ = command(&app, ProtocolCommand::SendRaw { peer, local_ip, payload });
            }
            None if fresh => log_event(&app, "WARN", "VK", "Логин TURN не уместился в ответ DNS"),
            None => {}
        }
        return;
    }
    // sealed anew for each request answered, a resend's too: no two answers alike (the review's F2)
    for payload in crate::turn_logins::seal_answer(&crate::turn_logins::Keys::of(&password), request.ask, &logins) {
        let _ = command(&app, ProtocolCommand::SendRaw { peer, local_ip, payload });
    }
}

/// What a client of `password`'s `device` gets for `streams` streams: its logins, at most its password's stream
/// limit (D4), or why none — the password off, the server not on «С сервера», no working account, VK busy.
/// «С сервера»: the streams a request is issued logins for now, and the streams its answer says. A direct answer carries the
/// first groups, the rest come through the tunnel (F3). The answer says the password's own limit — never this ask — so the
/// client counts what it holds against its own setting capped by it (the review's F11, the verify's N1: a raised
/// «Потоки» is then not covered, and is asked for).
fn turn_logins_streams(asked: u32, limit: u32, direct: bool) -> (u32, u32) {
    let limit = limit.max(1);
    let asked = asked.clamp(1, limit);
    (if direct { asked.min(crate::vk_server::DIRECT_MAX_STREAMS) } else { asked }, limit)
}

/// What a client's logins are made for: a direct request, a connect's push, or a push that also makes the first group again
/// while it has hours left (card p3-from-server-start).
#[derive(Clone, Copy, PartialEq, Eq)]
enum LoginsFor {
    Direct,
    Connect,
    Early,
}

async fn turn_logins_for(
    app: &Arc<App>,
    password: &str,
    device: DeviceKey,
    streams: u32,
    way: LoginsFor,
) -> crate::turn_logins::Logins {
    use crate::turn_logins::{Logins, VERSION, refusal};
    let refused = |why: &str| Logins { version: VERSION, refused: why.to_owned(), ..Default::default() };
    let asked_as = device.id();
    let direct = way == LoginsFor::Direct;
    let (limit, device, asker, order, no_dns) = {
        let db = app.db.read().await;
        let Ok(access) = getconf_credential_access(&db, password) else {
            return refused(refusal::DENIED);
        };
        if db.vk_calls() != crate::model::VK_CALLS_SERVER {
            return refused(refusal::OFF);
        }
        // a direct request names its device itself: no more of a password's devices wait — got logins, never connected
        // — than its B6 limit (the review's F2; the operator on the verify's N2, 2026-12-04: «только ждущие»); a connected
        // session's device is B6's to count
        // card p3-limits-server: a key of one device under swg-panel has one entry for whichever device it is
        let one = newest_replaces(&db, &access);
        let asker = if direct {
            let waiting = if one { None } else { device_limit_access(&db, &access) };
            crate::vk_server::Asker::Direct { waiting: waiting.map(|limit| limit as usize) }
        } else if way == LoginsFor::Early {
            crate::vk_server::Asker::Early
        } else {
            crate::vk_server::Asker::Connected
        };
        let device = if one { DeviceKey::Legacy } else { device };
        // card p3-controls-server: a device the owner's switches would turn away gets no logins either, or it would take the
        // waiting place of one that has its own. The request does not say `o1`, so an id is given the benefit of the doubt: its
        // GETCONF is judged on the word. A connected session was admitted: its push goes on
        if direct
            && let CredentialAccess::Slot(key) = &access
            && let Some(why) = db.turns_away(key, asked_as, true, crate::model::now())
        {
            return refused(if why == crate::owner_controls::DENIED_DEACTIVATED { refusal::DENIED } else { refusal::DEVICES });
        }
        let no_dns = dns_way_closed(&db);
        // the provider order and the Dion room (card p3-dion) from this snapshot: the server keeps no copy of either
        (resolve_worker_limit_access(&db, &access).unwrap_or(u32::from(MAX_STREAM_WORKERS_U16)), device, asker, db.call_order(), no_dns)
    };
    let (now, limit) = turn_logins_streams(streams, limit, direct);
    match app.vk.issue_in(password, device, now, asker, &order).await {
        Ok(mut logins) => {
            logins.streams = limit;
            logins.no_dns = no_dns;
            logins
        }
        Err(why) => {
            if let crate::vk_server::Refused::Busy(detail) | crate::vk_server::Refused::Limited(detail) = &why {
                log_event(app, "WARN", "VK", &format!("Логины TURN не выданы: {detail}"));
            }
            refused(why.code())
        }
    }
}

/// Whether a client asks no name of this server (card p3-dns-question): its owner closed the way. Under swg-panel the node says
/// it is open (card p3-dns-swg); one that does not hands nothing over, and a phone would name the server's address for nothing.
fn dns_way_closed(db: &crate::model::Database) -> bool {
    if crate::swgpanel::run_by_swg() { db.swg_net_dns.is_none() } else { db.net_dns_off }
}

/// «С сервера» (D5a): the logins of a client that reads `TURNLOGINS`, sent on its worker-1 session, chunked as HASHES.
async fn push_turn_logins(app: &Arc<App>, password: &str, device: DeviceKey, session_id: u64, streams: u32, way: LoginsFor) {
    let logins = turn_logins_for(app, password, device, streams, way).await;
    // nothing the client must hear at every sweep: it holds hours, or none since its connect (a run on its own call)
    if way == LoginsFor::Early && !logins.refused.is_empty() && !app.vk.hears_a_refusal(password, device) {
        return;
    }
    let Ok(json) = serde_json::to_string(&logins) else {
        return;
    };
    send_chunked(&ControlWriter { app, session_id }, "TURNLOGINS", json).await;
}

/// «С сервера» (D5a): every few minutes, fresh logins to each connected client whose group ends soon — one
/// sweep over the issued logins, no timer a client (review 2, Round 9).
pub async fn turn_logins_sweep(app: Arc<App>) {
    let mut ticker = tokio::time::interval(crate::vk_server::SWEEP_EVERY);
    ticker.tick().await;
    loop {
        ticker.tick().await;
        for (password, device, session_id) in app.vk.due(|session_id| app.sessions.contains_key(&session_id)) {
            if !app.vk.still_due(&password, device) {
                continue;
            }
            let streams = app
                .sessions
                .get(&session_id)
                .map(|session| session.desired_stream_count.load(Ordering::Acquire) as u32)
                .unwrap_or(0);
            push_turn_logins(&app, &password, device, session_id, streams, LoginsFor::Early).await;
        }
    }
}

async fn process_control_payload_event(
    app: Arc<App>,
    address: SocketAddr,
    session_id: u64,
    payload: Vec<u8>,
) {
    let session = app
        .sessions
        .get(&session_id)
        .and_then(|entry| (entry.value().id == session_id).then(|| entry.value().clone()));
    if let Some(session) = session
        && let Err(error) = process_control_payload(&app, &session, &payload).await
    {
        log_event(
            &app,
            "WARN",
            "SESSION",
            &format!("{address}: control payload rejected: {error}"),
        );
    }
}

async fn process_ingress_before_tunnel_event(
    app: Arc<App>,
    address: SocketAddr,
    session_id: u64,
    payload: Vec<u8>,
) {
    let session = app
        .sessions
        .get(&session_id)
        .and_then(|entry| (entry.value().id == session_id).then(|| entry.value().clone()));
    if let Some(session) = session {
        if let Err(error) = ensure_control_tunnel(&app, &session).await {
            log_event(
                &app,
                "WARN",
                "TUN",
                &format!("{address}: tunnel setup pending: {error}"),
            );
        } else {
            let _ = command(&app, ProtocolCommand::InjectTun { session_id, payload });
        }
    }
}

struct ControlWriter<'a> {
    app: &'a Arc<App>,
    session_id: u64,
}

impl ControlWriter<'_> {
    async fn write(&self, payload: &[u8]) -> Result<()> {
        command(
            self.app,
            ProtocolCommand::SendPlain {
                session_id: self.session_id,
                payload: payload.to_vec(),
            },
        )
    }
}

async fn process_control_payload(
    app: &Arc<App>,
    session: &Arc<Session>,
    payload: &[u8],
) -> Result<()> {
    let writer = ControlWriter {
        app,
        session_id: session.id,
    };
    if payload.starts_with(b"GETCONF:") {
        let text = std::str::from_utf8(payload)?;
        return handle_getconf(app, &writer, session, text).await;
    }
    if payload.starts_with(b"GETWORKERS:") {
        let text = std::str::from_utf8(payload)?;
        return handle_getworkers(app, &writer, session, text).await;
    }
    if payload.starts_with(NOTICE_ACK) {
        if let Some((id, rev)) = parse_notice_ack(payload) {
            take_notice_ack(app, &session.password, id, rev).await;
        }
        return Ok(());
    }
    if payload.starts_with(STREAM_KEEP) {
        // the streams the client's run keeps, on one of them: the rest of that run's sessions go
        if let Some((generation, mask)) = parse_stream_keep(payload)
            && keep_streams(app, session, mask)
        {
            writer.write(format!("KEPT:{generation}").as_bytes()).await?;
        }
        return Ok(());
    }
    if payload.starts_with(b"DISCONNECT:") {
        let text = std::str::from_utf8(payload)?;
        let content = text.strip_prefix("DISCONNECT:").unwrap_or_default().trim();
        let mut parts = content.splitn(2, '|');
        let pass_part = parts.next().unwrap_or("").trim();
        let salt = parts.next().unwrap_or("").trim();
        match handle_disconnect(app, session, pass_part, salt).await {
            Ok(_) => {
                let _ = writer.write(b"OK:disconnected").await;
            }
            Err(response) => writer.write(response.as_bytes()).await?,
        }
        return Ok(());
    }
    Ok(())
}

async fn handle_getworkers(
    app: &Arc<App>,
    writer: &ControlWriter<'_>,
    session: &Arc<Session>,
    text: &str,
) -> Result<()> {
    let raw = text.strip_prefix("GETWORKERS:").unwrap_or_default().trim();
    let (pass_part, count_part) = if let Some((p, cnt)) = raw.split_once('|') {
        (p.trim(), cnt.trim())
    } else {
        ("", raw)
    };
    let requested = count_part.parse::<u32>().unwrap_or(0);

    let db = db_read(app).await?;
    let password = if !pass_part.is_empty() {
        pass_part.to_string()
    } else {
        session.password.clone()
    };
    let access = getconf_credential_access(&db, &password);
    let server_limit = access
        .as_ref()
        .ok()
        .and_then(|a| resolve_worker_limit_access(&db, a));

    let (agreed, limit_val) = match server_limit {
        Some(limit) if (3..=MAX_STREAM_WORKERS_U16 as u32).contains(&limit) => {
            let eff = if (3..=MAX_STREAM_WORKERS_U16 as u32).contains(&requested) {
                requested.min(limit)
            } else if requested < 3 {
                3.min(limit)
            } else {
                limit
            };
            (eff, limit)
        }
        _ => {
            let req = if (3..=MAX_STREAM_WORKERS_U16 as u32).contains(&requested) {
                requested
            } else if requested > MAX_STREAM_WORKERS_U16 as u32 {
                MAX_STREAM_WORKERS_U16 as u32
            } else {
                3
            };
            (req, 0)
        }
    };

    let generation_id = session.generation_id.load(Ordering::Acquire);
    // B6: this device's run; two devices that started in the same second share a generation
    for s in app.sessions.iter() {
        if s.password == password
            && s.device == session.device
            && s.generation_id.load(Ordering::Acquire) == generation_id
        {
            s.desired_stream_count
                .store(agreed as u64, Ordering::Release);
        }
    }
    let _ = command(
        app,
        ProtocolCommand::UpdateDesiredStreams {
            password: password.clone(),
            device: session.device,
            generation_id,
            desired_count: agreed as u16,
        },
    );

    let response = format!("TUNWORKERS:{agreed}:{limit_val}");
    log_event(
        app,
        "INFO",
        "WORKERS",
        &format!(
            "TUNWORKERS pass={} requested={requested} agreed={agreed} limit={limit_val}",
            secret_tag(&password)
        ),
    );
    writer.write(response.as_bytes()).await?;
    Ok(())
}

fn getconf_credential_access(
    db: &Database,
    password: &str,
) -> std::result::Result<CredentialAccess, &'static str> {
    let token = password.trim();
    if token.is_empty() {
        return Err("DENIED:wrong_password");
    }
    if !db.main_password.is_empty() && secret_eq(&db.main_password, token) {
        return Ok(CredentialAccess::Main);
    }
    if let Some((slot_key, entry)) = db.passwords.get_key_value(token) {
        if entry.is_deactivated {
            return Err("DENIED:deactivated");
        }
        if is_expired(entry) {
            return Err("DENIED:expired");
        }
        return Ok(CredentialAccess::Slot(slot_key.clone()));
    }
    Err("DENIED:wrong_password")
}

/// Card p3-limits-server: how many devices of a credential may be on at once; none: no limit — the owner's main password on
/// a standalone server. Under swg-panel that password is the instance's, and one device, as before the card.
fn device_limit_access(db: &Database, access: &CredentialAccess) -> Option<u32> {
    let desired = crate::swgpanel::run_by_swg();
    match access {
        CredentialAccess::Main => desired.then_some(crate::model::DESIRED_DEVICE_LIMIT),
        CredentialAccess::Slot(key) => db.passwords.get(key).map(|entry| db.device_limit_of(entry, desired)),
    }
}

/// Card p3-limits-server: whether the newest device of a credential replaces the other, whatever app either is: under
/// swg-panel at a limit of 1, as when every client there was its password's one device. Standalone a limit of 1 refuses
/// (`decide_admission`), as it has since B6b.
fn newest_replaces(db: &Database, access: &CredentialAccess) -> bool {
    crate::swgpanel::run_by_swg() && device_limit_access(db, access) == Some(1)
}

/// Card p3-limits-server: the streams a client is told and holds. «Потоки» is a cap: the smaller of the client's own count and
/// the limit. Its count is GETCONF's field 5 first (the run's own number, on every stream), else the one agreed before, so
/// that a raised limit is not held down by a count agreed under the lower one; a client that says neither gets the limit.
/// With no limit the agreed count comes first, as before the card.
fn effective_streams(limit: Option<u16>, asked: u16, agreed: u16) -> u16 {
    let agreed = Some(agreed).filter(|count| (3..=MAX_STREAM_WORKERS_U16).contains(count));
    let asked = Some(asked).filter(|count| *count > 0);
    match limit {
        Some(limit) => asked.or(agreed).unwrap_or(limit).min(limit),
        None => agreed.or(asked).unwrap_or(3),
    }
}

fn resolve_worker_limit_access(db: &Database, access: &CredentialAccess) -> Option<u32> {
    // card p3-limits-server: under swg-panel only what desired.json wrote on the password counts; a group's or the owner's
    // value from before a take-over does not
    let desired = crate::swgpanel::run_by_swg();
    match access {
        CredentialAccess::Main => db
            .main_workers
            .filter(|&w| !desired && (3..=MAX_STREAM_WORKERS_U16 as u32).contains(&w)),
        CredentialAccess::Slot(key) => {
            if let Some(entry) = db.passwords.get(key) {
                if let Some(w) = entry.workers
                    && (3..=MAX_STREAM_WORKERS_U16 as u32).contains(&w)
                {
                    return Some(w);
                }
                if !desired
                    && !entry.group_id.is_empty()
                    && let Some(group) = db.groups.get(&entry.group_id)
                    && let Some(w) = group.workers
                    && (3..=MAX_STREAM_WORKERS_U16 as u32).contains(&w)
                {
                    return Some(w);
                }
            }
            None
        }
    }
}

fn resolve_routing_rule_access<'a>(
    db: &'a Database,
    access: &CredentialAccess,
) -> Option<&'a crate::model::RoutingRule> {
    match access {
        CredentialAccess::Main => {
            if !db.main_routing_rule_id.is_empty() {
                db.routing_rules.get(&db.main_routing_rule_id)
            } else {
                None
            }
        }
        CredentialAccess::Slot(key) => {
            if let Some(entry) = db.passwords.get(key) {
                if !entry.routing_rule_id.is_empty()
                    && let Some(rule) = db.routing_rules.get(&entry.routing_rule_id)
                {
                    return Some(rule);
                }
                if !entry.group_id.is_empty()
                    && let Some(group) = db.groups.get(&entry.group_id)
                    && !group.routing_rule_id.is_empty()
                {
                    return db.routing_rules.get(&group.routing_rule_id);
                }
            }
            None
        }
    }
}

fn session_epoch_identity(session: &Session) -> SessionEpochIdentity {
    SessionEpochIdentity {
        password: session.password.clone(),
        device: session.device,
        generation_id: session.generation_id.load(Ordering::Acquire),
        session_salt: lock_unpoison(&session.session_salt).clone(),
    }
}

fn set_public_epoch(session: &Session, generation_id: u64, session_salt: &str) {
    session
        .generation_id
        .store(generation_id, Ordering::Release);
    *lock_unpoison(&session.session_salt) = session_salt.to_owned();
}

fn current_password_epoch(app: &Arc<App>, password: &str, slot: &Arc<PasswordEpochSlot>) -> bool {
    app.password_epochs
        .get(password)
        .is_some_and(|entry| Arc::ptr_eq(entry.value(), slot))
}

async fn lock_password_epoch(
    app: &Arc<App>,
    password: &str,
) -> (
    Arc<PasswordEpochSlot>,
    OwnedMutexGuard<PasswordEpochState>,
    bool,
) {
    loop {
        let (slot, created) =
            if let Some(existing) = app.password_epochs.get(password).map(|e| e.value().clone()) {
                (existing, false)
            } else {
                let fresh = Arc::new(PasswordEpochSlot::new(
                    PasswordEpochState::default(),
                    unix_time_ms(),
                ));
                match app.password_epochs.entry(password.to_owned()) {
                    dashmap::mapref::entry::Entry::Occupied(entry) => (entry.get().clone(), false),
                    dashmap::mapref::entry::Entry::Vacant(entry) => {
                        entry.insert(fresh.clone());
                        (fresh, true)
                    }
                }
            };
        let guard = slot.epoch.clone().lock_owned().await;
        slot.last_used_ms.store(unix_time_ms(), Ordering::Relaxed);
        if current_password_epoch(app, password, &slot) {
            return (slot, guard, created);
        }
    }
}

async fn lock_existing_password_epoch(
    app: &Arc<App>,
    password: &str,
) -> Option<(Arc<PasswordEpochSlot>, OwnedMutexGuard<PasswordEpochState>)> {
    loop {
        let slot = app
            .password_epochs
            .get(password)
            .map(|entry| entry.value().clone())?;
        let guard = slot.epoch.clone().lock_owned().await;
        slot.last_used_ms.store(unix_time_ms(), Ordering::Relaxed);
        if current_password_epoch(app, password, &slot) {
            return Some((slot, guard));
        }
    }
}

fn rejected_session_is_request(
    session: &Session,
    password: &str,
    generation_id: u64,
    session_salt: &str,
) -> bool {
    let identity = session_epoch_identity(session);
    identity.password.is_empty()
        || (identity.password == password
            && identity.generation_id == generation_id
            && identity.session_salt == session_salt)
}

fn drop_exact_session(app: &Arc<App>, session: &Arc<Session>) {
    let _ = command(
        app,
        ProtocolCommand::DropSession {
            session_id: session.id,
        },
    );
    if let Some((_, removed)) = app
        .sessions
        .remove_if(&session.id, |_, current| current.id == session.id)
    {
        removed.cancel_token.cancel();
    }
}

fn getconf_log_status(response: &str) -> &str {
    if response.starts_with("TUNCONF:") {
        "TUNCONF"
    } else {
        response
    }
}

fn log_getconf_result(
    app: &Arc<App>,
    session: &Arc<Session>,
    password: &str,
    generation_id: Option<u64>,
    worker_id: Option<u16>,
    desired_count: Option<u16>,
    response: &str,
) {
    let generation = generation_id
        .map(|value| value.to_string())
        .unwrap_or_else(|| "?".to_owned());
    let worker = worker_id
        .map(|value| value.to_string())
        .unwrap_or_else(|| "?".to_owned());
    let desired = desired_count
        .map(|value| value.to_string())
        .unwrap_or_else(|| "?".to_owned());
    let pass = if !password.is_empty() {
        secret_tag(password)
    } else {
        "-".to_owned()
    };
    log_event(
        app,
        "INFO",
        "GETCONF",
        &format!(
            "GETCONF {} pass={}{} gen={} worker={}/{} -> {}",
            session.address,
            pass,
            session.device.log_tag(),
            generation,
            worker,
            desired,
            getconf_log_status(response)
        ),
    );
}

/// The sessions of `device`'s older runs of `password` (B6: another device's stay).
pub fn purge_stale_password_sessions(
    app: &Arc<App>,
    password: &str,
    device: DeviceKey,
    generation_id: u64,
    session_salt: &str,
    current_session_id: u64,
) {
    let candidates = app
        .sessions
        .iter()
        .filter_map(|entry| {
            let session = entry.value();
            if session.id == current_session_id || session.device != device {
                return None;
            }
            let identity = session_epoch_identity(session);
            (identity.password == password
                && (identity.generation_id != generation_id
                    || identity.session_salt != session_salt))
                .then_some((session.id, session.address))
        })
        .collect::<Vec<_>>();
    for (session_id, address) in candidates {
        let _ = command(app, ProtocolCommand::DropSession { session_id });
        if let Some((_, removed)) = app
            .sessions
            .remove_if(&session_id, |_, current| current.id == session_id)
        {
            removed.cancel_token.cancel();
            log_event(
                app,
                "INFO",
                "SESSION",
                &format!(
                    "Purged stale session for password {} at {address}",
                    crate::model::secret_tag(password)
                ),
            );
        }
    }
}

/// A KEEP (card p3-dynamic-streams): every session of the sender's own device and run (password, generation, salt) whose
/// worker id is not in `mask` goes, the sender never; the engine's repair round stops asking for those ids
/// (`ProtocolCommand::KeepStreams`) until one registers again. A sender with no run yet (no GETCONF: no password) is
/// nobody's: nothing goes, and no answer.
fn keep_streams(app: &Arc<App>, sender: &Arc<Session>, mask: u128) -> bool {
    let run = session_epoch_identity(sender);
    let Some(dropped) = streams_let_go(&app.sessions, sender, &run, mask) else {
        return false;
    };
    let mut ids = Vec::with_capacity(dropped.len());
    for (session_id, worker_id) in dropped {
        let _ = command(app, ProtocolCommand::DropSession { session_id });
        if let Some((_, removed)) = app
            .sessions
            .remove_if(&session_id, |_, current| current.id == session_id)
        {
            removed.cancel_token.cancel();
            ids.push(worker_id);
        }
    }
    let _ = command(
        app,
        ProtocolCommand::KeepStreams {
            password: run.password.clone(),
            generation_id: run.generation_id,
            session_salt: run.session_salt.clone(),
            mask,
        },
    );
    if !ids.is_empty() {
        ids.sort_unstable();
        log_event(
            app,
            "INFO",
            "STREAM",
            &format!(
                "Streams let go: pass={}{} gen={} dropped={ids:?}",
                secret_tag(&run.password),
                sender.device.log_tag(),
                run.generation_id
            ),
        );
    }
    true
}

/// The sessions a KEEP drops: (session id, worker id) of the sender's own device and run whose worker id is not kept;
/// `None` for a sender with no run yet (no GETCONF, no password), which would match every other such session. A session
/// whose GETCONF is still being handled (its worker id not known yet: `u64::MAX`, no route yet) is not dropped: at a
/// run's start the KEEP of its first stream would otherwise drop the next one mid-GETCONF (the verify's V2).
fn streams_let_go(
    sessions: &dashmap::DashMap<u64, Arc<Session>>,
    sender: &Session,
    run: &SessionEpochIdentity,
    mask: u128,
) -> Option<Vec<(u64, u64)>> {
    if run.password.is_empty() {
        return None;
    }
    let dropped = sessions
        .iter()
        .filter_map(|entry| {
            let session = entry.value();
            let worker_id = session.worker_id.load(Ordering::Acquire);
            if session.id == sender.id
                || session.device != run.device
                || worker_id == u64::MAX
                || keeps_worker(mask, worker_id)
            {
                return None;
            }
            let identity = session_epoch_identity(session);
            (identity.password == run.password
                && identity.generation_id == run.generation_id
                && identity.session_salt == run.session_salt)
                .then_some((session.id, worker_id))
        })
        .collect();
    Some(dropped)
}

fn purge_replaced_worker_sessions(
    app: &Arc<App>,
    password: &str,
    device: DeviceKey,
    generation_id: u64,
    session_salt: &str,
    worker_id: u64,
    current_session_id: u64,
) {
    let candidates = app
        .sessions
        .iter()
        .filter_map(|entry| {
            let session = entry.value();
            if session.id == current_session_id
                || session.device != device
                || session.worker_id.load(Ordering::Acquire) != worker_id
            {
                return None;
            }
            let identity = session_epoch_identity(session);
            (identity.password == password
                && identity.generation_id == generation_id
                && identity.session_salt == session_salt)
                .then_some(session.id)
        })
        .collect::<Vec<_>>();
    for session_id in candidates {
        let _ = command(app, ProtocolCommand::DropSession { session_id });
        if let Some((_, removed)) = app
            .sessions
            .remove_if(&session_id, |_, current| current.id == session_id)
        {
            removed.cancel_token.cancel();
        }
    }
}

/// B6 (D21): which of a password's devices a session belongs to. A client of 2.6 sends `dev=<32 hex>` after the six fields
/// every 2.5 client sends (an HMAC of its install key and the password, B6c), so each of its devices has its own runs and
/// tunnel address. A client that sends none — 2.5.x, csq-socks, the iOS app — is the password's one `Legacy` device, and
/// so is every client of the 2.1 format. Told apart on every server since card p3-limits-server: this is parsed on the
/// dataplane, which has no store, and the limit then says what a second device meets.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Hash)]
pub enum DeviceKey {
    #[default]
    Legacy,
    Id(u128),
}

impl DeviceKey {
    fn from_getconf(parts: &[&str]) -> Self {
        parts
            .iter()
            .skip(6)
            .filter_map(|field| field.trim().strip_prefix("dev="))
            .find_map(|hex| {
                if hex.len() == 32 && hex.bytes().all(|byte| byte.is_ascii_hexdigit()) {
                    u128::from_str_radix(hex, 16).ok()
                } else {
                    None
                }
            })
            .map_or(Self::Legacy, Self::Id)
    }

    /// The id its client sent; none for the legacy device.
    fn id(self) -> Option<u128> {
        match self {
            Self::Legacy => None,
            Self::Id(id) => Some(id),
        }
    }

    /// For the log: ` dev=` and the id's first 8 hex digits, as the client logs it; nothing for the legacy device.
    fn log_tag(self) -> String {
        match self {
            Self::Legacy => String::new(),
            Self::Id(id) => format!(" dev={:08x}", (id >> 96) as u32),
        }
    }
}

/// What a client announced in GETCONF: a field `caps=<name>,<name>…` after the six fields every 2.5 client sends. A
/// stock 2.5 server never reads past field 5, so the field is invisible to it (tested on the shipped 2.5.3 and the stock
/// 2.5.0 core, B3).
#[derive(Debug, Default, PartialEq, Eq)]
struct ClientCaps {
    /// `h1`: reads `HASHES:` (S8)
    hashes: bool,
    /// `t1`: runs «С сервера» and reads `TURNLOGINS:` (card p3-vk-server-calls)
    turn_logins: bool,
    /// `c1`: takes call packets — RTCP and silent audio (card p3-rtcp-idle-like-call)
    call: bool,
    /// `r1`: numbers voice and video each on its own SSRC, and takes them so (card p3-rtp-header-like-vk)
    rtp: bool,
    /// `i1`: opens each stream with an ICE check and keeps them going (card p3-ice-in-channel) — a key whose DTLS session
    /// comes without it is listed as one the lock would cut
    ice: bool,
    /// `n1`: reads `NOTICE:` and confirms each message with `NOTICEACK:` (S9, card p3-b8-notices) — said only by an app's
    /// run, which stores and shows them
    notices: bool,
    /// `o1` (card p3-controls-server): holds to the owner's restrictions — the streams limit, a forced rule, the client settings —
    /// and sends a device id. It is the app's word, not a proof
    follows: bool,
    /// `w1` (card p3-networks): a router's program that takes traffic to the networks behind it, and whose owner allowed that;
    /// reads `NETWORKS:`
    carries: bool,
}

impl ClientCaps {
    fn from_getconf(parts: &[&str]) -> Self {
        let mut caps = Self::default();
        for name in parts
            .iter()
            .skip(6)
            .filter_map(|field| field.trim().strip_prefix("caps="))
            .flat_map(|list| list.split(','))
        {
            match name.trim() {
                "h1" => caps.hashes = true,
                "t1" => caps.turn_logins = true,
                "c1" => caps.call = true,
                "r1" => caps.rtp = true,
                "i1" => caps.ice = true,
                "n1" => caps.notices = true,
                "o1" => caps.follows = true,
                "w1" => caps.carries = true,
                _ => {}
            }
        }
        caps
    }
}

/// What a GETCONF's client said of its packets: S2 (card p3-rtcp-idle-like-call) whether it takes call packets (`c1`);
/// card p3-rtp-header-like-vk whether it numbers voice and video apart (`r1`).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
struct GetconfWords {
    call: bool,
    rtp: bool,
}

/// Read where each session is made from the GETCONF that makes it — on the dataplane, once a session.
fn getconf_words(payload: &[u8]) -> GetconfWords {
    let Some(content) = std::str::from_utf8(payload)
        .ok()
        .and_then(|text| text.strip_prefix("GETCONF:"))
    else {
        return GetconfWords::default();
    };
    let parts: Vec<&str> = content.trim().split('|').collect();
    let caps = ClientCaps::from_getconf(&parts);
    GetconfWords { call: caps.call, rtp: caps.rtp }
}

/// Card p3-ice-in-channel: whether a GETCONF's client checks (`i1`).
fn getconf_ice(payload: &[u8]) -> bool {
    std::str::from_utf8(payload)
        .ok()
        .and_then(|text| text.strip_prefix("GETCONF:"))
        .is_some_and(|content| ClientCaps::from_getconf(&content.trim().split('|').collect::<Vec<_>>()).ice)
}

/// S8: the hashes this credential's link carries (web_panel's link builders take the same inputs).
fn link_hashes_for_access(db: &Database, access: &CredentialAccess) -> Vec<String> {
    let (own, token_mode, owner) = match access {
        CredentialAccess::Main => db.main_link_inputs(),
        CredentialAccess::Slot(key) => match db.passwords.get(key) {
            Some(entry) => db.entry_link_inputs(entry),
            None => return Vec::new(),
        },
    };
    crate::model::link_hashes(own, token_mode, owner)
}

/// S8: the HASHES message for this GETCONF, if one goes out: only to a client that announced `h1` (an old client takes
/// any unknown message for tunnel data), only on worker ≤ 1 of an accepted session, as ROUTING, and never an empty set
/// (an empty set never replaces a working one).
///
/// Card p3-teams-links: the server's VK Teams links ride in a field of their own, `teams` — never in `hashes`, which an
/// app before the card takes for VK hashes and puts in place of the owner's set. The message goes when either list holds
/// one; an app before the card ignores a message whose `hashes` is empty (ReceivedHashes takes 1–16).
///
/// Card p3-controls-server: `set`, the client settings the owner fixed — for a client that said `o1` (`Some`), and then always,
/// also empty and with no links to send, so that «nothing is fixed any more» arrives. With it, where the owner fixed them, the
/// server's way of calls and its provider (card p3-controls-app), as a link names them: a phone on a plain link knows only those of
/// the day its link was made, and `prov` alone says the provider of the links sent here, which under «С сервера» are none.
///
/// Card p3-dns-word: `no_dns` beside `set`, true and false both, the word the logins carry ([`dns_way_closed`]): a client on
/// its own call reads no logins, and one that keeps the last word it heard must hear that the way is open again.
#[allow(clippy::too_many_arguments)]
fn hashes_message(
    caps: &ClientCaps,
    worker_id: u16,
    rejected: bool,
    hashes: &[String],
    teams: &[String],
    dion: &[String],
    prov: &str,
    set: Option<&(crate::owner_controls::ClientSet, &'static str, &'static str, bool)>,
) -> Option<String> {
    let no_links = !caps.hashes || (hashes.is_empty() && teams.is_empty() && dion.is_empty());
    if rejected || worker_id > 1 || (no_links && set.is_none()) {
        return None;
    }
    let mut message = serde_json::json!({ "version": 1, "hashes": hashes });
    if !teams.is_empty() {
        message["teams"] = serde_json::json!(teams);
    }
    // card p3-dion: the server's Dion room, a field of its own (an app before the card reads named fields only)
    if !dion.is_empty() {
        message["dion"] = serde_json::json!(dion);
    }
    // and «Провайдер» when it is Dion (the review's F15): a phone on a plain link follows the owner's change; none is VK
    if prov == crate::model::PROV_DION {
        message["prov"] = serde_json::json!(prov);
    }
    if let Some((set, way, main, no_dns)) = set {
        message["set"] = serde_json::json!(set);
        message["no_dns"] = serde_json::json!(no_dns);
        if set.calls {
            message["calls"] = serde_json::json!(way);
        }
        if set.prov {
            message["prov"] = serde_json::json!(main);
        }
    }
    serde_json::to_string(&message).ok()
}

/// S9 (card p3-b8-notices): a client's confirmation of one message, `NOTICEACK:<id>:<rev>` — sent by a core that said `n1`
/// for each message of a set it took; counted for the session's own password, never for one the payload names
const NOTICE_ACK: &[u8] = b"NOTICEACK:";

/// S9: whether a GETCONF's session gets the password's messages — a client that said `n1`, an accepted session, worker ≤ 1
/// (as ROUTING and HASHES)
fn sends_notices(caps: &ClientCaps, worker_id: u16, rejected: bool) -> bool {
    caps.notices && !rejected && worker_id <= 1
}

/// `NOTICEACK:<id>:<rev>` → (id, rev); anything else (a long or odd id, a rev that is no number) is no ack
fn parse_notice_ack(payload: &[u8]) -> Option<(&str, u32)> {
    let text = std::str::from_utf8(payload.strip_prefix(NOTICE_ACK)?).ok()?;
    let (id, rev) = text.trim().split_once(':')?;
    crate::model::valid_notice_id(id).then_some(())?;
    Some((id, rev.parse().ok().filter(|rev| *rev > 0)?))
}

/// S9: the set a password's client is sent — the live messages aimed at it, newest first, each with the seconds it has
/// left (`expires_in`: the phone counts its expiry from when it got the set, whatever its clock says)
fn notices_message(db: &Database, password: &str, now: i64, standalone: bool) -> String {
    let notices: Vec<serde_json::Value> = db
        .notices_for(password, now, standalone)
        .into_iter()
        .map(|n| {
            serde_json::json!({
                "id": n.id,
                "rev": n.rev,
                "text": n.text,
                "created_at": n.created_at,
                "expires_in": n.expires_at - now,
            })
        })
        .collect();
    serde_json::json!({ "version": 1, "notices": notices }).to_string()
}

async fn notices_json(app: &Arc<App>, password: &str) -> Result<String> {
    let db = db_read(app).await?;
    Ok(notices_message(&db, password, crate::model::now(), !crate::swgpanel::run_by_swg()))
}

/// S9: an ack held already costs a read lock; a new one is recorded under the write lock and its row queued there, so it
/// is ahead of any snapshot that drops it (an edit's)
async fn take_notice_ack(app: &Arc<App>, password: &str, id: &str, rev: u32) {
    let (now, standalone) = (crate::model::now(), !crate::swgpanel::run_by_swg());
    match db_read(app).await {
        Ok(db) if db.notice_ack_is_new(id, rev, password, now, standalone) => {}
        _ => return,
    }
    let mut db = app.db.write().await;
    if let Some(row) = db.record_notice_ack(id, rev, password, now, standalone) {
        app.db_persistence.submit_notice_acks(vec![row]);
    }
}

/// S9: after a change of the messages (the panel's, or desired.json's), every session that reads them gets its
/// password's set again, each on a task of its own: a long set is paced (card p3-core-words)
pub fn push_notices(app: &Arc<App>) {
    for entry in app.sessions.iter().filter(|entry| entry.value().reads_notices.load(Ordering::Acquire)) {
        send_notices(app, entry.value(), entry.value().password.clone());
    }
}

/// The password's whole set of messages to one session, the empty one too, and from here on the pushes reach it. One set of
/// a session at a time, read when its turn comes: none goes out after a newer one.
fn send_notices(app: &Arc<App>, session: &Arc<Session>, password: String) {
    let (app, session) = (app.clone(), session.clone());
    tokio::spawn(async move {
        let _sending = session.notice_send.lock().await;
        session.reads_notices.store(true, Ordering::Release);
        if let Ok(json) = notices_json(&app, &password).await {
            send_chunked(&ControlWriter { app: &app, session_id: session.id }, "NOTICE", json).await;
        }
    });
}

/// Sends `json` as `<PREFIX>:START:<n>`, `<PREFIX>:<i>:<n>:<base64 gzip>` in 650-byte chunks, `<PREFIX>:FINISH:<n>`:
/// ROUTING's framing, which S8's HASHES shares. A pause after every [`CHUNKS_AT_ONCE`]: sent at once, a long set ran over
/// the queues on its way and did not come whole (card p3-core-words). It ends with its session.
/// `json` is let go of before the first pause: after a restart many phones' sets are on their way at once.
async fn send_chunked(writer: &ControlWriter<'_>, prefix: &str, json: String) {
    use base64::Engine;
    use flate2::Compression;
    use flate2::write::GzEncoder;
    use std::io::Write;
    let mut encoder = GzEncoder::new(Vec::new(), Compression::default());
    let payload_bytes = if encoder.write_all(json.as_bytes()).is_ok()
        && let Ok(finish) = encoder.finish()
    {
        finish
    } else {
        json.as_bytes().to_vec()
    };
    drop(json);
    let encoded = base64::engine::general_purpose::STANDARD.encode(&payload_bytes);
    drop(payload_bytes);
    let chunk_size = 650;
    let total_chunks = encoded.len().div_ceil(chunk_size).max(1);
    let _ = writer.write(format!("{prefix}:START:{total_chunks}").as_bytes()).await;
    for i in 1..=total_chunks {
        let start = (i - 1) * chunk_size;
        let end = std::cmp::min(i * chunk_size, encoded.len());
        let chunk = if start < encoded.len() { &encoded[start..end] } else { "" };
        let _ = writer.write(format!("{prefix}:{i}:{total_chunks}:{chunk}").as_bytes()).await;
        if i % CHUNKS_AT_ONCE == 0 {
            tokio::time::sleep(CHUNKS_PAUSE).await;
            if !writer.app.sessions.contains_key(&writer.session_id) {
                return;
            }
        }
    }
    let _ = writer.write(format!("{prefix}:FINISH:{total_chunks}").as_bytes()).await;
}

/// Whether this rule's cleaning is new to this process: the warning is logged once per rule, not once per session.
fn note_cleaned_rule(id: &str) -> bool {
    static NOTED: std::sync::OnceLock<std::sync::Mutex<std::collections::HashSet<String>>> = std::sync::OnceLock::new();
    crate::lock_unpoison(NOTED.get_or_init(Default::default)).insert(id.to_owned())
}

/// B6: in one pass over the live sessions, the address a session of `password`'s `device` already has (another worker
/// of its run, or its older run until that is purged), and every address another (password, device) holds.
fn device_addresses(
    app: &Arc<App>,
    password: &str,
    device: DeviceKey,
    session_id: u64,
) -> (Option<[u8; 4]>, std::collections::HashSet<[u8; 4]>) {
    let mut own = None;
    let mut held = std::collections::HashSet::new();
    for entry in app.sessions.iter() {
        let session = entry.value();
        if session.id == session_id {
            continue;
        }
        let Some(ip) = *lock_unpoison(&session.tunnel_ip) else {
            continue;
        };
        if session.device == device && session.password == password {
            own.get_or_insert(ip);
        } else {
            held.insert(ip);
        }
    }
    (own, held)
}

/// B6: every address a live session holds — the owner's further devices hold pool addresses no row records, and a session
/// may outlive its row's claim, so a new row or an imported one must not take them.
pub fn held_addresses(app: &Arc<App>) -> std::collections::HashSet<[u8; 4]> {
    held_addresses_without(app, &[])
}

/// [held_addresses] but for the sessions of `gone`: passwords removed just now, whose sessions are about to end.
pub fn held_addresses_without(app: &Arc<App>, gone: &[String]) -> std::collections::HashSet<[u8; 4]> {
    app.sessions
        .iter()
        .filter(|entry| !gone.contains(&entry.value().password))
        .filter_map(|entry| *lock_unpoison(&entry.value().tunnel_ip))
        .collect()
}

/// B6: the tunnel address of a session of `password`'s `device`, chosen under the db write lock (`db`): the one the device
/// already has; else the one it had last (`remembered`) while it is the password's and free; else the password's own — the
/// row's, `.2` for the owner — or a further one of its row, the first no other device of it holds; else the lowest free pool
/// address, which the row keeps until it is given back (card p3-limits-server: addresses belong to the key; admission bounds how
/// many it can need). The owner's password has no row: its further devices hold addresses nothing records, as before.
/// Empty when none is left (NOCONF). A password's only device gets the password's own address, as before B6.
#[allow(clippy::too_many_arguments)]
fn device_tunnel_ip(
    app: &Arc<App>,
    db: &mut Database,
    access: &CredentialAccess,
    password: &str,
    device: DeviceKey,
    remembered: Option<[u8; 4]>,
    session_id: u64,
    changed: &mut bool,
) -> String {
    let (device_ip, held) = device_addresses(app, password, device, session_id);
    let mine: Vec<[u8; 4]> = match access {
        CredentialAccess::Main => crate::tun_device::parse_ipv4(&crate::model::owner_tunnel_ip()).into_iter().collect(),
        CredentialAccess::Slot(slot_key) => {
            let needs_ip = db
                .passwords
                .get(slot_key)
                .is_some_and(|entry| !crate::model::ip_in_pool(&entry.ip));
            let next_ip = if needs_ip { get_next_ip(db, &held) } else { None };
            let Some(entry) = db.passwords.get_mut(slot_key) else {
                return String::new();
            };
            if let Some(ip) = next_ip {
                entry.ip = ip;
                *changed = true;
            }
            entry.addresses().collect()
        }
    };
    let owner = *access == CredentialAccess::Main;
    let remembered = remembered.filter(|address| {
        mine.contains(address) || (owner && !db.passwords.values().any(|entry| entry.addresses().any(|taken| taken == *address)))
    });
    if let Some(ip) = choose_device_ip(device_ip, remembered, &mine, &held) {
        return std::net::Ipv4Addr::from(ip).to_string();
    }
    if mine.is_empty() {
        return String::new(); // the pool gave the row no address of its own
    }
    // card p3-controls-server: a further address of this key that went back a moment ago rests for every other key only
    let resting = match access {
        CredentialAccess::Slot(slot_key) => db.take_back_resting(slot_key, &held, now()),
        CredentialAccess::Main => None,
    };
    let Some(ip) = resting.map(|ip| std::net::Ipv4Addr::from(ip).to_string()).or_else(|| get_next_ip(db, &held)) else {
        return String::new();
    };
    if let CredentialAccess::Slot(slot_key) = access
        && let Some(entry) = db.passwords.get_mut(slot_key)
    {
        entry.extra_ips.push(ip.clone());
        *changed = true;
    }
    ip
}

/// B6: the address the device has (`live`: its other workers' or its older run's); else its last one (`remembered`) or the
/// first of the password's (`mine`, its own first) that no other device holds. None: each of them is another device's.
fn choose_device_ip(
    live: Option<[u8; 4]>,
    remembered: Option<[u8; 4]>,
    mine: &[[u8; 4]],
    held: &std::collections::HashSet<[u8; 4]>,
) -> Option<[u8; 4]> {
    live.or_else(|| remembered.into_iter().chain(mine.iter().copied()).find(|address| !held.contains(address)))
}

/// B6b: a device keeps its slot against a newcomer while its client sends anything. A 2.6 phone sleeps with its screen
/// off (P3 §1.9: the app holds no wake lock for an idle tunnel) and its keepalives come when it wakes, minutes apart,
/// so the 180 s of the 2.5 app, which was awake to send one every 10 s, would call every sleeping phone gone. 600 s is
/// the relay allocation's lifetime: a phone silent that long has no path through the relay left and reconnects when it
/// is used again, where it meets the limit like any other device.
const DEVICE_LIVE_SECS: u64 = 600;

/// B6b: what a GETCONF of a device meets at its password's limit.
#[derive(Debug, PartialEq, Eq)]
enum Admission {
    Admit,
    /// admitted once these devices — silent ones, stalest first, or the one the newest replaces — have given way
    Evict(Vec<DeviceKey>),
    /// `DENIED:device_limit`
    Refuse,
}

/// B6b: one of a password's devices with an admitted session (one that holds an address), and its latest packet.
#[derive(Debug, Clone, Copy)]
struct Occupant {
    device: DeviceKey,
    last_inbound: u64,
}

/// B6b, the rule: a device that holds a slot keeps it; a new device fits while fewer than `limit` new-app devices have
/// an admitted session; else silent ones give way, stalest first, as many as make room; else it is refused. The legacy
/// device (an old app) is never refused and takes no slot: it is always the one extra, so a limit of 3 is three 2.6
/// devices and an old app in whatever order they connect (the operator, 2026-11-23: "up to 4 with three new apps";
/// counting it while it carried refused a phone just updated from 2.5, or the last 2.6 phone after a server restart).
/// Lowering a limit cuts nobody: it holds for the next device.
///
/// `newest_replaces` (card p3-limits-server, under swg-panel at a limit of 1): every other device gives way, silent or not.
fn decide_admission(device: DeviceKey, limit: u32, occupants: &[Occupant], now: u64, newest_replaces: bool) -> Admission {
    if newest_replaces {
        let others: Vec<DeviceKey> = occupants.iter().map(|occupant| occupant.device).filter(|other| *other != device).collect();
        return if others.is_empty() { Admission::Admit } else { Admission::Evict(others) };
    }
    if device == DeviceKey::Legacy || occupants.iter().any(|occupant| occupant.device == device) {
        return Admission::Admit;
    }
    let silent = |occupant: &&Occupant| now.saturating_sub(occupant.last_inbound) >= DEVICE_LIVE_SECS;
    let held = occupants
        .iter()
        .filter(|occupant| occupant.device != DeviceKey::Legacy)
        .count();
    let limit = limit.max(1) as usize;
    if held < limit {
        return Admission::Admit;
    }
    let mut give_way = occupants
        .iter()
        .filter(|occupant| occupant.device != DeviceKey::Legacy && silent(occupant))
        .collect::<Vec<_>>();
    let needed = held + 1 - limit;
    if give_way.len() < needed {
        return Admission::Refuse;
    }
    give_way.sort_by_key(|occupant| occupant.last_inbound);
    Admission::Evict(give_way.into_iter().take(needed).map(|occupant| occupant.device).collect())
}

/// B6b: the password's devices with an admitted session, besides `session_id`'s.
fn password_occupants(app: &Arc<App>, password: &str, session_id: u64) -> Vec<Occupant> {
    let mut occupants: Vec<Occupant> = Vec::new();
    for entry in app.sessions.iter() {
        let session = entry.value();
        if session.id == session_id
            || session.password != password
            || lock_unpoison(&session.tunnel_ip).is_none()
        {
            continue;
        }
        let last_inbound = session.last_inbound.load(Ordering::Relaxed);
        match occupants.iter_mut().find(|occupant| occupant.device == session.device) {
            Some(occupant) => occupant.last_inbound = occupant.last_inbound.max(last_inbound),
            None => occupants.push(Occupant {
                device: session.device,
                last_inbound,
            }),
        }
    }
    occupants
}

/// B6b: whether a GETCONF of `password`'s `device` is admitted; the owner's main password has no limit standalone.
fn device_admission(
    app: &Arc<App>,
    db: &Database,
    access: &CredentialAccess,
    password: &str,
    device: DeviceKey,
    session_id: u64,
    now: u64,
) -> Admission {
    let Some(limit) = device_limit_access(db, access) else {
        return Admission::Admit;
    };
    decide_admission(device, limit, &password_occupants(app, password, session_id), now, newest_replaces(db, access))
}

/// B6b: the password's addresses: the row's own and further ones, `.2` for the owner.
fn own_addresses(db: &Database, access: &CredentialAccess) -> Vec<[u8; 4]> {
    match access {
        CredentialAccess::Main => crate::tun_device::parse_ipv4(&crate::model::owner_tunnel_ip()).into_iter().collect(),
        CredentialAccess::Slot(key) => db.passwords.get(key).map(|entry| entry.addresses().collect()).unwrap_or_default(),
    }
}

/// B6b: a device gives way: its sessions end as a stop would end them (its address is free once they are gone).
fn evict_device(app: &Arc<App>, password: &str, device: DeviceKey, why: &str) {
    let candidates = app
        .sessions
        .iter()
        .filter(|entry| entry.value().password == password && entry.value().device == device)
        .map(|entry| entry.value().id)
        .collect::<Vec<_>>();
    for session_id in candidates {
        let _ = command(app, ProtocolCommand::DropSession { session_id });
        if let Some((_, removed)) = app
            .sessions
            .remove_if(&session_id, |_, current| current.id == session_id)
        {
            removed.cancel_token.cancel();
        }
    }
    log_event(
        app,
        "INFO",
        "SESSION",
        &format!(
            "Device{} of password {} gave way: {why}",
            device.log_tag().replacen(" dev=", " ", 1),
            crate::model::secret_tag(password)
        ),
    );
}

/// B6b: the pool is full: the stalest silent device holding an address no other row records (the owner's further devices'),
/// or one of this password's `own` (a silent old run of the same phone: an app updated from 2.5 is a new device beside its
/// old run's legacy sessions), so that a device that carries gets an address before one that vanished keeps it. A further
/// address of another key is that key's, and goes back ahead of need (`Database::give_back_idle_extra_ips`).
fn stalest_silent_extra_device(
    app: &Arc<App>,
    db: &Database,
    own: &[[u8; 4]],
    now: u64,
) -> Option<(String, DeviceKey)> {
    let mut recorded = db
        .passwords
        .values()
        .flat_map(crate::model::PasswordEntry::addresses)
        .collect::<std::collections::HashSet<_>>();
    recorded.extend(crate::tun_device::parse_ipv4(&crate::model::owner_tunnel_ip()));
    recorded.retain(|address| !own.contains(address));
    let mut devices: std::collections::HashMap<(String, DeviceKey), (u64, bool)> = std::collections::HashMap::new();
    for entry in app.sessions.iter() {
        let session = entry.value();
        let Some(ip) = *lock_unpoison(&session.tunnel_ip) else {
            continue;
        };
        let seen = devices
            .entry((session.password.clone(), session.device))
            .or_insert((0, false));
        seen.0 = seen.0.max(session.last_inbound.load(Ordering::Relaxed));
        seen.1 |= !recorded.contains(&ip);
    }
    devices
        .into_iter()
        .filter(|(_, (last_inbound, extra))| *extra && now.saturating_sub(*last_inbound) >= DEVICE_LIVE_SECS)
        .min_by_key(|(_, (last_inbound, _))| *last_inbound)
        .map(|(owner, _)| owner)
}

async fn handle_getconf(
    app: &Arc<App>,
    writer: &ControlWriter<'_>,
    session: &Arc<Session>,
    text: &str,
) -> Result<()> {
    let content = text.strip_prefix("GETCONF:").unwrap_or_default().trim();
    let parts: Vec<&str> = content.split('|').collect();
    let client_port = parts.first().copied().unwrap_or("9000").trim();
    let caps = ClientCaps::from_getconf(&parts);
    // B6: parsed once, when this GETCONF made the session (a GETCONF of another device makes a session of its own)
    let device = session.device;

    let (password, generation_text, session_salt, worker_text, desired_text) = if parts
        .get(2)
        .and_then(|s| parse_generation_id(s.trim()))
        .is_some()
    {
        let pass = parts.get(1).copied().unwrap_or("").trim();
        let effective_pass = if !pass.is_empty() {
            pass
        } else {
            session.password.as_str()
        };
        (
            effective_pass,
            parts.get(2).copied().unwrap_or("").trim(),
            parts.get(3).copied().unwrap_or("").trim(),
            parts.get(4).copied().unwrap_or("").trim(),
            parts.get(5).copied().unwrap_or("").trim(),
        )
    } else {
        let legacy_token1 = parts.get(1).copied().unwrap_or("").trim();
        let legacy_token2 = parts.get(2).copied().unwrap_or("").trim();
        let effective_pass = if !legacy_token2.is_empty() {
            legacy_token2
        } else if !session.password.is_empty() && session.password.as_str() != legacy_token1 {
            session.password.as_str()
        } else if !legacy_token1.is_empty() {
            legacy_token1
        } else {
            session.password.as_str()
        };
        (
            effective_pass,
            parts.get(3).copied().unwrap_or("").trim(),
            parts.get(4).copied().unwrap_or("").trim(),
            parts.get(5).copied().unwrap_or("").trim(),
            parts.get(6).copied().unwrap_or("").trim(),
        )
    };

    let Some(generation_id) = parse_generation_id(generation_text) else {
        log_getconf_result(
            app,
            session,
            password,
            None,
            None,
            None,
            "DENIED:invalid_epoch",
        );
        writer.write(b"DENIED:invalid_epoch").await?;
        return Ok(());
    };
    if password.is_empty() || password.len() > 128 {
        log_getconf_result(
            app,
            session,
            password,
            Some(generation_id),
            None,
            None,
            "DENIED:wrong_password",
        );
        writer.write(b"DENIED:wrong_password").await?;
        return Ok(());
    }
    if client_port.parse::<u16>().is_err() {
        log_getconf_result(
            app,
            session,
            password,
            Some(generation_id),
            None,
            None,
            "DENIED:invalid_port",
        );
        writer.write(b"DENIED:invalid_port").await?;
        return Ok(());
    }
    if session_salt.len() > 128 {
        log_getconf_result(
            app,
            session,
            password,
            Some(generation_id),
            None,
            None,
            "DENIED:invalid_epoch",
        );
        writer.write(b"DENIED:invalid_epoch").await?;
        return Ok(());
    }
    let Ok(worker_id @ 1..=MAX_STREAM_WORKERS_U16) = worker_text.parse::<u16>() else {
        log_getconf_result(
            app,
            session,
            password,
            Some(generation_id),
            None,
            None,
            "DENIED:invalid_worker",
        );
        writer.write(b"DENIED:invalid_worker").await?;
        return Ok(());
    };
    session
        .worker_id
        .store(u64::from(worker_id), Ordering::Release);
    let count = if desired_text.is_empty() {
        0
    } else {
        let Ok(count @ 1..=MAX_STREAM_WORKERS_U16) = desired_text.parse::<u16>() else {
            log_getconf_result(
                app,
                session,
                password,
                Some(generation_id),
                Some(worker_id),
                None,
                "DENIED:invalid_worker_count",
            );
            writer.write(b"DENIED:invalid_worker_count").await?;
            return Ok(());
        };
        count
    };
    let desired_count = count;
    let preliminary = {
        let db = db_read(app).await?;
        let access = getconf_credential_access(&db, password);
        match access {
            Err(e) => Err(e),
            Ok(access) => {
                let current_session_desired = {
                    let direct = session.desired_stream_count.load(Ordering::Acquire) as u16;
                    if (3..=MAX_STREAM_WORKERS_U16).contains(&direct) {
                        direct
                    } else {
                        app.sessions
                            .iter()
                            .find_map(|s| {
                                if s.password == password
                                    && s.device == device
                                    && s.generation_id.load(Ordering::Acquire) == generation_id
                                {
                                    let val = s.desired_stream_count.load(Ordering::Acquire) as u16;
                                    if (3..=MAX_STREAM_WORKERS_U16).contains(&val) {
                                        return Some(val);
                                    }
                                }
                                None
                            })
                            .unwrap_or(0)
                    }
                };
                let server_worker_limit = resolve_worker_limit_access(&db, &access);
                let max_allowed = if let Some(limit) = server_worker_limit {
                    limit as u16
                } else if (3..=MAX_STREAM_WORKERS_U16).contains(&current_session_desired) {
                    current_session_desired
                } else if desired_count > 0 {
                    desired_count
                } else {
                    MAX_STREAM_WORKERS_U16
                };
                if worker_id > 3 && worker_id > max_allowed {
                    Err("DENIED:invalid_worker_count")
                } else {
                    Ok(access)
                }
            }
        }
    };
    if let Err(response) = preliminary {
        log_getconf_result(
            app,
            session,
            password,
            Some(generation_id),
            Some(worker_id),
            Some(desired_count),
            response,
        );
        writer.write(response.as_bytes()).await?;
        if rejected_session_is_request(session, password, generation_id, session_salt) {
            drop_exact_session(app, session);
        }
        return Ok(());
    }
    let (epoch_lock, mut epoch, created_epoch) = lock_password_epoch(app, password).await;
    let dns = effective_dns(app).await;
    let (
        response,
        reject_session,
        authorization_rejected,
        tunnel_ip,
        changed,
        routing_rule,
        link_hashes,
        link_calls,
        client_set,
        effective_desired_count,
        logins_device,
    ) = {
        let mut db = db_write(app).await?;
        let mut changed = false;
        // what the store keeps beside the credentials: no reload of them for it
        let mut noted = false;
        let mut reject_session = false;
        let access = getconf_credential_access(&db, password);
        let server_worker_limit = access
            .as_ref()
            .ok()
            .and_then(|a| resolve_worker_limit_access(&db, a));
        let current_session_desired = {
            let direct = session.desired_stream_count.load(Ordering::Acquire) as u16;
            if (3..=MAX_STREAM_WORKERS_U16).contains(&direct) {
                direct
            } else {
                app.sessions
                    .iter()
                    .find_map(|s| {
                        if s.password == password
                            && s.device == device
                            && s.generation_id.load(Ordering::Acquire) == generation_id
                        {
                            let val = s.desired_stream_count.load(Ordering::Acquire) as u16;
                            if (3..=MAX_STREAM_WORKERS_U16).contains(&val) {
                                return Some(val);
                            }
                        }
                        None
                    })
                    .unwrap_or(0)
            }
        };
        let effective_desired_count =
            effective_streams(server_worker_limit.map(|limit| limit as u16), desired_count, current_session_desired);
        let max_allowed = if let Some(limit) = server_worker_limit {
            limit as u16
        } else {
            MAX_STREAM_WORKERS_U16
        };
        let worker_limit_mismatch = worker_id > 3 && worker_id > max_allowed;
        let access = if worker_limit_mismatch {
            Err("DENIED:invalid_worker_count")
        } else {
            access
        };
        // card p3-controls-server: the owner's two switches, before the device limit: a device they turn away makes no other
        // give way. The owner's main password is exempt from both
        let access = match access {
            Ok(CredentialAccess::Slot(key)) => {
                let at = now();
                noted |= db.note_unfollowing(&key, device.id(), caps.follows, at);
                match db.turns_away(&key, device.id(), caps.follows, at) {
                    Some(refusal) => Err(refusal),
                    None => Ok(CredentialAccess::Slot(key)),
                }
            }
            other => other,
        };
        let authorization_rejected = access.is_err();
        // B6b: a device beyond the password's limit is refused unless silent devices give way, before anything is
        // admitted or addressed (the epoch lock serialises the password's GETCONFs, so two newcomers never share a slot)
        let admission = match &access {
            Ok(access) => device_admission(app, &db, access, password, device, session.id, now().max(0) as u64),
            Err(_) => Admission::Admit,
        };
        let replaces = access.as_ref().is_ok_and(|access| newest_replaces(&db, access));
        if let Admission::Evict(others) = &admission {
            let why = if replaces {
                "one device at a time, and a newer one connected".to_owned()
            } else {
                format!("the password's device limit, after {DEVICE_LIVE_SECS} s without a packet")
            };
            for gone in others {
                evict_device(app, password, *gone, &why);
                epoch.forget(*gone);
            }
        }
        // what «С сервера» keeps this client's logins under, as turn_logins_for has it
        let logins_device = if replaces { DeviceKey::Legacy } else { device };
        let mut tunnel_ip = None;
        let mut routing_rule = None;
        let mut link_hashes = Vec::new();
        let mut link_calls = crate::teams_links::LinkCalls::default();
        let mut client_set = None;
        let response = match access {
            Err(response) => {
                reject_session = true;
                response.to_owned()
            }
            Ok(_) if admission == Admission::Refuse => {
                reject_session = true;
                "DENIED:device_limit".to_owned()
            }
            Ok(access) => match epoch.admit(device, generation_id, session_salt) {
                decision @ (PasswordEpochDecision::Current | PasswordEpochDecision::Replaced) => {
                    set_public_epoch(session, generation_id, session_salt);
                    session.follows.store(caps.follows, Ordering::Release);
                    session.carries.store(caps.carries && device != DeviceKey::Legacy, Ordering::Release);
                    session
                        .worker_id
                        .store(u64::from(worker_id), Ordering::Release);
                    session
                        .desired_stream_count
                        .store(u64::from(effective_desired_count), Ordering::Release);
                    // B6: the address before the purge, while the device's older run still shows the one it had; it is
                    // the session's at once, so the next choice — under this same lock — sees it taken
                    // card p3-limits-server: what a lowered limit left over goes back first
                    changed |= db.settle_extra_ips(&held_addresses(app), crate::swgpanel::run_by_swg());
                    let remembered = epoch.address_of(device);
                    let mut ip_str = device_tunnel_ip(
                        app,
                        &mut db,
                        &access,
                        password,
                        device,
                        remembered,
                        session.id,
                        &mut changed,
                    );
                    // B6b: the pool is full: the stalest silent device holding an address this password may take gives
                    // it up, and the choice runs again
                    if ip_str.is_empty()
                        && let Some((holder, gone)) = stalest_silent_extra_device(
                            app,
                            &db,
                            &own_addresses(&db, &access),
                            now().max(0) as u64,
                        )
                    {
                        evict_device(
                            app,
                            &holder,
                            gone,
                            &format!("the address pool is full, after {DEVICE_LIVE_SECS} s without a packet"),
                        );
                        if holder == password {
                            epoch.forget(gone);
                        }
                        ip_str = device_tunnel_ip(
                            app,
                            &mut db,
                            &access,
                            password,
                            device,
                            remembered,
                            session.id,
                            &mut changed,
                        );
                    }
                    if let Some(ip) = crate::tun_device::parse_ipv4(&ip_str) {
                        *lock_unpoison(&session.tunnel_ip) = Some(ip);
                        epoch.remember(device, ip);
                        db.address_used.insert(ip, now());
                    }
                    purge_stale_password_sessions(
                        app,
                        password,
                        device,
                        generation_id,
                        session_salt,
                        session.id,
                    );
                    purge_replaced_worker_sessions(
                        app,
                        password,
                        device,
                        generation_id,
                        session_salt,
                        u64::from(worker_id),
                        session.id,
                    );
                    if !ip_str.is_empty() {
                        // card p3-controls-server: the device's place, taken under the locks the check above was made under, so
                        // two newcomers never share one
                        if let (CredentialAccess::Slot(key), Some(id)) = (&access, device.id()) {
                            noted |= db.bind_device(key, id, matches!(decision, PasswordEpochDecision::Replaced), now());
                        }
                        client_set = caps.follows.then(|| (db.client_set.clone(), db.vk_calls(), db.prov(), dns_way_closed(&db)));
                        tunnel_ip = crate::tun_device::parse_ipv4(&ip_str);
                        routing_rule = resolve_routing_rule_access(&db, &access).cloned();
                        // S8: only a client that announced it reads HASHES:, so the work is done only for one
                        if caps.hashes {
                            link_hashes = link_hashes_for_access(&db, &access);
                            link_calls = crate::teams_links::link_calls(&db);
                        }
                        let words = if caps.follows && worker_id <= 1 { says(routing_rule.is_some()) } else { "" };
                        connect_tunconf(&ip_str, &dns, client_port, effective_desired_count, &caps, words)
                    } else {
                        "NOCONF".to_owned()
                    }
                }
            },
        };
        if changed || noted {
            app.db_persistence.submit(db.clone());
        }
        (
            response,
            reject_session,
            authorization_rejected,
            tunnel_ip,
            changed,
            routing_rule,
            link_hashes,
            link_calls,
            client_set,
            effective_desired_count,
            logins_device,
        )
    };
    if authorization_rejected && created_epoch {
        app.password_epochs
            .remove_if(password, |_, current| Arc::ptr_eq(current, &epoch_lock));
    }
    if !reject_session {
        command(
            app,
            ProtocolCommand::UpdateEpoch {
                session_id: session.id,
                password: password.to_owned(),
                generation_id,
                session_salt: session_salt.to_owned(),
            },
        )?;
        command(
            app,
            ProtocolCommand::SetAuthoritativeEpoch {
                password: password.to_owned(),
                device,
                generation_id,
                session_salt: session_salt.to_owned(),
            },
        )?;
    }
    log_getconf_result(
        app,
        session,
        password,
        Some(generation_id),
        Some(worker_id),
        Some(effective_desired_count),
        &response,
    );
    let should_activate_carrier = worker_id <= effective_desired_count;
    if !reject_session
        && should_activate_carrier
        && let Some(ip) = tunnel_ip
    {
        *lock_unpoison(&session.tunnel_ip) = Some(ip);
        let registration_id = ROUTE_REGISTRATION_COUNTER.fetch_add(1, Ordering::Relaxed);
        session.has_tunnel.store(true, Ordering::Release);
        session
            .desired_stream_count
            .store(u64::from(effective_desired_count), Ordering::Release);
        // card p3-networks: before the address is this session's on the dataplane, whose networks went to it is settled
        crate::networks::settle(app);
        command(
            app,
            ProtocolCommand::ActivateTunnel {
                session_id: session.id,
                ip,
                registration_id,
                worker_id,
                desired_count: effective_desired_count,
            },
        )?;
    }
    writer.write(response.as_bytes()).await?;
    let mut routing = None;
    if !reject_session
        && worker_id <= 1
        && let Some(stored) = routing_rule
    {
        // M-56: what the client would refuse goes out dropped, so an older stored rule never stops its tunnel
        let (rule, cleaning) = stored.cleaned_for_client();
        let warning = match cleaning {
            crate::model::RuleCleaning::None => None,
            crate::model::RuleCleaning::Dropped(dropped) => Some(format!(
                "Правило «{}»: {dropped} записей, которые клиент не примет (имя пакета или больше {} в списке), не отправлены; исправьте правило в панели",
                rule.name,
                crate::model::ROUTING_LIST_MAX
            )),
            crate::model::RuleCleaning::WhitelistAllInvalid => Some(format!(
                "Правило «{}»: в списке «Только список через VPN» нет ни одного допустимого имени пакета; клиент не примет правило и остановится — исправьте правило в панели",
                rule.name
            )),
        };
        if let Some(warning) = warning
            && note_cleaned_rule(&rule.id)
        {
            log_event(app, "WARNING", "ROUTING", &warning);
        }
        let mut json_val = serde_json::json!({
            "version": 2,
            "name": rule.name,
            "mode": if rule.is_whitelist { "whitelist" } else { "blacklist" },
            "is_whitelist": rule.is_whitelist,
            "packages": &rule.packages,
            "domains_mode": if rule.domains_is_whitelist { "whitelist" } else { "blacklist" },
            "domains_is_whitelist": rule.domains_is_whitelist,
            "domains": &rule.direct_domains,
            "template_domains": rule.template_domains,
            "ip_mode": if rule.ip_is_whitelist { "whitelist" } else { "blacklist" },
            "ip_is_whitelist": rule.ip_is_whitelist,
            "ips": &rule.ips
        });
        // card p3-controls-server: only to a client that said it holds to it
        if rule.forced && caps.follows {
            json_val["forced"] = true.into();
        }
        routing = Some(serde_json::to_string(&json_val).unwrap_or_default());
    }
    // S8: the hashes the participant's link carries, to a client that reads HASHES:, worker ≤ 1 as the rule
    let hashes = hashes_message(&caps, worker_id, reject_session, &link_hashes, &link_calls.teams, &link_calls.dion, link_calls.prov, client_set.as_ref());
    // «С сервера» (D5a): a client on it gets its logins at every connect (the same ones while they have an hour), and
    // the sweep sends it fresh ones while it stays; off the GETCONF answer's path, which never waits on VK
    if caps.turn_logins && !reject_session && worker_id <= 1 {
        app.vk.watch(password, logins_device, session.id);
        let (app, password, session_id) = (app.clone(), password.to_owned(), session.id);
        let streams = u32::from(desired_count);
        tokio::spawn(async move {
            push_turn_logins(&app, &password, logins_device, session_id, streams, LoginsFor::Connect).await;
            // the groups it needs now went first; then its first group anew, if that ends within hours and nobody waits
            if app.vk.idle() && app.vk.first_ends_early(&password, logins_device) {
                push_turn_logins(&app, &password, logins_device, session_id, streams, LoginsFor::Early).await;
            }
        });
    }
    drop(epoch);
    // On a task of their own (card p3-core-words): a long rule is paced for seconds, and neither the epoch lock nor one of the
    // few places for control tasks waits on it; the settings go ahead of it.
    if hashes.is_some() || routing.is_some() {
        let (app, session_id) = (app.clone(), session.id);
        tokio::spawn(async move {
            let writer = ControlWriter { app: &app, session_id };
            for (prefix, json) in [("HASHES", hashes), ("ROUTING", routing)] {
                if let Some(json) = json {
                    send_chunked(&writer, prefix, json).await;
                    tokio::time::sleep(CHUNKS_PAUSE).await;
                }
            }
        });
    }
    // S9: the password's whole set of messages, the empty one too (a message deleted on the server leaves the phone so),
    // beside the rule
    if sends_notices(&caps, worker_id, reject_session) {
        send_notices(app, session, password.to_owned());
    }
    // card p3-networks: what this router carries, if it said it can; an answer that is asked for again has it again
    if !reject_session {
        crate::networks::tell(app, session, Instant::now(), Duration::ZERO);
    }
    if reject_session {
        drop_exact_session(app, session);
    }
    if changed {
        let _ = refresh_credentials(app).await;
    }
    Ok(())
}

async fn ensure_control_tunnel(app: &Arc<App>, session: &Arc<Session>) -> Result<()> {
    if session.has_tunnel.load(Ordering::Acquire) {
        return Ok(());
    }
    let ip = if let Some(ip) = *lock_unpoison(&session.tunnel_ip) {
        ip
    } else {
        // B6: the address the device has, else the password's own unless another device holds it (only a GETCONF takes a
        // new pool address). Stored under the read lock, so a GETCONF's choice, under the write lock, sees it taken.
        let db = db_read(app).await?;
        let (device_ip, held) = device_addresses(app, &session.password, session.device, session.id);
        let parsed = match device_ip {
            Some(ip) => ip,
            None => {
                let ip = resolve_session_ip(&db, &session.password)
                    .ok_or_else(|| anyhow!("no IP assigned for this session"))?;
                let parsed = crate::tun_device::parse_ipv4(&ip)
                    .ok_or_else(|| anyhow!("invalid tunnel IP: {ip}"))?;
                if held.contains(&parsed) {
                    return Err(anyhow!("the password's address is another device's"));
                }
                parsed
            }
        };
        *lock_unpoison(&session.tunnel_ip) = Some(parsed);
        drop(db);
        parsed
    };
    let registration_id = ROUTE_REGISTRATION_COUNTER.fetch_add(1, Ordering::Relaxed);
    let worker_id = u16::try_from(session.worker_id.load(Ordering::Acquire))
        .ok()
        .filter(|worker| (1..=MAX_STREAM_WORKERS_U16).contains(worker))
        .unwrap_or(1);
    let desired_count = u16::try_from(session.desired_stream_count.load(Ordering::Acquire))
        .ok()
        .filter(|count| (1..=MAX_STREAM_WORKERS_U16).contains(count) && worker_id <= *count)
        .unwrap_or_default();
    // card p3-networks: as in handle_getconf
    crate::networks::settle(app);
    command(
        app,
        ProtocolCommand::ActivateTunnel {
            session_id: session.id,
            ip,
            registration_id,
            worker_id,
            desired_count,
        },
    )?;
    session.has_tunnel.store(true, Ordering::Release);
    Ok(())
}

fn disconnect_request_authorized(
    db: &Database,
    password: &str,
    requester: &SessionEpochIdentity,
    target_salt: &str,
    epoch: &PasswordEpochState,
) -> bool {
    !target_salt.is_empty()
        && secret_eq(&requester.password, password)
        && requester.session_salt == target_salt
        && epoch.matches(requester.device, requester.generation_id, target_salt)
        && (secret_eq(password, &db.main_password) || db.passwords.contains_key(password))
}

pub async fn handle_disconnect(
    app: &Arc<App>,
    requester: &Arc<Session>,
    password: &str,
    target_salt: &str,
) -> std::result::Result<usize, &'static str> {
    let effective_password = if !password.is_empty() {
        password
    } else {
        requester.password.as_str()
    };
    if effective_password.is_empty() || effective_password.len() > 128 {
        return Err("DENIED:wrong_password");
    }
    if target_salt.is_empty() || target_salt.len() > 128 {
        return Err("DENIED:invalid_epoch");
    }
    let preliminary = session_epoch_identity(requester);
    if preliminary.password != effective_password || preliminary.session_salt != target_salt {
        return Err("DENIED:not_owner");
    }
    let Some((_epoch_lock, mut epoch)) = lock_existing_password_epoch(app, effective_password).await
    else {
        return Err("DENIED:not_owner");
    };
    let db = db_read(app).await.map_err(|_| "DENIED:server_busy")?;
    let requester_identity = session_epoch_identity(requester);
    if !disconnect_request_authorized(
        &db,
        effective_password,
        &requester_identity,
        target_salt,
        &epoch,
    ) {
        return Err("DENIED:not_owner");
    }
    drop(db);
    // B6: the stopping device's sessions; the password's other devices keep theirs
    let device = requester.device;
    let stopping = |session: &Session| {
        session.id == requester.id
            || (secret_eq(&session.password, effective_password) && session.device == device)
    };
    let candidates = app
        .sessions
        .iter()
        .filter_map(|entry| stopping(entry.value()).then_some(entry.value().id))
        .collect::<Vec<_>>();
    command(
        app,
        ProtocolCommand::DisconnectPassword {
            password: effective_password.to_owned(),
            device,
            requester_session_id: requester.id,
        },
    )
    .map_err(|_| "DENIED:server_busy")?;
    let mut removed = 0usize;
    for session_id in candidates {
        if let Some((_, session)) = app
            .sessions
            .remove_if(&session_id, |_, current| current.id == session_id && stopping(current))
        {
            session.cancel_token.cancel();
            removed += 1;
        }
    }
    epoch.forget(device);
    Ok(removed)
}

#[inline(always)]
pub async fn flush_traffic(app: &Arc<App>) {
    let Ok(mut db) = db_write(app).await else {
        return;
    };
    let mut traffic = TrafficSnapshot::default();
    let mut carried = std::mem::take(&mut *lock_unpoison(&app.ended_traffic.0));
    for entry in app.sessions.iter() {
        let session = entry.value();
        let up = session.up_bytes.swap(0, Ordering::Relaxed);
        let down = session.down_bytes.swap(0, Ordering::Relaxed);
        // card p3-limits-server: when the address was last used (`give_back_idle_extra_ips`, below)
        if let Some(ip) = *lock_unpoison(&session.tunnel_ip) {
            let last = session.last_inbound.load(Ordering::Relaxed) as i64;
            db.address_used.entry(ip).and_modify(|used| *used = last.max(*used)).or_insert(last);
        }
        if up != 0 || down != 0 {
            let sum = carried.entry(session.password.clone()).or_default();
            *sum = (sum.0.saturating_add(up), sum.1.saturating_add(down));
        }
    }
    for (name, (up, down)) in carried {
        if let Some(password) = db.passwords.get_mut(&name) {
            password.up_bytes = password.up_bytes.saturating_add(up as i64);
            password.down_bytes = password.down_bytes.saturating_add(down as i64);
            let counters = TrafficCounters { up_bytes: password.up_bytes, down_bytes: password.down_bytes };
            traffic.passwords.insert(name, counters);
        } else if name == db.main_password {
            db.main_up_bytes = db.main_up_bytes.saturating_add(up as i64);
            db.main_down_bytes = db.main_down_bytes.saturating_add(down as i64);
            traffic.main = Some(TrafficCounters {
                up_bytes: db.main_up_bytes,
                down_bytes: db.main_down_bytes,
            });
        }
    }
    if db.passwords.values().any(|entry| !entry.extra_ips.is_empty()) {
        let given_back = db.give_back_idle_extra_ips(&held_addresses(app), app.started, now());
        for (password, address) in &given_back {
            let silent: std::collections::HashSet<DeviceKey> = app
                .sessions
                .iter()
                .filter(|session| session.password == *password && *lock_unpoison(&session.tunnel_ip) == Some(*address))
                .map(|session| session.device)
                .collect();
            for device in silent {
                evict_device(app, password, device, "the address pool is nearly full, and it sent nothing for an hour");
            }
            log_event(
                app,
                "INFO",
                "SESSION",
                &format!("The address pool is nearly full: password {} gave an unused further address back", secret_tag(password)),
            );
        }
        if !given_back.is_empty() {
            app.db_persistence.submit(db.clone());
        }
    }
    drop(db);
    app.db_persistence.submit_traffic(traffic);
}

pub(crate) fn refresh_monotonic_millis() -> u64 {
    static START: std::sync::OnceLock<Instant> = std::sync::OnceLock::new();
    let current = START
        .get_or_init(Instant::now)
        .elapsed()
        .as_millis()
        .min(u128::from(u64::MAX)) as u64
        + 1;
    CACHED_MONOTONIC_MS.store(current, Ordering::Relaxed);
    current
}

#[inline]
fn hot_session_idle_reason(is_authenticated: bool) -> &'static str {
    if is_authenticated {
        "authenticated-idle-10h"
    } else {
        "setup-idle-15s"
    }
}

#[inline]
fn public_session_is_stale(has_tunnel: bool, last_seen: u64, current_wall: u64) -> bool {
    let idle_limit = if has_tunnel {
        PUBLIC_AUTH_GHOST_IDLE_SECS
    } else {
        PUBLIC_SETUP_GHOST_IDLE_SECS
    };
    current_wall.saturating_sub(last_seen) >= idle_limit
}

pub async fn session_janitor(app: Arc<App>) {
    let mut timer = tokio::time::interval(Duration::from_secs(5));
    timer.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    let mut last_traffic_flush = Instant::now() - TRAFFIC_FLUSH_INTERVAL;
    loop {
        timer.tick().await;
        if last_traffic_flush.elapsed() >= TRAFFIC_FLUSH_INTERVAL {
            flush_traffic(&app).await;
            last_traffic_flush = Instant::now();
        }
        let current_wall = wall_clock();
        prune_public_sessions(&app, current_wall);
        if app.sessions.len().saturating_mul(4) < app.sessions.capacity() {
            app.sessions.shrink_to_fit();
        }
    }
}

fn prune_public_sessions(app: &Arc<App>, current_wall: u64) {
    let stale_public = app
        .sessions
        .iter()
        .filter_map(|entry| {
            let session = entry.value();
            public_session_is_stale(
                session.has_tunnel.load(Ordering::Acquire),
                session.last_seen.load(Ordering::Acquire),
                current_wall,
            )
            .then_some(session.id)
        })
        .collect::<Vec<_>>();
    for session_id in stale_public {
        let _ = command(app, ProtocolCommand::DropSession { session_id });
        if let Some((_, removed)) = app
            .sessions
            .remove_if(&session_id, |_, session| session.id == session_id)
        {
            removed.cancel_token.cancel();
        }
    }
    let overflow = app.sessions.len().saturating_sub(PUBLIC_SESSION_LIMIT);
    if overflow == 0 {
        return;
    }
    let mut inactive = app
        .sessions
        .iter()
        .filter(|entry| !entry.value().has_tunnel.load(Ordering::Acquire))
        .map(|entry| {
            (
                entry.value().last_seen.load(Ordering::Acquire),
                entry.value().id,
            )
        })
        .collect::<Vec<_>>();
    inactive.sort_unstable();
    for (_, session_id) in inactive.into_iter().take(overflow) {
        if let Some((_, removed)) = app
            .sessions
            .remove_if(&session_id, |_, session| session.id == session_id)
        {
            removed.cancel_token.cancel();
        }
    }
}

pub(crate) async fn run_password_janitor_cycle(app: &Arc<App>) {
    let expired = {
        let Ok(db) = db_read(app).await else {
            return;
        };
        db.passwords
            .iter()
            .filter(|(_, entry)| is_overdue(entry, db.restored.as_ref()))
            .map(|(password, _)| password.clone())
            .collect::<Vec<String>>()
    };
    let mut credentials_changed = false;
    for password in expired {
        {
            let Ok(mut db) = db_write(app).await else {
                continue;
            };
            if !db.passwords.get(&password).is_some_and(|entry| is_overdue(entry, db.restored.as_ref())) {
                continue;
            }
            db.passwords.remove(&password);
            app.db_persistence.submit(db.clone());
        }
        app.derived_keys.remove(&password);
        drop_password_sessions(app, &password);
        credentials_changed = true;
    }
    if credentials_changed {
        let _ = refresh_credentials(app).await;
    }
}

/// Under --desired the panel owns the password set, so no janitor removes entries — but an expired password must not
/// keep a live tunnel: GETCONF refuses its new sessions, this cuts the ones already up. The entries stay.
pub async fn cut_expired_password_sessions(app: &Arc<App>) {
    let expired = {
        let Ok(db) = db_read(app).await else {
            return;
        };
        db.passwords
            .iter()
            .filter(|(_, entry)| is_expired(entry))
            .map(|(password, _)| password.clone())
            .collect::<Vec<String>>()
    };
    for password in expired {
        drop_password_sessions(app, &password);
    }
}

pub async fn password_janitor(app: Arc<App>) {
    let mut timer = tokio::time::interval(Duration::from_secs(3600));
    loop {
        timer.tick().await;
        run_password_janitor_cycle(&app).await;
    }
}

#[cfg(test)]
#[path = "limits_tests.rs"]
mod limits_tests;

#[cfg(test)]
#[path = "controls_tests.rs"]
mod controls_tests;
#[cfg(test)]
#[path = "networks_tests.rs"]
mod networks_tests;
#[cfg(test)]
#[path = "engine_tests.rs"]
mod engine_tests;

#[cfg(test)]
#[path = "address_rest_tests.rs"]
mod address_rest_tests;

#[cfg(test)]
mod tests {
    use super::*;
    use crate::model::PasswordEntry;

    /// B6: the one device every client was before it, and every client of an old app still is
    const L: DeviceKey = DeviceKey::Legacy;

    #[test]
    fn turn_logins_say_the_passwords_own_limit_never_the_ask() {
        // no limit (70): a run of 20 gets 20 and hears 70, so a raise to 40 is not covered by its kept 2 groups
        assert_eq!(turn_logins_streams(20, 70, false), (20, 70));
        // a direct request gets the first group now (card p3-teams-guests: four guests overran the answer's 12 s)
        assert_eq!(turn_logins_streams(40, 70, true), (10, 70));
        // the owner's limit of 10 caps the ask and is what is said
        assert_eq!(turn_logins_streams(20, 10, false), (10, 10));
        assert_eq!(turn_logins_streams(0, 0, true), (1, 1));
    }

    #[test]
    fn caps_field_parsed() {
        let parts = |request: &'static str| -> Vec<&'static str> { request.split('|').collect() };
        // our client: field 6, after an empty desired count or a number
        assert!(ClientCaps::from_getconf(&parts("9000|pw|7|salt|1||caps=h1")).hashes);
        assert!(ClientCaps::from_getconf(&parts("9000|pw|7|salt|4|36|caps=x9, h1")).hashes);
        // every 2.5 client: six fields, no capability
        assert_eq!(ClientCaps::from_getconf(&parts("9000|pw|7|salt|1|")), ClientCaps::default());
        // a password, salt or the desired count that happen to read "caps=h1" are not a capability (fields 0-5)
        assert!(!ClientCaps::from_getconf(&parts("9000|caps=h1|7|caps=h1|1|caps=h1")).hashes);
        // an unknown capability alone
        assert!(!ClientCaps::from_getconf(&parts("9000|pw|7|salt|1||caps=n1")).hashes);
        // «С сервера»: `t1` reads TURNLOGINS, on its own and beside h1
        let both = ClientCaps::from_getconf(&parts("9000|pw|7|salt|1|20|caps=h1,t1|dev=00000000000000000000000000000001"));
        assert!(both.hashes && both.turn_logins);
        assert!(!ClientCaps::from_getconf(&parts("9000|pw|7|salt|1||caps=h1")).turn_logins);
        assert!(!ClientCaps::from_getconf(&parts("9000|caps=t1|7|salt|1|")).turn_logins, "field 1 is the password");
    }

    #[test]
    fn hashes_sent_only_with_capability() {
        let set = vec!["hash-a".to_owned(), "hash-b".to_owned()];
        let h1 = ClientCaps { hashes: true, ..Default::default() };
        let json = hashes_message(&h1, 1, false, &set, &[], &[], "", None).expect("a client with h1, worker 1, accepted");
        assert_eq!(json, r#"{"hashes":["hash-a","hash-b"],"version":1}"#);
        assert!(hashes_message(&ClientCaps::default(), 1, false, &set, &[], &[], "", None).is_none(), "an old client takes it for tunnel data");
        assert!(hashes_message(&h1, 2, false, &set, &[], &[], "", None).is_none(), "worker <= 1 only, as ROUTING");
        assert!(hashes_message(&h1, 1, true, &set, &[], &[], "", None).is_none(), "a rejected session");
        assert!(hashes_message(&h1, 1, false, &[], &[], &[], "", None).is_none(), "an empty set never replaces a working one");
        // card p3-teams-links: Teams links in a field of their own, never among the hashes; a Teams-only message goes too
        let teams = vec!["https://calls.myteam.mail.ru/join/abcdefghijklmnopqrstuvwxyz012345".to_owned()];
        let with: serde_json::Value = serde_json::from_str(&hashes_message(&h1, 1, false, &set, &teams, &[], "", None).unwrap()).unwrap();
        assert_eq!(with["hashes"], serde_json::json!(set));
        assert_eq!(with["teams"], serde_json::json!(teams));
        let only: serde_json::Value = serde_json::from_str(&hashes_message(&h1, 1, false, &[], &teams, &[], "", None).unwrap()).unwrap();
        assert_eq!(only["hashes"], serde_json::json!([]), "an app before the card ignores a message with no hash");
        // card p3-dion: the server's Dion room in a field of its own; a room alone goes too
        let room = vec!["https://dion.vc/event/kqz-mtr-wpa".to_owned()];
        let dion: serde_json::Value = serde_json::from_str(&hashes_message(&h1, 1, false, &[], &[], &room, "", None).unwrap()).unwrap();
        assert_eq!((dion["dion"].clone(), dion["hashes"].clone()), (serde_json::json!(room), serde_json::json!([])));
        assert!(dion.get("teams").is_none() && dion.get("prov").is_none(), "VK, the default, is said by nothing");
        // the review's F15: Dion first reaches a phone on a plain link through the push
        let first: serde_json::Value = serde_json::from_str(&hashes_message(&h1, 1, false, &[], &[], &room, "dion", None).unwrap()).unwrap();
        assert_eq!(first["prov"], "dion");
        assert!(!json.contains("teams") && !json.contains("prov"), "no Teams links, VK first: today's message, byte for byte");
    }

    #[test]
    fn hashes_precedence() {
        // S8 sends exactly what the participant's link carries: own, else (token mode) the group's, else the default
        let mut db = Database::default();
        db.vk_hashes = "default1,default2".to_owned();
        db.main_password = "main-password-0001".to_owned();
        db.groups.insert(
            "g1".to_owned(),
            crate::model::ClientGroup { id: "g1".to_owned(), vk_hashes: Some("group1".to_owned()), ..Default::default() },
        );
        let entry = |hashes: &str, token: bool, group: &str| PasswordEntry {
            vk_hashes: hashes.to_owned(),
            vk_token_enabled: token,
            group_id: group.to_owned(),
            ..Default::default()
        };
        db.passwords.insert("own".to_owned(), entry("own1", true, "g1"));
        db.passwords.insert("grouped".to_owned(), entry("", true, "g1"));
        db.passwords.insert("ungrouped".to_owned(), entry("", true, ""));
        db.passwords.insert("plain".to_owned(), entry("", false, "g1"));
        let of = |key: &str| link_hashes_for_access(&db, &CredentialAccess::Slot(key.to_owned()));
        assert_eq!(of("own"), ["own1"]);
        assert_eq!(of("grouped"), ["group1"]);
        assert_eq!(of("ungrouped"), ["default1", "default2"]);
        assert!(of("plain").is_empty(), "not token mode, no own hashes: the link carries none, so S8 sends none");
        assert!(of("missing").is_empty());
        // the link builder takes the same inputs
        let (own, token, owner) = db.entry_link_inputs(&db.passwords["grouped"]);
        assert_eq!(crate::model::link_hashes(own, token, owner), of("grouped"));
        // the main password: its own, else the default (make_main_link's choice)
        assert_eq!(link_hashes_for_access(&db, &CredentialAccess::Main), ["default1", "default2"]);
        db.main_vk_hashes = "main1".to_owned();
        assert_eq!(link_hashes_for_access(&db, &CredentialAccess::Main), ["main1"]);
    }

    #[test]
    fn hashes_never_carry_token() {
        // the message holds the hash list and its version, nothing else: no field can carry a VK token (M-169)
        let h1 = ClientCaps { hashes: true, ..Default::default() };
        let json = hashes_message(&h1, 0, false, &["x".to_owned()], &[], &[], "", None).unwrap();
        let value: serde_json::Value = serde_json::from_str(&json).unwrap();
        let mut keys: Vec<&str> = value.as_object().unwrap().keys().map(String::as_str).collect();
        keys.sort_unstable();
        assert_eq!(keys, ["hashes", "version"]);
    }

    #[test]
    fn a_client_that_says_n1_reads_messages_and_its_acks_are_read_strictly() {
        let parts = |request: &'static str| -> Vec<&'static str> { request.split('|').collect() };
        // S9: `n1` after field 5 only, beside the others
        assert!(ClientCaps::from_getconf(&parts("9000|pw|7|salt|1|20|caps=h1,c1,r1,i1,n1|dev=00000000000000000000000000000001")).notices);
        assert!(!ClientCaps::from_getconf(&parts("9000|pw|7|salt|1|20|caps=h1,c1,r1,i1")).notices);
        assert!(!ClientCaps::from_getconf(&parts("9000|caps=n1|7|salt|1|")).notices, "field 1 is the password");
        // NOTICEACK:<id>:<rev>, nothing looser
        assert_eq!(parse_notice_ack(b"NOTICEACK:m7f3a2c:2"), Some(("m7f3a2c", 2)));
        assert_eq!(parse_notice_ack(b"NOTICEACK:0123456789abcdef:1\n"), Some(("0123456789abcdef", 1)));
        for bad in [&b"NOTICEACK:id"[..], b"NOTICEACK:id:0", b"NOTICEACK:id:-1", b"NOTICEACK:id:x", b"NOTICEACK::1",
                    b"NOTICEACK:a:b:1", b"NOTICEACK:\xd1\x8f:1", b"NOTICE:id:1"] {
            assert_eq!(parse_notice_ack(bad), None, "{}", String::from_utf8_lossy(bad));
        }
        let long = format!("NOTICEACK:{}:1", "a".repeat(crate::model::NOTICE_ID_MAX + 1));
        assert_eq!(parse_notice_ack(long.as_bytes()), None);
        // the ack reaches the control task; NOTICE is a priority control downstream; both read as control in the DPI view
        assert!(is_control_payload(b"NOTICEACK:m7f3a2c:2"));
        assert!(!is_control_payload(b"NOTICE:START:1"), "the client never sends a set");
        assert!(should_flush_udp_immediately(b"NOTICE:1:1:H4sI"));
        assert!(should_flush_udp_immediately(b"NETWORKS:{}") && is_dpi_control(b"NETWORKS:{}"));
        assert!(should_flush_udp_immediately(b"TURNLOGINS:1:1:H4sI"));
        assert!(is_dpi_control(b"NOTICE:FINISH:1") && is_dpi_control(b"NOTICEACK:a:1"));
        // an IPv4 packet whose header starts with N (IHL 14) is tunnel data, not an ack
        assert!(!is_control_payload(&[0x4e, 0x00, 0x00, 0x54, 0, 0, 0, 0]));
        // the review's F13: who is sent a set — n1, accepted, worker ≤ 1; nobody else
        let n1 = ClientCaps { notices: true, ..Default::default() };
        assert!(sends_notices(&n1, 1, false) && sends_notices(&n1, 0, false));
        assert!(!sends_notices(&n1, 2, false), "another stream of the run");
        assert!(!sends_notices(&n1, 1, true), "a rejected session");
        assert!(!sends_notices(&ClientCaps { hashes: true, ..Default::default() }, 1, false), "no n1");
    }

    #[test]
    fn a_password_is_sent_its_live_messages_newest_first_with_the_seconds_left() {
        use crate::model::{Notice, NoticeTo};
        let mut db = Database { main_password: "owner".into(), ..Database::default() };
        db.passwords.insert("masha".into(), PasswordEntry::default());
        let n = |id: &str, created_at: i64, expires_at: i64| Notice {
            id: id.into(),
            rev: 2,
            text: format!("«{id}»\nвторая строка"),
            created_at,
            expires_at,
            to: NoticeTo::All,
            ..Notice::default()
        };
        db.notices.insert("a".into(), n("a", 100, 10_000));
        db.notices.insert("b".into(), n("b", 200, 1_600));
        db.notices.insert("c".into(), n("c", 300, 999));
        let set: serde_json::Value = serde_json::from_str(&notices_message(&db, "masha", 1_000, true)).unwrap();
        assert_eq!(
            set,
            serde_json::json!({ "version": 1, "notices": [
                { "id": "b", "rev": 2, "text": "«b»\nвторая строка", "created_at": 200, "expires_in": 600 },
                { "id": "a", "rev": 2, "text": "«a»\nвторая строка", "created_at": 100, "expires_in": 9_000 },
            ]})
        );
        // the whole set is sent, the empty one too: a message deleted on the server leaves the phone so
        let none: serde_json::Value = serde_json::from_str(&notices_message(&db, "stranger", 1_000, true)).unwrap();
        assert_eq!(none, serde_json::json!({ "version": 1, "notices": [] }));
    }

    #[test]
    fn hot_tunnel_configuration_preserves_client_ip_and_replaces_dns() {
        let payload = format!(
            "TUNCONF:{}:{}:0:stream-v1",
            Ipv4Addr::from([10, 66, 67, 42]),
            "8.8.8.8,8.8.4.4"
        );
        assert_eq!(payload, "TUNCONF:10.66.67.42:8.8.8.8,8.8.4.4:0:stream-v1");
    }

    #[test]
    fn password_authentication_authorizes_main_and_slots() {
        let mut db = Database {
            main_password: "OwnerSecretPass1".to_owned(),
            ..Database::default()
        };
        db.passwords.insert(
            "SlotSecretPass01".to_owned(),
            PasswordEntry {
                ip: "10.66.67.3".to_owned(),
                ..PasswordEntry::default()
            },
        );
        db.passwords.insert(
            "SlotSecretPass02".to_owned(),
            PasswordEntry {
                ip: "10.66.67.4".to_owned(),
                is_deactivated: true,
                ..PasswordEntry::default()
            },
        );

        assert_eq!(
            getconf_credential_access(&db, "OwnerSecretPass1"),
            Ok(CredentialAccess::Main)
        );

        assert_eq!(
            getconf_credential_access(&db, "SlotSecretPass01"),
            Ok(CredentialAccess::Slot("SlotSecretPass01".to_owned()))
        );

        assert_eq!(
            getconf_credential_access(&db, "SlotSecretPass02"),
            Err("DENIED:deactivated")
        );

        assert_eq!(
            getconf_credential_access(&db, "UnknownPassword1"),
            Err("DENIED:wrong_password")
        );
        assert_eq!(
            getconf_credential_access(&db, ""),
            Err("DENIED:wrong_password")
        );
    }

    fn fixture_credential(password: &str) -> Credential {
        let key = derive_wrap_key(password).unwrap();
        let dtls_keys = crate::dtls::derive_dtls_srtp_deterministic(&key);
        Credential {
            password: Arc::<str>::from(password),
            key,
            aes: make_aes_key(&key),
            hmac: make_hmac_key(&key),
            dtls_client_cipher_key: dtls_keys.client_cipher_key,
            dtls_client_aes: make_aes_key(&dtls_keys.client_cipher_key),
            dtls_client_hmac: make_hmac_key(&dtls_keys.client_cipher_key),
            dtls_server_cipher_key: dtls_keys.server_cipher_key,
            binding: crate::dtls::PasswordBinding::new(&key),
            turn: crate::turn_logins::RequestKey::of(password),
            ice: crate::ice::IceKey::of(&key),
        }
    }

    pub(super) fn fixture_engine(password: &str) -> (ProtocolEngine, mpsc::Receiver<ControlEvent>) {
        fixture_engine_of(&[password])
    }

    fn fixture_engine_of(passwords: &[&str]) -> (ProtocolEngine, mpsc::Receiver<ControlEvent>) {
        let credentials = Arc::new(CredentialSet {
            entries: passwords.iter().map(|password| fixture_credential(password)).collect(),
        });
        let (control_tx, control_rx) = mpsc::channel(64);
        let engine = ProtocolEngine::new(
            credentials,
            HashMap::new(),
            control_tx,
            Arc::new(AtomicBool::new(false)),
            EngineShared {
                global_up: Arc::new(AtomicU64::new(0)),
                global_down: Arc::new(AtomicU64::new(0)),
                ended_traffic: Default::default(),
                ice_lock: Arc::new(AtomicBool::new(false)),
                dtls_only: Arc::new(AtomicBool::new(false)),
                ice_unknown: Arc::new(AtomicU64::new(0)),
                networks: Default::default(),
            },
        );
        (engine, control_rx)
    }

    pub(super) fn fixture_wire() -> Vec<u8> {
        hex::decode(crate::wire_protocol::CLIENT_GETCONF_AUDIO_FIXTURE).unwrap()
    }

    /// A sink that sends nothing: for the dataplane's checks that answer through the control task.
    struct NoSink;

    impl PacketOutput for NoSink {
        fn client_data_headroom(&self, _: usize, _: usize, _: usize) -> usize {
            0
        }

        fn send_udp_prioritized<F>(&mut self, _: SocketAddr, _: Option<IpAddr>, _: bool, _: bool, _: F) -> bool
        where
            F: FnOnce(&mut crate::packet::PacketBuf) -> bool,
        {
            false
        }

        fn send_udp_client_with_headroom<F>(
            &mut self,
            _: usize,
            _: SocketAddr,
            _: Option<IpAddr>,
            _: bool,
            _: bool,
            _: usize,
            _: F,
        ) -> bool
        where
            F: FnOnce(&mut crate::packet::PacketBuf) -> bool,
        {
            false
        }

        fn request_udp_flush(&mut self) {}

        fn write_tun(&mut self, _: &[u8]) -> bool {
            false
        }
    }

    #[test]
    fn a_direct_request_is_found_by_its_passwords_key_and_nothing_else_is_taken_for_one() {
        use crate::turn_logins::{Keys, REQUEST_MIN};
        let passwords: Vec<String> = (0..50).map(|n| format!("pass-{n}")).collect();
        let (mut engine, mut events) = fixture_engine_of(&passwords.iter().map(String::as_str).collect::<Vec<_>>());
        let now = engine.wall_now;
        let source = |n: u8| -> SocketAddr { format!("198.51.100.{n}:40000").parse().unwrap() };
        let ask = |password: &str, at: u64| {
            crate::turn_logins::request(&Keys::of(password), crate::turn_logins::new_ask().unwrap(), at, 20, Some(5)).unwrap()
        };
        let taken = |events: &mut mpsc::Receiver<ControlEvent>| -> Vec<(String, crate::turn_logins::Ask)> {
            std::iter::from_fn(|| events.try_recv().ok())
                .filter_map(|event| match event {
                    ControlEvent::TurnRequest { password, request, .. } => Some((password.to_string(), request.ask)),
                    _ => None,
                })
                .collect()
        };
        let mine = crate::turn_logins::new_ask().unwrap();
        let mut packet = crate::turn_logins::request(&Keys::of("pass-37"), mine, now, 20, Some(5)).unwrap();
        engine.on_udp(source(1), None, &mut packet, &mut NoSink);
        assert_eq!(taken(&mut events), vec![("pass-37".to_owned(), mine)], "its password, by its key");
        // a datagram of a request's length that no password made, one of another length, one made outside its window: none
        // is a request, and each goes on as any unknown datagram — the setup path looks at it (the review's F3)
        let setups = engine.setup_budget;
        let mut stray = vec![0x47; REQUEST_MIN + 50];
        engine.on_udp(source(2), None, &mut stray, &mut NoSink);
        let mut short = ask("pass-1", now)[..REQUEST_MIN - 1].to_vec();
        engine.on_udp(source(3), None, &mut short, &mut NoSink);
        let mut stale = ask("pass-1", now - crate::turn_logins::REQUEST_WINDOW_SECS - 5);
        engine.on_udp(source(4), None, &mut stale, &mut NoSink);
        assert_eq!(taken(&mut events), vec![], "none of them is a request");
        assert_eq!(setups - engine.setup_budget, 3, "each went on to the setup path");
        // the tunnel's own RTP datagrams that reach no session (a server restarted under running clients) of a request's
        // length: never tried, so they spend no request's budget or source (the review's F1)
        for n in 20..40 {
            engine.on_udp(source(n), None, &mut vec![0x80; REQUEST_MIN + 100], &mut NoSink);
        }
        // one a source a tick, and TURN_REQUESTS_PER_TICK in all; the next tick takes them again
        let mut again = ask("pass-2", now);
        engine.on_udp(source(1), None, &mut again, &mut NoSink);
        assert_eq!(taken(&mut events), vec![], "its source's one this tick is spent");
        for n in 10..10 + TURN_REQUESTS_PER_TICK as u8 {
            engine.on_udp(source(n), None, &mut ask("pass-3", now), &mut NoSink);
        }
        assert_eq!(taken(&mut events).len(), TURN_REQUESTS_PER_TICK - 3, "the tick's budget: three were spent above (the short one and the RTP ones never tried)");
        engine.on_tick(&mut NoSink);
        engine.on_udp(source(1), None, &mut again, &mut NoSink);
        assert_eq!(taken(&mut events).len(), 1, "the next tick");
    }

    #[test]
    fn a_short_request_is_taken_from_the_servers_own_machine_only() {
        use crate::turn_logins::{Keys, new_ask, short_request};
        let (mut engine, mut events) = fixture_engine_of(&["pass-1", "pass-2"]);
        let now = engine.wall_now;
        let own: IpAddr = "203.0.113.7".parse().unwrap();
        let mine = new_ask().unwrap();
        let ask = |ask| short_request(&Keys::of("pass-2"), ask, now, 20, Some(5)).unwrap();
        let mut taken = move || match events.try_recv().ok()? {
            ControlEvent::TurnRequest { password, request, short, .. } => Some((password.to_string(), request.ask, short)),
            _ => None,
        };
        let from_here = |port| SocketAddr::new(own, port);
        // from anywhere else, or to an address not known, it is any unknown datagram
        for (peer, to) in [("198.51.100.1:53", Some(own)), ("203.0.113.8:53", Some(own)), ("203.0.113.7:53", None)] {
            let setups = engine.setup_budget;
            engine.on_udp(peer.parse().unwrap(), to, &mut ask(mine), &mut NoSink);
            assert!(taken().is_none(), "{peer}");
            assert_eq!(setups - engine.setup_budget, 1, "{peer}");
        }
        engine.on_udp(from_here(40000), Some(own), &mut ask(mine), &mut NoSink);
        assert_eq!(taken(), Some(("pass-2".to_owned(), mine, true)));
        // several in one tick from the one address, up to the tick's budget
        for port in 0..20 {
            engine.on_udp(from_here(41000 + port), Some(own), &mut ask(new_ask().unwrap()), &mut NoSink);
        }
        assert_eq!(std::iter::from_fn(&mut taken).count(), TURN_REQUESTS_PER_TICK - 1);
        // the direct form from there is the direct form still
        engine.on_tick(&mut NoSink);
        let mut direct = crate::turn_logins::request(&Keys::of("pass-1"), mine, now, 20, None).unwrap();
        engine.on_udp(from_here(42000), Some(own), &mut direct, &mut NoSink);
        assert_eq!(taken(), Some(("pass-1".to_owned(), mine, false)));
    }

    #[test]
    fn legacy_json_migration_with_16_char_passwords_and_ip() {
        use crate::model::{Database, PasswordEntry, load_database};

        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-legacy-getconf-{unique}"));
        std::fs::create_dir_all(&directory).unwrap();

        let mut legacy = Database {
            main_password: "OwnerMainPass123".to_owned(),
            ..Database::default()
        };
        legacy.passwords.insert(
            "16charclientpass".to_owned(),
            PasswordEntry {
                ip: "".to_owned(),
                ..PasswordEntry::default()
            },
        );
        std::fs::write(
            directory.join("passwords.json"),
            serde_json::to_vec_pretty(&legacy).unwrap(),
        )
        .unwrap();

        let migrated = load_database(&directory).unwrap();
        assert_eq!(migrated.passwords.len(), 1);
        let (new_pass, entry) = migrated.passwords.iter().next().unwrap();
        assert_eq!(new_pass.len(), 16);
        assert!(!entry.ip.is_empty());
        assert_eq!(
            getconf_credential_access(&migrated, new_pass),
            Ok(CredentialAccess::Slot(new_pass.clone()))
        );
        assert_eq!(
            getconf_credential_access(&migrated, "OwnerMainPass123"),
            Ok(CredentialAccess::Main)
        );
        let mut epoch = PasswordEpochState::default();
        assert_eq!(
            epoch.admit(L, 1_786_000_000, "fresh-session-salt"),
            PasswordEpochDecision::Replaced
        );
        assert!(!directory.join("passwords.json").exists());
        let _ = std::fs::remove_dir_all(directory);
    }

    #[tokio::test]
    async fn diagnostic_request_reader_accepts_128_bytes_and_rejects_more() {
        use tokio::io::AsyncWriteExt;

        let (mut writer, mut reader) = tokio::io::duplex(512);
        let expected = "x".repeat(DIAGNOSTIC_REQUEST_MAX_BYTES);
        writer
            .write_all(format!("{expected}\n").as_bytes())
            .await
            .unwrap();
        assert_eq!(
            read_diagnostic_request(&mut reader).await.unwrap(),
            Some(expected)
        );

        let (mut writer, mut reader) = tokio::io::duplex(512);
        writer
            .write_all("x".repeat(DIAGNOSTIC_REQUEST_MAX_BYTES + 1).as_bytes())
            .await
            .unwrap();
        assert_eq!(
            read_diagnostic_request(&mut reader)
                .await
                .unwrap_err()
                .kind(),
            std::io::ErrorKind::InvalidData
        );
    }

    #[test]
    fn public_auth_ghost_ttl_is_two_minutes_and_does_not_underflow() {
        assert!(!public_session_is_stale(true, 1_000, 1_119));
        assert!(public_session_is_stale(true, 1_000, 1_120));
        assert!(!public_session_is_stale(true, 1_000, 999));
        assert!(public_session_is_stale(false, 1_000, 1_030));
    }

    #[test]
    fn hot_authenticated_idle_timeout_is_ten_hours() {
        assert_eq!(SESSION_AUTH_IDLE_MS, 10 * 60 * 60 * 1_000);
        assert_eq!(hot_session_idle_reason(true), "authenticated-idle-10h");
        assert_eq!(hot_session_idle_reason(false), "setup-idle-15s");
    }

    #[test]
    fn idle_keepalives_are_ignored_after_refreshing_session_activity() {
        assert!(is_idle_keepalive(&[0xff; 16]));
        assert!(is_idle_keepalive(&[0xff, 0x11, 0x22, 0x33]));
        assert!(is_idle_keepalive(&[0xff, 1, 2, 3, 4, 5, 6, 7, 8]));
        assert!(!is_idle_keepalive(&[]));
        assert!(!is_idle_keepalive(&[0xff, 1, 2]));
    }

    #[test]
    fn epoch_cache_is_swept_regularly_and_expires_after_one_hour() {
        assert_eq!(EPOCH_SWEEP_INTERVAL_MS, 5 * 60_000);
        assert_eq!(EPOCH_IDLE_TTL_MS, 60 * 60_000);
    }

    #[test]
    fn a_full_segment_at_the_clamp_comes_down_as_no_more_than_1200_bytes() {
        // card p3-size-cap: a segment of TUNNEL_TCP_MSS bytes of payload (its IPv4 packet 40 bytes more), wrapped for the
        // client and framed in VK's relay's 4-byte ChannelData (unpadded over UDP), is at most 1 200 bytes on the leg to
        // the phone; the padding is drawn, so many draws
        let mut session = HotSession::legacy(
            1,
            "198.51.100.7:3478".parse().unwrap(),
            None,
            Arc::from("size-cap"),
            DeviceKey::Legacy,
            [7; 32],
            96,
            true,
            1,
            "salt",
            Arc::new(AtomicBool::new(false)),
            0,
            0,
            None,
        );
        let mut pool = crate::packet::PacketPool::new(1);
        let mut output = pool.try_acquire().unwrap();
        let mut rng = SmallRng::seed_from_u64(7);
        let plain = vec![0x45; usize::from(crate::wire_protocol::TUNNEL_TCP_MSS) + 40];
        let mut largest = 0;
        for _ in 0..500 {
            let length = wrap_legacy_into(&mut session, &plain, &mut rng, &mut output, Instant::now(), false).unwrap();
            largest = largest.max(length + 4);
        }
        assert!(largest <= 1200, "a full segment comes down as {largest} bytes");
        assert!(largest > plain.len() + 4, "the wrap added nothing: {largest}");
    }

    #[test]
    fn replay_window_handles_u16_wrap_and_duplicates() {
        let mut replay = ReplayState::new();
        assert!(replay.accept(65_534));
        assert!(replay.accept(65_535));
        assert!(replay.accept(0));
        assert!(replay.accept(1));
        assert!(!replay.accept(1));
        assert!(!replay.accept(65_535));
    }

    #[test]
    fn getconf_epoch_parser_is_strict() {
        let max = format!("GETCONF:9000|password|{}|salt", u64::MAX);
        assert_eq!(
            parse_getconf_identity(max.as_bytes()),
            Some(("password", u64::MAX, "salt", DeviceKey::Legacy))
        );
        let max_with_count = format!("GETCONF:9000|password|{}|salt|4|36", u64::MAX);
        assert_eq!(
            parse_getconf_identity(max_with_count.as_bytes()),
            Some(("password", u64::MAX, "salt", DeviceKey::Legacy))
        );
        let max_with_count_and_pad = format!(
            "GETCONF:9000|password|{}|salt|4|36|extra_padding_bytes_here",
            u64::MAX
        );
        assert_eq!(
            parse_getconf_identity(max_with_count_and_pad.as_bytes()),
            Some(("password", u64::MAX, "salt", DeviceKey::Legacy))
        );
        assert!(parse_getconf_identity(b"GETCONF:9000|password|-1|salt").is_none());
        assert!(parse_getconf_identity(b"GETCONF:9000|password|+1|salt").is_none());
        assert!(parse_getconf_identity(b"GETCONF:9000||1|salt").is_none());
    }

    /// The connect line a GETCONF (its text after `GETCONF:`) is answered with.
    fn line_for(getconf: &str) -> String {
        let caps = ClientCaps::from_getconf(&getconf.split('|').collect::<Vec<_>>());
        connect_tunconf("10.66.67.2", "1.1.1.1", 9000, 20, &caps, "")
    }

    /// Rawline (phone and desktop) refuses a line with anything after `workers=`: a client that says no `caps=` gets
    /// 2.5's line to the byte, and one that says some of the words gets the answers to those alone.
    #[test]
    fn the_connect_line_answers_only_the_words_a_client_said() {
        const PLAIN: &str = "TUNCONF:10.66.67.2:1.1.1.1:9000:stream-v1:workers=20";
        // 2.5's six fields (Rawline, a 2.5 app), and 2.1's form: a device id before the password, no caps either
        assert_eq!(line_for("9000|pw|7|salt|1|20"), PLAIN);
        assert_eq!(line_for("9000|device-1|pw|7|salt|1|20"), PLAIN);
        assert_eq!(line_for("9000|caps=c1|7|salt|1|20"), PLAIN, "field 1 is the password");
        assert_eq!(line_for("9000|pw|7|salt|1|20|caps=h1"), PLAIN);
        assert_eq!(line_for("9000|pw|7|salt|1|20|caps=h1,c1"), format!("{PLAIN}:keep-v1:call-v1"));
        assert_eq!(line_for("9000|pw|7|salt|1|20|caps=r1"), format!("{PLAIN}:rtp-v1"));
        assert_eq!(line_for("9000|pw|7|salt|1|20|caps=i1"), format!("{PLAIN}:ice-v1"));
        // every form the released 2.6.0 core says (csq-socks 1.2.0 runs it too; «С сервера» adds t1, the app n1)
        for caps in ["h1,c1,r1,i1", "h1,t1,c1,r1,i1", "h1,c1,r1,i1,n1", "h1,t1,c1,r1,i1,n1"] {
            let said = format!("9000|pw|7|salt|1|20|caps={caps}|dev=3491150b7870d83656cfb30a122e662e");
            assert_eq!(line_for(&said), format!("{PLAIN}:keep-v1:call-v1:rtp-v1:ice-v1"), "{caps}");
        }
    }

    /// Card p3-dynamic-streams: the connect line says `keep-v1` after `workers=`, where no app reads a routing rule; a
    /// client's KEEP is a control payload, never tunnel data, and the server's KEPT goes out at once.
    #[test]
    fn the_connect_line_offers_the_keep_where_no_app_reads_a_rule() {
        let line = line_for("9000|pw|7|salt|1|20|caps=h1,c1,r1,i1");
        // card p3-rtcp-idle-like-call (S3): `call-v1` after `keep-v1`, the fifth field still starting `workers=`
        // card p3-rtp-header-like-vk: `rtp-v1` after `call-v1`; card p3-ice-in-channel: `ice-v1` after `rtp-v1`
        assert_eq!(line, "TUNCONF:10.66.67.2:1.1.1.1:9000:stream-v1:workers=20:keep-v1:call-v1:rtp-v1:ice-v1");
        // the app: `removePrefix("TUNCONF:").split(":", limit = 5)`, its fifth field a rule unless pad= or workers=
        let fifth = line.trim_start_matches("TUNCONF:").splitn(5, ':').nth(4).unwrap();
        assert!(fifth.starts_with("workers="), "{fifth}");
        assert!(line.split(':').any(|part| part == "workers=20"));
        assert!(is_control_payload(b"KEEP:7:e"));
        assert!(!is_idle_keepalive(b"KEEP:7:e"));
        assert!(should_flush_udp_immediately(b"KEPT:7"));
    }

    #[test]
    fn a_keep_reads_its_generation_and_mask_and_nothing_malformed() {
        assert_eq!(parse_stream_keep(b"KEEP:7:e"), Some((7, 0b1110)));
        assert_eq!(parse_stream_keep(b"KEEP:0:70"), Some((0, 0x70)));
        let all = format!("KEEP:{}:{}", u32::MAX, "f".repeat(32));
        assert_eq!(parse_stream_keep(all.as_bytes()), Some((u32::MAX, u128::MAX)));
        for bad in [
            &b"KEEP:"[..],
            b"KEEP:7",
            b"KEEP:7:",
            b"KEEP:7:0",
            b"KEEP:x:e",
            b"KEEP:-1:e",
            b"KEEP:7:+e",
            b"KEEP:7:e:1",
            b"KEEP:7:fffffffffffffffffffffffffffffffff",
            b"KEPT:7:e",
        ] {
            assert_eq!(parse_stream_keep(bad), None, "{}", String::from_utf8_lossy(bad));
        }
        assert!(keeps_worker(0b1110, 1) && keeps_worker(0b1110, 3));
        assert!(!keeps_worker(0b1110, 0) && !keeps_worker(0b1110, 4) && !keeps_worker(u128::MAX, 128));
    }

    /// A KEEP drops exactly the sessions of the sender's own device and run whose worker id it does not keep: never the
    /// sender, nor another run (an older epoch), another device or another password.
    #[test]
    fn a_keep_lets_go_only_its_own_runs_other_streams() {
        let debug = Arc::new(AtomicBool::new(false));
        let address: SocketAddr = "127.0.0.1:46001".parse().unwrap();
        let sessions = dashmap::DashMap::new();
        let phone = DeviceKey::Id(7);
        let add = |id: u64, password: &str, device: DeviceKey, generation: u64, salt: &str, worker: u64| {
            let session = Session::new(id, address, password, device, generation, salt, false, debug.clone(), 100);
            session.worker_id.store(worker, Ordering::Release);
            sessions.insert(id, session);
        };
        for worker in 1..=6 {
            add(worker, "pw", phone, 5, "run", worker);
        }
        add(7, "pw", phone, 5, "run", 2); // a second session of a kept id stays
        add(13, "pw", phone, 5, "run", u64::MAX); // its GETCONF still being handled: no worker id yet, no route
        add(8, "pw", phone, 4, "old-run", 5); // another run of the device: not the KEEP's
        add(9, "pw", DeviceKey::Legacy, 5, "run", 5); // another device of the password
        add(10, "other", phone, 5, "run", 5); // another password
        let sender = sessions.get(&1).unwrap().clone();
        let run = session_epoch_identity(&sender);
        let mut gone = streams_let_go(&sessions, &sender, &run, 0b1110).unwrap();
        gone.sort_unstable();
        assert_eq!(gone, vec![(4, 4), (5, 5), (6, 6)]);
        // a dead link below the kept streams (K2): ids 1–3 go, 4–6 stay; the sender itself is never dropped
        let mut gone = streams_let_go(&sessions, &sender, &run, 0b111_0000).unwrap();
        gone.sort_unstable();
        assert_eq!(gone, vec![(2, 2), (3, 3), (7, 2)]);
        // a session with no run yet (before its GETCONF) is nobody's: it would match every other one with none
        add(11, "", DeviceKey::Legacy, 0, "", 5);
        add(12, "", DeviceKey::Legacy, 0, "", 9);
        let stranger = sessions.get(&11).unwrap().clone();
        assert_eq!(streams_let_go(&sessions, &stranger, &session_epoch_identity(&stranger), 0b10), None);
    }

    /// The verify's B6: a round whose run has no stream here goes — an active one after a minute, an inactive one after an
    /// hour — where an inactive one stayed until the server restarted.
    #[test]
    fn a_round_whose_run_is_gone_goes() {
        let mut round = StreamRepairRound { last_seen_ms: 1_000, ..Default::default() };
        assert!(round.outlives(true, 1_000 + 10 * EPOCH_IDLE_TTL_MS), "a run with streams here lost its round");
        assert!(round.outlives(false, 1_000 + EPOCH_IDLE_TTL_MS - 1));
        assert!(!round.outlives(false, 1_000 + EPOCH_IDLE_TTL_MS), "an inactive round outlived its run by an hour");
        round.last_missing = vec![4];
        assert!(round.outlives(false, 1_000 + STREAM_ROUND_ORPHAN_TTL_MS - 1));
        assert!(!round.outlives(false, 1_000 + STREAM_ROUND_ORPHAN_TTL_MS));
    }

    /// K9 through the engine: once a run's KEEP reaches it, the repair round no longer asks for the ids the run let go of.
    #[test]
    fn a_keep_reaches_the_engines_repair_round() {
        let (mut engine, mut events) = fixture_engine("wire-password");
        let wire = fixture_wire();
        engine.setup_budget = 10;
        for worker in 1..=3u16 {
            let peer = SocketAddr::from(([198, 51, 100, 30], 47000 + worker));
            engine.handle_unknown_legacy(peer, None, &wire);
            let id = engine.sessions.iter().find(|(_, session)| session.peer == peer).unwrap().1.id;
            assert!(engine.activate_tunnel(id, [10, 66, 67, 2], u64::from(worker), worker, 20));
        }
        let (password, generation_id, session_salt) = {
            let session = engine.sessions.iter().next().unwrap().1;
            (session.cold.password.to_string(), session.cold.generation_id, session.cold.session_salt.clone())
        };
        let mut repairs = |engine: &mut ProtocolEngine, at_ms: u64| {
            engine.monotonic_ms = at_ms;
            engine.reconcile_streams(&mut NoSink);
            let mut asked = Vec::new();
            while let Ok(event) = events.try_recv() {
                if let ControlEvent::StreamRepair { missing, .. } = event {
                    asked.push(missing);
                }
            }
            asked
        };
        assert!(repairs(&mut engine, 10_000).is_empty(), "asked inside the grace");
        let at = 10_000 + STREAM_REPAIR_GRACE_MS;
        assert_eq!(repairs(&mut engine, at), vec![(4..=20).collect::<Vec<u16>>()], "a quiet run with no KEEP is asked");
        engine.on_command(
            ProtocolCommand::KeepStreams { password, generation_id, session_salt, mask: 0b1110 },
            &mut NoSink,
        );
        let later = at + STREAM_REPAIR_ESCALATE_MS + STREAM_RECONCILE_INTERVAL_MS;
        assert!(repairs(&mut engine, later).is_empty(), "the round asked for ids the run let go of");
        assert!(repairs(&mut engine, later + 2 * STREAM_REPAIR_ESCALATE_MS).is_empty());
    }

    /// The repair round asks only for the ids a run's KEEP keeps, says none of the others came back, and asks for all
    /// again once a stream outside the KEEP registers (the run grew).
    #[test]
    fn a_keep_quiets_the_repair_round_until_the_run_grows() {
        let mut inventory = StreamInventory::new();
        inventory.desired_count = 20;
        for worker in 1..=3 {
            inventory.present[worker] = true;
        }
        let mut round = StreamRepairRound::default();
        let mut missing = Vec::new();
        inventory.fill_missing(&mut missing);
        assert_eq!(missing.len(), 17);
        round.last_missing = missing.clone();
        round.keep(0b1110);
        round.wanted_missing(&inventory, &mut missing);
        assert!(missing.is_empty(), "{missing:?}");
        round.recovered(20, 1_000);
        assert!(round.alive_payload(1_000).is_none(), "ids the run let go of were announced alive");
        // stream 2 lost while quiet: still asked for
        inventory.present[2] = false;
        let mut missing = Vec::new();
        inventory.fill_missing(&mut missing);
        round.wanted_missing(&inventory, &mut missing);
        assert_eq!(missing, vec![2]);
        // the run grew: stream 4 registered, every missing id counts again
        inventory.present[2] = true;
        inventory.present[4] = true;
        let mut missing = Vec::new();
        inventory.fill_missing(&mut missing);
        round.wanted_missing(&inventory, &mut missing);
        assert_eq!(missing, (5..=20).collect::<Vec<u16>>());
        assert!(round.kept.is_none());
    }

    #[test]
    fn tunconf_padding_is_sized_for_audio_frames() {
        let base = "TUNCONF:10.66.67.2:1.1.1.1:9000:stream-v1";
        let padded = pad_tunconf(base);
        assert_eq!(padded, base);
    }

    /// Card p3-rtp-header-like-vk: a 2.5 client's GETCONF (P = 1, its own extension ids) opens as this tree's does.
    #[test]
    fn a_2_5_clients_getconf_still_opens() {
        let wire = hex::decode(crate::wire_protocol::CLIENT_GETCONF_AUDIO_FIXTURE_2_5).unwrap();
        let key = derive_wrap_key("wire-password").unwrap();
        let mut packet = wire.clone();
        let decoded = unwrap_legacy_in_place(&make_aes_key(&key), &make_hmac_key(&key), &mut packet, None, false).unwrap();
        assert_eq!(decoded.range.get(&packet), b"GETCONF:46000|wire-device|wire-password|7|wire-salt|1|27|CSQTT-WIRE-2");
        let (mut engine, _events) = fixture_engine("wire-password");
        engine.handle_unknown_legacy(SocketAddr::from(([198, 51, 100, 11], 46000)), None, &wire);
        assert_eq!(engine.sessions.len(), 1);
        let (_, session) = engine.sessions.iter().next().unwrap();
        assert!(!session.apart, "a 2.5 client said no `r1`");
    }

    #[test]
    fn client_getconf_fixture_authenticates_with_matching_password_only() {
        let wire = hex::decode(crate::wire_protocol::CLIENT_GETCONF_AUDIO_FIXTURE).unwrap();
        let key = derive_wrap_key("wire-password").unwrap();
        let aes = make_aes_key(&key);
        let hmac = make_hmac_key(&key);
        let mut matching = wire.clone();
        let decoded = unwrap_legacy_in_place(&aes, &hmac, &mut matching, None, false).unwrap();
        assert_eq!(
            decoded.range.get(&matching),
            b"GETCONF:46000|wire-device|wire-password|7|wire-salt|1|27|CSQTT-WIRE-2"
        );
        assert_eq!(
            parse_getconf_identity(decoded.range.get(&matching)),
            Some(("wire-password", 7, "wire-salt", DeviceKey::Legacy)),
        );

        let wrong_key = derive_wrap_key("wrong-password").unwrap();
        let wrong_aes = make_aes_key(&wrong_key);
        let wrong_hmac = make_hmac_key(&wrong_key);
        let mut mismatched = wire;
        assert!(
            unwrap_legacy_in_place(&wrong_aes, &wrong_hmac, &mut mismatched, None, false,).is_err()
        );
    }

    #[test]
    fn client_fixture_creates_hot_session_and_control_event_through_engine() {
        let (mut engine, mut events) = fixture_engine("wire-password");
        let peer = SocketAddr::from(([198, 51, 100, 10], 46000));
        engine.handle_unknown_legacy(peer, None, &fixture_wire());

        assert_eq!(engine.sessions.len(), 1);
        let (_, session) = engine.sessions.iter().next().unwrap();
        assert_eq!(session.peer, peer);
        assert_eq!(&*session.cold.password, "wire-password");
        assert_eq!(session.cold.generation_id, 7);
        assert_eq!(session.cold.session_salt, "wire-salt");

        match events.try_recv().unwrap() {
            ControlEvent::SessionCreated(session) => {
                assert_eq!(session.address, peer);
                assert_eq!(session.password, "wire-password");
            }
            _ => panic!("expected SessionCreated"),
        }
        match events.try_recv().unwrap() {
            ControlEvent::Payload {
                address, payload, ..
            } => {
                assert_eq!(address, peer);
                assert_eq!(
                    payload,
                    b"GETCONF:46000|wire-device|wire-password|7|wire-salt|1|27|CSQTT-WIRE-2"
                );
            }
            _ => panic!("expected GETCONF payload"),
        }
    }

    #[test]
    fn client_fixture_with_wrong_server_key_cannot_create_a_hot_session() {
        let (mut engine, mut events) = fixture_engine("wrong-password");
        engine.handle_unknown_legacy(
            SocketAddr::from(([198, 51, 100, 11], 46000)),
            None,
            &fixture_wire(),
        );
        assert!(engine.sessions.is_empty());
        assert!(events.try_recv().is_err());
    }

    /// A client's SRTP packet under [key], as the core sends one (no padding, audio PT, no extension).
    fn client_srtp(key: &[u8; 32], plain: &[u8]) -> Vec<u8> {
        client_srtp_seq(key, 7, plain)
    }

    fn client_srtp_seq(key: &[u8; 32], seq: u16, plain: &[u8]) -> Vec<u8> {
        let (ssrc, timestamp) = (0x1234_5678u32, 960u32);
        let mut wire = vec![0x80, 111];
        wire.extend_from_slice(&seq.to_be_bytes());
        wire.extend_from_slice(&timestamp.to_be_bytes());
        wire.extend_from_slice(&ssrc.to_be_bytes());
        let start = wire.len();
        wire.extend_from_slice(plain);
        aes_ctr(&make_aes_key(key), &build_srtp_iv(ssrc, seq, timestamp)).apply_keystream(&mut wire[start..]);
        let mut mac = make_hmac_key(key);
        mac.update(&wire);
        let tag = mac.finalize().into_bytes();
        wire.extend_from_slice(&tag[..10]);
        wire
    }

    fn getconf_of(password: &str) -> Vec<u8> {
        format!("GETCONF:46000|wire-device|{password}|7|wire-salt|1|27|CSQTT-WIRE-2").into_bytes()
    }

    /// A finished handshake with [peer], as handle_dtls leaves it: its keys kept for the first packet.
    fn negotiated(engine: &mut ProtocolEngine, peer: SocketAddr, seed: u8) -> crate::dtls::DtlsSrtpKeys {
        let keys = crate::dtls::derive_dtls_srtp_deterministic(&[seed; 32]);
        let negotiated = NegotiatedHandshake {
            keys,
            client_random: [seed; 32],
            client_key_exchange: vec![seed],
        };
        engine.dtls_negotiated.insert(EndpointKey::new(peer, None), (negotiated, Vec::new(), 0));
        keys
    }

    fn bound_key(password: &str, handshake: &crate::dtls::DtlsSrtpKeys) -> crate::dtls::DtlsSrtpKeys {
        crate::dtls::PasswordBinding::new(&derive_wrap_key(password).unwrap()).bind(handshake)
    }

    #[test]
    fn a_new_clients_bound_getconf_makes_a_session_on_its_bound_keys() {
        let (mut engine, mut events) = fixture_engine("bind-password");
        let peer = SocketAddr::from(([198, 51, 100, 40], 46000));
        let handshake = negotiated(&mut engine, peer, 1);
        let bound = bound_key("bind-password", &handshake);
        engine.handle_unknown_legacy(peer, None, &client_srtp(&bound.client_cipher_key, &getconf_of("bind-password")));

        assert_eq!(engine.sessions.len(), 1);
        let (_, session) = engine.sessions.iter().next().unwrap();
        assert_eq!(&*session.cold.password, "bind-password");
        assert_eq!(session.cold.key, bound.client_cipher_key);
        // the answer goes under the bound server key: what proves to the client that the server knows the password
        assert_eq!(session.cold.out_key, Some(bound.server_cipher_key));
        assert!(matches!(events.try_recv().unwrap(), ControlEvent::SessionCreated(_)));
    }

    #[test]
    fn an_old_clients_getconf_under_the_handshakes_own_keys_is_still_taken() {
        // the operator, 2026-12-05: a 2.6 server accepts both; an old client (2.5.x, csq-socks's 2.5.3) is unbound
        let (mut engine, _events) = fixture_engine("bind-password");
        let peer = SocketAddr::from(([198, 51, 100, 41], 46000));
        let handshake = negotiated(&mut engine, peer, 2);
        engine.handle_unknown_legacy(peer, None, &client_srtp(&handshake.client_cipher_key, &getconf_of("bind-password")));

        assert_eq!(engine.sessions.len(), 1);
        let (_, session) = engine.sessions.iter().next().unwrap();
        assert_eq!(session.cold.key, handshake.client_cipher_key);
        assert_eq!(session.cold.out_key, Some(handshake.server_cipher_key));
    }

    #[test]
    fn a_relay_running_its_own_handshake_to_each_side_gets_no_session() {
        // the man-in-the-middle of D2: handshake A with the client, handshake B with the server. The client's bound
        // GETCONF is made with A's keys; passed on to the server, it meets B's
        let (mut engine, mut events) = fixture_engine("bind-password");
        let peer = SocketAddr::from(([198, 51, 100, 42], 46000));
        let client_leg = crate::dtls::derive_dtls_srtp_deterministic(&[3; 32]);
        let _server_leg = negotiated(&mut engine, peer, 4);
        let wire = client_srtp(&bound_key("bind-password", &client_leg).client_cipher_key, &getconf_of("bind-password"));
        engine.handle_unknown_legacy(peer, None, &wire);

        assert!(engine.sessions.is_empty());
        assert!(events.try_recv().is_err());
        // and what the relay could read with the keys it holds is nothing: A's own keys do not open the packet
        let mut copy = wire;
        assert!(
            unwrap_legacy_in_place(
                &make_aes_key(&client_leg.client_cipher_key),
                &make_hmac_key(&client_leg.client_cipher_key),
                &mut copy,
                None,
                false
            )
            .is_err()
        );
    }

    /// A sink that keeps what the engine sends, to whom.
    #[derive(Default)]
    struct SentSink(Vec<(SocketAddr, Vec<u8>)>);

    impl PacketOutput for SentSink {
        fn client_data_headroom(&self, _: usize, _: usize, _: usize) -> usize {
            0
        }

        fn send_udp_prioritized<F>(&mut self, peer: SocketAddr, _: Option<IpAddr>, _: bool, _: bool, fill: F) -> bool
        where
            F: FnOnce(&mut crate::packet::PacketBuf) -> bool,
        {
            let mut buffer = crate::packet::PacketPool::new(1).try_acquire().unwrap();
            let filled = fill(&mut buffer);
            if filled {
                self.0.push((peer, buffer.as_slice().to_vec()));
            }
            filled
        }

        fn send_udp_client_with_headroom<F>(
            &mut self,
            _: usize,
            _: SocketAddr,
            _: Option<IpAddr>,
            _: bool,
            _: bool,
            _: usize,
            _: F,
        ) -> bool
        where
            F: FnOnce(&mut crate::packet::PacketBuf) -> bool,
        {
            false
        }

        fn request_udp_flush(&mut self) {}

        fn write_tun(&mut self, _: &[u8]) -> bool {
            false
        }
    }

    /// What the engine sends back to [peer] for a datagram of its.
    fn answers(engine: &mut ProtocolEngine, peer: SocketAddr, wire: &[u8]) -> Vec<Vec<u8>> {
        let mut sink = SentSink::default();
        engine.on_udp(peer, None, &mut wire.to_vec(), &mut sink);
        sink.0
            .into_iter()
            .map(|(to, datagram)| {
                assert_eq!(to, peer);
                datagram
            })
            .collect()
    }


    // ---- card p3-rtcp-idle-like-call ----

    /// A session made directly with [call], under one key both ways; its peer.
    fn call_session(engine: &mut ProtocolEngine, host: u8, call: bool) -> (SocketAddr, [u8; 32], usize) {
        let peer = SocketAddr::from(([198, 51, 100, host], 46000));
        let key = [host; 32];
        let slot = engine.create_legacy_session(
            peer,
            None,
            Arc::from("call-password"),
            DeviceKey::Legacy,
            key,
            111,
            true,
            7,
            "call-salt",
            Some((0x1234_5678, 1)),
            None,
            GetconfWords { call, rtp: false },
        );
        (peer, key, slot)
    }

    /// What the engine sends back for one client packet: (RTCP datagrams, the plaintexts of its RTP).
    fn call_answers(engine: &mut ProtocolEngine, peer: SocketAddr, key: &[u8; 32], seq: u16, plain: &[u8]) -> (Vec<Vec<u8>>, Vec<Vec<u8>>) {
        let mut rtcp = Vec::new();
        let mut rtp = Vec::new();
        for mut datagram in answers(engine, peer, &client_srtp_seq(key, seq, plain)) {
            if crate::call_shape::is_rtcp(&datagram) {
                rtcp.push(datagram);
                continue;
            }
            let decoded = unwrap_legacy_in_place(&make_aes_key(key), &make_hmac_key(key), &mut datagram, None, false).unwrap();
            rtp.push(decoded.range.get(&datagram).to_vec());
        }
        (rtcp, rtp)
    }

    /// S1: RTCP is dropped before any lookup — from a session's relay and from an unknown source alike, it spends no
    /// setup slot and gets nothing, where it went on to the setup path.
    #[test]
    fn rtcp_spends_no_setup_slot_and_gets_nothing() {
        let (mut engine, mut events) = fixture_engine("call-password");
        let (peer, _, _) = call_session(&mut engine, 60, true);
        let setups = engine.setup_budget;
        for second in [200u8, 201, 205, 206, 207] {
            let mut rtcp = vec![0x81, second, 0, 7];
            rtcp.extend_from_slice(&[0x5a; 32]);
            assert_eq!(answers(&mut engine, peer, &rtcp), Vec::<Vec<u8>>::new());
            assert_eq!(answers(&mut engine, SocketAddr::from(([203, 0, 113, 9], 5000)), &rtcp), Vec::<Vec<u8>>::new());
        }
        assert_eq!(engine.setup_budget, setups, "an RTCP datagram went on to the setup path");
        assert!(events.try_recv().is_err());
        // the tunnel's own RTP still reaches it
        engine.on_udp(SocketAddr::from(([203, 0, 113, 9], 5000)), None, &mut vec![0x80; 120], &mut NoSink);
        assert_eq!(setups - engine.setup_budget, 1);
    }

    /// S2: a GETCONF that says `c1` makes a session that takes call packets, at each of the three places a session is
    /// made; one that does not, a plain one.
    #[test]
    fn c1_makes_a_call_session_wherever_a_session_is_made() {
        let with = "GETCONF:9000|call-password|7|salt|1|20|caps=h1,c1";
        let without = "GETCONF:9000|call-password|7|salt|1|20|caps=h1";
        assert!(getconf_words(with.as_bytes()).call);
        assert!(!getconf_words(without.as_bytes()).call);
        assert!(!getconf_words(b"GETCONF:9000|caps=c1|7|salt|1|20").call, "field 1 is the password");
        assert!(!getconf_words(b"READY").call);
        // card p3-rtp-header-like-vk: `r1` alone of the words
        let words = |caps: &str| getconf_words(format!("GETCONF:9000|pw|7|salt|1|20|caps={caps}").as_bytes());
        assert_eq!(words("h1,c1,r1"), GetconfWords { call: true, rtp: true });
        assert_eq!(words("h1,t1,c1,r1"), GetconfWords { call: true, rtp: true });
        assert_eq!(words("h1,r1"), GetconfWords { call: false, rtp: true });
        assert_eq!(words("h1,c1"), GetconfWords { call: true, rtp: false });
        let call_of = |engine: &ProtocolEngine, peer: SocketAddr| {
            let slot = engine.by_peer[&EndpointKey::new(peer, None)];
            engine.sessions[slot].call.is_some()
        };
        // 1. the first GETCONF on the relay (handle_unknown_legacy)
        let (mut engine, _events) = fixture_engine("call-password");
        for (host, getconf, call) in [(70u8, with, true), (71, without, false)] {
            let peer = SocketAddr::from(([198, 51, 100, host], 46000));
            let handshake = negotiated(&mut engine, peer, host);
            engine.handle_unknown_legacy(peer, None, &client_srtp(&handshake.client_cipher_key, getconf.as_bytes()));
            assert_eq!(call_of(&engine, peer), call, "{getconf}");
            // 3. a GETCONF of a new generation on the session replaces it (the epoch replace)
            for (next, next_call) in [(without, false), (with, true)] {
                let next = next.replace("|7|", "|8|").replace("salt", &format!("salt-{next_call}"));
                engine.on_udp(peer, None, &mut client_srtp_seq(&handshake.client_cipher_key, 20 + u16::from(next_call), next.as_bytes()), &mut NoSink);
                assert_eq!(call_of(&engine, peer), next_call, "{next}");
            }
        }
        // 2. a GETCONF inside the DTLS handshake's last flight
        for (host, getconf, call) in [(72u8, with, true), (73, without, false)] {
            let peer = SocketAddr::from(([198, 51, 100, host], 46000));
            let mut client = crate::dtls::DtlsClientHandshake::new().unwrap();
            let flight = answers(&mut engine, peer, &client.start().unwrap());
            let mut last = client.handle_datagram(&flight[0]).unwrap().unwrap();
            last.extend_from_slice(&client.write_application_data(getconf.as_bytes()).unwrap());
            answers(&mut engine, peer, &last);
            assert_eq!(call_of(&engine, peer), call, "{getconf}");
        }
    }

    /// R1–R3 and R5: a call session's RTP gets transport-wide feedback and reports, its silent audio one packet of its
    /// kind back; its 10-s lease nothing; a plain session nothing at all.
    #[test]
    fn a_call_session_answers_in_kind_and_never_the_lease() {
        let (mut engine, _events) = fixture_engine("call-password");
        let (peer, key, slot) = call_session(&mut engine, 80, true);
        engine.monotonic_ms = 10_000;
        // the lease: nothing, not even feedback — the one packet a phone sends while it may sleep
        assert_eq!(call_answers(&mut engine, peer, &key, 2, &[0xff; 4]), (vec![], vec![]));
        // a comfort noise: feedback (the first: transport-wide, SR, RR) and a comfort noise back
        let (rtcp, rtp) = call_answers(&mut engine, peer, &key, 3, &[0xff; 30]);
        assert_eq!(rtcp.iter().map(|d| (d[1], d[0] & 31, d.len())).collect::<Vec<_>>(), vec![(205, 15, 38), (200, 0, 70), (201, 1, 46)]);
        assert!(rtcp.iter().all(|d| d[4..8] == engine.sessions[slot].output.ssrc.to_be_bytes()), "the session's own SSRC");
        assert_eq!(rtp.len(), 1);
        assert!(crate::call_shape::is_silent_audio(&rtp[0]) && rtp[0].len() >= 20, "{:?}", rtp[0]);
        // its DTX packet 20 ms later: a DTX packet back, no feedback within the gap
        engine.monotonic_ms += 20;
        let (rtcp, rtp) = call_answers(&mut engine, peer, &key, 4, &[0xff; crate::call_shape::DTX_LEN]);
        assert_eq!((rtcp.len(), rtp), (0, vec![vec![0xff; crate::call_shape::DTX_LEN]]));
        // data after a gap in the sequence, 100 ms on: transport-wide feedback for both, and a NACK
        engine.monotonic_ms += 100;
        let (rtcp, rtp) = call_answers(&mut engine, peer, &key, 9, b"READY");
        assert_eq!(rtcp.iter().map(|d| (d[1], d[0] & 31)).collect::<Vec<_>>(), vec![(205, 15), (205, 1)]);
        assert_eq!(rtp, vec![b"READY_OK".to_vec()]);
        // a plain session: its silent audio is a keepalive as on every server since 2.5.0, answered by nothing
        let (peer, key, _) = call_session(&mut engine, 81, false);
        assert_eq!(call_answers(&mut engine, peer, &key, 2, &[0xff; 30]), (vec![], vec![]));
        assert_eq!(call_answers(&mut engine, peer, &key, 3, &[0xff; crate::call_shape::DTX_LEN]), (vec![], vec![]));
    }

    /// Card p3-server-gone: a stop's notice reaches every session as the panel's restart notice does — call session or
    /// plain — and says when it is queued, which the stop waits for before the dataplane ends.
    #[test]
    fn a_stop_tells_every_session_and_says_when_it_is_queued() {
        let (mut engine, _events) = fixture_engine("call-password");
        let (call_peer, call_key, _) = call_session(&mut engine, 90, true);
        let (plain_peer, plain_key, _) = call_session(&mut engine, 91, false);
        let (sent, mut queued) = oneshot::channel();
        let mut sink = SentSink::default();
        engine.on_command(ProtocolCommand::BroadcastPlain { payload: PANEL_RESTART_NOTICE.to_vec(), sent: Some(sent) }, &mut sink);
        assert!(queued.try_recv().is_ok(), "the stop hears that the notice is queued");
        let mut heard = Vec::new();
        for (to, mut datagram) in sink.0 {
            let key = if to == call_peer { call_key } else { plain_key };
            let decoded = unwrap_legacy_in_place(&make_aes_key(&key), &make_hmac_key(&key), &mut datagram, None, false).unwrap();
            heard.push((to, decoded.range.get(&datagram).to_vec()));
        }
        heard.sort();
        let mut want = vec![(call_peer, PANEL_RESTART_NOTICE.to_vec()), (plain_peer, PANEL_RESTART_NOTICE.to_vec())];
        want.sort();
        assert_eq!(heard, want);
        // a restart from the panel waits for nothing
        let mut sink = SentSink::default();
        engine.on_command(ProtocolCommand::BroadcastPlain { payload: PANEL_RESTART_NOTICE.to_vec(), sent: None }, &mut sink);
        assert_eq!(sink.0.len(), 2);
        assert!(should_flush_udp_immediately(PANEL_RESTART_NOTICE), "the notice goes even with the send queue full");
    }

    /// The server's silent audio goes as VK's DTX pair does: 39 bytes and 58–80, no padding (card p3-rtp-header-like-vk: a
    /// 1-byte DTX payload and 20–42 of comfort noise under the 28-byte audio header).
    #[test]
    fn silent_audio_goes_unpadded() {
        let (mut engine, _events) = fixture_engine("call-password");
        let (peer, key, _) = call_session(&mut engine, 82, true);
        for (seq, payload, sizes) in [(2u16, crate::call_shape::DTX_LEN, 39..=39), (3, 30, 58..=80)] {
            let mut sink = SentSink::default();
            engine.on_udp(peer, None, &mut client_srtp_seq(&key, seq, &vec![0xff; payload]), &mut sink);
            let audio: Vec<_> = sink.0.iter().map(|(_, d)| d).filter(|d| !crate::call_shape::is_rtcp(d)).collect();
            assert_eq!(audio.len(), 1);
            assert!(sizes.contains(&audio[0].len()), "{}", audio[0].len());
            assert_eq!(audio[0][0], 0x90, "P = 0");
        }
    }

    fn client_srtp_kind(key: &[u8; 32], pt: u8, ssrc: u32, seq: u16, plain: &[u8]) -> Vec<u8> {
        let mut wire = client_srtp_seq(key, seq, plain);
        // re-sealed under its own PT and SSRC
        let timestamp = 960u32;
        wire.truncate(wire.len() - 10);
        let start = 12;
        aes_ctr(&make_aes_key(key), &build_srtp_iv(0x1234_5678, seq, timestamp)).apply_keystream(&mut wire[start..]);
        wire[1] = pt;
        wire[8..12].copy_from_slice(&ssrc.to_be_bytes());
        aes_ctr(&make_aes_key(key), &build_srtp_iv(ssrc, seq, timestamp)).apply_keystream(&mut wire[start..]);
        let mut mac = make_hmac_key(key);
        mac.update(&wire);
        let tag = mac.finalize().into_bytes();
        wire.extend_from_slice(&tag[..10]);
        wire
    }

    fn rtp_session(engine: &mut ProtocolEngine, host: u8, words: GetconfWords) -> (SocketAddr, [u8; 32], usize) {
        let peer = SocketAddr::from(([198, 51, 100, host], 46000));
        let key = [host; 32];
        let slot = engine.create_legacy_session(
            peer, None, Arc::from("call-password"), DeviceKey::Legacy, key, 111, true, 7, "call-salt", Some((0xa0a0_a0a0, 1)), None,
            words,
        );
        (peer, key, slot)
    }

    /// Card p3-rtp-header-like-vk: a session checks a window an SSRC. A client that numbers its voice and video apart, on
    /// their own SSRCs, has every packet of both taken; so has one that numbers them on one counter and one SSRC (every
    /// 2.5 client), even after a long run of one kind — where a window a payload type would read the other kind's jump
    /// past 32 768 as a step back (the review's F1). An r1 client or not, the same: the window follows the sender's form.
    #[test]
    fn a_session_takes_every_packet_of_either_form() {
        let (mut engine, _events) = fixture_engine("call-password");
        for (host, rtp) in [(90u8, true), (91, false)] {
            let (peer, key, slot) = rtp_session(&mut engine, host, GetconfWords { call: false, rtp });
            let mut answered = 0;
            for i in 0..15u16 {
                for (pt, ssrc, seq) in [(111u8, 0xa0a0_a0a0u32, 2 + i), (96, 0xb0b0_b0b0, 40_000 + i)] {
                    answered += answers(&mut engine, peer, &client_srtp_kind(&key, pt, ssrc, seq, b"READY")).len();
                }
            }
            assert_eq!(answered, 30, "split: r1 {rtp}");
            let _ = slot;
        }
        // one form (a core before it hears `rtp-v1`, every 2.5 core): voice and video on the first SSRC and one counter;
        // a large packet, 40 000 small ones (an upload's ACKs), then a large one — 40 001 on — is still taken, where a
        // window a payload type read that jump as a step back (the review's F1)
        let (peer, key, _) = rtp_session(&mut engine, 95, GetconfWords { call: false, rtp: true });
        assert_eq!(answers(&mut engine, peer, &client_srtp_kind(&key, 96, 0xa0a0_a0a0, 2, b"READY")).len(), 1);
        for seq in 3..40_003u32 {
            let lease = client_srtp_kind(&key, 111, 0xa0a0_a0a0, seq as u16, &[0xff; 4]);
            assert!(answers(&mut engine, peer, &lease).is_empty());
        }
        assert_eq!(answers(&mut engine, peer, &client_srtp_kind(&key, 96, 0xa0a0_a0a0, 40_003u32 as u16, b"READY")).len(), 1);
    }

    /// Card p3-rtp-header-like-vk: toward an `r1` client the server's voice and video go on their own SSRCs, each
    /// numbered on its own and contiguous; toward any other one SSRC and one counter, as an older client's one window
    /// needs. VK's extension ids, P never, a 28-byte audio header.
    #[test]
    fn the_downlink_numbers_voice_and_video_apart_only_for_r1() {
        let (mut engine, _events) = fixture_engine("call-password");
        let mut rng = SmallRng::seed_from_u64(3);
        let mut pool = crate::packet::PacketPool::new(1);
        for (host, rtp) in [(92u8, true), (93, false)] {
            let (_, _, slot) = rtp_session(&mut engine, host, GetconfWords { call: false, rtp });
            let mut sent: Vec<(u32, u16, u8, usize)> = Vec::new();
            for i in 0..40usize {
                let plain = vec![0x45u8; if i % 3 == 0 { 900 } else { 100 }];
                let mut output = pool.try_acquire().unwrap();
                let len = wrap_legacy_into(&mut engine.sessions[slot], &plain, &mut rng, &mut output, Instant::now(), false)
                    .unwrap();
                let wire = &output.as_slice()[..len];
                assert_eq!(wire[0], 0x90, "P = 0, X = 1");
                assert_eq!((wire[16], wire[20]), (0x22, 0x31), "abs-send-time 2, transport-cc 3");
                let header = 16 + 4 * usize::from(u16::from_be_bytes([wire[14], wire[15]]));
                assert_eq!(len, header + plain.len() + 10, "no padding");
                let ssrc = u32::from_be_bytes(wire[8..12].try_into().unwrap());
                sent.push((ssrc, u16::from_be_bytes([wire[2], wire[3]]), wire[1] & 0x7f, header));
                pool.recycle(output);
            }
            let output = &engine.sessions[slot].output;
            for (ssrc, pt) in [(output.ssrc, 111u8), (output.video_ssrc, 96)] {
                let of: Vec<_> = sent.iter().filter(|(s, ..)| *s == ssrc).collect();
                if !rtp && pt == 96 {
                    assert!(of.is_empty(), "no video SSRC toward a client without r1");
                    continue;
                }
                assert!(of.windows(2).all(|w| w[1].1 == w[0].1.wrapping_add(1)), "contiguous on {ssrc:#x}: {of:?}");
                if rtp {
                    assert!(of.iter().all(|(_, _, p, _)| *p == pt), "{ssrc:#x} carries one kind");
                }
            }
            assert!(sent.iter().filter(|(_, _, p, _)| *p == 111).all(|(.., h)| *h == 28), "VK's audio header");
        }
    }

    /// Card p3-rtp-header-like-vk: an `r1` call session sends its SR from its audio SSRC and the rest from its video SSRC.
    #[test]
    fn an_r1_call_session_sends_rtcp_from_both_ssrcs() {
        let (mut engine, _events) = fixture_engine("call-password");
        let (peer, key, slot) = rtp_session(&mut engine, 94, GetconfWords { call: true, rtp: true });
        engine.monotonic_ms = 10_000;
        let (rtcp, _) = call_answers(&mut engine, peer, &key, 2, b"READY");
        let output = &engine.sessions[slot].output;
        let from = |d: &Vec<u8>| u32::from_be_bytes(d[4..8].try_into().unwrap());
        assert_eq!(
            rtcp.iter().map(|d| (d[1], from(d))).collect::<Vec<_>>(),
            vec![(205, output.video_ssrc), (200, output.ssrc), (201, output.video_ssrc)]
        );
    }

    #[test]
    fn a_finished_handshake_keeps_its_keys_through_its_own_hello_and_answers_only_its_clients_flight_again() {
        let (mut engine, _events) = fixture_engine("hs-password");
        let peer = SocketAddr::from(([198, 51, 100, 50], 46000));
        let mut client = crate::dtls::DtlsClientHandshake::new().unwrap();
        let hello = client.start().unwrap();
        let hello_again = client.retransmit().unwrap().expect("the hello waits for its answer");
        let flight = answers(&mut engine, peer, &hello);
        assert_eq!(flight.len(), 1);
        let client_flight = client.handle_datagram(&flight[0]).unwrap().unwrap();
        let client_flight_again = client.retransmit().unwrap().expect("the flight waits for the server's Finished");
        let finished = answers(&mut engine, peer, &client_flight);
        assert_eq!(finished.len(), 1);
        client.handle_datagram(&finished[0]).unwrap();
        assert!(client.is_connected());
        let kept = |engine: &ProtocolEngine| engine.dtls_negotiated.get(&EndpointKey::new(peer, None)).map(|entry| entry.0.keys);
        assert_eq!(kept(&engine), client.srtp_keys().copied());
        // its hello again, either copy, crossing the handshake's end: nothing sent, the keys stay (they were removed and a
        // new handshake began)
        assert_eq!(answers(&mut engine, peer, &hello_again), Vec::<Vec<u8>>::new());
        assert_eq!(answers(&mut engine, peer, &hello), Vec::<Vec<u8>>::new());
        assert_eq!(kept(&engine), client.srtp_keys().copied());
        // its flight again, sealed anew or the very datagram (a 2.5.x core): the server's Finished again
        assert_eq!(answers(&mut engine, peer, &client_flight_again), finished);
        assert_eq!(answers(&mut engine, peer, &client_flight), finished);
        // anything else on the endpoint: nothing — one byte, a record of 20–63 garbage, a forged ClientKeyExchange
        assert_eq!(answers(&mut engine, peer, &[22]), Vec::<Vec<u8>>::new());
        assert_eq!(answers(&mut engine, peer, &[20, 0xfe, 0xfd, 0, 0, 0, 0, 0, 0, 0, 9, 0, 1, 1]), Vec::<Vec<u8>>::new());
        let mut forged = Vec::new();
        crate::dtls::write_handshake_msg(crate::dtls::HANDSHAKE_TYPE_CLIENT_KEY_EXCHANGE, 1, &[65; 66], &mut forged);
        let mut record = Vec::new();
        crate::dtls::write_dtls_record(crate::dtls::CONTENT_TYPE_HANDSHAKE, 0, 7, &forged, &mut record);
        assert_eq!(answers(&mut engine, peer, &record), Vec::<Vec<u8>>::new());
        assert_eq!(kept(&engine), client.srtp_keys().copied());
        // another hello (a stream started again on the relay address): a new handshake, as before
        let mut next = crate::dtls::DtlsClientHandshake::new().unwrap();
        let answered = answers(&mut engine, peer, &next.start().unwrap());
        assert_eq!(answered.len(), 1);
        assert!(next.handle_datagram(&answered[0]).unwrap().is_some(), "the new hello's own flight");
        assert_eq!(kept(&engine), None);
    }

    #[test]
    fn a_full_server_refuses_a_hello_with_an_alert_and_a_spent_budget_with_nothing() {
        let (mut engine, _events) = fixture_engine("full-password");
        let peer = SocketAddr::from(([198, 51, 100, 51], 46000));
        let hello = crate::dtls::DtlsClientHandshake::new().unwrap().start().unwrap();
        // the tick's budget spent, the server not full: nothing (the client's next resend gets in)
        engine.setup_budget = 0;
        assert_eq!(answers(&mut engine, peer, &hello), Vec::<Vec<u8>>::new());
        engine.setup_budget = SETUP_BUDGET_PER_TICK;
        for n in 0..MAX_ACTIVE_SESSIONS {
            let address = SocketAddr::from(([10, 1, (n >> 8) as u8, n as u8], 40000));
            engine.create_legacy_session(
                address,
                None,
                Arc::from("full-password"),
                DeviceKey::Legacy,
                [7; 32],
                111,
                true,
                1,
                "full-salt",
                None,
                None,
                GetconfWords::default(),
            );
        }
        assert_eq!(engine.sessions.len(), MAX_ACTIVE_SESSIONS);
        // full: a hello gets the fatal alert internal_error, 15 bytes, for one setup of the tick's budget
        let budget = engine.setup_budget;
        let refused = answers(&mut engine, peer, &hello);
        assert_eq!(refused, vec![crate::dtls::fatal_alert(crate::dtls::ALERT_INTERNAL_ERROR)]);
        assert_eq!(refused[0].len(), 15);
        assert_eq!(budget - engine.setup_budget, 1);
        assert!(engine.dtls_handshakes.is_empty());
        // what is not a hello gets nothing
        assert_eq!(answers(&mut engine, peer, &[22]), Vec::<Vec<u8>>::new());
        let mut not_hello = Vec::new();
        crate::dtls::write_dtls_record(crate::dtls::CONTENT_TYPE_HANDSHAKE, 0, 1, &[16, 0, 0, 1, 0, 1, 0, 0, 0, 0, 0, 1, 0], &mut not_hello);
        assert_eq!(answers(&mut engine, peer, &not_hello), Vec::<Vec<u8>>::new());
        // full with the tick's budget spent: nothing either
        engine.setup_budget = 0;
        assert_eq!(answers(&mut engine, peer, &hello), Vec::<Vec<u8>>::new());
    }

    #[test]
    fn a_hello_the_server_will_not_take_is_refused_with_an_alert() {
        let (mut engine, _events) = fixture_engine("refuse-password");
        let peer = SocketAddr::from(([198, 51, 100, 52], 46000));
        let mut hello = crate::dtls::DtlsClientHandshake::new().unwrap().create_client_hello(&[]);
        hello.extensions.retain(|extension| extension.ext_type != crate::dtls::EXT_USE_SRTP);
        let mut message = Vec::new();
        crate::dtls::write_handshake_msg(crate::dtls::HANDSHAKE_TYPE_CLIENT_HELLO, 0, &hello.marshal().unwrap(), &mut message);
        let mut wire = Vec::new();
        crate::dtls::write_dtls_record(crate::dtls::CONTENT_TYPE_HANDSHAKE, 0, 0, &message, &mut wire);
        assert_eq!(
            answers(&mut engine, peer, &wire),
            vec![crate::dtls::fatal_alert(crate::dtls::ALERT_HANDSHAKE_FAILURE)]
        );
        assert!(engine.dtls_handshakes.is_empty());
        // a handshake message that is not a hello, refused as well: no alert (only a hello is answered with one)
        let mut stray = Vec::new();
        crate::dtls::write_handshake_msg(crate::dtls::HANDSHAKE_TYPE_CLIENT_KEY_EXCHANGE, 1, &[65; 66], &mut stray);
        let mut record = Vec::new();
        crate::dtls::write_dtls_record(crate::dtls::CONTENT_TYPE_HANDSHAKE, 0, 1, &stray, &mut record);
        assert_eq!(answers(&mut engine, peer, &record), Vec::<Vec<u8>>::new());
    }

    #[test]
    fn the_right_password_is_found_among_many() {
        let passwords: Vec<String> = (0..40).map(|i| format!("many-password-{i:02}")).collect();
        let refs: Vec<&str> = passwords.iter().map(String::as_str).collect();
        let (mut engine, _events) = fixture_engine_of(&refs);
        for (round, target) in [0usize, 17, 39].into_iter().enumerate() {
            let peer = SocketAddr::from(([198, 51, 100, 43], 46000 + round as u16));
            let handshake = negotiated(&mut engine, peer, 10 + round as u8);
            let password = &passwords[target];
            let bound = bound_key(password, &handshake);
            engine.setup_budget = 1;
            engine.handle_unknown_legacy(peer, None, &client_srtp(&bound.client_cipher_key, &getconf_of(password)));
            let slot = engine.by_peer[&EndpointKey::new(peer, None)];
            assert_eq!(&*engine.sessions[slot].cold.password, password.as_str());
            assert_eq!(engine.sessions[slot].cold.key, bound.client_cipher_key);
        }
    }

    /// D2's cost (the session prompt §2.2): a bound first packet tries each password; the worst case is the last one.
    /// `cargo test --release -- --ignored --nocapture bound_first_packet_cost`
    #[test]
    #[ignore]
    fn bound_first_packet_cost() {
        for count in [1usize, 100, 1000] {
            let passwords: Vec<String> = (0..count).map(|i| format!("bench-password-{i:04}")).collect();
            let refs: Vec<&str> = passwords.iter().map(String::as_str).collect();
            let (mut engine, _events) = fixture_engine_of(&refs);
            let rounds = 200u16;
            let mut runs = Vec::new();
            for (label, target) in [("first", 0usize), ("last", count - 1)] {
                let password = &passwords[target];
                let wires: Vec<(SocketAddr, Vec<u8>)> = (0..rounds)
                    .map(|round| {
                        let peer = SocketAddr::from(([198, 51, 100, 44], 1000 + round));
                        let handshake = negotiated(&mut engine, peer, 20);
                        (peer, client_srtp(&bound_key(password, &handshake).client_cipher_key, &getconf_of(password)))
                    })
                    .collect();
                let started = Instant::now();
                for (peer, wire) in &wires {
                    engine.setup_budget = 1;
                    engine.handle_unknown_legacy(*peer, None, wire);
                }
                runs.push(format!("{label} {:.1} µs", started.elapsed().as_secs_f64() * 1e6 / f64::from(rounds)));
                assert_eq!(engine.sessions.len(), usize::from(rounds));
                let slots: Vec<usize> = engine.sessions.iter().map(|(slot, _)| slot).collect();
                for slot in slots {
                    engine.remove_slot_with_reason(slot, "bench");
                }
            }
            eprintln!("bound first packet, {count} passwords: {}", runs.join(", "));
        }
    }

    #[test]
    fn duplicate_client_handshake_replaces_in_place_without_a_phantom_session() {
        let (mut engine, mut events) = fixture_engine("wire-password");
        let peer = SocketAddr::from(([198, 51, 100, 12], 46000));
        let wire = fixture_wire();
        engine.handle_unknown_legacy(peer, None, &wire);
        let first_id = engine.sessions.iter().next().unwrap().1.id;
        engine.handle_unknown_legacy(peer, None, &wire);

        assert_eq!(engine.sessions.len(), 1);
        let second_id = engine.sessions.iter().next().unwrap().1.id;
        assert_ne!(first_id, second_id);
        assert!(!engine.by_id.contains_key(&first_id));
        assert!(engine.by_id.contains_key(&second_id));
        let mut created = 0;
        let mut payloads = 0;
        let mut closed = 0;
        while let Ok(event) = events.try_recv() {
            match event {
                ControlEvent::SessionCreated(_) => created += 1,
                ControlEvent::Payload { .. } => payloads += 1,
                ControlEvent::SessionClosed { session_id, .. } => {
                    assert_eq!(session_id, first_id);
                    closed += 1;
                }
                // card p3-server-panel-fixes: the fixture is a WRAP start without `i1`, which names its key
                ControlEvent::IceKey { .. } => {}
                _ => panic!("unexpected control event during duplicate handshake"),
            }
        }
        assert_eq!(created, 2);
        assert_eq!(payloads, 2);
        assert_eq!(closed, 1);
    }

    #[test]
    fn ten_client_endpoints_complete_the_encrypted_setup_path_without_collisions() {
        let (mut engine, mut events) = fixture_engine("wire-password");
        let wire = fixture_wire();
        for client in 0..10u8 {
            let peer = SocketAddr::from(([198, 51, 100, client + 20], 46_000 + u16::from(client)));
            engine.handle_unknown_legacy(peer, None, &wire);
        }

        assert_eq!(engine.sessions.len(), 10);
        assert_eq!(engine.by_peer.len(), 10);
        assert_eq!(engine.by_id.len(), 10);
        // each session's two events; the names of the fixture's WRAP key (card p3-server-panel-fixes) aside
        let sessions = std::iter::from_fn(|| events.try_recv().ok()).filter(|event| !matches!(event, ControlEvent::IceKey { .. })).count();
        assert_eq!(sessions, 20);
    }

    #[test]
    fn client_getconf_fixture_rejects_every_single_bit_wire_mutation() {
        let wire = hex::decode(crate::wire_protocol::CLIENT_GETCONF_AUDIO_FIXTURE).unwrap();
        let key = derive_wrap_key("wire-password").unwrap();
        let aes = make_aes_key(&key);
        let hmac = make_hmac_key(&key);

        for byte_index in 0..wire.len() {
            for bit in 0..8 {
                let mut corrupted = wire.clone();
                corrupted[byte_index] ^= 1 << bit;
                assert!(
                    unwrap_legacy_in_place(&aes, &hmac, &mut corrupted, None, false).is_err(),
                    "accepted mutation at byte {byte_index}, bit {bit}"
                );
            }
        }
    }

    #[test]
    fn stream_control_payload_is_compact_and_deterministic() {
        let payload = stream_control_payload(STREAM_REPAIR_PREFIX, 7, 36, &[14, 28]);
        assert!(payload.starts_with(STREAM_REPAIR_PREFIX));
        let offset = STREAM_REPAIR_PREFIX.len();
        assert_eq!(&payload[offset..offset + 8], &7u64.to_be_bytes());
        assert_eq!(&payload[offset + 8..offset + 10], &36u16.to_be_bytes());
        assert_eq!(payload[offset + 10], 2);
        assert_eq!(&payload[offset + 11..offset + 13], &14u16.to_be_bytes());
        assert_eq!(&payload[offset + 13..offset + 15], &28u16.to_be_bytes());
        assert_eq!(payload.len(), STREAM_REPAIR_PREFIX.len() + 15);
    }

    #[test]
    fn stream_repair_round_deduplicates_and_escalates_by_sequence() {
        let mut round = StreamRepairRound::default();
        assert!(round.repair_payload(&[14, 28], 36, 0).is_none());
        let first = round.repair_payload(&[14, 28], 36, 30_000).unwrap();
        assert!(round.repair_payload(&[14, 28], 36, 31_000).is_none());
        let next = round.repair_payload(&[14, 28], 36, 90_000).unwrap();
        assert_ne!(first, next);
    }

    #[test]
    fn stream_repair_round_emits_alive_after_recovery() {
        let mut round = StreamRepairRound::default();
        assert!(round.repair_payload(&[14], 36, 0).is_none());
        let repair = round.repair_payload(&[14], 36, 30_000).unwrap();
        round.recovered(36, 30_100);
        let alive = round.alive_payload(30_100).unwrap();
        assert!(alive.starts_with(STREAM_ALIVE_PREFIX));
        assert_ne!(repair, alive);
        assert!(round.alive_payload(35_500).is_none());
        assert!(round.alive_payload(40_100).is_some());
        assert!(round.alive_payload(45_100).is_none());
    }

    #[test]
    fn session_lease_is_control() {
        assert!(is_control_payload(SESSION_LEASE));
    }

    #[test]
    fn udp_flushes_control_without_flushing_regular_data() {
        assert!(should_flush_udp_immediately(b"GETCONF:9000|device"));
        assert!(should_flush_udp_immediately(STREAM_REPAIR_PREFIX));
        assert!(should_flush_udp_immediately(b"READY"));
        assert!(!should_flush_udp_immediately(&[0x45, 0, 0, 28]));
    }

    #[test]
    fn reconnect_session_key_replaces_stale_and_conflicting_values() {
        assert_eq!(
            getconf_reconnect_action_hot(("device", L), 77, "salt-a", ("device", L), 76, "old"),
            GetconfReconnectAction::Replace
        );
        assert_eq!(
            getconf_reconnect_action_hot(("device", L), 77, "salt-a", ("device", L), 77, "salt-b"),
            GetconfReconnectAction::Replace
        );
        assert_eq!(
            getconf_reconnect_action_hot(("device", L), 77, "salt-a", ("device", L), 77, "salt-a"),
            GetconfReconnectAction::Process
        );
        assert_eq!(
            getconf_reconnect_action_hot(("device", L), 77, "salt-a", ("device", L), 77, "salt-a"),
            GetconfReconnectAction::Process
        );
    }

    #[test]
    fn active_password_session_replaces_any_different_key_without_ordering() {
        let mut state = PasswordEpochState::default();

        assert_eq!(state.admit(L, 77, "salt-a"), PasswordEpochDecision::Replaced);
        assert_eq!(state.admit(L, 77, "salt-a"), PasswordEpochDecision::Current);
        assert_eq!(state.admit(L, 12, "salt-b"), PasswordEpochDecision::Replaced);
        assert!(state.matches(L, 12, "salt-b") && !state.matches(L, 77, "salt-a"));
        assert_eq!(state.admit(L, 12, "salt-c"), PasswordEpochDecision::Replaced);
        assert!(state.matches(L, 12, "salt-c") && !state.matches(L, 12, "salt-b"));
    }

    #[test]
    fn active_session_key_retires_every_different_session() {
        assert!(session_is_retired_by_epoch(
            ("pass1", L), 41, "old-a", ("pass1", L), 42, "current"
        ));
        assert!(session_is_retired_by_epoch(
            ("pass1", L), 1, "old-b", ("pass1", L), 42, "current"
        ));
        assert!(session_is_retired_by_epoch(
            ("pass1", L), 42, "conflict", ("pass1", L), 42, "current"
        ));
        assert!(!session_is_retired_by_epoch(
            ("pass1", L), 42, "current", ("pass1", L), 42, "current"
        ));
        assert!(session_is_retired_by_epoch(
            ("pass1", L), 43, "future", ("pass1", L), 42, "current"
        ));
        assert!(!session_is_retired_by_epoch(
            ("other", L), 1, "old", ("pass1", L), 42, "current"
        ));
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn concurrent_session_admission_accepts_each_new_session_key() {
        let state = Arc::new(Mutex::new(PasswordEpochState::default()));
        let mut tasks = Vec::new();
        for generation in (1..=128u64).rev().chain(1..=128) {
            let state = state.clone();
            tasks.push(tokio::spawn(async move {
                let mut state = state.lock().await;
                state.admit(L, generation, &format!("salt-{generation}"))
            }));
        }
        for task in tasks {
            task.await.unwrap();
        }
        let mut state = state.lock().await;
        assert!(
            (1..=128).any(|generation| state.matches(L, generation, &format!("salt-{generation}")))
        );
        assert_eq!(
            state.admit(L, 129, "salt-129"),
            PasswordEpochDecision::Replaced
        );
        assert_eq!(state.admit(L, 129, "salt-129"), PasswordEpochDecision::Current);
    }

    #[test]
    fn the_device_id_rides_after_the_six_fields_only() {
        let parts = |request: &'static str| -> Vec<&'static str> { request.split('|').collect() };
        let id = DeviceKey::Id(0x3491150b7870d83656cfb30a122e662e);
        // our 2.6 client (B6c): after caps; the case of the digits does not matter
        let ours = "9000|pw|7|salt|1|10|caps=h1|dev=3491150b7870d83656cfb30a122e662e";
        assert_eq!(DeviceKey::from_getconf(&parts(ours)), id);
        assert_eq!(
            DeviceKey::from_getconf(&parts("9000|pw|7|salt|1|10|caps=h1|dev=3491150B7870D83656CFB30A122E662E")),
            id
        );
        // every 2.5 client, and an id that is not 32 hex digits: the legacy device
        for request in [
            "9000|pw|7|salt|1|",
            "9000|pw|7|salt|1|10|caps=h1",
            "9000|pw|7|salt|1|10|caps=h1|dev=",
            "9000|pw|7|salt|1|10|caps=h1|dev=3491150b7870d83656cfb30a122e662",
            "9000|pw|7|salt|1|10|caps=h1|dev=3491150b7870d83656cfb30a122e662ee",
            "9000|pw|7|salt|1|10|caps=h1|dev=+491150b7870d83656cfb30a122e662e",
            "9000|pw|7|salt|1|10|caps=h1|dev=3491150b7870d83656cfb30a122e66zz",
        ] {
            assert_eq!(DeviceKey::from_getconf(&parts(request)), L, "{request}");
        }
        // a password or a salt that reads "dev=…" is no id (fields 0-5)
        let fields = "9000|dev=3491150b7870d83656cfb30a122e662e|7|dev=3491150b7870d83656cfb30a122e662e|1|10";
        assert_eq!(DeviceKey::from_getconf(&parts(fields)), L);
        // the GETCONF parse carries it, on every server; the 2.1 format is always the legacy device
        assert_eq!(
            parse_getconf_identity(format!("GETCONF:{ours}").as_bytes()),
            Some(("pw", 7, "salt", id))
        );
        assert_eq!(
            parse_getconf_identity(
                b"GETCONF:46000|wire-device|wire-password|7|wire-salt|1|27|dev=3491150b7870d83656cfb30a122e662e"
            )
            .map(|identity| identity.3),
            Some(L)
        );
        assert_eq!(id.log_tag(), " dev=3491150b");
        assert_eq!(L.log_tag(), "");
    }

    #[test]
    fn each_device_of_a_password_has_a_run_of_its_own() {
        let (a, b) = (DeviceKey::Id(1), DeviceKey::Id(2));
        let mut state = PasswordEpochState::default();
        assert_eq!(state.admit(a, 7, "salt-a"), PasswordEpochDecision::Replaced);
        assert_eq!(state.admit(b, 7, "salt-b"), PasswordEpochDecision::Replaced);
        assert_eq!(state.admit(L, 7, "salt-l"), PasswordEpochDecision::Replaced);
        // a second device replaces nobody: the three runs are current together
        assert!(state.matches(a, 7, "salt-a") && state.matches(b, 7, "salt-b") && state.matches(L, 7, "salt-l"));
        // a device's new run replaces its own only
        assert_eq!(state.admit(a, 8, "salt-a2"), PasswordEpochDecision::Replaced);
        assert!(!state.matches(a, 7, "salt-a") && state.matches(a, 8, "salt-a2") && state.matches(b, 7, "salt-b"));
        assert_eq!(state.admit(a, 8, "salt-a2"), PasswordEpochDecision::Current);
        // one device's run never authorises another's DISCONNECT
        assert!(!state.matches(b, 8, "salt-a2"));
        // a stop forgets that device alone
        state.remember(a, [10, 66, 67, 7]);
        state.remember(a, [10, 66, 67, 8]);
        state.forget(a);
        assert!(!state.matches(a, 8, "salt-a2") && state.matches(b, 7, "salt-b") && state.matches(L, 7, "salt-l"));
        // ...and keeps its last address for its next run (review F2: an in-run restart stops the old core first)
        assert_eq!(state.address_of(a), Some([10, 66, 67, 8]));
        assert_eq!(state.address_of(b), None);
    }

    #[test]
    fn a_new_run_and_a_stop_touch_their_own_device_only() {
        let (a, b) = (DeviceKey::Id(1), DeviceKey::Id(2));
        // a's new run retires a's older sessions; b's and the legacy device's stay
        assert!(session_is_retired_by_epoch(("pw", a), 7, "old", ("pw", a), 8, "new"));
        assert!(!session_is_retired_by_epoch(("pw", b), 7, "old", ("pw", a), 8, "new"));
        assert!(!session_is_retired_by_epoch(("pw", L), 7, "old", ("pw", a), 8, "new"));
        // an old app's new run retires the legacy device's older sessions, as before B6, and no device's
        assert!(session_is_retired_by_epoch(("pw", L), 7, "old", ("pw", L), 8, "new"));
        assert!(!session_is_retired_by_epoch(("pw", a), 7, "old", ("pw", L), 8, "new"));
        // a stop ends the stopping device's sessions (and the requester's own), no other device's
        assert!(session_is_disconnected_password(8, ("pw", a), 7, ("pw", a)));
        assert!(session_is_disconnected_password(7, ("pw", b), 7, ("pw", a)));
        assert!(!session_is_disconnected_password(8, ("pw", b), 7, ("pw", a)));
        assert!(!session_is_disconnected_password(8, ("pw", L), 7, ("pw", a)));
        // a GETCONF of another device on an endpoint makes a session of its own
        assert_eq!(
            getconf_reconnect_action_hot(("pw", a), 7, "s", ("pw", b), 7, "s"),
            GetconfReconnectAction::Replace
        );
        assert_eq!(
            getconf_reconnect_action_hot(("pw", a), 7, "s", ("pw", a), 7, "s"),
            GetconfReconnectAction::Process
        );
    }

    #[test]
    fn a_device_keeps_its_address_and_another_takes_a_free_one() {
        let held = |addresses: &[[u8; 4]]| addresses.iter().copied().collect::<std::collections::HashSet<_>>();
        let (own, further, other) = ([10, 66, 67, 3], [10, 66, 67, 9], [10, 66, 67, 7]);
        // the device has an address (its other workers, its older run): it keeps it, whatever else is free
        assert_eq!(choose_device_ip(Some(other), Some(further), &[own, further], &held(&[])), Some(other));
        // the password's first device: the password's own address
        assert_eq!(choose_device_ip(None, None, &[own], &held(&[])), Some(own));
        assert_eq!(choose_device_ip(None, None, &[own, further], &held(&[other])), Some(own));
        // the one it had last, while no other device holds it
        assert_eq!(choose_device_ip(None, Some(further), &[own, further], &held(&[])), Some(further));
        assert_eq!(choose_device_ip(None, Some(further), &[own, further], &held(&[further])), Some(own));
        // another device holds the password's own: a further one of the password's, or none of it is free
        assert_eq!(choose_device_ip(None, None, &[own, further], &held(&[own])), Some(further));
        assert_eq!(choose_device_ip(None, None, &[own, further], &held(&[own, further])), None);
        assert_eq!(choose_device_ip(None, None, &[], &held(&[])), None);
    }

    #[test]
    fn an_address_is_never_two_devices_at_once() {
        fn session(engine: &mut ProtocolEngine, client: u8, device: DeviceKey, salt: &str) -> u64 {
            let slot = engine.create_legacy_session(
                SocketAddr::from(([198, 51, 100, client], 46000)),
                None,
                Arc::from("wire-password"),
                device,
                derive_wrap_key("wire-password").unwrap(),
                111,
                false,
                7,
                salt,
                None,
                None,
                GetconfWords::default(),
            );
            engine.sessions[slot].id
        }
        let (mut engine, _events) = fixture_engine("wire-password");
        let a1 = session(&mut engine, 1, DeviceKey::Id(1), "run-a");
        let a2 = session(&mut engine, 2, DeviceKey::Id(1), "run-a");
        let b = session(&mut engine, 3, DeviceKey::Id(2), "run-b");
        let legacy = session(&mut engine, 4, L, "run-l");
        let address = [10, 66, 67, 3];
        assert!(engine.activate_tunnel(a1, address, 1, 1, 2));
        // the device's other worker shares its address
        assert!(engine.activate_tunnel(a2, address, 2, 2, 2));
        assert!(engine.by_id.contains_key(&a1) && engine.by_id.contains_key(&a2));
        // another device on it — a command that never arrived — drops its holders before the route registers
        assert!(engine.activate_tunnel(b, address, 3, 1, 1));
        assert!(!engine.by_id.contains_key(&a1) && !engine.by_id.contains_key(&a2));
        assert!(engine.by_id.contains_key(&b));
        // and the legacy device is a device like any other here
        assert!(engine.activate_tunnel(legacy, address, 4, 1, 1));
        assert!(!engine.by_id.contains_key(&b) && engine.by_id.contains_key(&legacy));
        // another address leaves everyone in place
        let other = session(&mut engine, 5, DeviceKey::Id(3), "run-c");
        assert!(engine.activate_tunnel(other, [10, 66, 67, 4], 5, 1, 1));
        assert!(engine.by_id.contains_key(&legacy) && engine.by_id.contains_key(&other));
    }

    #[test]
    fn the_device_limit_as_a_table() {
        let (a, b, c, d) = (DeviceKey::Id(1), DeviceKey::Id(2), DeviceKey::Id(3), DeviceKey::Id(4));
        let now = 10_000;
        let live = |device| Occupant { device, last_inbound: now - 5 };
        let silent = |device, secs: u64| Occupant { device, last_inbound: now - secs };
        let admit = |device, limit, occupants: &[Occupant]| decide_admission(device, limit, occupants, now, false);
        // under the limit
        assert_eq!(admit(d, 3, &[live(a), live(b)]), Admission::Admit);
        // at it while everyone carries: refused
        assert_eq!(admit(d, 3, &[live(a), live(b), live(c)]), Admission::Refuse);
        // a device that holds a slot keeps it, also over a limit lowered since
        assert_eq!(admit(a, 1, &[live(a), live(b), live(c)]), Admission::Admit);
        // 600 s without a packet: silent (a phone asleep for a few minutes is not, P3 §1.9); the stalest gives way
        // first, and only as many as make room
        assert_eq!(DEVICE_LIVE_SECS, 600);
        assert_eq!(admit(d, 3, &[live(a), silent(b, 700), silent(c, 900)]), Admission::Evict(vec![c]));
        assert_eq!(admit(d, 3, &[live(a), live(b), silent(c, 599)]), Admission::Refuse);
        assert_eq!(admit(d, 3, &[live(a), live(b), silent(c, 600)]), Admission::Evict(vec![c]));
        // the legacy device (an old app): never refused, past the limit too; it takes no slot and never gives way, so a
        // limit of 3 is three new-app devices and an old app, whichever came first (review F1)
        assert_eq!(admit(L, 1, &[live(a), live(b)]), Admission::Admit);
        assert_eq!(admit(c, 3, &[live(a), live(L), live(b)]), Admission::Admit);
        assert_eq!(admit(d, 3, &[live(a), live(b), live(c), live(L)]), Admission::Refuse);
        assert_eq!(admit(d, 3, &[live(a), silent(b, 700), live(c), live(L)]), Admission::Evict(vec![b]));
        assert_eq!(admit(d, 3, &[live(a), live(b), live(c), silent(L, 600)]), Admission::Refuse);
        // a limit lowered below the devices holding a slot: the silent ones give way if they make room, or nobody does
        assert_eq!(admit(d, 2, &[silent(a, 700), silent(b, 900), live(c)]), Admission::Evict(vec![b, a]));
        assert_eq!(admit(d, 1, &[silent(a, 700), silent(b, 900), live(c)]), Admission::Refuse);
        // card p3-limits-server, under swg-panel at a limit of 1: the newest replaces every other one, whatever app either is
        let newest = |device, occupants: &[Occupant]| decide_admission(device, 1, occupants, now, true);
        assert_eq!(newest(a, &[]), Admission::Admit);
        assert_eq!(newest(a, &[live(a)]), Admission::Admit);
        assert_eq!(newest(b, &[live(a)]), Admission::Evict(vec![a]));
        assert_eq!(newest(L, &[live(a)]), Admission::Evict(vec![a]));
        assert_eq!(newest(a, &[live(L), silent(b, 700), live(a)]), Admission::Evict(vec![L, b]));
    }

    #[test]
    fn disconnect_targets_requester_and_all_password_sessions() {
        assert!(session_is_disconnected_password(7, ("", L), 7, ("pass", L)));
        assert!(session_is_disconnected_password(8, ("pass", L), 7, ("pass", L)));
        assert!(!session_is_disconnected_password(8, ("other", L), 7, ("pass", L)));
    }

    #[test]
    fn ten_clients_one_gigabit_replay_path_is_predictable() {
        use std::sync::atomic::{AtomicU64, Ordering};

        const CLIENTS: usize = 10;
        const PACKET_BYTES: u64 = 1_250;
        const PACKETS_PER_CLIENT: u16 = 10_000;
        let admitted_bytes = AtomicU64::new(0);

        std::thread::scope(|scope| {
            for client in 0..CLIENTS {
                let admitted_bytes = &admitted_bytes;
                scope.spawn(move || {
                    let mut replay = ReplayState::new();
                    for sequence in 0..PACKETS_PER_CLIENT {
                        assert!(
                            replay.accept(sequence),
                            "client {client}, sequence {sequence}"
                        );
                        admitted_bytes.fetch_add(PACKET_BYTES, Ordering::Relaxed);
                    }
                });
            }
        });

        assert_eq!(
            admitted_bytes.load(Ordering::Relaxed),
            u64::try_from(CLIENTS).unwrap() * u64::from(PACKETS_PER_CLIENT) * PACKET_BYTES
        );
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn ten_clients_concurrent_reconnections_keep_password_identities_isolated() {
        let states: Vec<_> = (0..10)
            .map(|_| Arc::new(Mutex::new(PasswordEpochState::default())))
            .collect();
        let mut tasks = Vec::new();

        for client in 0..10u64 {
            for generation in 1..=128u64 {
                let state = states[client as usize].clone();
                tasks.push(tokio::spawn(async move {
                    let salt = format!("client-{client}-generation-{generation}");
                    let mut state = state.lock().await;
                    state.admit(L, generation, &salt);
                }));
            }
        }
        for task in tasks {
            task.await.unwrap();
        }

        for (client, state) in states.iter().enumerate() {
            let state = state.lock().await;
            assert!(
                (1..=128).any(|generation| state.matches(L, 
                    generation,
                    &format!("client-{client}-generation-{generation}")
                )),
                "client {client} retained another client's generation identity"
            );
        }
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn same_password_reconnections_converge_to_a_complete_generation_pair() {
        let state = Arc::new(Mutex::new(PasswordEpochState::default()));
        let mut tasks = Vec::new();
        for attempt in 0..1024u64 {
            let state = state.clone();
            tasks.push(tokio::spawn(async move {
                let generation = attempt.wrapping_mul(37).wrapping_add(11);
                let salt = format!("salt-{generation}-{attempt}");
                let mut state = state.lock().await;
                state.admit(L, generation, &salt);
            }));
        }
        for task in tasks {
            task.await.unwrap();
        }

        let state = state.lock().await;
        assert!(
            (0..1024u64).any(|attempt| {
                let generation = attempt.wrapping_mul(37).wrapping_add(11);
                state.matches(L, generation, &format!("salt-{generation}-{attempt}"))
            }),
            "generation and salt were observed from different reconnects"
        );
    }

    #[test]
    fn replay_window_accepts_one_hundred_thousand_packets_through_wraps() {
        let mut replay = ReplayState::new();
        for sequence in 0..100_000u32 {
            assert!(replay.accept(sequence as u16), "sequence {sequence}");
        }
    }

    #[test]
    fn replay_window_rejects_deterministic_duplicates_and_stale_packets() {
        let mut replay = ReplayState::new();
        for sequence in 0..20_000u32 {
            assert!(replay.accept(sequence as u16));
            assert!(!replay.accept(sequence as u16));
        }
        assert!(!replay.accept(0));
        assert!(!replay.accept(1));
    }

    #[test]
    fn replay_window_accepts_initial_sequence_in_upper_half() {
        for start_seq in [32768u16, 40000, 49151, 65535] {
            let mut replay = ReplayState::new();
            for offset in 0..1000u16 {
                let seq = start_seq.wrapping_add(offset);
                assert!(replay.accept(seq), "start {start_seq}, seq {seq}");
            }
        }
    }

    #[test]
    fn ten_stream_repair_rounds_converge_without_cross_client_state() {
        let mut rounds: Vec<_> = (0..10).map(|_| StreamRepairRound::default()).collect();
        for (client, round) in rounds.iter_mut().enumerate() {
            let missing = [client as u16 + 1, client as u16 + 21];
            assert!(round.repair_payload(&missing, 36, 0).is_none());
            let repair = round
                .repair_payload(&missing, 36, STREAM_REPAIR_GRACE_MS)
                .unwrap();
            assert!(repair.ends_with(&(client as u16 + 21).to_be_bytes()));
            round.recovered(36, STREAM_REPAIR_GRACE_MS + 1);
            let alive = round.alive_payload(STREAM_REPAIR_GRACE_MS + 1).unwrap();
            assert!(alive.starts_with(STREAM_ALIVE_PREFIX));
        }
    }

    #[test]
    fn stream_control_payload_represents_all_supported_workers() {
        let workers: Vec<u16> = (1..=MAX_STREAM_WORKERS_U16).collect();
        let payload =
            stream_control_payload(STREAM_REPAIR_PREFIX, 9, MAX_STREAM_WORKERS_U16, &workers);
        let offset = STREAM_REPAIR_PREFIX.len();
        assert_eq!(payload[offset + 10], MAX_STREAM_WORKERS_U16 as u8);
        assert_eq!(
            &payload[payload.len() - 2..],
            &MAX_STREAM_WORKERS_U16.to_be_bytes()
        );
    }

    #[test]
    fn stream_control_payload_caps_untrusted_worker_list_at_u8_limit() {
        let workers: Vec<u16> = (0..300u16).collect();
        let payload = stream_control_payload(STREAM_REPAIR_PREFIX, 4, 300, &workers);
        let offset = STREAM_REPAIR_PREFIX.len();
        assert_eq!(payload[offset + 10], u8::MAX);
        assert_eq!(
            payload.len(),
            STREAM_REPAIR_PREFIX.len() + 11 + usize::from(u8::MAX) * 2
        );
    }

    #[test]
    fn generation_parser_accepts_decimal_boundaries_without_timestamp_ordering() {
        for value in ["0", "1", "0001", "42", "18446744073709551615"] {
            assert!(parse_generation_id(value).is_some(), "{value}");
        }
    }

    #[test]
    fn generation_parser_rejects_non_decimal_and_overflow_values() {
        for value in ["-1", "+1", "1.0", "abc", "18446744073709551616", " 7", "7 "] {
            assert!(parse_generation_id(value).is_none(), "{value:?}");
        }
    }

    #[test]
    fn test_two_stage_handshake_getworkers_parsing_and_limits() {
        let mut db = Database {
            main_workers: Some(15),
            ..Database::default()
        };
        db.passwords.insert(
            "client-key".to_string(),
            PasswordEntry {
                workers: Some(10),
                ..PasswordEntry::default()
            },
        );
        db.passwords
            .insert("unlimited-key".to_string(), PasswordEntry::default());

        let access = CredentialAccess::Slot("client-key".to_string());
        let limit = resolve_worker_limit_access(&db, &access);
        assert_eq!(limit, Some(10));

        let requested = 25u32;
        let (agreed, limit_val) = match limit {
            Some(l) if (3..=MAX_STREAM_WORKERS_U16 as u32).contains(&l) => {
                let eff = if (3..=MAX_STREAM_WORKERS_U16 as u32).contains(&requested) {
                    requested.min(l)
                } else if requested < 3 {
                    3.min(l)
                } else {
                    l
                };
                (eff, l)
            }
            _ => (requested, 0),
        };
        assert_eq!(agreed, 10);
        assert_eq!(limit_val, 10);

        let access_unlimited = CredentialAccess::Slot("unlimited-key".to_string());
        let limit_unlimited = resolve_worker_limit_access(&db, &access_unlimited);
        assert_eq!(limit_unlimited, None);
        let (agreed_u, limit_val_u) = match limit_unlimited {
            Some(l) if (3..=MAX_STREAM_WORKERS_U16 as u32).contains(&l) => (requested.min(l), l),
            _ => {
                let req = if (3..=MAX_STREAM_WORKERS_U16 as u32).contains(&requested) {
                    requested
                } else {
                    3
                };
                (req, 0)
            }
        };
        assert_eq!(agreed_u, 25);
        assert_eq!(limit_val_u, 0);

        let requested_low = 1u32;
        let (agreed_low, _) = match limit_unlimited {
            Some(l) if (3..=MAX_STREAM_WORKERS_U16 as u32).contains(&l) => {
                (requested_low.min(l), l)
            }
            _ => {
                let req = if (3..=MAX_STREAM_WORKERS_U16 as u32).contains(&requested_low) {
                    requested_low
                } else if requested_low > MAX_STREAM_WORKERS_U16 as u32 {
                    MAX_STREAM_WORKERS_U16 as u32
                } else {
                    3
                };
                (req, 0)
            }
        };
        assert_eq!(agreed_low, 3);

        let requested_high = 200u32;
        let (agreed_high, _) = match limit_unlimited {
            Some(l) if (3..=MAX_STREAM_WORKERS_U16 as u32).contains(&l) => {
                (requested_high.min(l), l)
            }
            _ => {
                let req = if (3..=MAX_STREAM_WORKERS_U16 as u32).contains(&requested_high) {
                    requested_high
                } else if requested_high > MAX_STREAM_WORKERS_U16 as u32 {
                    MAX_STREAM_WORKERS_U16 as u32
                } else {
                    3
                };
                (req, 0)
            }
        };
        assert_eq!(agreed_high, MAX_STREAM_WORKERS_U16 as u32);
    }

    #[test]
    fn test_bootstrap_effective_workers_prevents_phantom_max_repair() {
        let desired_count = 0u16;
        let current_session_desired = 0u16;
        let server_worker_limit: Option<u32> = None;

        let effective_desired_count =
            effective_streams(server_worker_limit.map(|limit| limit as u16), desired_count, current_session_desired);
        assert_eq!(effective_desired_count, 3);

        let active_carriers: std::collections::HashSet<u16> = [1, 2, 3].into_iter().collect();
        let missing: Vec<u16> = (1..=effective_desired_count)
            .filter(|worker| !active_carriers.contains(worker))
            .collect();

        assert!(
            missing.is_empty(),
            "expected 0 missing streams on bootstrap of 3, got: {:?}",
            missing
        );

        let buggy_effective_desired = MAX_STREAM_WORKERS_U16;
        let buggy_missing: Vec<u16> = (1..=buggy_effective_desired)
            .filter(|worker| !active_carriers.contains(worker))
            .collect();
        assert_eq!(
            buggy_missing.len(),
            usize::from(MAX_STREAM_WORKERS_U16 - 3),
            "demonstrates the old bug that caused a full repair request"
        );
    }

    #[test]
    fn test_stream_descriptor_tracking_and_no_leak_on_reconnect_and_teardown() {
        use crate::tun_device::RouteTable;
        let ip = [10, 66, 67, 10];
        let mut table = RouteTable::new();

        assert!(table.register(ip, 101, 1, 1, 0));
        assert!(table.register(ip, 102, 2, 2, 1));
        assert!(table.register(ip, 103, 3, 3, 2));

        assert_eq!(table.stream_count(ip), 3);
        assert_eq!(table.active_client_count(), 1);

        assert!(table.register(ip, 202, 20, 2, 1));
        assert_eq!(table.stream_count(ip), 3);

        assert!(table.register(ip, 104, 4, 4, 3));
        assert!(table.register(ip, 105, 5, 5, 4));
        assert_eq!(table.stream_count(ip), 5);

        assert!(table.unregister(ip, 1));
        assert!(table.unregister(ip, 20));
        assert!(table.unregister(ip, 3));
        assert!(table.unregister(ip, 4));
        assert!(table.unregister(ip, 5));

        assert_eq!(table.stream_count(ip), 0);
        assert_eq!(table.active_client_count(), 0);
    }

    #[tokio::test]
    async fn dns_fallback_identifies_yandex_immediately_without_network() {
        assert_eq!(FALLBACK_DNS, "77.88.8.8,77.88.8.1");
    }

    // ---- card p3-ice-in-channel ----

    /// A run's pair under [password], and a client check of it (the opening one when [nominate]).
    fn ice_check(password: &str, c: &[u8; 4], nominate: bool) -> (crate::ice::Pair, Vec<u8>) {
        ice_check_as(password, c, nominate, crate::ice::Look::Vk)
    }

    fn ice_check_as(password: &str, c: &[u8; 4], nominate: bool, look: crate::ice::Look) -> (crate::ice::Pair, Vec<u8>) {
        let key = crate::ice::IceKey::of(&derive_wrap_key(password).unwrap());
        let pair = key.pair(*c, look);
        let slot = u32::try_from(wall_clock() / 60).unwrap();
        let id = crate::ice::client_transaction(&key, &rand::random::<[u8; 8]>(), slot);
        (pair, crate::ice::client_check(&pair, &id, &[1; 8], 3, nominate, look))
    }

    fn verified_answer(datagram: &[u8], pwd: &[u8; 24], peer: SocketAddr) -> bool {
        crate::ice::Message::parse(datagram).is_some_and(|message| {
            message.kind == crate::ice::BINDING_SUCCESS && message.verify(pwd) && message.xor_mapped_address() == Some(peer)
        })
    }

    /// §3.6: an opening check from a new address is answered under its password's pwd — found among several by its ufrag —
    /// and nothing is kept; one under no password of the server's, or tampered with, gets nothing.
    #[test]
    fn an_opening_check_is_answered_under_its_password_and_nothing_else_is() {
        let (mut engine, _events) = fixture_engine_of(&["first-password", "second-password"]);
        let peer = SocketAddr::from(([198, 51, 100, 30], 47000));
        let (pair, check) = ice_check("second-password", b"Ab1/", true);
        let sent = answers(&mut engine, peer, &check);
        assert_eq!(sent.len(), 1);
        assert!(verified_answer(&sent[0], &pair.ps, peer));
        assert_eq!(sent[0].len(), 64);
        assert!(engine.sessions.is_empty() && engine.dtls_handshakes.is_empty());
        let (_, stranger) = ice_check("not-a-password", b"Ab1/", false);
        assert!(answers(&mut engine, peer, &stranger).is_empty());
        let mut tampered = check.clone();
        tampered[40] ^= 1;
        assert!(answers(&mut engine, peer, &tampered).is_empty());
        // the controlled side's check (a server's, reflected) and an answer open nothing
        let reflected =
            crate::ice::server_check(&pair, &crate::ice::drawn_transaction(&[2; 12]), &[3; 8], 1, crate::ice::Look::Vk);
        assert!(answers(&mut engine, peer, &reflected).is_empty());
        assert!(answers(&mut engine, peer, &sent[0]).is_empty());
    }

    /// The review's Round 4: hundreds of phones' allocations share one VK relay address, so 300 opening checks from one
    /// address in a tick are all answered — the tick's setup budget is the only bound, as for any stranger's datagram.
    #[test]
    fn opening_checks_from_one_relay_address_are_not_queued_behind_each_other() {
        let (mut engine, _events) = fixture_engine("relay-password");
        let peer = SocketAddr::from(([198, 51, 100, 31], 3478));
        engine.setup_budget = SETUP_BUDGET_PER_TICK;
        let mut answered = 0;
        for index in 0..300u32 {
            let c = crate::ice::drawn_transaction(&[index as u8; 12])[..4].try_into().unwrap();
            let (pair, check) = ice_check("relay-password", &c, false);
            answered += answers(&mut engine, peer, &check).iter().filter(|a| verified_answer(a, &pair.ps, peer)).count();
        }
        assert_eq!(answered, 300);
        assert_eq!(engine.setup_budget, SETUP_BUDGET_PER_TICK - 300);
        engine.setup_budget = 0;
        let (_, check) = ice_check("relay-password", b"zzzz", false);
        assert!(answers(&mut engine, peer, &check).is_empty(), "a spent budget");
    }

    /// §3.5: a session's checks are answered and count as its inbound, spending no setup slot; the server checks back —
    /// at once after the session's first, then 2.3–2.7 s after its last, on any inbound packet, while the client checked
    /// within 6 s — and its check verifies under the client's pwd.
    #[test]
    fn a_session_that_checks_is_answered_and_checked_back_while_it_checks() {
        let (mut engine, _events) = fixture_engine("call-password");
        let (peer, key, slot) = call_session(&mut engine, 32, false);
        engine.setup_budget = 0;
        engine.monotonic_ms = 10_000;
        let (pair, check) = ice_check("call-password", b"Run1", false);
        let sent = answers(&mut engine, peer, &check);
        assert_eq!(sent.len(), 2, "the answer, then the server's own check");
        assert!(verified_answer(&sent[0], &pair.ps, peer));
        let own = crate::ice::Message::parse(&sent[1]).unwrap();
        assert_eq!(own.kind, crate::ice::BINDING_REQUEST);
        assert!(own.verify(&pair.pc) && !own.is_controlling());
        assert_eq!(own.ufrags(), Some((&pair.c[..], pair.s())));
        assert_eq!(engine.sessions[slot].last_inbound_ms, 10_000);
        // within 2.3 s: data and checks bring no check of the server's
        engine.monotonic_ms = 12_299;
        assert_eq!(answers(&mut engine, peer, &client_srtp_seq(&key, 2, b"data")).len(), 0);
        assert_eq!(answers(&mut engine, peer, &ice_check("call-password", b"Run1", false).1).len(), 1);
        // past 2.7 s: the next inbound packet brings it
        engine.monotonic_ms = 12_701;
        let after_data = answers(&mut engine, peer, &client_srtp_seq(&key, 3, b"data"));
        assert_eq!(after_data.len(), 1);
        assert!(crate::ice::Message::parse(&after_data[0]).unwrap().verify(&pair.pc));
        // the client stopped checking (its screen went off): 6 s after its last, the server stops too
        engine.monotonic_ms = 18_400;
        assert_eq!(answers(&mut engine, peer, &client_srtp_seq(&key, 4, b"data")).len(), 0);
        // a run's new ufrag (the app restarted on the same relay address) makes the session's pair again
        let (second, check) = ice_check("call-password", b"Run2", false);
        let sent = answers(&mut engine, peer, &check);
        assert!(verified_answer(&sent[0], &second.ps, peer));
        assert_eq!(engine.sessions[slot].ice.as_ref().unwrap().pair, second);
        // another password's check from the session's address is not this session's
        let (_, foreign) = ice_check("not-a-password", b"Run2", false);
        assert!(answers(&mut engine, peer, &foreign).is_empty());
    }

    /// The classifier takes STUN only: a session's data never reaches it, and a client that never checks never gets the
    /// server's checks.
    #[test]
    fn a_client_that_never_checks_gets_no_check() {
        let (mut engine, _events) = fixture_engine("call-password");
        let (peer, key, slot) = call_session(&mut engine, 33, false);
        for (seq, ms) in [(2u16, 1_000u64), (3, 5_000), (4, 20_000)] {
            engine.monotonic_ms = ms;
            assert!(answers(&mut engine, peer, &client_srtp_seq(&key, seq, b"data")).is_empty());
        }
        assert!(engine.sessions[slot].ice.is_none());
        assert!(crate::ice::is_stun(&ice_check("call-password", b"abcd", false).1));
        assert!(!crate::ice::is_stun(&client_srtp_seq(&key, 5, b"data")));
    }

    /// M1: a Dion-looking check (an SFU's 16-character ufrag) is answered as Dion's SFU answers: its own check comes right
    /// behind every answer and every ~2 s, without network info and with a host's PRIORITY; a Teams-looking one (USE-
    /// CANDIDATE) as a browser peer; the opening finds either look's password.
    #[test]
    fn the_server_plays_the_other_end_of_the_checks_look() {
        let (mut engine, _events) = fixture_engine("call-password");
        let (peer, key, _slot) = call_session(&mut engine, 34, false);
        engine.monotonic_ms = 10_000;
        let (pair, check) = ice_check_as("call-password", b"Dn01", false, crate::ice::Look::Dion);
        let sent = answers(&mut engine, peer, &check);
        assert_eq!(sent.len(), 2);
        assert!(verified_answer(&sent[0], &pair.ps, peer));
        let own = crate::ice::Message::parse(&sent[1]).unwrap();
        assert_eq!(own.attribute_kinds(), [0x0006, 0x8029, 0x0024, 0x0008, 0x8028], "no GOOG-NETWORK-INFO");
        assert_eq!(own.attribute(0x0024), Some(&crate::ice::SFU_PRIORITY.to_be_bytes()[..]));
        // a check before the SFU's own ~2-s timer is due (1 s on): answered, and the SFU checks right behind it all the
        // same — the trigger, not the timer (red-green's SD)
        engine.monotonic_ms = 11_000;
        assert_eq!(answers(&mut engine, peer, &ice_check_as("call-password", b"Dn01", false, crate::ice::Look::Dion).1).len(), 2);
        // the browser's next check 2.656 s on: answered, and the SFU checks right behind it
        engine.monotonic_ms = 13_656;
        assert_eq!(answers(&mut engine, peer, &ice_check_as("call-password", b"Dn01", false, crate::ice::Look::Dion).1).len(), 2);
        // and on its own ~2 s timer (1.95–2.05 s after the last, so due by 15 706 at the latest), on any inbound packet
        engine.monotonic_ms = 15_710;
        assert_eq!(answers(&mut engine, peer, &client_srtp_seq(&key, 2, b"data")).len(), 1);
        // a Teams-looking check from a new address is answered (the opening), a browser peer's way on a session
        let (teams, check) = ice_check_as("call-password", b"Tm01", false, crate::ice::Look::Teams);
        let stranger = SocketAddr::from(([198, 51, 100, 35], 47000));
        engine.setup_budget = 4;
        assert!(verified_answer(&answers(&mut engine, stranger, &check)[0], &teams.ps, stranger));
        let (dion, check) = ice_check_as("call-password", b"Dn02", true, crate::ice::Look::Dion);
        assert!(verified_answer(&answers(&mut engine, stranger, &check)[0], &dion.ps, stranger));
    }

    // ---- card p3-ice-in-channel, 6b: the lock ----

    /// An opening check of [password] made [slot_offset] minutes from the engine's clock (its own, so a minute turning
    /// over between the two never moves the window).
    fn opening_check(engine: &ProtocolEngine, password: &str, c: &[u8; 4], slot_offset: i64) -> (crate::ice::Pair, Vec<u8>) {
        let key = crate::ice::IceKey::of(&derive_wrap_key(password).unwrap());
        let pair = key.pair(*c, crate::ice::Look::Vk);
        let slot = u32::try_from(engine.wall_now as i64 / 60 + slot_offset).unwrap();
        let id = crate::ice::client_transaction(&key, &rand::random::<[u8; 8]>(), slot);
        (pair, crate::ice::client_check(&pair, &id, &[1; 8], 3, true, crate::ice::Look::Vk))
    }

    fn hello() -> Vec<u8> {
        crate::dtls::DtlsClientHandshake::new().unwrap().start().unwrap()
    }

    /// A plain STUN Binding with no attributes: what a STUN scanner sends.
    fn bare_binding() -> Vec<u8> {
        let mut binding = vec![0, 1, 0, 0, 0x21, 0x12, 0xa4, 0x42];
        binding.extend_from_slice(&[7; 12]);
        binding
    }

    /// The engine's clock `ms` on, and a tick: its 1-s maintenance runs.
    fn tick_after(engine: &mut ProtocolEngine, ms: u64) {
        engine.started = engine.started.checked_sub(Duration::from_millis(ms)).unwrap();
        engine.on_tick(&mut NoSink);
    }

    fn ice_events(events: &mut mpsc::Receiver<ControlEvent>) -> Vec<(String, IceSeen)> {
        let mut seen = Vec::new();
        while let Ok(event) = events.try_recv() {
            if let ControlEvent::IceKey { password, seen: why } = event {
                seen.push((password.to_string(), why));
            }
        }
        seen
    }

    fn unknown(engine: &ProtocolEngine) -> u64 {
        engine.ice_unknown.load(Ordering::Relaxed)
    }

    /// §3b.1–§3b.2, the lock off (every server today): every hello is answered and nothing is refused; a valid check opens
    /// its address on its MESSAGE-INTEGRITY alone, stale or seen before, and a stale one names its key «clock off»; what no
    /// key can be tied to — a stranger's Binding, a handshake that ended with no session from an address no check opened —
    /// counts once while it is remembered.
    #[test]
    fn the_lock_off_answers_every_hello_and_counts_what_no_check_opened() {
        let (mut engine, mut events) = fixture_engine("lock-password");
        engine.on_tick(&mut NoSink);
        assert!(!engine.ice_locked);
        let at = |host: u8| SocketAddr::from(([198, 51, 100, host], 47000));
        // a stranger's hello: answered, as on every server since 2.5
        assert_eq!(answers(&mut engine, at(1), &hello()).len(), 1);
        // a fresh check opens its address and keeps its id; its hello is answered
        let (pair, check) = opening_check(&engine, "lock-password", b"Op01", 0);
        assert!(verified_answer(&answers(&mut engine, at(2), &check)[0], &pair.ps, at(2)));
        assert!(engine.ice_opened.contains_key(&at(2)) && engine.ice_ids.len() == 1);
        assert_eq!(answers(&mut engine, at(2), &hello()).len(), 1);
        // the same check replayed from elsewhere, and a stale one: still answered with the lock off
        assert_eq!(answers(&mut engine, at(3), &check).len(), 1);
        let (stale_pair, stale) = opening_check(&engine, "lock-password", b"Op02", -11);
        assert!(verified_answer(&answers(&mut engine, at(4), &stale)[0], &stale_pair.ps, at(4)));
        assert_eq!(ice_events(&mut events), [("lock-password".to_owned(), IceSeen::ClockOff)]);
        assert_eq!(engine.ice_ids.len(), 1, "neither a replayed nor a stale id is kept");
        // within the window either side: not stale
        let (_, edge) = opening_check(&engine, "lock-password", b"Op03", 10);
        assert_eq!(answers(&mut engine, at(5), &edge).len(), 1);
        assert!(ice_events(&mut events).is_empty());
        // a stranger's Binding: nothing, counted once while remembered
        assert!(answers(&mut engine, at(6), &bare_binding()).is_empty());
        assert!(answers(&mut engine, at(6), &bare_binding()).is_empty());
        assert_eq!(unknown(&engine), 1);
        // 11 s on: the stranger's handshake ended with no session and counts; the checked address's does not
        assert_eq!(engine.dtls_handshakes.len(), 2);
        tick_after(&mut engine, 11_000);
        assert!(engine.dtls_handshakes.is_empty());
        assert_eq!(unknown(&engine), 2);
        assert!(engine.ice_opened.contains_key(&at(2)), "an opened address stays 30 s");
        // 30 s on: opened and unknown addresses go, the ids stay (20 minutes)
        tick_after(&mut engine, 31_000);
        assert!(engine.ice_opened.is_empty() && engine.ice_unknown_seen.is_empty());
        assert_eq!(engine.ice_ids.len(), 2, "at(2)'s and at(5)'s");
        assert!(answers(&mut engine, at(6), &bare_binding()).is_empty());
        assert_eq!(unknown(&engine), 3, "remembered no longer: counted again");
    }

    /// The review's F3: a check that opened, replayed once its minute is stale (a capture sent again later), names no key
    /// «clock off»; stale checks of different ids do, at most ICE_KEY_EVENTS_PER_TICK a tick, so a flood never crowds
    /// the control channel the sessions' events share.
    #[test]
    fn a_replay_names_no_clock_and_stale_checks_send_a_few_events_a_tick() {
        let (mut engine, mut events) = fixture_engine("lock-password");
        engine.on_tick(&mut NoSink);
        let at = |host: u8| SocketAddr::from(([198, 51, 100, host], 49000));
        let (_, check) = opening_check(&engine, "lock-password", b"Rp01", 0);
        assert_eq!(answers(&mut engine, at(1), &check).len(), 1);
        engine.wall_now += 11 * 60;
        assert_eq!(answers(&mut engine, at(2), &check).len(), 1, "the lock is off: answered");
        assert!(ice_events(&mut events).is_empty(), "a replayed id is no phone's clock");
        for index in 0..20u8 {
            let c = [b'S', b't', b'0' + index / 10, b'0' + index % 10];
            let (_, stale) = opening_check(&engine, "lock-password", &c, -11);
            assert_eq!(answers(&mut engine, at(10 + index), &stale).len(), 1);
        }
        assert_eq!(ice_events(&mut events).len(), ICE_KEY_EVENTS_PER_TICK);
        engine.on_tick(&mut NoSink);
        let (_, stale) = opening_check(&engine, "lock-password", b"St99", -11);
        assert_eq!(answers(&mut engine, at(40), &stale).len(), 1);
        assert_eq!(ice_events(&mut events).len(), 1, "the next tick sends again");
    }

    /// §3b.1, the lock on (the operator's «Stay silent»): a hello is answered only from an address a fresh, unused, valid
    /// check opened, or one holding a session; anything else gets nothing — not a setup slot, not the «full» alert — and
    /// counts unknown; a stale check is not answered and names its key; a replayed one opens nothing; turning it on ends no
    /// session, and a WRAP client's GETCONF still makes one.
    #[test]
    fn the_lock_answers_a_hello_only_where_a_fresh_check_opened() {
        let (mut engine, mut events) = fixture_engine_of(&["call-password", "wire-password"]);
        let (session_peer, _, _) = call_session(&mut engine, 60, false);
        engine.ice_lock.store(true, Ordering::Relaxed);
        engine.on_tick(&mut NoSink);
        assert!(engine.ice_locked);
        assert_eq!(engine.sessions.len(), 1, "turning it on ends nobody's session");
        let at = |host: u8| SocketAddr::from(([198, 51, 100, host], 48000));
        // a stranger's hello: silence, no setup slot spent, no handshake kept, counted
        let budget = engine.setup_budget;
        assert!(answers(&mut engine, at(1), &hello()).is_empty());
        assert_eq!(engine.setup_budget, budget);
        assert!(engine.dtls_handshakes.is_empty());
        assert_eq!(unknown(&engine), 1);
        // a fresh check: answered, and its address's hello too
        let (pair, check) = opening_check(&engine, "call-password", b"Lk01", 0);
        assert!(verified_answer(&answers(&mut engine, at(2), &check)[0], &pair.ps, at(2)));
        assert_eq!(answers(&mut engine, at(2), &hello()).len(), 1);
        // the same check replayed from another address: nothing, and nothing for its hello
        assert!(answers(&mut engine, at(3), &check).is_empty());
        assert!(answers(&mut engine, at(3), &hello()).is_empty());
        // a stale one: not answered, its key named; its address's hello refused
        let (_, stale) = opening_check(&engine, "call-password", b"Lk02", -11);
        assert!(answers(&mut engine, at(4), &stale).is_empty());
        assert!(answers(&mut engine, at(4), &hello()).is_empty());
        assert_eq!(ice_events(&mut events), [("call-password".to_owned(), IceSeen::ClockOff)]);
        // a check under no password and a stranger's Binding: nothing
        let (_, foreign) = opening_check(&engine, "not-a-password", b"Lk03", 0);
        assert!(answers(&mut engine, at(5), &foreign).is_empty());
        assert!(answers(&mut engine, at(6), &bare_binding()).is_empty());
        assert_eq!(unknown(&engine), 5, "at(3), at(4), at(5), at(6) beside at(1)");
        // a session's own address (its relay allocation starting a stream again): its hello is answered
        assert_eq!(answers(&mut engine, session_peer, &hello()).len(), 1);
        // a WRAP client's GETCONF (sealed under its password, nothing for a scanner to learn) makes its session
        engine.on_udp(at(7), None, &mut fixture_wire(), &mut NoSink);
        assert!(engine.session_at(EndpointKey::new(at(7), None)).is_some());
        // off again: a stranger's hello is answered
        engine.ice_lock.store(false, Ordering::Relaxed);
        engine.on_tick(&mut NoSink);
        assert_eq!(answers(&mut engine, at(8), &hello()).len(), 1);
    }

    /// §3b.1: the gate comes before the «full» alert — a full server under the lock sends a stranger's hello nothing,
    /// where an open full one answers it with the 15-byte alert.
    #[test]
    fn a_full_locked_server_sends_a_strangers_hello_no_alert() {
        let (mut engine, _events) = fixture_engine("full-password");
        for n in 0..MAX_ACTIVE_SESSIONS {
            let address = SocketAddr::from(([10, 2, (n >> 8) as u8, n as u8], 40000));
            engine.create_legacy_session(
                address,
                None,
                Arc::from("full-password"),
                DeviceKey::Legacy,
                [7; 32],
                111,
                true,
                1,
                "full-salt",
                None,
                None,
                GetconfWords::default(),
            );
        }
        let stranger = SocketAddr::from(([198, 51, 100, 99], 46000));
        assert_eq!(answers(&mut engine, stranger, &hello()).len(), 1, "open: the alert");
        engine.ice_lock.store(true, Ordering::Relaxed);
        engine.on_tick(&mut NoSink);
        assert!(answers(&mut engine, SocketAddr::from(([198, 51, 100, 98], 46000)), &hello()).is_empty());
    }

    /// §3b.2: the key of a DTLS session whose GETCONF says no `i1` — an app that sends no checks, which the lock would cut —
    /// goes to the control thread after the session's own events, on either way a DTLS session is made; one with `i1`
    /// does not. A WRAP session names its key for «Только DTLS» (card p3-server-panel-fixes), and as an old app too when it
    /// says no `i1` (`a_wrap_start_names_its_key_and_only_dtls_refuses_it_in_silence`).
    #[test]
    fn a_dtls_session_without_i1_names_its_key_and_no_other_does() {
        let (mut engine, mut events) = fixture_engine_of(&["call-password", "wire-password"]);
        let old = "GETCONF:9000|call-password|7|salt|1|20|caps=h1,c1,r1";
        let new = "GETCONF:9000|call-password|7|salt|1|20|caps=h1,c1,r1,i1";
        assert!(getconf_ice(new.as_bytes()) && !getconf_ice(old.as_bytes()));
        assert!(!getconf_ice(b"GETCONF:9000|caps=i1|7|salt|1|20"), "field 1 is the password");
        // the GETCONF inside the handshake's last flight
        for (host, getconf, named) in [(90u8, old, true), (91, new, false)] {
            let peer = SocketAddr::from(([198, 51, 100, host], 46000));
            let mut client = crate::dtls::DtlsClientHandshake::new().unwrap();
            let flight = answers(&mut engine, peer, &client.start().unwrap());
            let mut last = client.handle_datagram(&flight[0]).unwrap().unwrap();
            last.extend_from_slice(&client.write_application_data(getconf.as_bytes()).unwrap());
            answers(&mut engine, peer, &last);
            assert!(engine.session_at(EndpointKey::new(peer, None)).is_some());
            let kinds: Vec<&str> = std::iter::from_fn(|| events.try_recv().ok())
                .map(|event| match event {
                    ControlEvent::SessionCreated(_) => "created",
                    ControlEvent::IceKey { password, seen: IceSeen::OldApp } if &*password == "call-password" => "old app",
                    _ => "other",
                })
                .filter(|kind| *kind != "other")
                .collect();
            assert_eq!(kinds, if named { vec!["created", "old app"] } else { vec!["created"] }, "{getconf}: the session's own first");
        }
        // the first GETCONF on the handshake's keys (bound, or an old client's own)
        for (host, getconf, named) in [(92u8, old, true), (93, new, false)] {
            let peer = SocketAddr::from(([198, 51, 100, host], 46000));
            let handshake = negotiated(&mut engine, peer, host);
            let bound = bound_key("call-password", &handshake);
            engine.handle_unknown_legacy(peer, None, &client_srtp(&bound.client_cipher_key, getconf.as_bytes()));
            assert!(engine.session_at(EndpointKey::new(peer, None)).is_some());
            let expected = if named { vec![("call-password".to_owned(), IceSeen::OldApp)] } else { vec![] };
            assert_eq!(ice_events(&mut events), expected, "{getconf}");
        }
        // WRAP: no handshake — named for «Только DTLS» (the fixture's GETCONF says no `i1`: an old app too)
        engine.handle_unknown_legacy(SocketAddr::from(([198, 51, 100, 94], 46000)), None, &fixture_wire());
        assert_eq!(engine.sessions.len(), 5);
        let named: Vec<IceSeen> = ice_events(&mut events).into_iter().map(|(_, seen)| seen).collect();
        assert_eq!(named, [IceSeen::Wrap, IceSeen::OldApp]);
    }

    /// Card p3-server-panel-fixes: a WRAP start — a GETCONF under the password's own keys (an older WRAP client) or under
    /// the keys derived from it (today's WRAP mode), no handshake behind either — names its key for «Только DTLS»'s list,
    /// and as an old app when it says no `i1`. With the switch on it makes no session and nothing answers it (the
    /// operator's «Stay silent»), sessions already running stay (their «Keep them until they reconnect»), a DTLS session is
    /// made as before, and a flood of refused starts sends at most ICE_KEY_EVENTS_PER_TICK names a tick.
    #[test]
    fn a_wrap_start_names_its_key_and_only_dtls_refuses_it_in_silence() {
        let (mut engine, mut events) = fixture_engine_of(&["call-password", "wire-password"]);
        let key = derive_wrap_key("call-password").unwrap();
        let derived = crate::dtls::derive_dtls_srtp_deterministic(&key).client_cipher_key;
        let old = b"GETCONF:9000|call-password|7|salt|1|20|caps=h1,c1,r1";
        let new = b"GETCONF:9000|call-password|7|salt|1|20|caps=h1,c1,r1,i1";
        let at = |host: u8| SocketAddr::from(([198, 51, 100, host], 46100));
        let made = |engine: &ProtocolEngine, host: u8| engine.session_at(EndpointKey::new(at(host), None)).is_some();
        let drain = |events: &mut mpsc::Receiver<ControlEvent>| -> (usize, Vec<IceSeen>) {
            let mut created = 0;
            let mut named = Vec::new();
            while let Ok(event) = events.try_recv() {
                match event {
                    ControlEvent::SessionCreated(_) | ControlEvent::Payload { .. } => created += 1,
                    ControlEvent::IceKey { seen, .. } => named.push(seen),
                    _ => {}
                }
            }
            (created, named)
        };
        // the switch off: both WRAP ways make their session, and each names its key
        engine.handle_unknown_legacy(at(1), None, &client_srtp(&key, old));
        engine.handle_unknown_legacy(at(2), None, &client_srtp(&derived, new));
        assert!(made(&engine, 1) && made(&engine, 2));
        let (created, named) = drain(&mut events);
        assert!(created >= 2, "{created}");
        assert_eq!(named, [IceSeen::Wrap, IceSeen::OldApp, IceSeen::Wrap]);
        // on: the running WRAP sessions stay
        engine.dtls_only.store(true, Ordering::Relaxed);
        engine.on_tick(&mut NoSink);
        assert!(engine.wrap_refused);
        assert_eq!(engine.sessions.len(), 2);
        // a new WRAP start, either way: no session, nothing sent, nothing for the control task but the key's name
        for (host, wire, expected) in [
            (3u8, client_srtp(&key, old), vec![IceSeen::Wrap, IceSeen::OldApp]),
            (4, client_srtp(&derived, new), vec![IceSeen::Wrap]),
        ] {
            assert!(answers(&mut engine, at(host), &wire).is_empty());
            assert!(!made(&engine, host));
            assert_eq!(drain(&mut events), (0, expected), "{host}");
        }
        // a DTLS session (bound keys) is made as before
        let handshake = negotiated(&mut engine, at(5), 5);
        engine.handle_unknown_legacy(at(5), None, &client_srtp(&bound_key("call-password", &handshake).client_cipher_key, new));
        assert!(made(&engine, 5));
        // a flood of refused starts in one tick: at most the budget's names, and the next tick names again
        engine.on_tick(&mut NoSink);
        drain(&mut events);
        for host in 10..40u8 {
            engine.handle_unknown_legacy(at(host), None, &client_srtp(&derived, new));
        }
        assert_eq!(drain(&mut events).1.len(), ICE_KEY_EVENTS_PER_TICK);
        engine.on_tick(&mut NoSink);
        engine.handle_unknown_legacy(at(40), None, &client_srtp(&derived, new));
        assert_eq!(drain(&mut events).1, [IceSeen::Wrap]);
        assert!(!made(&engine, 40));
        // off again: a WRAP start makes its session
        engine.dtls_only.store(false, Ordering::Relaxed);
        engine.on_tick(&mut NoSink);
        engine.handle_unknown_legacy(at(41), None, &client_srtp(&derived, new));
        assert!(made(&engine, 41));
    }

    /// §3b.2: opening ids are kept 20 minutes and at most 2^17, oldest out first; the unknown count goes to the store once
    /// a minute while it moves.
    #[test]
    fn opening_ids_age_out_and_the_unknown_count_is_published_while_it_moves() {
        let (mut engine, mut events) = fixture_engine("lock-password");
        engine.on_tick(&mut NoSink);
        let peer = SocketAddr::from(([198, 51, 100, 70], 47000));
        let (_, check) = opening_check(&engine, "lock-password", b"Id01", 0);
        assert_eq!(answers(&mut engine, peer, &check).len(), 1);
        let id: [u8; 12] = crate::ice::Message::parse(&check).unwrap().transaction;
        // an id kept 1 200 s still refuses its replay under the lock; past that it is gone
        engine.ice_ids[0].1 = engine.wall_now - ICE_ID_SECS + 5;
        tick_after(&mut engine, 1_000);
        assert!(engine.ice_id_set.contains(&id));
        engine.ice_ids[0].1 = engine.wall_now - ICE_ID_SECS - 1;
        tick_after(&mut engine, 1_000);
        assert!(engine.ice_ids.is_empty() && engine.ice_id_set.is_empty());
        // the cap: the oldest goes first
        for n in 0..ICE_ID_LIMIT as u32 {
            let mut fake = [b'A'; 12];
            fake[..4].copy_from_slice(&n.to_be_bytes());
            engine.ice_ids.push_back((fake, engine.wall_now));
            engine.ice_id_set.insert(fake);
        }
        let (_, check) = opening_check(&engine, "lock-password", b"Id02", 0);
        assert_eq!(answers(&mut engine, SocketAddr::from(([198, 51, 100, 71], 47000)), &check).len(), 1);
        assert_eq!(engine.ice_ids.len(), ICE_ID_LIMIT);
        assert!(!engine.ice_id_set.contains(&[0, 0, 0, 0, b'A', b'A', b'A', b'A', b'A', b'A', b'A', b'A']));
        // the count: published once it moves and a minute has passed since the last
        while events.try_recv().is_ok() {}
        assert!(answers(&mut engine, SocketAddr::from(([198, 51, 100, 72], 47000)), &bare_binding()).is_empty());
        tick_after(&mut engine, 60_000);
        let published: Vec<u64> =
            std::iter::from_fn(|| events.try_recv().ok()).filter_map(|e| if let ControlEvent::IceUnknown(n) = e { Some(n) } else { None }).collect();
        assert_eq!(published, [1]);
        // moved again within the minute: nothing yet; a minute after the last: the new count (the review's F5)
        let unknowns = |events: &mut mpsc::Receiver<ControlEvent>| -> Vec<u64> {
            std::iter::from_fn(|| events.try_recv().ok())
                .filter_map(|e| if let ControlEvent::IceUnknown(n) = e { Some(n) } else { None })
                .collect()
        };
        assert!(answers(&mut engine, SocketAddr::from(([198, 51, 100, 73], 47000)), &bare_binding()).is_empty());
        tick_after(&mut engine, 1_000);
        assert!(unknowns(&mut events).is_empty(), "within the minute");
        tick_after(&mut engine, 60_000);
        assert_eq!(unknowns(&mut events), [2]);
        tick_after(&mut engine, 60_000);
        assert!(unknowns(&mut events).is_empty(), "unmoved: nothing");
    }

    /// The review's F5: a handshake is kept under its local address and with none (IP_PKTINFO gives every IPv4 datagram
    /// its local address); once it ends, both copies are one address — the session it made, keyed with the local address,
    /// keeps its phone out of the unknown count, and a stranger's two copies count once.
    #[test]
    fn a_handshakes_two_copies_are_one_address_when_it_ends() {
        let (mut engine, _events) = fixture_engine("lock-password");
        engine.on_tick(&mut NoSink);
        let local = Some(IpAddr::from([203, 0, 113, 5]));
        let phone = SocketAddr::from(([198, 51, 100, 80], 47000));
        engine.create_legacy_session(
            phone,
            local,
            Arc::from("lock-password"),
            DeviceKey::Legacy,
            [8; 32],
            111,
            true,
            7,
            "lock-salt",
            Some((0x1234_5678, 1)),
            None,
            GetconfWords { call: false, rtp: false },
        );
        // the copy with no local address first: only the merge gives the kept key the address its session is under
        // (the verify's V1)
        let mut ended = vec![EndpointKey::new(phone, None), EndpointKey::new(phone, local)];
        engine.ice_maintenance(&mut ended);
        assert_eq!(unknown(&engine), 0, "the phone's own handshake");
        let stranger = SocketAddr::from(([198, 51, 100, 81], 47000));
        let mut ended = vec![EndpointKey::new(stranger, None), EndpointKey::new(stranger, local)];
        engine.ice_maintenance(&mut ended);
        assert_eq!(unknown(&engine), 1);
    }
}
