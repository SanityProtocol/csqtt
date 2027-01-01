use crate::{
    auth::TurnCredentials,
    dispatcher::{Dispatcher, WorkerChannels},
    events::Events,
    obfs::{ObfsCipher, ObfsConfig, ObfsMode, ObfsState, SessionCipher, is_rtp_packet},
    packet::{PacketBuf, PacketPool},
    protocol::{
        ConfigResponse, config_request, disconnect_request, is_config_response,
        is_control_response, is_panel_restart_notice, parse_config_response, parse_stream_alive,
        parse_stream_repair,
    },
    repair::RepairState,
    srtp_mode::SrtpMode,
    stats::Stats,
    turn::{TurnAllocation, TurnConnectTarget, TurnReceiver, TurnRequestError},
    turn_endpoint::{TurnTransportMode, resolve_turn_endpoints},
};
use anyhow::{Context, Result, anyhow, bail};
use arc_swap::ArcSwap;
use bytes::Bytes;
use std::{
    net::SocketAddr,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, AtomicU32, AtomicU64, AtomicUsize, Ordering},
    },
    time::Duration,
};
use tokio::{
    sync::{mpsc, oneshot},
    task::JoinHandle,
};
use tokio_util::sync::CancellationToken;

const CONFIG_RESPONSE_TIMEOUT_MS: [u64; 4] = [400, 800, 1600, 3000];
const DEALLOCATE_TIMEOUT: Duration = Duration::from_millis(700);
const CONNECT_CANCEL_GRACE: Duration = Duration::from_secs(1);
const SESSION_SHUTDOWN_GRACE: Duration = Duration::from_secs(2);
const DISCONNECT_SEND_TIMEOUT: Duration = Duration::from_millis(300);

/// D2: the GETCONF tries under keys bound to the password a server never seen to bind gets (0.4 + 0.8 s) before it is
/// taken for an old one (the operator, 2026-12-05).
const BOUND_TRIES: usize = 2;

fn configuration_timeout_message(attempts: usize) -> String {
    format!("GETCONF чтение ответа конфига: timeout после {attempts} попыток")
}

/// D2 (card p3-dtls-password-binding; the operator, 2026-12-05: «remember per profile»): whether this run's server binds
/// a session's keys to the connection password. `required` starts as the app's memory (`-require-bind`: this server
/// and password answered bound before) and turns on at the run's first bound answer; from then on no stream of the run
/// sends its GETCONF (the password) under the handshake's own keys, which a man-in-the-middle could hold. Each of the
/// three outcomes is said once a run: in the log and to the app (`BIND`), which keeps the memory.
#[derive(Default)]
pub struct ServerBinding {
    required: AtomicBool,
    bound_said: AtomicBool,
    unbound_said: AtomicBool,
    refused_said: AtomicBool,
}

impl ServerBinding {
    pub fn new(required: bool) -> Self {
        Self {
            required: AtomicBool::new(required),
            ..Self::default()
        }
    }

    fn required(&self) -> bool {
        self.required.load(Ordering::Acquire)
    }

    /// A packet opened under the bound keys: only a server that knows the password can have made it.
    fn confirmed(&self, events: &Events, id: usize) {
        self.required.store(true, Ordering::Release);
        if !self.bound_said.swap(true, Ordering::AcqRel) {
            crate::log_error!("[СЕССИЯ #{id}] SRTP: ключи привязаны к паролю ✓ (сервер подтвердил пароль)");
            events.bind("bound");
        }
    }

    /// A server never seen to bind left BOUND_TRIES unanswered and then answered the unbound GETCONF: an old one (2.5).
    /// Said at the answer, never at the switch: a server that answers neither (most often a password it no longer holds)
    /// is no old server (the review's F1).
    fn answered_unbound(&self, events: &Events, id: usize) {
        // a late unbound answer after another stream's bound one says nothing: the server binds (the verify's N1)
        if self.required() {
            return;
        }
        if !self.unbound_said.swap(true, Ordering::AcqRel) {
            crate::log_error!(
                "[СЕССИЯ #{id}] SRTP: сервер ответил без ключей, привязанных к паролю, — старый сервер; сессии без привязки"
            );
            events.bind("unbound");
        }
    }

    /// Every bound try went unanswered by a server that answered bound before, and none of this run's streams has had
    /// a bound answer: the session fails, the password is not sent unbound. A server is silent to a password it does not
    /// hold, so the likeliest cause is said first (the review's F1): the password removed or expired on the server.
    fn refused(&self, events: &Events, id: usize) {
        if self.bound_said.load(Ordering::Acquire) {
            return;
        }
        if !self.refused_said.swap(true, Ordering::AcqRel) {
            crate::log_error!(
                "[СЕССИЯ #{id}] SRTP: сервер не ответил на ключи, привязанные к паролю, хотя раньше отвечал: пароль удалён или истёк на сервере, сервер вернули на старую версию или подключение перехвачено; без привязки пароль не отправлен"
            );
            events.bind("refused");
        }
    }
}
const DISCONNECT_ACK_TIMEOUT: Duration = Duration::from_millis(600);
const DISCONNECT_CONTROL_ATTEMPTS: usize = 3;
const WRITER_COMMAND_CAPACITY: usize = 256;
static NEXT_INCARNATION_ID: AtomicU64 = AtomicU64::new(1);

#[derive(Debug)]
pub struct TurnAllocateError(anyhow::Error);

impl TurnAllocateError {
    pub fn stun_code(&self) -> Option<i32> {
        self.0.chain().find_map(|cause| {
            cause
                .downcast_ref::<TurnRequestError>()
                .map(TurnRequestError::stun_code)
        })
    }
}

impl std::fmt::Display for TurnAllocateError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(formatter, "TURN Allocate: {:#}", self.0)
    }
}

impl std::error::Error for TurnAllocateError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        Some(self.0.as_ref())
    }
}

/// The server ended the stream's handshake with an alert: its word that it will not take a stream now (it is full) or
/// this hello (it refuses it), where it sent nothing and the core gave up after 4 s and started over on a new allocation.
/// The worker waits its long retry before the stream's next try (`worker::fatal_retry_delay`).
#[derive(Debug)]
pub struct ServerRefusedHandshake(pub u8);

impl std::fmt::Display for ServerRefusedHandshake {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let reason = match self.0 {
            crate::dtls::ALERT_INTERNAL_ERROR => "сервер заполнен",
            crate::dtls::ALERT_HANDSHAKE_FAILURE => "сервер не принял ClientHello",
            crate::dtls::ALERT_CLOSE_NOTIFY => "сервер закрыл рукопожатие",
            _ => "сервер прервал рукопожатие",
        };
        write!(formatter, "DTLS: {reason} (alert {})", self.0)
    }
}

impl std::error::Error for ServerRefusedHandshake {}

/// Card p3-server-gone: a handshake the server did not answer at all — DTLS with no datagram from it in
/// [`DTLS_SILENT_SERVER`], or WRAP's GETCONF with no answer — through a relay that works. A start whose run has no session
/// then waits for its server instead of taking a new allocation every few seconds.
#[derive(Debug)]
pub struct ServerSilent(pub String);

impl std::fmt::Display for ServerSilent {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for ServerSilent {}

pub struct SessionConfig {
    pub id: usize,
    pub peer: SocketAddr,
    pub turn_host: Option<Arc<str>>,
    pub turn_port: Option<Arc<str>>,
    pub srtp_mode: SrtpMode,
    pub turn_transport: TurnTransportMode,
    pub dpi_split: crate::dpi_split::DpiSplit,
    pub local_port: Arc<str>,
    pub password: Arc<str>,
    /// B6: this install's id for the password on this server (`protocol::device_id`); `None` sends no `dev=`
    pub device_id: Option<Arc<str>>,
    pub generation: u64,
    pub turn_endpoint_cursor: usize,
    /// card p3-silent-start: the change of logins that brought this stream's (0: none did)
    pub login: u32,
    pub salt: Arc<str>,
    pub mode: ObfsMode,
    #[allow(dead_code)]
    pub wrap_key: [u8; 32],
    pub client_wrap_key: [u8; 32],
    /// D2: the run's one record of whether its server binds keys to the password
    pub bind: Arc<ServerBinding>,
    pub get_config: bool,
    pub server_stream_repair: Arc<AtomicBool>,
    pub repair: Arc<RepairState>,
    pub configured_workers: usize,
}

pub struct SessionRuntime {
    pub dispatcher: Arc<Dispatcher>,
    pub pool: Arc<PacketPool>,
    pub stats: Arc<Stats>,
    pub events: Events,
    pub config_tx: mpsc::Sender<String>,
    pub config_delivery: Option<ConfigDeliveryState>,
    pub cancel: CancellationToken,
    pub shutdown: Arc<ShutdownCoordinator>,
    pub ready_tx: Option<oneshot::Sender<()>>,
    /// card p3-relay-later: each session of the allocation, those after a wait too, where `ready_tx` says the first
    pub answered: Arc<tokio::sync::Notify>,
    pub allocation_started: Option<oneshot::Sender<()>>,
    pub allocation_ready: Option<oneshot::Sender<()>>,
    pub scale_notify: Option<Arc<tokio::sync::Notify>>,
    pub target_workers: Option<Arc<AtomicUsize>>,
    pub configured_workers: usize,
}

fn build_registration_payload(config: &SessionConfig) -> Bytes {
    Bytes::from(config_request(
        &config.local_port,
        &config.password,
        config.generation,
        &config.salt,
        config.id,
        Some(config.configured_workers.max(1)),
        config.device_id.as_deref(),
    ))
}

fn apply_workers_limit(
    agreed: usize,
    target_workers: Option<&Arc<AtomicUsize>>,
    scale_notify: Option<&Arc<tokio::sync::Notify>>,
) {
    let effective = crate::server_logins::cap_agreed(agreed).max(1);
    if let Some(target) = target_workers {
        crate::stream_demand::set_target(effective, target, scale_notify);
    }
}

pub fn parse_workers_from_tunconf(text: &str) -> Option<usize> {
    for part in text.split(':') {
        if let Some(count) = part
            .strip_prefix("workers=")
            .and_then(|s| s.trim().parse::<usize>().ok())
        {
            return Some(count);
        }
    }
    None
}

pub struct ConfigDeliveryState {
    pub sent: Arc<AtomicBool>,
    pub in_flight: Arc<AtomicBool>,
}

impl ConfigDeliveryState {
    fn complete(&self, delivered: bool) {
        if delivered {
            self.sent.store(true, Ordering::Release);
        }
        self.in_flight.store(false, Ordering::Release);
    }
}

struct TransportShared {
    allocation: Arc<TurnAllocation>,
    cipher: ArcSwap<SessionCipher>,
    recv_cipher: ArcSwap<SessionCipher>,
    config: ObfsConfig,
    pool: Arc<PacketPool>,
}

struct TransportWriter {
    shared: Arc<TransportShared>,
    write_state: Arc<ObfsState>,
}

struct TransportReader {
    shared: Arc<TransportShared>,
    receiver: TurnReceiver,
    replay: ReplayProtection,
    /// M-32, only with diagnostics on; this task is its `down` half's one writer
    counters: Option<Arc<crate::diag::WorkerCounters>>,
    /// card p3-server-gone: the authenticated packets taken on this allocation (the stream's `WorkerChannels::heard`), and
    /// this reader's own count of them — one store a packet, no clock read
    heard: Arc<AtomicU64>,
    heard_count: u64,
}

enum WriterCommand {
    SendBytes {
        data: Bytes,
        completion: oneshot::Sender<Result<()>>,
    },
    /// Card p3-rtcp-idle-like-call (C3): an RTCP decoy the reader made, sent on the allocation as it is — past the wrap,
    /// its error ignored, not the stream's activity; dropped when the allocation cannot take it now.
    Raw(PacketBuf),
}

struct WriterRuntime {
    commands: mpsc::Receiver<WriterCommand>,
    shutdown: Arc<ShutdownCoordinator>,
    activity: Arc<AtomicU64>,
    /// R4: the stream's number (silent audio on streams 1–3 only) and the run's words
    id: usize,
    words: crate::call_traffic::Words,
}

/// Card p3-dynamic-streams: when a stream the run keeps says which streams the run keeps (`KEEP:`, [`keep_sender`]): a
/// moment after the word moved, so the marks of one shrink go as one, then again on these gaps until the server answers.
const KEEP_FIRST: Duration = Duration::from_millis(100);
const KEEP_AGAIN: [Duration; 6] = [
    Duration::from_secs(1),
    Duration::from_secs(2),
    Duration::from_secs(4),
    Duration::from_secs(8),
    Duration::from_secs(16),
    Duration::from_secs(30),
];

pub const MAX_ROUTING_CHUNKS: usize = 8192;

/// Reassembles one chunked control family (`<PREFIX>:START/<i>/FINISH`, base64 of gzip JSON): ROUTING, and S8's HASHES.
pub struct RoutingReassembler {
    prefix: &'static str,
    total_chunks: usize,
    chunks: Vec<Option<String>>,
    received_count: usize,
    finished: bool,
    /// a set came whole on this session
    whole: bool,
    /// it is known to follow — the connect line said so, or it was begun and asked for again
    announced: bool,
    /// all pieces came and were no text — two answers that differ joined, or a set the server broke: their bytes
    broken: Option<usize>,
}

impl Default for RoutingReassembler {
    fn default() -> Self {
        Self::with_prefix("ROUTING:")
    }
}

impl RoutingReassembler {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn with_prefix(prefix: &'static str) -> Self {
        Self { prefix, total_chunks: 0, chunks: Vec::new(), received_count: 0, finished: false, whole: false, announced: false, broken: None }
    }

    pub fn feed(&mut self, payload: &[u8]) -> Option<String> {
        let text = std::str::from_utf8(payload).ok()?;
        let rest = text.strip_prefix(self.prefix)?;
        if let Some(total_str) = rest.strip_prefix("START:") {
            let total: usize = total_str.trim().parse().ok()?;
            if total == 0 || total > MAX_ROUTING_CHUNKS {
                return None;
            }
            if self.total_chunks != total {
                self.total_chunks = total;
                self.chunks = vec![None; total];
                self.received_count = 0;
                self.finished = false;
            }
            return None;
        }
        if let Some(total_str) = rest.strip_prefix("FINISH:") {
            let total: usize = total_str.trim().parse().ok()?;
            if total == 0 || total > MAX_ROUTING_CHUNKS {
                return None;
            }
            if self.total_chunks != total {
                self.total_chunks = total;
                self.chunks = vec![None; total];
                self.received_count = 0;
            }
            self.finished = true;
            if self.received_count == self.total_chunks && self.total_chunks > 0 {
                return self.assemble();
            }
            return None;
        }
        let mut parts = rest.splitn(3, ':');
        let seq_str = parts.next()?;
        let total_str = parts.next()?;
        let chunk_data = parts.next()?;
        let seq: usize = seq_str.trim().parse().ok()?;
        let total: usize = total_str.trim().parse().ok()?;
        if total == 0 || total > MAX_ROUTING_CHUNKS || seq == 0 || seq > total {
            return None;
        }
        if self.total_chunks != total {
            self.total_chunks = total;
            self.chunks = vec![None; total];
            self.received_count = 0;
            self.finished = false;
        }
        if self.chunks[seq - 1].is_none() {
            self.chunks[seq - 1] = Some(chunk_data.to_string());
            self.received_count += 1;
        }
        if self.finished && self.received_count == self.total_chunks && self.total_chunks > 0 {
            return self.assemble();
        }
        None
    }

    fn assemble(&mut self) -> Option<String> {
        let bytes = self.chunks.iter().flatten().map(String::len).sum();
        let text = self.text();
        match text {
            Some(_) => (self.whole, self.broken) = (true, None),
            None => self.broken = Some(bytes),
        }
        text
    }

    fn drop_pieces(&mut self) {
        self.chunks.clear();
        self.received_count = 0;
        self.total_chunks = 0;
        self.finished = false;
    }

    fn text(&mut self) -> Option<String> {
        use base64::Engine;
        let mut b64_combined = String::new();
        for chunk in &self.chunks {
            b64_combined.push_str(chunk.as_deref().unwrap_or_default());
        }
        self.drop_pieces();

        let decoded = base64::engine::general_purpose::STANDARD
            .decode(b64_combined.trim())
            .ok()?;
        if decoded.len() >= 2 && decoded[0] == 0x1f && decoded[1] == 0x8b {
            use flate2::read::GzDecoder;
            use std::io::Read;
            let mut gz = GzDecoder::new(&decoded[..]);
            let mut decompressed = String::new();
            if gz.read_to_string(&mut decompressed).is_ok() {
                return Some(decompressed);
            }
        }
        String::from_utf8(decoded).ok()
    }
}

/// A chunked control message, reassembled.
#[derive(Debug, PartialEq, Eq)]
pub enum ControlMessage {
    Routing(String),
    /// S8: the hashes the participant's link carries, sent only to a client that announced `caps=h1`
    Hashes(String),
    /// «С сервера»: fresh TURN logins, sent only to a client that announced `t1`
    TurnLogins(String),
    /// S9 (card p3-b8-notices): the password's whole set of server messages, sent only to a client that said `n1`
    Notices(String),
    /// Card p3-networks: the networks this device carries, sent only to a client that said `w1`
    Networks(String),
}

impl ControlMessage {
    /// S9: what this stream answers the server for it — `NOTICEACK:<id>:<rev>` for each message of a set, sent the moment
    /// the set is whole (the app stores it from the same event); every connection's set is confirmed again, and the
    /// server ignores an ack it holds
    pub fn answers(&self) -> Vec<String> {
        match self {
            Self::Notices(json) => crate::protocol::notice_acks(json),
            _ => Vec::new(),
        }
    }
}

/// A set of which something came and that is not whole: the event it stands for, its pieces, and the bytes of a last join
/// that was no text (card p3-core-words).
#[derive(Debug, PartialEq, Eq)]
struct Missing {
    kind: &'static str,
    came: usize,
    of: usize,
    broken: Option<usize>,
}

/// A connect line as the app gets it, without what [`ControlReassembler::announced`] reads: only the stream of worker 1 has
/// those words, and a line that differs from the last one makes the app set its VPN interface again.
fn without_says(connect_line: &str) -> String {
    connect_line.replace(":says-set", "").replace(":says-rule", "")
}

/// The chunked control families a session reads: ROUTING, and HASHES (S8).
#[derive(Default)]
pub struct ControlReassembler {
    routing: RoutingReassembler,
    hashes: Option<RoutingReassembler>,
    turn_logins: Option<RoutingReassembler>,
    notices: Option<RoutingReassembler>,
}

impl ControlReassembler {
    pub fn new() -> Self {
        Self::default()
    }

    /// Runs for every packet the reader gets: the first byte settles it for tunnel data (an IPv4 packet starts 0x45, an
    /// IPv6 one 0x6_; 'R' never starts an IP packet), so ordinary traffic pays one compare, less than before S8.
    #[inline]
    pub fn is_chunked(payload: &[u8]) -> bool {
        match payload.first() {
            Some(b'R') => payload.starts_with(b"ROUTING:"),
            Some(b'H') => payload.starts_with(b"HASHES:"),
            Some(b'T') => payload.starts_with(b"TURNLOGINS:"),
            // S9: an IPv4 header may start 0x4E, but "NOTICE:" would make its total length 0x5449 — past any tunnel MTU
            // ("NETWORKS:" 0x5457, the same)
            Some(b'N') => payload.starts_with(b"NOTICE:") || payload.starts_with(b"NETWORKS:"),
            _ => false,
        }
    }

    /// The kinds of which something came on this session and no whole set yet (card p3-core-words).
    fn missing(&self) -> impl Iterator<Item = Missing> {
        [
            ("ROUTING", Some(&self.routing)),
            ("HASHES", self.hashes.as_ref()),
            ("TURN_LOGINS", self.turn_logins.as_ref()),
            ("NOTICES", self.notices.as_ref()),
        ]
        .into_iter()
        .filter_map(|(kind, set)| set.map(|set| (kind, set)))
        .filter(|(_, set)| !set.whole && (set.announced || set.total_chunks > 0 || set.broken.is_some()))
        .map(|(kind, set)| Missing { kind, came: set.received_count, of: set.total_chunks, broken: set.broken })
    }

    /// A connect line: a server that knows `o1` says in it that its settings follow, and whether a rule does. A set lost with
    /// all its pieces is then missing too; and what is left of a rule taken away meanwhile is not waited for.
    fn announced(&mut self, connect_line: &str) {
        if !connect_line.contains(":says-set") {
            return;
        }
        self.hashes.get_or_insert_with(|| RoutingReassembler::with_prefix("HASHES:")).announced = true;
        self.routing.announced = connect_line.contains(":says-rule");
        if !self.routing.announced {
            self.routing.drop_pieces();
            self.routing.broken = None;
        }
    }

    /// Before the sets are asked for again: the messages say how long each has left, so no two answers are the same and
    /// their pieces do not join. The other kinds' do. The set is still waited for.
    fn forget_message_pieces(&mut self) {
        if let Some(notices) = self.notices.as_mut().filter(|set| !set.whole) {
            notices.drop_pieces();
            notices.announced = true;
        }
    }

    pub fn feed(&mut self, payload: &[u8]) -> Option<ControlMessage> {
        if payload.starts_with(b"HASHES:") {
            // built on the first HASHES: line, so a server without S8 costs nothing
            let hashes = self.hashes.get_or_insert_with(|| RoutingReassembler::with_prefix("HASHES:"));
            return hashes.feed(payload).map(ControlMessage::Hashes);
        }
        if payload.starts_with(b"TURNLOGINS:") {
            let logins = self.turn_logins.get_or_insert_with(|| RoutingReassembler::with_prefix("TURNLOGINS:"));
            return logins.feed(payload).map(ControlMessage::TurnLogins);
        }
        if payload.starts_with(b"NOTICE:") {
            let notices = self.notices.get_or_insert_with(|| RoutingReassembler::with_prefix("NOTICE:"));
            return notices.feed(payload).map(ControlMessage::Notices);
        }
        if payload.starts_with(b"NETWORKS:") {
            // one whole line; one that is lost is not asked for (missing()): the server says it again within a minute
            return std::str::from_utf8(&payload[9..]).ok().map(|json| ControlMessage::Networks(json.to_owned()));
        }
        self.routing.feed(payload).map(ControlMessage::Routing)
    }
}

impl Events {
    fn control(&self, message: ControlMessage) {
        match message {
            ControlMessage::Routing(json) => self.routing(&json),
            ControlMessage::Hashes(json) => self.hashes(&json),
            ControlMessage::TurnLogins(json) => crate::server_logins::pushed(&json, self),
            ControlMessage::Notices(json) => self.notices(&json),
            ControlMessage::Networks(json) => self.networks(&json),
        }
    }
}

/// Card p3-core-words: a set of the server's words that is not whole. After [`QUIET`] without a piece it is asked for again
/// with the stream's own GETCONF, which any server answers with all of them — the pieces of every answer join
/// ([`RoutingReassembler`]) — [`ASKS`] times at most; and [`SAY`] after the first word of it it is said to be unread, before the app
/// takes 30 s of silence for a server that has nothing to say. One that comes whole later is handed on all the same.
const QUIET: Duration = Duration::from_millis(1_500);
const ASKS: u8 = 3;
const SAY: Duration = Duration::from_secs(25);

#[derive(Default)]
struct Late {
    /// the first word of a set (its connect line, or a piece) and the last one, while it is not whole
    waits: Option<(tokio::time::Instant, tokio::time::Instant)>,
    asks: u8,
    said: bool,
}

#[derive(Debug, PartialEq, Eq)]
enum LateStep {
    Nothing,
    AskAgain(Vec<Missing>),
    Unread(Vec<Missing>),
}

impl Late {
    fn ask_at(&self) -> Option<tokio::time::Instant> {
        self.waits.filter(|_| self.asks < ASKS).map(|(_, last)| last + QUIET)
    }

    fn due(&self) -> Option<tokio::time::Instant> {
        let say = self.waits.filter(|_| !self.said).map(|(began, _)| began + SAY);
        self.ask_at().into_iter().chain(say).min()
    }

    /// The time of [`Self::due`] came.
    fn act(&mut self, control: &mut ControlReassembler) -> LateStep {
        let now = tokio::time::Instant::now();
        let kinds: Vec<_> = control.missing().collect();
        if kinds.is_empty() {
            *self = Self::default();
            LateStep::Nothing
        } else if self.ask_at().is_some_and(|at| at <= now) {
            self.asks += 1;
            self.waits = self.waits.map(|(began, _)| (began, now));
            control.forget_message_pieces();
            LateStep::AskAgain(kinds)
        } else {
            self.said = true;
            LateStep::Unread(kinds)
        }
    }

    /// A piece came, or a connect line.
    fn seen(&mut self, control: &ControlReassembler) {
        if control.missing().next().is_none() {
            *self = Self::default();
        } else {
            let now = tokio::time::Instant::now();
            self.waits = Some((self.waits.map_or(now, |(began, _)| began), now));
        }
    }
}

struct ReaderRuntime {
    /// this stream's GETCONF, sent again for a set that did not come whole
    getconf: Bytes,
    dispatcher: Arc<Dispatcher>,
    events: Events,
    repair: Arc<RepairState>,
    shutdown: Arc<ShutdownCoordinator>,
    config_tx: mpsc::Sender<String>,
    routing_reassembler: ControlReassembler,
    scale_notify: Option<Arc<tokio::sync::Notify>>,
    target_workers: Option<Arc<AtomicUsize>>,
    configured_workers: usize,
    /// C3: the stream's writer, for its RTCP decoys, and whether the run's server takes them
    writer: mpsc::Sender<WriterCommand>,
    server_call: tokio::sync::watch::Receiver<bool>,
}

pub struct ShutdownCoordinator {
    state: Mutex<ShutdownState>,
    changed: tokio::sync::Notify,
    next_activity: AtomicU64,
    /// the run's own stop: a session cancelled while it stands (a dead link's, review B2) ends without DISCONNECT
    run: Option<CancellationToken>,
}

struct ShutdownState {
    active: bool,
    completed: bool,
    streams: Vec<ShutdownControlStream>,
}

struct ShutdownControlStream {
    incarnation_id: u64,
    writer: mpsc::Sender<WriterCommand>,
    activity: Arc<AtomicU64>,
}

struct ShutdownRegistration {
    coordinator: Arc<ShutdownCoordinator>,
    incarnation_id: u64,
    activity: Arc<AtomicU64>,
}

impl ShutdownCoordinator {
    pub fn new() -> Self {
        Self {
            state: Mutex::new(ShutdownState {
                active: false,
                completed: false,
                streams: Vec::new(),
            }),
            changed: tokio::sync::Notify::new(),
            next_activity: AtomicU64::new(1),
            run: None,
        }
    }

    /// A run's: only its own stop (`run` cancelled) says DISCONNECT, which drops every session of the device on the
    /// server. A session cancelled for anything else — its link's call ended («По ссылкам») — ends alone (review B2: it
    /// said DISCONNECT, and the other links' streams were cut on the server while the phone kept them).
    pub fn for_run(run: CancellationToken) -> Self {
        Self {
            run: Some(run),
            ..Self::new()
        }
    }

    fn register(
        self: &Arc<Self>,
        incarnation_id: u64,
        writer: mpsc::Sender<WriterCommand>,
    ) -> ShutdownRegistration {
        let activity = Arc::new(AtomicU64::new(self.next_activity()));
        let mut state = self.lock_state();
        if !state.active {
            state.streams.push(ShutdownControlStream {
                incarnation_id,
                writer,
                activity: activity.clone(),
            });
        }
        ShutdownRegistration {
            coordinator: self.clone(),
            incarnation_id,
            activity,
        }
    }

    fn mark_activity(&self, activity: &AtomicU64) {
        activity.store(self.next_activity(), Ordering::Release);
    }

    async fn request_disconnect(&self, password: &str, salt: &str) {
        if self.run.as_ref().is_some_and(|run| !run.is_cancelled()) {
            return;
        }
        let leader = {
            let mut state = self.lock_state();
            if state.active {
                false
            } else {
                state.active = true;
                state.completed = false;
                true
            }
        };
        if !leader {
            self.wait_until_completed(Duration::from_secs(2)).await;
            return;
        }

        let request = disconnect_request(password, salt);
        for writer in self
            .control_streams()
            .into_iter()
            .take(DISCONNECT_CONTROL_ATTEMPTS)
        {
            if self.is_completed() {
                break;
            }
            let delivered = tokio::time::timeout(
                DISCONNECT_SEND_TIMEOUT,
                send_writer_bytes(&writer, request.as_bytes()),
            )
            .await
            .is_ok_and(|result| result.is_ok());
            if delivered && self.wait_until_completed(DISCONNECT_ACK_TIMEOUT).await {
                break;
            }
        }
        self.complete();
    }

    fn observe_control_response(&self, response: &[u8]) -> bool {
        if response != b"OK:disconnected" && !response.starts_with(b"DENIED:") {
            return false;
        }
        let mut state = self.lock_state();
        if !state.active || state.completed {
            return false;
        }
        state.completed = true;
        drop(state);
        self.changed.notify_waiters();
        true
    }

    fn control_streams(&self) -> Vec<mpsc::Sender<WriterCommand>> {
        let state = self.lock_state();
        let mut streams: Vec<_> = state
            .streams
            .iter()
            .map(|stream| {
                (
                    stream.activity.load(Ordering::Acquire),
                    stream.incarnation_id,
                    stream.writer.clone(),
                )
            })
            .collect();
        streams.sort_unstable_by(|left, right| {
            right.0.cmp(&left.0).then_with(|| right.1.cmp(&left.1))
        });
        streams.into_iter().map(|(_, _, writer)| writer).collect()
    }

    fn complete(&self) {
        let mut state = self.lock_state();
        if state.completed {
            return;
        }
        state.completed = true;
        drop(state);
        self.changed.notify_waiters();
    }

    fn is_completed(&self) -> bool {
        self.lock_state().completed
    }

    async fn wait_until_completed(&self, timeout: Duration) -> bool {
        let deadline = tokio::time::Instant::now() + timeout;
        loop {
            let notified = self.changed.notified();
            if self.is_completed() {
                return true;
            }
            if tokio::time::timeout_at(deadline, notified).await.is_err() {
                return self.is_completed();
            }
        }
    }

    fn unregister(&self, incarnation_id: u64) {
        let mut state = self.lock_state();
        state
            .streams
            .retain(|stream| stream.incarnation_id != incarnation_id);
    }

    fn next_activity(&self) -> u64 {
        self.next_activity.fetch_add(1, Ordering::Relaxed).max(1)
    }

    fn lock_state(&self) -> std::sync::MutexGuard<'_, ShutdownState> {
        self.state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }
}

impl Drop for ShutdownRegistration {
    fn drop(&mut self) {
        self.coordinator.unregister(self.incarnation_id);
    }
}

struct ReplayWindow {
    highest: Option<u64>,
    seen: Box<[u64; 256]>,
}

const REPLAY_WINDOW_BITS: usize = 16_384;
const REPLAY_WORD_BITS: usize = 64;

/// A window an SSRC (card p3-rtp-header-like-vk): the first for the stream's first SSRC, the second for any other. A
/// server that numbers voice and video on one counter (every 2.5 server, a new one toward an older client) sends on one
/// SSRC, checked in one window as before; a new server numbers them apart, each on its own SSRC, a window each. (A
/// window a payload type would read an older server's switch of kind after a long run of the other — a jump past 32 768
/// — as a step back: the review's F1.)
#[derive(Default)]
struct ReplayProtection {
    rtp: [ReplayWindow; 2],
    first_ssrc: Option<u32>,
}

impl Default for ReplayWindow {
    fn default() -> Self {
        Self {
            highest: None,
            seen: Box::new([0; 256]),
        }
    }
}

impl ReplayWindow {
    fn accept(&mut self, counter: u64) -> bool {
        let Some(highest) = self.highest else {
            self.highest = Some(counter);
            self.set_bit(counter);
            return true;
        };
        if counter > highest {
            let shift = counter - highest;
            if shift >= REPLAY_WINDOW_BITS as u64 {
                self.seen.fill(0);
            } else {
                self.clear_advanced(highest.wrapping_add(1), shift as usize);
            }
            self.highest = Some(counter);
            self.set_bit(counter);
            return true;
        }
        let age = highest - counter;
        if age >= REPLAY_WINDOW_BITS as u64 {
            return false;
        }
        if self.test_bit(counter) {
            return false;
        }
        self.set_bit(counter);
        true
    }

    fn set_bit(&mut self, counter: u64) {
        let idx = (counter as usize) % REPLAY_WINDOW_BITS;
        self.seen[idx / REPLAY_WORD_BITS] |= 1 << (idx % REPLAY_WORD_BITS);
    }

    fn clear_advanced(&mut self, first: u64, count: usize) {
        let mut bit = (first as usize) % REPLAY_WINDOW_BITS;
        let mut remaining = count;
        while remaining != 0 {
            let offset = bit % REPLAY_WORD_BITS;
            let width = remaining.min(REPLAY_WORD_BITS - offset);
            let mask = if width == REPLAY_WORD_BITS {
                u64::MAX
            } else {
                ((1u64 << width) - 1) << offset
            };
            self.seen[bit / REPLAY_WORD_BITS] &= !mask;
            bit = (bit + width) % REPLAY_WINDOW_BITS;
            remaining -= width;
        }
    }

    fn test_bit(&self, counter: u64) -> bool {
        let idx = (counter as usize) % REPLAY_WINDOW_BITS;
        (self.seen[idx / REPLAY_WORD_BITS] & (1 << (idx % REPLAY_WORD_BITS))) != 0
    }

    fn accept_rtp(&mut self, sequence: u16) -> bool {
        let Some(highest) = self.highest else {
            return self.accept(sequence as u64);
        };
        let base = highest & !(u16::MAX as u64);
        let mut extended = base | sequence as u64;
        if extended.saturating_add(1 << 15) < highest {
            extended = extended.saturating_add(1 << 16);
        } else if extended > highest.saturating_add(1 << 15) && extended >= 1 << 16 {
            extended -= 1 << 16;
        }
        self.accept(extended)
    }
}

const DTLS_HANDSHAKE_TIMEOUT: Duration = Duration::from_millis(8000);
// A handshake's resends, timed as VK's Android app times them: its libwebrtc (WebRTC source stamp 2025-05-26 in VK 8.186's
// libjingle_peerconnection_so.so; p2p/dtls/dtls_transport.cc at that stamp) waits twice the path's round trip before the
// first resend, within 50 ms and 3 s, and its BoringSSL (ssl/d1_both.cc dtls1_flush) doubles the wait after each resend,
// up to 60 s.
const DTLS_FIRST_RESEND_MIN: Duration = Duration::from_millis(50);
const DTLS_FIRST_RESEND_MAX: Duration = Duration::from_millis(3000);
const DTLS_RESEND_MAX: Duration = Duration::from_secs(60);
// No handshake of the run has measured the path yet: the first resend waits 500 ms, as every resend did before (what
// libwebrtc waits on a 250-ms path), not libwebrtc's own 50 ms with no estimate, which would resend before nearly every
// answer through a relay comes.
const DTLS_FIRST_RESEND_UNMEASURED: Duration = Duration::from_millis(500);
// A handshake the server sends nothing to gives up in 4 s, where it waited its whole 8 s. Measured 2026-12-10 (card
// p3-stream-start-resends, both ends captured): each start lost so was an allocation whose relay forwarded none of the
// server's datagrams back (17 hellos, each answered, none of the answers arrived), while the relay answered the core's
// TURN requests on it; only a new allocation helps, and the stream's retry makes one. 4 s hold 4–5 hellos while the
// run's round trip is under ~285 ms (an answer lost once is back within a second), 3 up to ~665 ms and 2 above (a
// round trip raised by an answer to a resend, until a flight sent once sets it), and a path whose first answer takes up
// to 4 s, longer than the core's last GETCONF try waits (3 s). The cost: the core cannot tell a dead way back from a
// server that does not answer (down, its port blocked, full, refusing the hello without an alert), so while a server is
// unreachable each stream takes a new allocation every ~8 s (4 s here, the worker's retry up to 4 s), where it took one
// every ~12 s.
const DTLS_SILENT_SERVER: Duration = Duration::from_millis(4000);

fn first_resend_wait(round_trip_ms: u32) -> Duration {
    if round_trip_ms == 0 {
        return DTLS_FIRST_RESEND_UNMEASURED;
    }
    (Duration::from_millis(u64::from(round_trip_ms)) * 2).clamp(DTLS_FIRST_RESEND_MIN, DTLS_FIRST_RESEND_MAX)
}

/// What an answered flight says of the path's round trip: its time from its send, if it went once; if it went again,
/// the time from its first send, which the round trip is at most — Karn's rule takes no sample from it, but a run
/// whose kept round trip is under half the path's would resend every flight before its answer and never measure again,
/// so it raises the kept one (the next flight sent once sets it back).
#[derive(Debug, PartialEq, Eq)]
enum RoundTrip {
    Measured(u32),
    AtMost(u32),
}

fn keep_round_trip(kept: &AtomicU32, round_trip: RoundTrip) {
    match round_trip {
        RoundTrip::Measured(ms) => kept.store(ms, Ordering::Relaxed),
        RoundTrip::AtMost(ms) => {
            kept.fetch_max(ms, Ordering::Relaxed);
        }
    }
}

/// A handshake's resend timer, as libwebrtc and BoringSSL run it: the first wait from the round trip the run last
/// measured, each resend's wait twice the last, the first again once the server's answer moves the handshake on.
struct ResendTimer {
    first: Duration,
    wait: Duration,
    flight_sent: tokio::time::Instant,
    resent: bool,
    due: tokio::time::Instant,
}

impl ResendTimer {
    fn new(round_trip_ms: u32, now: tokio::time::Instant) -> Self {
        let first = first_resend_wait(round_trip_ms);
        Self {
            first,
            wait: first,
            flight_sent: now,
            resent: false,
            due: now + first,
        }
    }

    /// The flight went again now: the next wait is twice this one.
    fn resent(&mut self, now: tokio::time::Instant) {
        self.resent = true;
        self.wait = (self.wait * 2).min(DTLS_RESEND_MAX);
        self.due = now + self.wait;
    }

    /// The server answered and the next flight went now: what the answered flight says of the round trip.
    fn answered(&mut self, now: tokio::time::Instant) -> RoundTrip {
        let since_sent = u32::try_from(now.duration_since(self.flight_sent).as_millis()).unwrap_or(u32::MAX).max(1);
        let round_trip = if self.resent {
            RoundTrip::AtMost(since_sent)
        } else {
            RoundTrip::Measured(since_sent)
        };
        self.flight_sent = now;
        self.resent = false;
        self.wait = self.first;
        self.due = now + self.first;
        round_trip
    }
}

/// The password's wrap key this session's keys come from: WRAP's, and the one a handshake's keys are bound with (D2).
fn session_wrap_key(config: &SessionConfig) -> &[u8; 32] {
    if config.client_wrap_key != [0; 32] {
        &config.client_wrap_key
    } else {
        &config.wrap_key
    }
}

fn wrap_key_material(config: &SessionConfig) -> crate::dtls::DtlsSrtpKeys {
    crate::dtls::derive_dtls_srtp_deterministic(session_wrap_key(config))
}

fn cipher_pair(
    keys: crate::dtls::DtlsSrtpKeys,
) -> Result<(Arc<SessionCipher>, Arc<SessionCipher>)> {
    Ok((
        Arc::new(SessionCipher::Obfs(Arc::new(ObfsCipher::new(
            keys.client_cipher_key,
        )?))),
        Arc::new(SessionCipher::Obfs(Arc::new(ObfsCipher::new(
            keys.server_cipher_key,
        )?))),
    ))
}

fn install_cipher_pair(shared: &TransportShared, pair: (Arc<SessionCipher>, Arc<SessionCipher>)) {
    shared.cipher.store(pair.0);
    shared.recv_cipher.store(pair.1);
}

/// The session's keys before its GETCONF. WRAP: the password's own, and None. DTLS: the handshake's keys bound to the
/// password are installed (D2), and the handshake's own are returned for an old server (`request_configuration`). A
/// handshake that fails fails the session, which the worker makes again (D10, the operator, 2026-12-05: «Авто» became
/// DTLS-SRTP — no session goes on with no handshake behind it).
async fn install_session_ciphers(
    shared: &Arc<TransportShared>,
    writer: &mut TransportWriter,
    reader: &mut TransportReader,
    config: &SessionConfig,
    events: &crate::events::Events,
    round_trip: &AtomicU32,
) -> Result<Option<crate::dtls::DtlsSrtpKeys>> {
    if !config.srtp_mode.uses_dtls() {
        install_cipher_pair(shared, cipher_pair(wrap_key_material(config))?);
        crate::log_error!(
            "[СЕССИЯ #{}] SRTP: {} (legacy WRAP-производные ключи)",
            config.id,
            config.srtp_mode.as_str()
        );
        return Ok(None);
    }
    match run_dtls_handshake(writer, reader, config, round_trip).await {
        Ok(keys) => {
            let bound = crate::dtls::PasswordBinding::new(session_wrap_key(config)).bind(&keys);
            install_cipher_pair(shared, cipher_pair(bound)?);
            if config.id == 1 {
                crate::log_error!("[СЕССИЯ #{}] SRTP: DTLS-SRTP ✓", config.id);
            }
            events.dtls(config.id, "DTLS-хендшейк успешен (ECDSA P-256)");
            Ok(Some(keys))
        }
        Err(error) => {
            events.dtls(config.id, &format!("рукопожатие не состоялось ({error:#})"));
            crate::log_error!("[СЕССИЯ #{}] DTLS-SRTP не состоялся ({error:#})", config.id);
            Err(error)
        }
    }
}

async fn run_dtls_handshake(
    writer: &mut TransportWriter,
    reader: &mut TransportReader,
    config: &SessionConfig,
    round_trip: &AtomicU32,
) -> Result<crate::dtls::DtlsSrtpKeys> {
    let mut handshake = crate::dtls::DtlsClientHandshake::new()?;
    let hello = handshake.start()?;
    let mut flight_len = hello.len();
    writer.send_bytes(&hello).await?;
    let started = tokio::time::Instant::now();
    let deadline = started + DTLS_HANDSHAKE_TIMEOUT;
    let mut timer = ResendTimer::new(round_trip.load(Ordering::Relaxed), started);
    if config.id == 1 {
        crate::log_error!(
            "[СЕССИЯ #{}] DTLS: старт рукопожатия WebRTC (ClientHello {} байт, повтор через {} мс)",
            config.id,
            flight_len,
            timer.first.as_millis()
        );
    }
    let mut retransmits = 0u32;
    let mut inbound_datagrams = 0u32;
    // card p3-ice-in-channel (plan §3.3): an opening check still unanswered goes again through the channel while the
    // handshake runs — a locked server answers the hello only from an address a check opened, so a lost first check
    // costs the next one, not the stream
    let ice_shared = reader.shared.clone();
    let mut ice_resend = Some(started + ice_resend_wait());
    while !handshake.is_connected() {
        let now = tokio::time::Instant::now();
        if inbound_datagrams == 0 && now >= started + DTLS_SILENT_SERVER {
            crate::log_error!(
                "[СЕССИЯ #{}] DTLS: сервер не ответил за {} мс (повторов {}), поток начнётся на новой аллокации",
                config.id,
                DTLS_SILENT_SERVER.as_millis(),
                retransmits
            );
            return Err(ServerSilent("DTLS handshake got no answer from the server".to_owned()).into());
        }
        if now >= deadline {
            crate::log_error!(
                "[СЕССИЯ #{}] DTLS: таймаут рукопожатия за {} мс (состояние {}, входящих {}, повторов {})",
                config.id,
                DTLS_HANDSHAKE_TIMEOUT.as_millis(),
                handshake_message_label(&handshake),
                inbound_datagrams,
                retransmits
            );
            bail!("DTLS handshake did not finish in time");
        }
        let give_up = if inbound_datagrams == 0 {
            started + DTLS_SILENT_SERVER
        } else {
            deadline
        };
        tokio::select! {
            biased;
            result = reader.recv() => {
                let (packet, _) = result?;
                inbound_datagrams += 1;
                let outcome = handshake.handle_datagram(packet.as_slice());
                // the server's alert (full, or a hello it will not take) ends the handshake now, where the alert was
                // logged and the core waited out its 8 s, resending to a server that had said no
                if let Some(alert) = handshake.peer_alert() {
                    let refused = ServerRefusedHandshake(alert);
                    crate::log_error!("[СЕССИЯ #{}] {refused}: рукопожатие окончено", config.id);
                    return Err(refused.into());
                }
                let reply = match outcome {
                    Ok(reply) => reply,
                    Err(err) => {
                        if config.id == 1 {
                            crate::log_error!(
                                "[СЕССИЯ #{}] DTLS: отброшен некорректный датаграмм ({err:#}), продолжаем ожидание",
                                config.id
                            );
                        }
                        None
                    }
                };
                match reply {
                    Some(bytes) => {
                        if config.id == 1 {
                            crate::log_error!(
                                "[СЕССИЯ #{}] DTLS: полёт ← сервер ({} байт, #{}) → ответ {} байт, состояние {}",
                                config.id,
                                packet.len(),
                                inbound_datagrams,
                                bytes.len(),
                                handshake_message_label(&handshake)
                            );
                        }
                        writer.send_bytes(&bytes).await?;
                        flight_len = bytes.len();
                        retransmits = 0;
                        keep_round_trip(round_trip, timer.answered(tokio::time::Instant::now()));
                    }
                    None => {
                        if config.id == 1 && inbound_datagrams <= 2 {
                            crate::log_error!(
                                "[СЕССИЯ #{}] DTLS: полёт ← сервер ({} байт, #{}), ответа нет, состояние {}",
                                config.id,
                                packet.len(),
                                inbound_datagrams,
                                handshake_message_label(&handshake)
                            );
                        }
                    }
                }
            }
            _ = tokio::time::sleep_until(ice_resend.unwrap_or(give_up)), if ice_resend.is_some() => {
                ice_resend = None;
                if let Some(ice) = ice_shared.allocation.ice().filter(|ice| ice.resends()) {
                    send_ice(&ice_shared, &ice.check(false)).await;
                    ice_resend = Some(tokio::time::Instant::now() + ice_resend_wait());
                }
            }
            _ = tokio::time::sleep_until(timer.due.min(give_up)) => {
                let now = tokio::time::Instant::now();
                if now < timer.due || now >= give_up {
                    continue;
                }
                let Some(again) = handshake.retransmit()? else {
                    // nothing waits for an answer (a handshake the server closed): the deadline ends it
                    timer.resent(now);
                    continue;
                };
                retransmits += 1;
                flight_len = again.len();
                writer.send_bytes(&again).await?;
                timer.resent(tokio::time::Instant::now());
                if config.id == 1 || retransmits >= 3 {
                    crate::log_error!(
                        "[СЕССИЯ #{}] DTLS: повтор последнего полёта #{} ({} байт, состояние {}, следующий через {} мс)",
                        config.id,
                        retransmits,
                        flight_len,
                        handshake_message_label(&handshake),
                        timer.wait.as_millis()
                    );
                }
            }
        }
    }
    let keys = handshake
        .srtp_keys()
        .copied()
        .ok_or_else(|| anyhow!("DTLS handshake finished without SRTP keying material"))?;
    if config.id == 1 {
        crate::log_error!(
            "[СЕССИЯ #{}] DTLS: рукопожатие завершено за {} мс (входящих {}, повторов {}), профиль SRTP согласован, ключи установлены",
            config.id,
            started.elapsed().as_millis(),
            inbound_datagrams,
            retransmits
        );
    }
    Ok(keys)
}

fn handshake_message_label(handshake: &crate::dtls::DtlsClientHandshake) -> &'static str {
    match handshake.state() {
        crate::dtls::DtlsHandshakeState::Idle => "Idle",
        crate::dtls::DtlsHandshakeState::AwaitingServerFlight => "ждём полёт сервера",
        crate::dtls::DtlsHandshakeState::AwaitingServerFinished => "ждём Finished сервера",
        crate::dtls::DtlsHandshakeState::AwaitingClientFlight => "ждём полёт клиента",
        crate::dtls::DtlsHandshakeState::Connected => "Connected",
        crate::dtls::DtlsHandshakeState::Failed => "Failed",
    }
}

#[derive(Debug, PartialEq, Eq)]
enum InboundDrop {
    NonRtp,
    Auth,
    Replay,
}

/// C2 (card p3-rtcp-idle-like-call): a connect line's words — a TUNCONF with `workers=`: on call packets (`call-v1`),
/// card p3-rtp-header-like-vk, on numbering voice and video apart (`rtp-v1`) and, card p3-ice-in-channel, on answering
/// ICE checks (`ice-v1`); the hot DNS line (no `workers=`) says nothing. Every server this client can join says
/// `workers=` (a server before 2.5.0 refuses its GETCONF: the verify's V3 of review A's F1).
fn connect_line_words(config: &str) -> Option<(bool, bool, bool)> {
    parse_workers_from_tunconf(config)
        .map(|_| (config.contains(":call-v1"), config.contains(":rtp-v1"), config.contains(":ice-v1")))
}

fn hear_connect_line(config: &str) {
    if let Some((call, rtp, ice)) = connect_line_words(config) {
        crate::call_traffic::server_says(call);
        crate::call_traffic::server_numbers_apart(rtp);
        crate::call_traffic::server_checks(ice);
    }
}

/// An authenticated packet; `Ok(true)` when its sequence jumped past the highest seen + 1 (R3's gap).
fn authenticate_inbound(
    cipher: &SessionCipher,
    config: &ObfsConfig,
    replay: &mut ReplayProtection,
    packet: &mut PacketBuf,
) -> Result<bool, InboundDrop> {
    if cipher.is_plain() {
        return Ok(false);
    }
    if !is_rtp_packet(packet.as_slice()) {
        return Err(InboundDrop::NonRtp);
    }
    let wire = packet.as_slice();
    let ssrc = u32::from_be_bytes([wire[8], wire[9], wire[10], wire[11]]);
    let Ok(sequence) = cipher.unwrap(packet, config.mode) else {
        return Err(InboundDrop::Auth);
    };
    // the window only from an authenticated packet, as the server: an unauthenticated one (a replaced session's late
    // answer, anything injected through the relay) must not name the stream's first SSRC (the verify's V1)
    let first = *replay.first_ssrc.get_or_insert(ssrc);
    let window = &mut replay.rtp[usize::from(ssrc != first)];
    let before = window.highest;
    if window.accept_rtp(sequence) {
        Ok(matches!((before, window.highest), (Some(before), Some(after)) if after > before + 1))
    } else {
        Err(InboundDrop::Replay)
    }
}

struct ActiveConnection {
    stats: Arc<Stats>,
    events: Events,
    worker: usize,
}

struct WorkerRegistration {
    dispatcher: Arc<Dispatcher>,
    id: usize,
    incarnation_id: u64,
}

impl WorkerRegistration {
    fn new(dispatcher: Arc<Dispatcher>, id: usize, incarnation_id: u64) -> Self {
        Self {
            dispatcher,
            id,
            incarnation_id,
        }
    }
}

impl Drop for WorkerRegistration {
    fn drop(&mut self) {
        self.dispatcher.unregister(self.id, self.incarnation_id);
    }
}

impl ActiveConnection {
    fn new(stats: Arc<Stats>, events: Events, worker: usize) -> Self {
        stats.active_connections.fetch_add(1, Ordering::Relaxed);
        Self { stats, events, worker }
    }
}

impl Drop for ActiveConnection {
    fn drop(&mut self) {
        if self.worker <= 1 {
            self.events.down(self.worker);
        }
        if self.stats.active_connections.fetch_sub(1, Ordering::AcqRel) == 1 {
            self.events.active_zero();
        }
    }
}

impl TransportWriter {
    fn new(shared: Arc<TransportShared>) -> Self {
        Self {
            shared,
            write_state: Arc::new(ObfsState::new()),
        }
    }

    async fn send_packet_duplicate(
        &mut self,
        mut packet: PacketBuf,
        duplicate: bool,
    ) -> Result<()> {
        let echo_packet = if duplicate {
            self.duplicate_plain_packet(&packet)
        } else {
            None
        };
        self.shared
            .cipher
            .load()
            .wrap(&mut packet, &self.shared.config, &self.write_state)?;
        self.shared.allocation.send(packet).await?;
        if let Some(mut copy) = echo_packet
            && self
                .shared
                .cipher
                .load()
                .wrap(&mut copy, &self.shared.config, &self.write_state)
                .is_ok()
        {
            let _ = self.shared.allocation.send(copy).await;
        }
        Ok(())
    }

    fn duplicate_plain_packet(&self, packet: &PacketBuf) -> Option<PacketBuf> {
        let mut copy = self.shared.pool.try_acquire()?;
        let source = packet.as_slice();
        let area = copy.read_area();
        if source.len() > area.len() {
            return None;
        }
        area[..source.len()].copy_from_slice(source);
        copy.set_read_len(source.len()).ok()?;
        Some(copy)
    }

    async fn send_bytes(&mut self, data: &[u8]) -> Result<()> {
        self.send_bytes_duplicate(data, false).await
    }

    async fn send_bytes_duplicate(&mut self, data: &[u8], duplicate: bool) -> Result<()> {
        let mut packet = self
            .shared
            .pool
            .try_acquire()
            .context("packet budget exhausted")?;
        if data.len() > packet.read_area().len() {
            bail!("transport payload too large: {}", data.len());
        }
        packet.read_area()[..data.len()].copy_from_slice(data);
        packet.set_read_len(data.len())?;
        self.send_packet_duplicate(packet, duplicate).await
    }
}

impl TransportReader {
    fn new(shared: Arc<TransportShared>, receiver: TurnReceiver, heard: Arc<AtomicU64>) -> Self {
        let heard_count = heard.load(Ordering::Relaxed);
        Self {
            shared,
            receiver,
            replay: ReplayProtection::default(),
            counters: None,
            heard,
            heard_count,
        }
    }

    /// Card p3-server-gone: the same receiver for the allocation's next session — a new replay window, the count going on.
    fn next_session(self) -> Self {
        let counters = self.counters.clone();
        let mut reader = Self::new(self.shared, self.receiver, self.heard);
        reader.counters = counters;
        reader
    }

    /// The next authenticated packet, and whether it came after a gap (R3).
    async fn recv(&mut self) -> Result<(PacketBuf, bool)> {
        loop {
            let mut packet = self
                .receiver
                .recv()
                .await
                .context("TURN allocation receive")?;
            // card p3-ice-in-channel (plan §3.5): STUN in the channel is ICE's — an answer to the stream's check, or the
            // server's check, answered at once — never data and never the handshake's (whose silent-server rule counts
            // only the server's DTLS)
            if crate::ice::is_stun(packet.as_slice()) {
                if let Some(answer) = self.shared.allocation.ice().and_then(|ice| ice.input(packet.as_slice())) {
                    send_ice(&self.shared, &answer).await;
                }
                continue;
            }
            // card p3-rtcp-idle-like-call (C3): the server's RTCP is expected, answered by nothing, no fault
            if crate::call_shape::is_rtcp(packet.as_slice()) {
                continue;
            }
            let recv_cipher = self.shared.recv_cipher.load();
            match authenticate_inbound(
                &recv_cipher,
                &self.shared.config,
                &mut self.replay,
                &mut packet,
            ) {
                Ok(gap) => {
                    self.heard_count = self.heard_count.wrapping_add(1);
                    self.heard.store(self.heard_count, Ordering::Relaxed);
                    return Ok((packet, gap));
                }
                Err(drop) => {
                    if let Some(counters) = &self.counters {
                        match drop {
                            InboundDrop::NonRtp => counters.down.non_rtp_drops.bump(1),
                            InboundDrop::Auth => counters.down.auth_drops.bump(1),
                            InboundDrop::Replay => counters.down.replay_drops.bump(1),
                        }
                    }
                }
            }
        }
    }
}

/// Card p3-ice-in-channel: a check or an answer goes on the stream's allocation as it is — past the wrap, in the
/// channel; an error is no fault of the stream's (a lost check is sent again, a lost answer asked again).
async fn send_ice(shared: &TransportShared, message: &[u8]) {
    let Some(mut packet) = shared.pool.try_acquire() else {
        return;
    };
    if message.len() > packet.read_area().len() {
        return;
    }
    packet.read_area()[..message.len()].copy_from_slice(message);
    if packet.set_read_len(message.len()).is_ok() {
        let _ = shared.allocation.send(packet).await;
    }
}

/// The wait before an unanswered check goes again: 0.9–1.1 s (VK's app on a pair it has not heard from, M0).
fn ice_resend_wait() -> Duration {
    use rand::RngExt;
    Duration::from_millis(rand::rng().random_range(900..=1_100))
}

pub async fn run_session(
    config: SessionConfig,
    credentials: TurnCredentials,
    runtime: SessionRuntime,
) -> Result<bool> {
    // M-32: this worker session's stage record, only with diagnostics on
    let attempt = runtime
        .stats
        .diag
        .clone()
        .map(|diag| crate::diag::Attempt::new(diag, runtime.events.clone(), config.id));
    let result = run_session_inner(config, credentials, runtime, attempt.clone()).await;
    if let Some(attempt) = attempt {
        attempt.finish(result.as_ref().err().map(|error| format!("{error:#}")).as_deref());
    }
    result
}

async fn run_session_inner(
    config: SessionConfig,
    credentials: TurnCredentials,
    mut runtime: SessionRuntime,
    attempt: Option<Arc<crate::diag::Attempt>>,
) -> Result<bool> {
    if credentials.server_addresses.is_empty() {
        bail!("нет TURN URL в учётных данных");
    }
    let turn_address = select_turn_address(&credentials.server_addresses, &config)?;
    let turn_path = turn_path_key(turn_address, &config)?;
    let relays = relays_of(&credentials.server_addresses, &config).len() as u32;
    let target_display = match (&config.turn_host, &config.turn_port) {
        (Some(host), Some(port)) => format!("{host}:{port}"),
        (Some(host), None) => format!("{host}:19302"),
        (None, _) => turn_address.to_string(),
    };
    crate::log_error!("[TURN] Подключение к {target_display}");
    if let Some(attempt) = &attempt {
        attempt.endpoint(&target_display, format!("{:?}", config.turn_transport));
    }
    let cancel = runtime.cancel.clone();
    let look = credentials.look;
    let turn_host = config.turn_host.clone();
    let turn_port = config.turn_port.clone();
    let turn_transport = config.turn_transport;
    if let Some(started) = runtime.allocation_started.take() {
        let _ = started.send(());
    }
    let mut connect = Box::pin(TurnAllocation::connect(
        TurnConnectTarget {
            address: turn_address,
            override_host: turn_host.as_deref(),
            override_port: turn_port.as_deref(),
            transport_mode: turn_transport,
            dpi_split: config.dpi_split,
            look: credentials.look,
        },
        credentials.username,
        credentials.password,
        config.peer,
        runtime.pool.clone(),
    ));
    let allocation = tokio::select! {
        biased;
        result = &mut connect => result.map_err(TurnAllocateError)?,
        _ = cancel.cancelled() => {
            if let Ok(Ok(allocation)) = tokio::time::timeout(CONNECT_CANCEL_GRACE, &mut connect).await {
                let _ = tokio::time::timeout(DEALLOCATE_TIMEOUT, allocation.deallocate()).await;
            }
            return Ok(false);
        },
    };
    drop(connect);
    if let Some(ready) = runtime.allocation_ready.take() {
        let _ = ready.send(());
    }
    crate::log_error!("[СЕССИЯ #{}] Relay: {}", config.id, allocation.local_addr());
    // card p3-ice-in-channel: the stream opens with a check and keeps them going (plan §3.3–§3.5), whatever follows —
    // DTLS or WRAP, over UDP or a TURN stream
    allocation.set_ice(Arc::new(crate::ice_stream::StreamIce::new(session_wrap_key(&config), config.peer, look)));
    if let Some(attempt) = &attempt {
        attempt.stage("channel");
    }
    let channel = tokio::select! {
        biased;
        result = allocation.prepare_channel() => result,
        _ = cancel.cancelled() => {
            let _ = tokio::time::timeout(DEALLOCATE_TIMEOUT, allocation.deallocate()).await;
            return Ok(false);
        },
    };
    if let Err(error) = channel {
        let _ = tokio::time::timeout(DEALLOCATE_TIMEOUT, allocation.deallocate()).await;
        return Err(error.context("TURN ChannelBind обязателен"));
    }
    let session = tokio::spawn(run_allocated_session(
        config,
        runtime,
        allocation.clone(),
        turn_path,
        relays,
        attempt,
    ));
    let result = await_session_task(&cancel, session).await;
    let _ = tokio::time::timeout(DEALLOCATE_TIMEOUT, allocation.deallocate()).await;
    result
}

struct SessionTaskGuard(Option<JoinHandle<Result<bool>>>);

impl Drop for SessionTaskGuard {
    fn drop(&mut self) {
        if let Some(handle) = self.0.take() {
            handle.abort();
        }
    }
}

async fn await_session_task(
    cancel: &CancellationToken,
    session: JoinHandle<Result<bool>>,
) -> Result<bool> {
    let mut guard = SessionTaskGuard(Some(session));
    let Some(handle) = guard.0.as_mut() else {
        return Err(anyhow!("session handle missing"));
    };
    let result = tokio::select! {
        biased;
        res = &mut *handle => match res {
            Ok(res) => res,
            Err(error) if error.is_panic() => Err(anyhow!("паника сессии изолирована: {error}")),
            Err(error) => Err(anyhow!("задача сессии завершена аварийно: {error}")),
        },
        _ = cancel.cancelled() => {
            match tokio::time::timeout(SESSION_SHUTDOWN_GRACE, &mut *handle).await {
                Ok(Ok(res)) => res,
                Ok(Err(error)) if error.is_panic() => {
                    Err(anyhow!("session panicked during graceful shutdown: {error}"))
                }
                Ok(Err(error)) => {
                    Err(anyhow!("session stopped during graceful shutdown: {error}"))
                }
                Err(_) => {
                    if let Some(handle) = guard.0.take() {
                        handle.abort();
                        let _ = handle.await;
                    }
                    return Ok(false);
                }
            }
        }
    };
    guard.0 = None;
    result
}

async fn run_allocated_session(
    mut config: SessionConfig,
    mut runtime: SessionRuntime,
    allocation: Arc<TurnAllocation>,
    turn_path: Arc<str>,
    relays: u32,
    mut attempt: Option<Arc<crate::diag::Attempt>>,
) -> Result<bool> {
    if let Some(attempt) = &attempt {
        attempt.stage("srtp");
    }
    let turn_receiver = allocation.take_receiver()?;
    crate::log_error!(
        "[СЕССИЯ #{}] [DIRECT] Прямой режим обфускации ({:?})",
        config.id,
        config.mode
    );
    let shared = Arc::new(TransportShared {
        allocation: allocation.clone(),
        cipher: ArcSwap::new(Arc::new(SessionCipher::Plain)),
        recv_cipher: ArcSwap::new(Arc::new(SessionCipher::Plain)),
        config: ObfsConfig::new(config.mode),
        pool: runtime.pool.clone(),
    });
    // M-32: this session's counters, only with diagnostics on
    let counters = runtime
        .stats
        .diag
        .as_ref()
        .map(|diag| diag.register(allocation.drops()));
    let heard = Arc::new(AtomicU64::new(0));
    let mut reader_transport = TransportReader::new(shared.clone(), turn_receiver, heard.clone());
    reader_transport.counters = counters.clone();
    // card p3-server-gone (plan §2.4): the sessions this allocation carries — one, unless the run waits for its server;
    // then the stream keeps its allocation, waits, and makes its next session on it. `opened`: the channel's opening
    // check is fresh (the first session, right after prepare_channel)
    let mut opened = true;
    let relay_name = Arc::new(crate::server_watch::RelayName {
        host: relay_host(&turn_path).to_owned(),
        mark: crate::server_watch::relay_mark(&config.password, relay_host(&turn_path)),
    });
    let relay = relay_name.mark.as_str();
    loop {
        let mut ticket = None;
        if crate::server_watch::waiting() {
            opened = false;
            let turn = tokio::select! {
                turn = crate::server_watch::turn(&runtime.dispatcher.demand, &runtime.cancel, config.login, relays, &relay_name.host) => turn,
                _ = scaled_out(&config, &runtime) => return Ok(false),
            };
            match turn {
                crate::server_watch::Turn::Stop => return Ok(false),
                crate::server_watch::Turn::Back => {}
                crate::server_watch::Turn::Change(number) => {
                    return Err(anyhow::Error::new(crate::server_watch::Renewal { logins: Some(number), silent_relay: false }));
                }
                // the try asks for the configuration: the app hears the server's TUNCONF and its rule again
                crate::server_watch::Turn::Try(held) => {
                    config.get_config = true;
                    ticket = Some(held);
                }
            }
            if !allocation.is_alive() {
                bail!("TURN-аллокация закрылась, пока поток ждал сервер");
            }
        }
        if !opened {
            // the allocation's last session left its keys installed: this handshake goes in the clear, as the first did —
            // on an empty ring with a fresh replay window: what came while no session read it (a WRAP server's stop notice
            // among it, under the same keys) is dropped (review A's F1)
            install_cipher_pair(&shared, (Arc::new(SessionCipher::Plain), Arc::new(SessionCipher::Plain)));
            reader_transport = reader_transport.next_session();
            reader_transport.receiver.drain();
            // a restarted server knows this address no more: under its lock a fresh check opens it for the hello
            if let Some(check) = allocation.ice().and_then(|ice| ice.reopen()) {
                send_ice(&shared, &check).await;
            }
        }
        opened = false;
        // when this session's handshake began: an answer to one begun before the run's wait says nothing of the server now
        let handshake_started = tokio::time::Instant::now();
        let mut writer_transport = TransportWriter::new(shared.clone());
        let handshake = match install_session_ciphers(
            &shared,
            &mut writer_transport,
            &mut reader_transport,
            &config,
            &runtime.events,
            &runtime.stats.dtls_round_trip_ms,
        )
        .await
        {
            Ok(handshake) => handshake,
            Err(error) => {
                waits_for_server(error.context("инициализация SRTP"), ticket, &runtime.stats, relay)?;
                continue;
            }
        };
        if let Some(attempt) = &attempt {
            attempt.stage("getconf");
        }
        // card p3-relay-later: a stream left out with its silent relay has a way again, and the server is about to hold its
        // session: no word may drop it
        let returning = crate::stream_demand::returning(config.id);
        let incarnation_id = NEXT_INCARNATION_ID.fetch_add(1, Ordering::Relaxed).max(1);
        let config_tx = config.get_config.then(|| runtime.config_tx.clone());
        let mut routing_reassembler = ControlReassembler::new();
        let config_delivered = match request_configuration(
            &mut writer_transport,
            &mut reader_transport,
            &config,
            handshake,
            &runtime.events,
            config_tx.clone(),
            &mut routing_reassembler,
            WorkerScale {
                notify: runtime.scale_notify.as_ref(),
                target: runtime.target_workers.as_ref(),
                configured: runtime.configured_workers,
            },
        )
        .await
        {
            Ok(delivered) => {
                let delivered = config.get_config && delivered;
                if let Some(state) = runtime.config_delivery.take() {
                    state.complete(delivered);
                }
                delivered
            }
            Err(error) => {
                if let Some(state) = runtime.config_delivery.take() {
                    state.complete(false);
                }
                // the server may have taken this GETCONF and hold a route to it
                drop(returning);
                waits_for_server(error, ticket, &runtime.stats, relay)?;
                continue;
            }
        };
        // card p3-server-gone: the server answered — a run that waited has it back
        crate::server_watch::heard(handshake_started, relay);
        drop(ticket);
        if let Some(target) = &runtime.target_workers
            && config.id > target.load(Ordering::Acquire)
            && config.id > crate::stream_demand::kept(runtime.configured_workers)
        {
            return Ok(false);
        }
        let session_cancel = CancellationToken::new();
        let worker_channels = WorkerChannels {
            id: config.id,
            incarnation_id,
            allocation: allocation.clone(),
            cipher: shared.cipher.load_full(),
            config: shared.config,
            write_state: writer_transport.write_state.clone(),
            counters: counters.clone(),
            heard: heard.clone(),
            relay: relay_name.clone(),
        };
        let (writer_command_tx, writer_command_rx) = mpsc::channel(WRITER_COMMAND_CAPACITY);
        let shutdown_registration = runtime
            .shutdown
            .register(incarnation_id, writer_command_tx.clone());
        let writer_activity = shutdown_registration.activity.clone();
        runtime.dispatcher.register(worker_channels.clone());
        let _registration =
            WorkerRegistration::new(runtime.dispatcher.clone(), config.id, incarnation_id);
        if let Some(ready_tx) = runtime.ready_tx.take() {
            let _ = ready_tx.send(());
        }
        crate::log_error!("[ВОРКЕР #{}] [READY] Поток готов ✓", config.id);
        runtime.events.ready(config.id);
        if let Some(attempt) = attempt.take() {
            attempt.ready();
        }
        config.repair.mark_ready(config.id);
        runtime.answered.notify_one();
        returning.there();
        crate::stream_demand::registered(config.id);
        let _active = ActiveConnection::new(runtime.stats.clone(), runtime.events.clone(), config.id);
        let mut writer = tokio::spawn(writer_loop(
            writer_transport,
            WriterRuntime {
                commands: writer_command_rx,
                shutdown: runtime.shutdown.clone(),
                activity: writer_activity,
                id: config.id,
                words: crate::call_traffic::words(),
            },
            session_cancel.clone(),
        ));
        let reader_runtime = ReaderRuntime {
            getconf: build_registration_payload(&config),
            dispatcher: runtime.dispatcher.clone(),
            events: runtime.events.clone(),
            repair: config.repair.clone(),
            shutdown: runtime.shutdown.clone(),
            config_tx: runtime.config_tx.clone(),
            routing_reassembler,
            scale_notify: runtime.scale_notify.clone(),
            target_workers: runtime.target_workers.clone(),
            configured_workers: runtime.configured_workers,
            writer: writer_command_tx.clone(),
            server_call: crate::call_traffic::words().server,
        };
        // the reader hands its transport back: the allocation's receiver goes on to its next session
        let reader_cancel = session_cancel.clone();
        let mut reader = tokio::spawn(async move {
            let result = reader_loop(&mut reader_transport, reader_runtime, reader_cancel).await;
            (result, reader_transport)
        });
        let repair_generation = config.repair.restart_generation(config.id);
        let (session_result, completed): (Result<()>, u8) = tokio::select! {
            biased;
            _ = runtime.cancel.cancelled() => {
                runtime
                    .shutdown
                    .request_disconnect(&config.password, &config.salt)
                    .await;
                (Ok(()), 0)
            }
            _ = scaled_out(&config, &runtime) => {
                (Ok(()), 0)
            }
            _ = keep_sender(config.id, &writer_command_tx) => {
                (Ok(()), 0)
            }
            _ = config.repair.changed(config.id, repair_generation) => {
                (Err(anyhow!("TARGET_REPAIR")), 0)
            }
            // card p3-silent-path: the stream's way is dead, a new connection passes
            // (card p3-relay-later: or its relay is silent)
            silent_relay = crate::server_watch::renewed(incarnation_id) => {
                (Err(anyhow::Error::new(crate::server_watch::Renewal { logins: None, silent_relay })), 0)
            }
            // card p3-server-gone: the run waits for its server
            _ = crate::server_watch::gone_now() => {
                (Ok(()), 3)
            }
            result = &mut writer => {
                (result.map_err(anyhow::Error::from).and_then(|value| value), 1)
            }
            result = &mut reader => {
                (result.map_err(anyhow::Error::from).and_then(|(value, _)| value), 2)
            }
        };
        session_cancel.cancel();
        if completed == 3 {
            writer.abort();
            let _ = writer.await;
            // the reader ends at the cancel, first in its select
            reader_transport = match reader.await {
                Ok((_, transport)) => transport.next_session(),
                Err(error) => bail!("поток чтения не вернул аллокацию: {error}"),
            };
            crate::log_error!("[СЕССИЯ #{}] Ждёт сервер", config.id);
            continue;
        }
        stop_session_tasks(completed, writer, reader).await;
        crate::log_error!("[СЕССИЯ #{}] Завершена", config.id);
        session_result?;
        return Ok(config_delivered);
    }
}

/// Card p3-server-gone: a handshake (or its GETCONF) that failed — the session's end, or the stream's wait for its server on
/// its allocation (`Ok`). The run's try counts; a stream of a waiting run waits with the rest; a server that answered
/// nothing while no stream of the run has a session is waited for (plan §2.4b). Anything else ends the session as before.
fn waits_for_server(
    error: anyhow::Error,
    ticket: Option<crate::server_watch::TryTicket>,
    stats: &Stats,
    relay: &str,
) -> Result<()> {
    if let Some(ticket) = ticket {
        if ticket.failed() {
            return Err(anyhow::Error::new(crate::server_watch::Renewal { logins: None, silent_relay: false }));
        }
        return Ok(());
    }
    if crate::server_watch::waiting() {
        return Ok(());
    }
    if error.downcast_ref::<ServerSilent>().is_some() && stats.active_connections.load(Ordering::Acquire) == 0 {
        crate::server_watch::gone(crate::server_watch::Cause::StartSilent, relay);
        return Ok(());
    }
    Err(error)
}

async fn stop_session_tasks<R>(
    completed: u8,
    writer: JoinHandle<Result<()>>,
    reader: JoinHandle<R>,
) {
    match completed {
        0 => {
            writer.abort();
            reader.abort();
            let _ = writer.await;
            let _ = reader.await;
        }
        1 => {
            reader.abort();
            let _ = reader.await;
        }
        _ => {
            writer.abort();
            let _ = writer.await;
        }
    }
}

/// Resolves when the run no longer wants this stream: its id above both the target and the streams kept. Under
/// «Динамически» the server learns it from a stream the run keeps ([`keep_sender`]), not from this one, whose path may
/// be dead (card p3-dynamic-streams, review F1).
async fn scaled_out(config: &SessionConfig, runtime: &SessionRuntime) {
    let (Some(notify), Some(target)) = (&runtime.scale_notify, &runtime.target_workers) else {
        return std::future::pending().await;
    };
    loop {
        let notified = notify.notified();
        tokio::pin!(notified);
        notified.as_mut().enable();
        if config.id > target.load(Ordering::Acquire)
            && config.id > crate::stream_demand::kept(runtime.configured_workers)
        {
            break;
        }
        notified.await;
    }
}

/// Card p3-dynamic-streams (review F1, F2): while the run's word on the streams it keeps is unanswered and this stream
/// is one of them, says it on this stream — [`KEEP_FIRST`] after it moved, then on [`KEEP_AGAIN`]'s gaps (the last
/// one for good) on the boot clock, so a wake says it at once. Every stream kept says it: one live path is enough. Never
/// resolves.
async fn keep_sender(id: usize, writer: &mpsc::Sender<WriterCommand>) {
    let Some(demand) = crate::stream_demand::active() else {
        return std::future::pending().await;
    };
    let mut sleeps = crate::clock::sleeps();
    let mut said: Option<(u32, usize)> = None;
    loop {
        let notified = demand.keep_notified();
        tokio::pin!(notified);
        notified.as_mut().enable();
        let Some(generation) = demand.keep_due(id) else {
            said = None;
            notified.await;
            continue;
        };
        let gap = match said {
            Some((said_generation, sends)) if said_generation == generation => {
                KEEP_AGAIN[(sends - 1).min(KEEP_AGAIN.len() - 1)]
            }
            _ => KEEP_FIRST,
        };
        tokio::select! {
            _ = crate::clock::wait(gap, &mut sleeps) => {}
            _ = &mut notified => continue,
        }
        let Some(generation) = demand.keep_due(id) else {
            continue;
        };
        let _ = send_writer_bytes(writer, demand.keep_message().as_bytes()).await;
        said = Some(match said {
            Some((said_generation, sends)) if said_generation == generation => (generation, sends + 1),
            _ => (generation, 1),
        });
    }
}

#[derive(Clone, Copy)]
struct WorkerScale<'a> {
    notify: Option<&'a Arc<tokio::sync::Notify>>,
    target: Option<&'a Arc<AtomicUsize>>,
    configured: usize,
}

async fn request_configuration(
    writer: &mut TransportWriter,
    reader: &mut TransportReader,
    config: &SessionConfig,
    handshake: Option<crate::dtls::DtlsSrtpKeys>,
    events: &Events,
    config_tx: Option<mpsc::Sender<String>>,
    routing_reassembler: &mut ControlReassembler,
    scale: WorkerScale<'_>,
) -> Result<bool> {
    let request = build_registration_payload(config);
    // D2: after a handshake the GETCONF goes under the keys bound to the password (install_session_ciphers). A server
    // never seen to bind gets BOUND_TRIES of them; unanswered, it is taken for an old one (2.5) and the same GETCONF goes
    // under the handshake's own keys, the wait starting over. Once this server and password answered bound (the app's
    // memory, or any stream of this run), nothing goes unbound: a failure stays a failure.
    let mut bound = handshake.is_some();
    let mut unbound = false;
    let schedule: Vec<u64> = if bound && !config.bind.required() {
        CONFIG_RESPONSE_TIMEOUT_MS[..BOUND_TRIES]
            .iter()
            .chain(CONFIG_RESPONSE_TIMEOUT_MS.iter())
            .copied()
            .collect()
    } else {
        CONFIG_RESPONSE_TIMEOUT_MS.to_vec()
    };
    let unbound_at = (schedule.len() > CONFIG_RESPONSE_TIMEOUT_MS.len()).then_some(BOUND_TRIES);
    'attempts: for (attempt, timeout_ms) in schedule.iter().copied().enumerate() {
        if bound
            && unbound_at == Some(attempt)
            && !config.bind.required()
            && let Some(keys) = handshake
        {
            install_cipher_pair(&writer.shared, cipher_pair(keys)?);
            bound = false;
            unbound = true;
            // said whatever comes after: the password goes under the handshake's own keys from here (the verify's N2)
            crate::log_error!(
                "[СЕССИЯ #{}] SRTP: нет ответа на ключи, привязанные к паролю, за {} попытки — GETCONF без привязки",
                config.id,
                BOUND_TRIES
            );
        }
        if !config.srtp_mode.uses_dtls()
            && config.client_wrap_key != [0; 32]
            && config.client_wrap_key != config.wrap_key
        {
            let key = if attempt % 2 == 0 {
                config.client_wrap_key
            } else {
                config.wrap_key
            };
            if let Ok(pair) = cipher_pair(crate::dtls::derive_dtls_srtp_deterministic(&key)) {
                install_cipher_pair(&writer.shared, pair);
            }
        }
        writer
            .send_bytes_duplicate(request.as_ref(), true)
            .await
            .context("отправка GETCONF")?;
        let deadline = tokio::time::Instant::now() + Duration::from_millis(timeout_ms);
        loop {
            match tokio::time::timeout_at(deadline, reader.recv()).await {
                Ok(result) => {
                    let packet = match result {
                        Ok((p, _)) => p,
                        Err(e) => {
                            return Err(e.context("ошибка чтения ответа GETCONF"));
                        }
                    };
                    if bound {
                        // it opened under the bound key: made by a server that knows the password, for this handshake
                        config.bind.confirmed(events, config.id);
                    } else if unbound {
                        config.bind.answered_unbound(events, config.id);
                    }
                    if is_panel_restart_notice(packet.as_slice()) {
                        crate::server_watch::gone(crate::server_watch::Cause::Notice, "");
                        continue;
                    }
                    if ControlReassembler::is_chunked(packet.as_slice()) {
                        if let Some(message) = routing_reassembler.feed(packet.as_slice()) {
                            let answers = message.answers();
                            events.control(message);
                            for answer in answers {
                                let _ = writer.send_bytes(answer.as_bytes()).await;
                            }
                        }
                        continue;
                    }
                    if packet.as_slice().starts_with(b"TUNWORKERS:")
                        || packet.as_slice().starts_with(b"WORKERS:")
                    {
                        if let Some((agreed, server_limit)) =
                            crate::protocol::parse_tunworkers_response(packet.as_slice())
                        {
                            crate::log_error!(
                                "[ВОРКЕР #{}] TUNWORKERS: согласовано {}, лимит сервера {}",
                                config.id,
                                agreed,
                                server_limit
                            );
                            events.workers(server_limit as u32);
                            apply_workers_limit(agreed, scale.target, scale.notify);
                        }
                        continue;
                    }
                    if !is_config_response(packet.as_slice()) {
                        continue;
                    }
                    match parse_config_response(packet.as_slice()) {
                        Ok(ConfigResponse::NoConfig) => {
                            if config.get_config {
                                events.error(
                                    "handshake_no_config",
                                    "сервер не выдал TUNCONF для слота; проверьте адресный пул",
                                    true,
                                );
                                bail!("сервер вернул NOCONF вместо TUNCONF");
                            }
                            return Ok(false);
                        }
                        Ok(ConfigResponse::Config(value)) => {
                            let _ = writer.send_bytes(b"READY").await;
                            if value.contains(":stream-v1") || value.contains(":stream-v2") {
                                config.server_stream_repair.store(true, Ordering::Release);
                            }
                            // card p3-rtcp-idle-like-call (C2): whether this server takes call packets, from every
                            // connect line, here and in the reader loop
                            hear_connect_line(&value);
                            routing_reassembler.announced(&value);
                            if let Some(agreed) = parse_workers_from_tunconf(&value) {
                                // card p3-dynamic-streams: whether this server drops the streams a run does not keep —
                                // read from a connect line only: the hot DNS line (no `workers=`, every server since
                                // 2.5.0) can land here first, and says nothing of it (the verify's B5)
                                crate::stream_demand::server_keeps(value.contains(":keep-v1"));
                                apply_workers_limit(agreed, scale.target, scale.notify);
                            }
                            if let Some(sender) = &config_tx {
                                let _ = sender.try_send(without_says(&value));
                            }
                            crate::log_error!("[ВОРКЕР #{}] Конфиг получен", config.id);
                            if config.get_config {
                                let req = crate::protocol::workers_request(
                                    &config.password,
                                    scale.configured,
                                );
                                let _ = writer.send_bytes(req.as_bytes()).await;
                            }
                            return Ok(true);
                        }
                        Err(error) => {
                            let message = error.to_string();
                            if config.get_config && message.contains("FATAL_") {
                                events.error("handshake_rejected", &message, true);
                                bail!("{message}");
                            }
                            crate::log_error!(
                                "[ВОРКЕР #{}] Нефатальная ошибка разбора TUNCONF: {message}, продолжаем ожидание",
                                config.id
                            );
                            continue;
                        }
                    }
                }
                Err(_) if attempt + 1 < schedule.len() => continue 'attempts,
                Err(_) => {
                    if bound {
                        config.bind.refused(events, config.id);
                    }
                    // card p3-server-gone: with WRAP the GETCONF is the handshake — no answer to it is a silent server; after
                    // a DTLS handshake the server answered, and a GETCONF it leaves unanswered is not silence
                    if handshake.is_none() {
                        return Err(ServerSilent(configuration_timeout_message(schedule.len())).into());
                    }
                    bail!(configuration_timeout_message(schedule.len()))
                }
            }
        }
    }
    bail!("GETCONF ответ не получен")
}

async fn writer_loop(
    mut transport: TransportWriter,
    runtime: WriterRuntime,
    cancel: CancellationToken,
) -> Result<()> {
    let WriterRuntime {
        mut commands,
        shutdown,
        activity,
        id,
        mut words,
    } = runtime;
    let keepalive_interval = Duration::from_secs(10);
    let mut sleeps = crate::clock::sleeps();
    let mut rng = crate::obfs::seeded_rng();
    let mut silence = crate::call_traffic::Silence::default();
    // card p3-ice-in-channel (plan §3.5): consent while the run's server answers checks and the screen is on
    let ice = transport.shared.allocation.ice().cloned();
    let mut consent = crate::call_traffic::Consent::default();
    loop {
        // R4 (card p3-rtcp-idle-like-call): silent audio while the rest traffic is on and the run's server takes it, on
        // streams 1–3 (`Words::ticks`, `Silence`). Each pass of this loop starts the 10-s lease's wait again — a command,
        // a tick, an RTCP decoy the reader hands over, a word that changed — so the lease goes only after 10 s with none
        // of them (with call packets on, a stream that receives RTP sends decoys instead; the server's idle limits are
        // hours and a device's newest stream counts, review F2/F4); with the rest traffic off the ticks stop
        let ticking = words.ticks(id);
        let tick = silence.deadline(ticking, tokio::time::Instant::now(), &mut rng);
        let consents = ice.is_some() && words.consents();
        let gap = ice.as_ref().map_or((0, 0), |ice| ice.look().client_consent_ms());
        let check_due = consent.deadline(consents, gap, tokio::time::Instant::now(), &mut rng);
        let command = tokio::select! {
            biased;
            _ = cancel.cancelled() => return Ok(()),
            command = commands.recv() => {
                let Some(command) = command else {
                    return Ok(());
                };
                Some(command)
            }
            // §1.9: or sooner, when the phone slept: the server hears from this stream as soon as it wakes
            _ = crate::clock::wait(keepalive_interval, &mut sleeps) => {
                None
            }
            _ = tokio::time::sleep_until(tick.unwrap_or_else(tokio::time::Instant::now)), if tick.is_some() => {
                let sent = transport.write_state.sent();
                if let Some(len) = silence.fire(tokio::time::Instant::now(), sent, &mut rng) {
                    let _ = transport.send_bytes(&[0xff; crate::call_shape::COMFORT_NOISE_LEN.1 as usize][..len]).await;
                }
                silence.sent(transport.write_state.sent());
                continue;
            }
            _ = tokio::time::sleep_until(check_due.unwrap_or_else(tokio::time::Instant::now)), if check_due.is_some() => {
                if let Some(ice) = &ice {
                    send_ice(&transport.shared, &ice.check(false)).await;
                }
                consent.fire(gap, tokio::time::Instant::now(), &mut rng);
                continue;
            }
            Ok(()) = words.rest.changed() => continue,
            Ok(()) = words.server.changed() => continue,
            Ok(()) = words.ice.changed() => continue,
        };
        match command {
            // a decoy is no activity of the stream's
            Some(WriterCommand::Raw(packet)) => send_raw(&transport, packet).await,
            Some(cmd) => {
                handle_writer_command(&mut transport, cmd).await?;
                shutdown.mark_activity(&activity);
            }
            None => {
                let _ = transport.send_bytes(&[0xff; 4]).await;
            }
        }
    }
}

async fn handle_writer_command(
    transport: &mut TransportWriter,
    command: WriterCommand,
) -> Result<()> {
    match command {
        WriterCommand::SendBytes { data, completion } => {
            let result = transport.send_bytes(&data).await;
            let _ = completion.send(result);
            Ok(())
        }
        WriterCommand::Raw(packet) => {
            send_raw(transport, packet).await;
            Ok(())
        }
    }
}

/// C3: an RTCP decoy goes on the allocation as it is, only when it can take it now; an error is no fault of the stream's.
async fn send_raw(transport: &TransportWriter, packet: PacketBuf) {
    if transport.shared.allocation.is_sendable() {
        let _ = transport.shared.allocation.send(packet).await;
    }
}

async fn send_writer_bytes(sender: &mpsc::Sender<WriterCommand>, data: &[u8]) -> Result<()> {
    let (completion, result) = oneshot::channel();
    sender
        .try_send(WriterCommand::SendBytes {
            data: Bytes::copy_from_slice(data),
            completion,
        })
        .context("writer command queue closed")?;
    result.await.context("writer command response closed")?
}

async fn reader_loop(
    transport: &mut TransportReader,
    runtime: ReaderRuntime,
    cancel: CancellationToken,
) -> Result<()> {
    let ReaderRuntime {
        getconf,
        dispatcher,
        events,
        repair,
        shutdown,
        config_tx,
        mut routing_reassembler,
        scale_notify,
        target_workers,
        configured_workers,
        writer,
        mut server_call,
    } = runtime;
    let counters = transport.counters.clone();
    let mut dropped_non_ip = 0u64;
    // C3 (card p3-rtcp-idle-like-call): this stream's feedback for the RTP it receives, while the run's server takes it
    let mut call = crate::call_shape::CallState::new();
    let mut takes_call = *server_call.borrow_and_update();
    let mut rng = crate::obfs::seeded_rng();
    let started = tokio::time::Instant::now();
    let mut late = Late::default();
    late.seen(&routing_reassembler);
    loop {
        let (packet, gap) = tokio::select! {
            biased;
            _ = cancel.cancelled() => return Ok(()),
            // ahead of the packets, which under a load are always there; no set waits: not polled
            _ = async { tokio::time::sleep_until(late.due().unwrap_or(started)).await }, if late.due().is_some() => {
                match late.act(&mut routing_reassembler) {
                    LateStep::Nothing => {}
                    LateStep::AskAgain(kinds) => {
                        for Missing { kind, came, of, .. } in kinds {
                            let came = if of == 0 { String::new() } else { format!(", {came} из {of}") };
                            crate::log_error!("[СЕРВЕР] Пришло не целиком: {kind}{came} — запрашиваем ещё раз");
                        }
                        let (completion, _) = oneshot::channel();
                        let _ = writer.try_send(WriterCommand::SendBytes { data: getconf.clone(), completion });
                    }
                    LateStep::Unread(kinds) => kinds.iter().for_each(|set| match set.broken {
                        Some(bytes) => events.unread(set.kind, "broken", bytes),
                        None => events.unread(set.kind, "lost", 0),
                    }),
                }
                continue;
            }
            result = transport.recv() => result?,
        };
        if server_call.has_changed().unwrap_or(false) {
            takes_call = *server_call.borrow_and_update();
        }
        if takes_call {
            let now_ms = u64::try_from(started.elapsed().as_millis()).unwrap_or(u64::MAX);
            let due = call.on_rtp(now_ms, gap, &mut rng);
            let ssrcs = [transport.shared.config.ssrc, transport.shared.config.video_ssrc];
            // the writer's queue only if it has room
            crate::call_traffic::decoys(&mut call, due, ssrcs, &transport.shared.pool, &mut rng, |decoy| {
                let _ = writer.try_send(WriterCommand::Raw(decoy));
            });
        }
        // the server's silent audio: its answer to this stream's, no fault and no data
        if crate::call_shape::is_silent_audio(packet.as_slice()) {
            continue;
        }
        if is_panel_restart_notice(packet.as_slice()) {
            crate::server_watch::gone(crate::server_watch::Cause::Notice, "");
            continue;
        }
        if let Some(command) = parse_stream_repair(packet.as_slice()) {
            let max_workers = target_workers
                .as_ref()
                .map(|t| t.load(Ordering::Acquire))
                .unwrap_or(configured_workers);
            let result = repair.apply_repair(&command, max_workers);
            if result.restarts != 0 {
                crate::log_error!(
                    "[REPAIR] Сервер запросил перезапуск потоков {:?}, sequence {}, resets {}",
                    command.worker_ids,
                    command.sequence,
                    result.credential_resets
                );
            }
            continue;
        }
        if let Some(generation) = crate::protocol::parse_stream_kept(packet.as_slice()) {
            crate::stream_demand::server_kept(generation);
            continue;
        }
        if let Some(command) = parse_stream_alive(packet.as_slice()) {
            let max_workers = target_workers
                .as_ref()
                .map(|t| t.load(Ordering::Acquire))
                .unwrap_or(configured_workers);
            repair.apply_alive(&command, max_workers);
            continue;
        }
        if shutdown.observe_control_response(packet.as_slice()) {
            continue;
        }
        if packet.as_slice().starts_with(b"TUNCONF:") {
            if let Ok(ConfigResponse::Config(config)) = parse_config_response(packet.as_slice()) {
                hear_connect_line(&config);
                routing_reassembler.announced(&config);
                late.seen(&routing_reassembler);
                if let Some(agreed) = parse_workers_from_tunconf(&config) {
                    apply_workers_limit(agreed, target_workers.as_ref(), scale_notify.as_ref());
                }
                let _ = config_tx.try_send(without_says(&config));
            }
            continue;
        }
        if ControlReassembler::is_chunked(packet.as_slice()) {
            if let Some(message) = routing_reassembler.feed(packet.as_slice()) {
                let answers = message.answers();
                events.control(message);
                // S9: the writer's queue, never waited on here — a full queue drops an ack, which the next connection repeats
                for answer in answers {
                    let (completion, _) = oneshot::channel();
                    let _ = writer.try_send(WriterCommand::SendBytes { data: Bytes::from(answer.into_bytes()), completion });
                }
            }
            late.seen(&routing_reassembler);
            continue;
        }
        if packet.as_slice().starts_with(b"TUNWORKERS:")
            || packet.as_slice().starts_with(b"WORKERS:")
        {
            if let Some((agreed, server_limit)) =
                crate::protocol::parse_tunworkers_response(packet.as_slice())
            {
                crate::log_error!(
                    "[СЕССИЯ] TUNWORKERS: согласовано {}, лимит сервера {}",
                    agreed,
                    server_limit
                );
                events.workers(server_limit as u32);
                apply_workers_limit(agreed, target_workers.as_ref(), scale_notify.as_ref());
            }
            continue;
        }
        if is_control_response(packet.as_slice()) {
            continue;
        }
        if let Some(counters) = &counters {
            counters.down.packets.bump(1);
            counters.down.bytes.bump(packet.len() as u64);
        }
        if packet.as_slice().first().copied() == Some(crate::wire_protocol::CSQTT_FRAG_MAGIC) {
            dispatcher.handle_incoming_fragment(packet.as_slice());
            continue;
        }
        if !is_ip_packet(packet.as_slice()) {
            if let Some(counters) = &counters {
                counters.down.non_ip_drops.bump(1);
            }
            dropped_non_ip += 1;
            if dropped_non_ip <= 8 || dropped_non_ip.is_multiple_of(1000) {
                crate::log_error!(
                    "[СЕССИЯ] Отброшен не-IP пакет от пира #{}: {} байт, первый байт 0x{:02X}",
                    dropped_non_ip,
                    packet.len(),
                    packet.as_slice().first().copied().unwrap_or_default()
                );
            }
            continue;
        }
        dispatcher.return_packet(packet);
    }
}

fn is_ip_packet(packet: &[u8]) -> bool {
    is_plain_ip_packet(packet) || (packet.len() > 24 && is_plain_ip_packet(&packet[24..]))
}

fn is_plain_ip_packet(packet: &[u8]) -> bool {
    match packet.first().map(|byte| byte >> 4) {
        Some(4) => {
            if packet.len() < 20 {
                return false;
            }
            let header_len = usize::from(packet[0] & 0x0f) * 4;
            (20..=packet.len()).contains(&header_len)
        }
        Some(6) => packet.len() >= 40,
        _ => false,
    }
}

fn turn_endpoint_index(id: usize, cursor: usize, endpoint_count: usize) -> usize {
    debug_assert!(endpoint_count > 0);
    (id % endpoint_count + cursor % endpoint_count) % endpoint_count
}

fn select_turn_address<'a>(addresses: &'a [Arc<str>], config: &SessionConfig) -> Result<&'a str> {
    let count = addresses.len();
    let start = turn_endpoint_index(config.id, config.turn_endpoint_cursor, count);
    for offset in 0..count {
        let address = addresses[(start + offset) % count].as_ref();
        if resolve_turn_endpoints(
            address,
            config.turn_host.as_deref(),
            config.turn_port.as_deref(),
            config.turn_transport,
        )
        .is_ok()
        {
            return Ok(address);
        }
    }
    bail!("Нет TURN endpoint для выбранного транспорта")
}

/// A TURN path's host, without its port.
fn relay_host(path: &str) -> &str {
    path.rsplit_once(':').map_or(path, |(host, _)| host)
}

/// The relays of a set of logins as «Логи» names them.
pub(crate) fn relay_marks(addresses: &[Arc<str>], password: &str) -> String {
    let mut marks: Vec<String> = Vec::new();
    for address in addresses.iter() {
        let Ok(endpoints) = resolve_turn_endpoints(address, None, None, TurnTransportMode::Udp) else { continue };
        for endpoint in endpoints {
            let mark = crate::server_watch::relay_mark(password, relay_host(&endpoint.socket_authority()));
            if !marks.contains(&mark) {
                marks.push(mark);
            }
        }
    }
    format!("{} {}", if marks.len() > 1 { "узлы" } else { "узел" }, marks.join(", "))
}

/// The relays a stream with this config may reach through these addresses, each once.
fn relays_of(addresses: &[Arc<str>], config: &SessionConfig) -> Vec<String> {
    let mut hosts: Vec<String> = Vec::new();
    for path in addresses.iter().filter_map(|address| turn_path_key(address, config).ok()) {
        let host = relay_host(&path);
        if !hosts.iter().any(|known| known == host) {
            hosts.push(host.to_owned());
        }
    }
    hosts
}

fn turn_path_key(address: &str, config: &SessionConfig) -> Result<Arc<str>> {
    let endpoint = resolve_turn_endpoints(
        address,
        config.turn_host.as_deref(),
        config.turn_port.as_deref(),
        config.turn_transport,
    )
    .context("TURN endpoint is invalid")?
    .into_iter()
    .next()
    .ok_or_else(|| anyhow!("TURN endpoint list is empty"))?;
    Ok(Arc::from(endpoint.socket_authority()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use anyhow::Result;
    use proptest::prelude::*;
    use std::collections::HashSet;
    use std::future::pending;
    use std::time::Instant;

    #[test]
    fn the_first_resend_waits_twice_the_round_trip_within_libwebrtcs_bounds() {
        // libwebrtc's ComputeRetransmissionTimeout: max(50, min(3000, 2 × RTT))
        assert_eq!(first_resend_wait(130), Duration::from_millis(260));
        assert_eq!(first_resend_wait(10), Duration::from_millis(50));
        assert_eq!(first_resend_wait(25), Duration::from_millis(50));
        assert_eq!(first_resend_wait(26), Duration::from_millis(52));
        assert_eq!(first_resend_wait(1_500), Duration::from_millis(3_000));
        assert_eq!(first_resend_wait(9_000), Duration::from_millis(3_000));
        // nothing measured yet: the core's old 500 ms, not libwebrtc's 50 ms with no estimate
        assert_eq!(first_resend_wait(0), Duration::from_millis(500));
    }

    #[test]
    fn each_resend_waits_twice_the_last_and_an_answer_starts_over() {
        let start = tokio::time::Instant::now();
        let at = |ms: u64| start + Duration::from_millis(ms);
        let mut timer = ResendTimer::new(130, start);
        assert_eq!(timer.due, at(260));
        // BoringSSL's dtls1_flush: the wait doubles after each resend
        timer.resent(at(260));
        assert_eq!(timer.due, at(260 + 520));
        timer.resent(at(780));
        assert_eq!(timer.due, at(780 + 1_040));
        // an answer to a flight that went more than once measures nothing (Karn): it says the round trip is at most its
        // time from the first send; the next flight waits the first wait again
        assert_eq!(timer.answered(at(1_900)), RoundTrip::AtMost(1_900));
        assert_eq!(timer.due, at(1_900 + 260));
        // the next flight went once: its round trip
        assert_eq!(timer.answered(at(1_900 + 140)), RoundTrip::Measured(140));
        assert_eq!(timer.due, at(2_040 + 260));
        // a flight answered at once still measures a round trip, never «none»
        assert_eq!(ResendTimer::new(0, start).answered(start), RoundTrip::Measured(1));
        // the doubling stops at BoringSSL's 60 s
        let mut long = ResendTimer::new(1_500, start);
        for _ in 0..4 {
            long.resent(start);
        }
        assert_eq!(long.wait, Duration::from_secs(48));
        long.resent(start);
        assert_eq!(long.wait, Duration::from_secs(60));
        long.resent(start);
        assert_eq!(long.wait, Duration::from_secs(60));
    }

    #[test]
    fn a_kept_round_trip_too_small_for_the_path_is_raised_by_an_answer_to_a_resend() {
        let kept = AtomicU32::new(20);
        // Wi-Fi's 20 ms kept, the phone on LTE now: the hello went at 0 and 50 ms, the answer came at 90 ms
        keep_round_trip(&kept, RoundTrip::AtMost(90));
        assert_eq!(kept.load(Ordering::Relaxed), 90);
        // never lowered by an ambiguous answer
        keep_round_trip(&kept, RoundTrip::AtMost(60));
        assert_eq!(kept.load(Ordering::Relaxed), 90);
        // a flight sent once sets it, up or down
        keep_round_trip(&kept, RoundTrip::Measured(75));
        assert_eq!(kept.load(Ordering::Relaxed), 75);
        // the next handshake's first wait is the path's again: no resend before a 75-ms answer
        assert_eq!(first_resend_wait(kept.load(Ordering::Relaxed)), Duration::from_millis(150));
    }

    #[test]
    fn the_resends_before_a_silent_server_ends_the_handshake_come_as_libwebrtc_sends_them() {
        // the sends of a hello the server never answers, on a 130-ms path and on an unmeasured one, before the
        // handshake gives up at 4 s: 5 and 4, where the core sent 17 in 8 s, one each 500 ms
        for (round_trip, sends) in [(130, vec![0, 260, 780, 1_820, 3_900]), (0, vec![0, 500, 1_500, 3_500])] {
            let start = tokio::time::Instant::now();
            let mut timer = ResendTimer::new(round_trip, start);
            let mut at = vec![0u64];
            while timer.due < start + DTLS_SILENT_SERVER {
                at.push(timer.due.duration_since(start).as_millis() as u64);
                let due = timer.due;
                timer.resent(due);
            }
            assert_eq!(at, sends);
        }
    }

    #[test]
    fn transport_selection_skips_incompatible_turn_endpoints() {
        let addresses: Arc<[Arc<str>]> = [
            Arc::from("turn:relay.example:3478?transport=udp"),
            Arc::from("turn:relay.example:3478?transport=tcp"),
        ]
        .into();
        let config = SessionConfig {
            id: 0,
            peer: "127.0.0.1:46000".parse().unwrap(),
            turn_host: None,
            turn_port: None,
            turn_transport: TurnTransportMode::TcpTls,
            dpi_split: crate::dpi_split::DpiSplit::OFF,
            srtp_mode: SrtpMode::Dtls,
            local_port: Arc::from("9000"),
            password: Arc::from("pass1234"),
            device_id: None,
            generation: 0,
            turn_endpoint_cursor: 0,
            login: Default::default(),
            salt: Arc::from(""),
            mode: ObfsMode::Audio,
            wrap_key: [0; 32],
            client_wrap_key: [0; 32],
            bind: Default::default(),
            get_config: false,
            server_stream_repair: Arc::new(AtomicBool::new(false)),
            repair: RepairState::new(18),
            configured_workers: 18,
        };
        assert_eq!(
            select_turn_address(&addresses, &config).unwrap(),
            "turn:relay.example:3478?transport=tcp"
        );
    }

    #[test]
    fn first_registration_announces_the_full_stream_set_before_the_feature_reply() {
        let config = SessionConfig {
            id: 1,
            peer: "127.0.0.1:46000".parse().unwrap(),
            turn_host: None,
            turn_port: None,
            turn_transport: TurnTransportMode::Udp,
            dpi_split: crate::dpi_split::DpiSplit::OFF,
            srtp_mode: SrtpMode::Dtls,
            local_port: Arc::from("9000"),
            password: Arc::from("pass1234"),
            device_id: None,
            generation: 7,
            turn_endpoint_cursor: 0,
            login: Default::default(),
            salt: Arc::from("generation-id"),
            mode: ObfsMode::Audio,
            wrap_key: [0; 32],
            client_wrap_key: [0; 32],
            bind: Default::default(),
            get_config: true,
            server_stream_repair: Arc::new(AtomicBool::new(false)),
            repair: RepairState::new(9),
            configured_workers: 18,
        };
        assert_eq!(
            build_registration_payload(&config).as_ref(),
            b"GETCONF:9000|pass1234|7|generation-id|1|18|caps=h1,c1,r1,i1"
        );
        // B6: a run with a device id puts it on every GETCONF the session sends
        let config = SessionConfig {
            device_id: Some(Arc::from("3491150b7870d83656cfb30a122e662e")),
            ..config
        };
        assert_eq!(
            build_registration_payload(&config).as_ref(),
            b"GETCONF:9000|pass1234|7|generation-id|1|18|caps=h1,c1,r1,i1|dev=3491150b7870d83656cfb30a122e662e"
        );
    }

    #[tokio::test]
    async fn shutdown_uses_the_most_recently_active_control_stream_once() {
        let shutdown = Arc::new(ShutdownCoordinator::new());
        let (older_tx, mut older_rx) = mpsc::channel(1);
        let older = shutdown.register(1, older_tx);
        let (newer_tx, mut newer_rx) = mpsc::channel(1);
        let newer = shutdown.register(2, newer_tx);
        shutdown.mark_activity(&older.activity);

        let coordinator = shutdown.clone();
        let task = tokio::spawn(async move {
            coordinator.request_disconnect("device", "salt").await;
        });
        let command = tokio::time::timeout(Duration::from_millis(100), older_rx.recv())
            .await
            .unwrap_or(None);
        let completion = match command {
            Some(WriterCommand::SendBytes { data, completion }) => {
                assert_eq!(data.as_ref(), b"DISCONNECT:device|salt");
                completion
            }
            Some(WriterCommand::Raw(_)) | None => panic!("shutdown did not select the active control stream"),
        };
        assert!(completion.send(Ok(())).is_ok());
        assert!(shutdown.observe_control_response(b"OK:disconnected"));
        assert!(
            tokio::time::timeout(Duration::from_secs(1), task)
                .await
                .is_ok()
        );
        assert!(newer_rx.try_recv().is_err());
        drop(older);
        drop(newer);
    }

    /// Review B2 (card p3-dynamic-streams): a run's session cancelled while the run stands — its link's call ended —
    /// says no DISCONNECT, which would drop every session of the device on the server; the run's own stop still does.
    #[tokio::test]
    async fn only_the_runs_own_stop_says_disconnect() {
        let run = CancellationToken::new();
        let shutdown = Arc::new(ShutdownCoordinator::for_run(run.clone()));
        let (tx, mut rx) = mpsc::channel(1);
        let stream = shutdown.register(1, tx);
        tokio::time::timeout(Duration::from_secs(1), shutdown.request_disconnect("device", "salt"))
            .await
            .expect("a link's cancel waited on a DISCONNECT");
        assert!(rx.try_recv().is_err(), "a link's cancel said DISCONNECT");
        run.cancel();
        let coordinator = shutdown.clone();
        let task = tokio::spawn(async move { coordinator.request_disconnect("device", "salt").await });
        match tokio::time::timeout(Duration::from_secs(1), rx.recv()).await {
            Ok(Some(WriterCommand::SendBytes { data, completion })) => {
                assert_eq!(data.as_ref(), b"DISCONNECT:device|salt");
                let _ = completion.send(Ok(()));
            }
            _ => panic!("the run's stop said no DISCONNECT"),
        }
        assert!(shutdown.observe_control_response(b"OK:disconnected"));
        assert!(tokio::time::timeout(Duration::from_secs(1), task).await.is_ok());
        drop(stream);
    }

    #[test]
    fn a_connect_line_says_whether_its_server_takes_call_packets_and_the_dns_line_nothing() {
        assert_eq!(
            connect_line_words("10.66.67.2:1.1.1.1:9000:stream-v1:workers=20:keep-v1:call-v1:rtp-v1:ice-v1"),
            Some((true, true, true))
        );
        assert_eq!(
            connect_line_words("10.66.67.2:1.1.1.1:9000:stream-v1:workers=20:keep-v1:call-v1:rtp-v1"),
            Some((true, true, false))
        );
        assert_eq!(
            connect_line_words("10.66.67.2:1.1.1.1:9000:stream-v1:workers=20:keep-v1:call-v1"),
            Some((true, false, false))
        );
        assert_eq!(connect_line_words("10.66.67.2:1.1.1.1:9000:stream-v1:workers=20:keep-v1"), Some((false, false, false)));
        assert_eq!(connect_line_words("10.66.67.2:1.1.1.1:0:stream-v1"), None, "the hot DNS line");
        assert_eq!(connect_line_words("TUNCONF:10.66.67.2:2001:db8::1,1.1.1.1:0:stream-v1"), None, "its DNS may be IPv6");
    }

    #[test]
    fn the_servers_kept_answer_is_read() {
        assert_eq!(crate::protocol::parse_stream_kept(b"KEPT:7"), Some(7));
        assert_eq!(crate::protocol::parse_stream_kept(b"KEPT:"), None);
        assert_eq!(crate::protocol::parse_stream_kept(b"KEPT:x"), None);
        assert_eq!(crate::protocol::parse_stream_kept(b"KEEP:7"), None);
    }

    #[tokio::test]
    async fn shutdown_never_uses_a_dropped_control_stream() {
        let shutdown = Arc::new(ShutdownCoordinator::new());
        let (stale_tx, mut stale_rx) = mpsc::channel(1);
        let stale = shutdown.register(1, stale_tx);
        drop(stale);
        let (active_tx, mut active_rx) = mpsc::channel(1);
        let active = shutdown.register(2, active_tx);

        let coordinator = shutdown.clone();
        let task = tokio::spawn(async move {
            coordinator.request_disconnect("device", "salt").await;
        });
        let command = tokio::time::timeout(Duration::from_millis(100), active_rx.recv())
            .await
            .unwrap_or(None);
        let completion = match command {
            Some(WriterCommand::SendBytes { completion, .. }) => completion,
            Some(WriterCommand::Raw(_)) | None => panic!("shutdown did not select a live control stream"),
        };
        assert!(completion.send(Ok(())).is_ok());
        assert!(shutdown.observe_control_response(b"OK:disconnected"));
        assert!(
            tokio::time::timeout(Duration::from_secs(1), task)
                .await
                .is_ok()
        );
        assert!(stale_rx.try_recv().is_err());
        drop(active);
    }

    #[derive(Clone, Copy, Default)]
    struct ReplayCoverage {
        duplicate: usize,
        age_16383: usize,
        age_16384: usize,
        age_16385: usize,
        forward_small: usize,
        forward_large: usize,
    }

    impl ReplayCoverage {
        fn complete(self) -> bool {
            self.duplicate > 0
                && self.age_16383 > 0
                && self.age_16384 > 0
                && self.age_16385 > 0
                && self.forward_small > 0
                && self.forward_large > 0
        }
    }

    struct DropFlag(Arc<AtomicBool>);

    fn model_accept(
        highest: &mut Option<u64>,
        seen: &mut HashSet<u64>,
        counter: u64,
        model_window: u64,
    ) -> bool {
        match *highest {
            None => {
                *highest = Some(counter);
                seen.insert(counter);
                true
            }
            Some(current) if counter > current => {
                *highest = Some(counter);
                seen.retain(|value| counter - *value < model_window);
                seen.insert(counter);
                true
            }
            Some(current) if current - counter >= model_window => false,
            Some(_) => seen.insert(counter),
        }
    }

    fn replay_trace_matches(counters: &[u64], model_window: u64) -> bool {
        let mut window = ReplayWindow::default();
        let mut highest = None;
        let mut seen = HashSet::new();
        for &counter in counters {
            let expected = model_accept(&mut highest, &mut seen, counter, model_window);
            if window.accept(counter) != expected {
                return false;
            }
        }
        true
    }

    fn replay_trace_coverage(counters: &[u64]) -> ReplayCoverage {
        let mut highest = None;
        let mut seen = HashSet::new();
        let mut coverage = ReplayCoverage::default();
        for &counter in counters {
            if seen.contains(&counter) {
                coverage.duplicate += 1;
            }
            if let Some(current) = highest {
                if counter > current {
                    let delta = counter - current;
                    if delta < 16384 {
                        coverage.forward_small += 1;
                    } else {
                        coverage.forward_large += 1;
                    }
                } else {
                    match current - counter {
                        16383 => coverage.age_16383 += 1,
                        16384 => coverage.age_16384 += 1,
                        16385 => coverage.age_16385 += 1,
                        _ => {}
                    }
                }
            }
            model_accept(&mut highest, &mut seen, counter, 16384);
        }
        coverage
    }

    fn extend_rtp_reference(highest: u64, sequence: u16) -> u64 {
        let base = highest & !(u16::MAX as u64);
        let current = base | u64::from(sequence);
        let previous = current.checked_sub(1 << 16);
        let next = current.saturating_add(1 << 16);
        let mut selected = current;
        let mut distance = current.abs_diff(highest);
        if let Some(previous) = previous {
            let candidate_distance = previous.abs_diff(highest);
            if candidate_distance < distance {
                selected = previous;
                distance = candidate_distance;
            }
        }
        if next.abs_diff(highest) < distance {
            selected = next;
        }
        selected
    }

    fn rtp_trace_matches(sequences: &[u16]) -> bool {
        let mut window = ReplayWindow::default();
        let mut highest = None;
        let mut seen = HashSet::new();
        for &sequence in sequences {
            let extended = highest
                .map(|value| extend_rtp_reference(value, sequence))
                .unwrap_or(u64::from(sequence));
            let expected = model_accept(&mut highest, &mut seen, extended, 16384);
            if window.accept_rtp(sequence) != expected {
                return false;
            }
        }
        true
    }

    fn mix64(mut value: u64) -> u64 {
        value = value.wrapping_add(0x9e37_79b9_7f4a_7c15);
        value = (value ^ (value >> 30)).wrapping_mul(0xbf58_476d_1ce4_e5b9);
        value = (value ^ (value >> 27)).wrapping_mul(0x94d0_49bb_1331_11eb);
        value ^ (value >> 31)
    }

    fn deterministic_replay_trace(seed: u64, length: usize) -> Vec<u64> {
        let mut state = seed;
        let mut counters = Vec::with_capacity(length);
        let prefix = [1_000, 1_000, 1_001, 17_385, 1_002, 1_001, 1_000, 25_000];
        counters.extend(prefix.into_iter().take(length));
        let mut highest = (seed & 0xffff).max(counters.iter().copied().max().unwrap_or(0));
        for _ in counters.len()..length {
            state = mix64(state);
            let counter = match state % 8 {
                0 => highest,
                1 => highest.saturating_sub(16383),
                2 => highest.saturating_sub(16384),
                3 => highest.saturating_sub(16385),
                4 => highest.saturating_sub(state % 512),
                5 => {
                    highest = highest.saturating_add(1 + (state >> 8) % 4);
                    highest
                }
                6 => {
                    highest = highest.saturating_add(16384 + (state >> 8) % 4_096);
                    highest
                }
                _ => state & 0x0000_ffff_ffff_ffff,
            };
            highest = highest.max(counter);
            counters.push(counter);
        }
        counters
    }

    #[test]
    fn replay_window_accepts_reordering_once_and_rejects_duplicates() {
        let mut window = ReplayWindow::default();
        assert!(window.accept(100));
        assert!(window.accept(102));
        assert!(window.accept(101));
        assert!(!window.accept(101));
        assert!(!window.accept(100));
        assert!(window.accept(230));
        assert!(!window.accept(102));
    }

    #[test]
    fn replay_window_handles_rtp_wrap_and_late_packets() {
        let mut window = ReplayWindow::default();
        for sequence in [65_534, 65_535, 0, 2, 1, 3] {
            assert!(window.accept_rtp(sequence));
        }
        assert!(!window.accept_rtp(0));
        assert!(!window.accept_rtp(65_535));
        assert_eq!(window.highest, Some(65_539));
    }

    #[test]
    fn replay_window_is_bounded_under_million_packet_attack() {
        let mut window = ReplayWindow::default();
        for counter in 0..1_000_000 {
            assert!(window.accept(counter));
            assert!(!window.accept(counter));
        }
        assert_eq!(std::mem::size_of_val(&window), 24);
    }

    proptest! {
        #[test]
        fn replay_window_matches_independent_set_model(
            counters in proptest::collection::vec(any::<u32>(), 1..=5_000)
        ) {
            let counters = counters.into_iter().map(u64::from).collect::<Vec<_>>();
            prop_assert!(replay_trace_matches(&counters, 16384));
        }

        #[test]
        fn rtp_replay_window_matches_independent_extended_sequence_model(
            sequences in proptest::collection::vec(any::<u16>(), 1..=2_000)
        ) {
            prop_assert!(rtp_trace_matches(&sequences));
        }
    }

    #[test]
    fn replay_oracle_detects_window_off_by_one_mutation() {
        let counters = [100, 16484, 101];
        assert!(replay_trace_matches(&counters, 16384));
        assert!(!replay_trace_matches(&counters, 16383));
    }

    #[test]
    fn deterministic_replay_fault_generator_is_reproducible_and_hits_boundaries() {
        let first = deterministic_replay_trace(0x1234_5678_9abc_def0, 4_096);
        let second = deterministic_replay_trace(0x1234_5678_9abc_def0, 4_096);
        let different = deterministic_replay_trace(0x1234_5678_9abc_def1, 4_096);
        assert_eq!(first, second);
        assert_ne!(first, different);
        assert!(first.windows(2).any(|pair| pair[0] == pair[1]));
        assert!(replay_trace_coverage(&first).complete());
    }

    #[test]
    fn replay_coverage_oracle_rejects_each_missing_boundary() {
        let complete = ReplayCoverage {
            duplicate: 1,
            age_16383: 1,
            age_16384: 1,
            age_16385: 1,
            forward_small: 1,
            forward_large: 1,
        };
        assert!(complete.complete());
        for index in 0..6 {
            let mut mutated = complete;
            match index {
                0 => mutated.duplicate = 0,
                1 => mutated.age_16383 = 0,
                2 => mutated.age_16384 = 0,
                3 => mutated.age_16385 = 0,
                4 => mutated.forward_small = 0,
                _ => mutated.forward_large = 0,
            }
            assert!(!mutated.complete());
        }
    }

    #[test]
    fn rtp_replay_reference_survives_multiple_wraps_duplicates_and_late_packets() {
        let mut sequence = 65_000u16;
        let mut trace = Vec::with_capacity(20_000);
        for index in 0..10_000 {
            sequence = sequence.wrapping_add(97);
            trace.push(sequence);
            if index % 7 == 0 {
                trace.push(sequence);
            }
            if index % 11 == 0 {
                trace.push(sequence.wrapping_sub(16383));
                trace.push(sequence.wrapping_sub(16384));
                trace.push(sequence.wrapping_sub(16385));
            }
        }
        assert!(rtp_trace_matches(&trace));
    }

    #[test]
    #[ignore = "explicit deterministic stability soak"]
    fn deterministic_replay_chaos_soak() {
        let seconds = std::env::var("CSQTT_SOAK_SECONDS")
            .ok()
            .and_then(|value| value.parse::<u64>().ok())
            .unwrap_or(120)
            .max(1);
        let first_seed = std::env::var("CSQTT_SOAK_SEED")
            .ok()
            .and_then(|value| value.parse::<u64>().ok())
            .unwrap_or(0);
        let counters_per_seed = std::env::var("CSQTT_REPLAY_SOAK_COUNTERS")
            .ok()
            .and_then(|value| value.parse::<usize>().ok())
            .unwrap_or(4_096)
            .max(8);
        let started = Instant::now();
        let mut offset = 0u64;
        loop {
            let seed = first_seed.wrapping_add(offset);
            let counters = deterministic_replay_trace(seed, counters_per_seed);
            assert!(
                replay_trace_matches(&counters, 16384)
                    && replay_trace_coverage(&counters).complete(),
                "replay window diverged at reproducible seed {seed}"
            );
            offset = offset.wrapping_add(1);
            if started.elapsed() >= Duration::from_secs(seconds) {
                break;
            }
        }
    }

    impl Drop for DropFlag {
        fn drop(&mut self) {
            self.0.store(true, Ordering::Release);
        }
    }

    #[tokio::test]
    async fn completed_writer_is_not_polled_twice() {
        let mut writer = tokio::spawn(async { Ok(()) });
        let reader: tokio::task::JoinHandle<Result<()>> = tokio::spawn(async {
            pending::<()>().await;
            Ok(())
        });

        let result: Result<()> = (&mut writer).await.unwrap();
        result.unwrap();
        stop_session_tasks(1, writer, reader).await;
    }

    #[tokio::test]
    async fn completed_reader_is_not_polled_twice() {
        let writer = tokio::spawn(async {
            pending::<()>().await;
            Ok(())
        });
        let mut reader = tokio::spawn(async { Ok(()) });

        let result: Result<()> = (&mut reader).await.unwrap();
        result.unwrap();
        stop_session_tasks(2, writer, reader).await;
    }

    #[tokio::test]
    async fn cancelled_session_aborts_every_child_task() {
        let writer = tokio::spawn(async {
            pending::<()>().await;
            Ok(())
        });
        let reader: tokio::task::JoinHandle<Result<()>> = tokio::spawn(async {
            pending::<()>().await;
            Ok(())
        });

        tokio::time::timeout(
            Duration::from_secs(1),
            stop_session_tasks(0, writer, reader),
        )
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn panicked_writer_handle_is_consumed_only_once() {
        let mut writer = tokio::spawn(async { panic!("injected writer failure") });
        let reader: tokio::task::JoinHandle<Result<()>> = tokio::spawn(async {
            pending::<()>().await;
            Ok(())
        });

        assert!((&mut writer).await.unwrap_err().is_panic());
        stop_session_tasks(1, writer, reader).await;
    }

    #[tokio::test]
    async fn cancellation_aborts_and_awaits_pending_session_startup() {
        let dropped = Arc::new(AtomicBool::new(false));
        let task_dropped = dropped.clone();
        let session = tokio::spawn(async move {
            let _flag = DropFlag(task_dropped);
            pending::<()>().await;
            Ok(false)
        });
        tokio::task::yield_now().await;
        let cancel = CancellationToken::new();
        cancel.cancel();
        assert!(!await_session_task(&cancel, session).await.unwrap());
        assert!(dropped.load(Ordering::Acquire));
    }

    /// Card p3-rtp-header-like-vk, old peers both ways. Toward a server that has not said `rtp-v1` the wrap numbers voice
    /// and video on one counter, and ONE window — the 2.5.0 / 2.5.3 receiver's, the code here unchanged — takes every
    /// packet of a long mixed stream, payload exact; once the server said it, voice and video go on their own SSRCs and
    /// counters and a window an SSRC takes every packet; ONE window then would not (the card's T0: why the split waits for
    /// the word).
    #[test]
    fn old_and_new_receivers_take_every_packet_of_their_form() {
        let pool = PacketPool::new(4);
        let cipher = SessionCipher::Obfs(Arc::new(ObfsCipher::new([0x52; 32]).unwrap()));
        let config = ObfsConfig::new(ObfsMode::Unified);
        for split in [false, true] {
            crate::call_traffic::server_numbers_apart(split);
            let state = ObfsState::new();
            let mut one = ReplayWindow::default();
            let mut per_ssrc = ReplayProtection::default();
            let (mut one_dropped, mut ssrcs) = (0, std::collections::BTreeSet::new());
            for i in 0..100_000usize {
                let size = if i % 3 == 0 { 80 } else { 900 };
                let mut packet = pool.acquire();
                packet.read_area()[..size].fill((i % 251) as u8);
                packet.set_read_len(size).unwrap();
                cipher.wrap(&mut packet, &config, &state).unwrap();
                let wire = packet.as_slice().to_vec();
                ssrcs.insert(u32::from_be_bytes(wire[8..12].try_into().unwrap()));
                let sequence = u16::from_be_bytes([wire[2], wire[3]]);
                one_dropped += usize::from(!one.accept_rtp(sequence));
                assert_eq!(authenticate_inbound(&cipher, &config, &mut per_ssrc, &mut packet).map(|_| ()), Ok(()), "{split} {i}");
                assert_eq!(packet.as_slice(), vec![(i % 251) as u8; size]);
            }
            if split {
                assert_eq!(ssrcs.len(), 2, "voice and video on their own SSRCs");
                assert!(one_dropped > 0, "one window takes two counters: T0's drops");
            } else {
                assert_eq!((ssrcs.len(), one_dropped), (1, 0), "one SSRC, one counter: a 2.5 window takes it all");
            }
        }
    }

    /// The verify's V1: a packet that does not authenticate — a replaced session's late answer, one injected through the
    /// relay — names no window: the stream's first SSRC is the first authenticated one, so a split stream after it still
    /// gets a window an SSRC and every packet of both is taken.
    #[test]
    fn an_unauthenticated_packet_names_no_window() {
        let pool = PacketPool::new(4);
        let cipher = SessionCipher::Obfs(Arc::new(ObfsCipher::new([0x54; 32]).unwrap()));
        let stranger = SessionCipher::Obfs(Arc::new(ObfsCipher::new([0x55; 32]).unwrap()));
        let config = ObfsConfig::new(ObfsMode::Unified);
        let mut replay = ReplayProtection::default();
        let mut forged = pool.acquire();
        forged.read_area()[..900].fill(0x45);
        forged.set_read_len(900).unwrap();
        stranger.wrap(&mut forged, &ObfsConfig::new(ObfsMode::Unified), &ObfsState::new()).unwrap();
        assert_eq!(authenticate_inbound(&cipher, &config, &mut replay, &mut forged), Err(InboundDrop::Auth));
        drop(forged);
        assert_eq!(replay.first_ssrc, None, "named by nothing yet");
        crate::call_traffic::server_numbers_apart(true);
        let state = ObfsState::new();
        for i in 0..300usize {
            let size = if i % 3 == 0 { 80 } else { 900 };
            let mut packet = pool.acquire();
            packet.read_area()[..size].fill(0x45);
            packet.set_read_len(size).unwrap();
            cipher.wrap(&mut packet, &config, &state).unwrap();
            assert_eq!(authenticate_inbound(&cipher, &config, &mut replay, &mut packet).map(|_| ()), Ok(()), "{i}");
        }
        assert_eq!(replay.first_ssrc, Some(config.ssrc), "the first authenticated packet's: the audio SSRC");
    }

    /// The review's F1: an older server numbers voice and video on one counter; after a run of one kind long enough that
    /// the other's next number is 32 768 or more on — an upload's 40 000 small ACKs, then the download's first large
    /// packet — the core still takes it: its windows follow SSRCs (one here), where a window a payload type read the jump
    /// as a step back and dropped the other kind.
    #[test]
    fn a_one_counter_server_after_a_long_run_of_one_kind() {
        let pool = PacketPool::new(4);
        let cipher = SessionCipher::Obfs(Arc::new(ObfsCipher::new([0x53; 32]).unwrap()));
        let config = ObfsConfig::new(ObfsMode::Unified);
        crate::call_traffic::server_numbers_apart(false);
        let state = ObfsState::fixed(crate::rtp_shape::RtpShape::fixed(65_000, 0, 0, 0, 0));
        let mut replay = ReplayProtection::default();
        let mut send = |size: usize| {
            let mut packet = pool.acquire();
            packet.read_area()[..size].fill(0x45);
            packet.set_read_len(size).unwrap();
            cipher.wrap(&mut packet, &config, &state).unwrap();
            authenticate_inbound(&cipher, &config, &mut replay, &mut packet).map(|_| packet.as_slice().len())
        };
        assert_eq!(send(900), Ok(900), "a large one");
        for _ in 0..40_000 {
            assert_eq!(send(52), Ok(52));
        }
        assert_eq!(send(900), Ok(900), "the large one after the run");
    }

    #[test]
    fn plaintext_corruption_and_replay_never_authenticate() {
        let pool = PacketPool::new(5);
        let cipher = SessionCipher::Obfs(Arc::new(ObfsCipher::new([0x52; 32]).unwrap()));
        let config = ObfsConfig::new(ObfsMode::Video);
        let mut replay = ReplayProtection::default();
        let mut encoded = pool.acquire();
        encoded.read_area()[..7].copy_from_slice(b"payload");
        encoded.set_read_len(7).unwrap();
        cipher
            .wrap(&mut encoded, &config, &ObfsState::new())
            .unwrap();
        let wire = encoded.as_slice().to_vec();
        drop(encoded);

        let mut plaintext = pool.acquire();
        plaintext.read_area()[..6].copy_from_slice(b"DENIED");
        plaintext.set_read_len(6).unwrap();
        assert_eq!(
            authenticate_inbound(&cipher, &config, &mut replay, &mut plaintext),
            Err(InboundDrop::NonRtp)
        );

        let mut corrupt_wire = wire.clone();
        let last = corrupt_wire.len() - 1;
        corrupt_wire[last] ^= 0x80;
        let mut corrupt = pool.acquire();
        corrupt.read_area()[..corrupt_wire.len()].copy_from_slice(&corrupt_wire);
        corrupt.set_read_len(corrupt_wire.len()).unwrap();
        assert_eq!(
            authenticate_inbound(&cipher, &config, &mut replay, &mut corrupt),
            Err(InboundDrop::Auth)
        );

        let mut valid = pool.acquire();
        valid.read_area()[..wire.len()].copy_from_slice(&wire);
        valid.set_read_len(wire.len()).unwrap();
        assert_eq!(
            authenticate_inbound(&cipher, &config, &mut replay, &mut valid),
            Ok(false)
        );
        assert_eq!(valid.as_slice(), b"payload");
        // card p3-rtcp-idle-like-call (R3): the next packet in order is no gap, one past a lost packet is
        let state = ObfsState::new();
        let mut sent = Vec::new();
        for _ in 0..4 {
            let mut packet = pool.acquire();
            packet.read_area()[..7].copy_from_slice(b"payload");
            packet.set_read_len(7).unwrap();
            cipher.wrap(&mut packet, &config, &state).unwrap();
            sent.push(packet.as_slice().to_vec());
        }
        let mut gaps = ReplayProtection::default();
        let mut received = |wire: &[u8]| {
            let mut packet = pool.acquire();
            packet.read_area()[..wire.len()].copy_from_slice(wire);
            packet.set_read_len(wire.len()).unwrap();
            authenticate_inbound(&cipher, &config, &mut gaps, &mut packet)
        };
        assert_eq!(received(&sent[0]), Ok(false), "the first");
        assert_eq!(received(&sent[1]), Ok(false), "the next");
        assert_eq!(received(&sent[3]), Ok(true), "one lost before it");
        assert_eq!(received(&sent[2]), Ok(false), "the late one");

        let mut replayed = pool.acquire();
        replayed.read_area()[..wire.len()].copy_from_slice(&wire);
        replayed.set_read_len(wire.len()).unwrap();
        assert_eq!(
            authenticate_inbound(&cipher, &config, &mut replay, &mut replayed),
            Err(InboundDrop::Replay)
        );
    }

    #[tokio::test]
    async fn cancellation_waits_for_graceful_session_exit() {
        let cancel = CancellationToken::new();
        let exited = Arc::new(AtomicBool::new(false));
        let task_cancel = cancel.clone();
        let task_exited = exited.clone();
        let session = tokio::spawn(async move {
            task_cancel.cancelled().await;
            tokio::time::sleep(Duration::from_millis(25)).await;
            task_exited.store(true, Ordering::Release);
            Ok(false)
        });
        cancel.cancel();
        assert!(!await_session_task(&cancel, session).await.unwrap());
        assert!(exited.load(Ordering::Acquire));
    }

    #[test]
    fn transport_shutdown_token_is_independent() {
        let global = CancellationToken::new();
        let transport = CancellationToken::new();
        global.cancel();
        assert!(!transport.is_cancelled());
        transport.cancel();
        assert!(transport.is_cancelled());
    }

    #[test]
    fn endpoint_rotation_is_local_cyclic_and_overflow_safe() {
        for endpoint_count in 1..=8 {
            for id in 1..=100 {
                let selected = (0..endpoint_count)
                    .map(|cursor| turn_endpoint_index(id, cursor, endpoint_count))
                    .collect::<std::collections::HashSet<_>>();
                assert_eq!(selected.len(), endpoint_count);
                assert!(selected.iter().all(|endpoint| *endpoint < endpoint_count));
                assert_eq!(
                    turn_endpoint_index(id, usize::MAX, endpoint_count),
                    (id % endpoint_count + usize::MAX % endpoint_count) % endpoint_count
                );
            }
        }
    }

    #[test]
    fn turn_allocate_error_exposes_nested_io_source() {
        let error = anyhow::Error::new(TurnAllocateError(anyhow::Error::new(
            std::io::Error::from_raw_os_error(101),
        )));
        assert!(error.chain().any(|cause| {
            cause
                .downcast_ref::<std::io::Error>()
                .is_some_and(|error| error.raw_os_error() == Some(101))
        }));
    }

    #[test]
    fn turn_allocate_error_exposes_structured_stun_code() {
        let error = TurnAllocateError(anyhow::Error::new(TurnRequestError::new(3, 0, 486)));
        assert_eq!(error.stun_code(), Some(486));
    }

    #[test]
    fn successful_config_delivery_is_sticky() {
        let sent = Arc::new(AtomicBool::new(false));
        let in_flight = Arc::new(AtomicBool::new(true));
        ConfigDeliveryState {
            sent: sent.clone(),
            in_flight: in_flight.clone(),
        }
        .complete(true);
        assert!(sent.load(Ordering::Acquire));
        assert!(!in_flight.load(Ordering::Acquire));
    }

    #[test]
    fn failed_config_delivery_can_be_retried() {
        let sent = Arc::new(AtomicBool::new(false));
        let in_flight = Arc::new(AtomicBool::new(true));
        ConfigDeliveryState {
            sent: sent.clone(),
            in_flight: in_flight.clone(),
        }
        .complete(false);
        assert!(!sent.load(Ordering::Acquire));
        assert!(!in_flight.load(Ordering::Acquire));
    }

    #[test]
    fn configuration_timeout_is_recoverable() {
        let message = configuration_timeout_message(CONFIG_RESPONSE_TIMEOUT_MS.len());
        assert!(message.contains("GETCONF"));
        assert!(message.contains("timeout"));
        assert!(!message.contains("FATAL_"));
    }

    fn bind_said(events: &crate::events::Events) -> Vec<String> {
        events
            .captured()
            .into_iter()
            .filter(|(kind, _)| kind == "BIND")
            .map(|(_, json)| {
                serde_json::from_str::<serde_json::Value>(&json).unwrap()["state"].as_str().unwrap().to_owned()
            })
            .collect()
    }

    /// D2: each outcome is said once a run, and nothing against the run's bound answer comes after it: neither a late
    /// unbound answer of a stream that switched before it (the verify's N1) nor a stream failing after it.
    #[test]
    fn a_run_says_each_binding_outcome_once_and_nothing_against_its_bound_answer() {
        let events = crate::events::Events::new(true);
        let bind = ServerBinding::new(false);
        bind.confirmed(&events, 1);
        bind.answered_unbound(&events, 2);
        bind.refused(&events, 3);
        bind.confirmed(&events, 4);
        assert!(bind.required());
        assert_eq!(bind_said(&events), ["bound"]);

        let events = crate::events::Events::new(true);
        let bind = ServerBinding::new(false);
        bind.answered_unbound(&events, 1);
        bind.answered_unbound(&events, 2);
        assert!(!bind.required());
        assert_eq!(bind_said(&events), ["unbound"]);

        let events = crate::events::Events::new(true);
        let bind = ServerBinding::new(true);
        bind.refused(&events, 1);
        bind.refused(&events, 2);
        bind.answered_unbound(&events, 3);
        assert_eq!(bind_said(&events), ["refused"]);
    }

    #[test]
    fn ip_filter_accepts_valid_packets() {
        let mut ipv4 = vec![0u8; 60];
        ipv4[0] = 0x45;
        assert!(is_ip_packet(&ipv4));
        ipv4[0] = 0x4f;
        assert!(is_ip_packet(&ipv4));
        let mut ipv6 = vec![0u8; 40];
        ipv6[0] = 0x60;
        assert!(is_ip_packet(&ipv6));
    }

    #[test]
    fn ip_filter_accepts_plain_packet_whose_seq_byte_looks_like_a_version() {
        for seq_byte in [0x40u8, 0x4f, 0x50, 0x60, 0x6f] {
            let mut ipv4 = vec![0u8; 60];
            ipv4[0] = 0x45;
            ipv4[24] = seq_byte;
            assert!(
                is_ip_packet(&ipv4),
                "plain IPv4 with TCP seq byte 0x{seq_byte:02X} must not be dropped"
            );
        }
    }

    /// A TCP packet behind a 24-byte CQF1 frame (magic + sender + flow + sequence), as pre-2.5 servers sent
    /// downlink TCP. 0x43 alone reads as IPv4 with IHL 3, which is how #39's filter dropped every framed TCP
    /// packet (#40); the filter must look past the frame (M-24).
    fn framed_tcp_packet() -> Vec<u8> {
        let mut tcp = vec![0u8; 40];
        tcp[0] = 0x45;
        tcp[2..4].copy_from_slice(&40u16.to_be_bytes());
        tcp[9] = 6;
        tcp[33] = 0x12; // SYN-ACK
        let mut framed = b"CQF1".to_vec();
        framed.extend_from_slice(&[0x11; 20]);
        framed.extend_from_slice(&tcp);
        framed
    }

    #[test]
    fn framed_tcp_survives_ip_filter() {
        let framed = framed_tcp_packet();
        assert!(!is_plain_ip_packet(&framed));
        assert!(is_ip_packet(&framed));
    }

    #[test]
    fn ip_filter_rejects_server_control_bytes() {
        assert!(!is_ip_packet(&[0xff]));
        assert!(!is_ip_packet(&[0xff, 0x00, 0x00, 0x00]));
        assert!(!is_ip_packet(&[]));
        assert!(!is_ip_packet(&[0x55; 60]));
        assert!(!is_ip_packet(&[0x00; 60]));
    }

    #[test]
    fn ip_filter_rejects_truncated_headers() {
        assert!(!is_ip_packet(&[0x45, 0x00, 0x00, 0x14]));
        let mut ipv4 = vec![0u8; 24];
        ipv4[0] = 0x4f;
        assert!(!is_ip_packet(&ipv4));
        let mut ipv4 = vec![0u8; 40];
        ipv4[0] = 0x40;
        assert!(!is_ip_packet(&ipv4));
        let mut ipv6 = vec![0u8; 39];
        ipv6[0] = 0x60;
        assert!(!is_ip_packet(&ipv6));
    }

    #[test]
    fn test_routing_reassembler_out_of_order_and_gzip() {
        use base64::Engine;
        use flate2::Compression;
        use flate2::write::GzEncoder;
        use std::io::Write;

        let original = r#"{"mode":"whitelist","domains":["test.com"],"ips":["1.2.3.4"]}"#;
        let mut enc = GzEncoder::new(Vec::new(), Compression::default());
        enc.write_all(original.as_bytes()).unwrap();
        let compressed = enc.finish().unwrap();
        let b64 = base64::engine::general_purpose::STANDARD.encode(&compressed);

        let part1 = &b64[..b64.len() / 3];
        let part2 = &b64[b64.len() / 3..2 * b64.len() / 3];
        let part3 = &b64[2 * b64.len() / 3..];

        let mut reassembler = RoutingReassembler::new();
        assert_eq!(
            reassembler.feed(format!("ROUTING:2:3:{}", part2).as_bytes()),
            None
        );
        assert_eq!(reassembler.feed(b"ROUTING:FINISH:3"), None);
        assert_eq!(reassembler.feed(b"ROUTING:START:3"), None);
        assert_eq!(
            reassembler.feed(format!("ROUTING:3:3:{}", part3).as_bytes()),
            None
        );
        let res = reassembler.feed(format!("ROUTING:1:3:{}", part1).as_bytes());
        assert_eq!(res, Some(original.to_string()));
    }

    #[test]
    fn hashes_reassembled() {
        use base64::Engine;
        use flate2::Compression;
        use flate2::write::GzEncoder;
        use std::io::Write;
        let gz_b64 = |text: &str| {
            let mut enc = GzEncoder::new(Vec::new(), Compression::default());
            enc.write_all(text.as_bytes()).unwrap();
            base64::engine::general_purpose::STANDARD.encode(enc.finish().unwrap())
        };
        let hashes = r#"{"hashes":["hash-a","hash-b"],"version":1}"#;
        let routing = r#"{"mode":"blacklist","packages":["com.vk"]}"#;
        let (h, r) = (gz_b64(hashes), gz_b64(routing));
        let (h1, h2) = h.split_at(h.len() / 2);
        let mut control = ControlReassembler::new();
        // the server sends ROUTING, then HASHES; both are control, neither is tunnel data, and they never mix
        for line in [
            "ROUTING:START:1".to_owned(),
            format!("ROUTING:1:1:{r}"),
        ] {
            assert!(ControlReassembler::is_chunked(line.as_bytes()));
            assert_eq!(control.feed(line.as_bytes()), None);
        }
        assert_eq!(control.feed(b"HASHES:START:2"), None);
        assert_eq!(control.feed(format!("HASHES:2:2:{h2}").as_bytes()), None);
        assert_eq!(
            control.feed(b"ROUTING:FINISH:1"),
            Some(ControlMessage::Routing(routing.to_owned()))
        );
        assert_eq!(control.feed(format!("HASHES:1:2:{h1}").as_bytes()), None);
        assert_eq!(control.feed(b"HASHES:FINISH:2"), Some(ControlMessage::Hashes(hashes.to_owned())));
        // a client that never sees HASHES: (any stock server) builds nothing for it
        let mut quiet = ControlReassembler::new();
        assert_eq!(quiet.feed(b"ROUTING:START:1"), None);
        assert!(quiet.hashes.is_none());
        // «С сервера»: TURNLOGINS is control and chunked as HASHES; TUNCONF / TUNWORKERS, which start with T too, are not
        let logins = r#"{"v":1,"groups":[[{"u":"u","p":"c","a":["turn:1.2.3.4:3478"],"e":9}]],"streams":10}"#;
        let t = gz_b64(logins);
        assert!(ControlReassembler::is_chunked(b"TURNLOGINS:START:1"));
        assert!(!ControlReassembler::is_chunked(b"TUNCONF:10.8.0.2"));
        assert!(crate::protocol::is_control_response(b"TURNLOGINS:START:1"));
        assert_eq!(control.feed(b"TURNLOGINS:START:1"), None);
        assert_eq!(control.feed(format!("TURNLOGINS:1:1:{t}").as_bytes()), None);
        assert_eq!(control.feed(b"TURNLOGINS:FINISH:1"), Some(ControlMessage::TurnLogins(logins.to_owned())));
        assert!(quiet.turn_logins.is_none());
        assert!(crate::protocol::is_control_response(b"HASHES:START:1"));
        // S9: NOTICE is control and chunked as HASHES; the whole set comes as one message, and its answers are one ack each
        let set = r#"{"version":1,"notices":[{"id":"m1","rev":3,"text":"Работы\nв субботу","created_at":1,"expires_in":60}]}"#;
        let n = gz_b64(set);
        assert!(ControlReassembler::is_chunked(b"NOTICE:START:1"));
        assert!(!ControlReassembler::is_chunked(&[0x4e, 0x00, 0x00, 0x54]), "an IPv4 header with options is tunnel data");
        assert!(crate::protocol::is_control_response(b"NOTICE:START:1"));
        assert_eq!(control.feed(b"NOTICE:START:1"), None);
        assert_eq!(control.feed(format!("NOTICE:1:1:{n}").as_bytes()), None);
        let message = control.feed(b"NOTICE:FINISH:1").unwrap();
        assert_eq!(message, ControlMessage::Notices(set.to_owned()));
        assert_eq!(message.answers(), ["NOTICEACK:m1:3"]);
        assert!(ControlMessage::Hashes(hashes.to_owned()).answers().is_empty(), "only a set of messages is answered");
        assert!(quiet.notices.is_none());
        // card p3-networks: NETWORKS is control too, and one line whole: the newest is what counts, whatever was lost before it
        for networks in [r#"{"from":"10.66.67.0/24","to":["192.168.1.0/24"],"version":1}"#, r#"{"from":"10.66.67.0/24","to":[],"version":1}"#] {
            let line = format!("NETWORKS:{networks}");
            assert!(ControlReassembler::is_chunked(line.as_bytes()) && crate::protocol::is_control_response(line.as_bytes()));
            let message = control.feed(line.as_bytes()).expect("whole");
            assert_eq!(message, ControlMessage::Networks(networks.to_owned()));
            assert!(message.answers().is_empty());
            let events = crate::events::Events::new(true);
            events.control(message);
            assert_eq!(events.captured(), [("NETWORKS".to_owned(), serde_json::json!({"networks": networks}).to_string())]);
        }
        assert_eq!(control.feed(b"NETWORKS:\xff"), None);
        // the event the app reads carries the set as the server wrote it
        let events = crate::events::Events::new(true);
        events.control(message);
        assert_eq!(events.captured(), [("NOTICES".to_owned(), serde_json::json!({"notices": set}).to_string())]);
    }

    /// Card p3-controls-app: the server says its rule and settings on the stream of worker ≤ 1, so the end of that one is said.
    #[test]
    fn the_end_of_the_first_stream_is_said_and_of_no_other() {
        let (stats, events) = (Arc::new(Stats::default()), crate::events::Events::new(true));
        let first = ActiveConnection::new(stats.clone(), events.clone(), 1);
        let other = ActiveConnection::new(stats.clone(), events.clone(), 2);
        drop(first);
        assert_eq!(events.captured(), [("DOWN".to_owned(), serde_json::json!({"worker": 1}).to_string())]);
        drop(other);
        let said: Vec<String> = events.captured().into_iter().map(|(kind, _)| kind).collect();
        assert_eq!(said, ["DOWN", "ACTIVE_ZERO"]);
    }

    #[test]
    fn config_request_announces_h1() {
        // the capability is field 6, after the six fields every 2.5 server reads (fields 0-5)
        let request = crate::protocol::config_request("9000", "pw", 7, "salt", 1, None, None);
        let fields: Vec<&str> = request.strip_prefix("GETCONF:").unwrap().split('|').collect();
        assert_eq!(fields.len(), 7);
        assert_eq!(fields[6], "caps=h1,c1,r1,i1");
    }

    #[test]
    fn test_routing_reassembler_corrupted_payload() {
        let mut reassembler = RoutingReassembler::new();
        assert_eq!(reassembler.feed(b"ROUTING:START:1"), None);
        assert_eq!(reassembler.feed(b"ROUTING:1:1:not-valid-base64-!!!"), None);
        assert_eq!(reassembler.feed(b"ROUTING:FINISH:1"), None);
        // it is no whole set: the session asks for it again (card p3-core-words)
        let mut control = ControlReassembler::new();
        for line in ["ROUTING:START:1", "ROUTING:1:1:not-valid-base64-!!!"] {
            assert_eq!(control.feed(line.as_bytes()), None);
            assert_eq!(control.missing().collect::<Vec<_>>().len(), 1);
        }
        assert_eq!(control.feed(b"ROUTING:FINISH:1"), None);
        assert_eq!(control.missing().collect::<Vec<_>>(), [Missing { kind: "ROUTING", came: 0, of: 0, broken: Some(20) }]);
    }

    /// Card p3-core-words: a piece lost on the way — the set is asked for again once nothing more comes, the pieces of the
    /// answers join, and one that never comes whole is said to be lost, once, within the app's 30 s.
    #[tokio::test(start_paused = true)]
    async fn a_set_with_a_lost_piece_is_asked_for_again_and_joined() {
        use base64::Engine;
        let rule = r#"{"forced":true}"#;
        let whole = base64::engine::general_purpose::STANDARD.encode(rule);
        let (first, second) = whole.split_at(8);
        let part = |came| Missing { kind: "ROUTING", came, of: 2, broken: None };
        let began = tokio::time::Instant::now();
        let mut control = ControlReassembler::new();
        let mut late = Late::default();
        late.seen(&control);
        assert!(late.due().is_none(), "nothing came: nothing waits");
        for line in ["ROUTING:START:2".to_owned(), format!("ROUTING:1:2:{first}"), "ROUTING:FINISH:2".into()] {
            tokio::time::advance(Duration::from_millis(100)).await;
            assert_eq!(control.feed(line.as_bytes()), None);
            late.seen(&control);
        }
        assert_eq!(late.due(), Some(began + Duration::from_millis(300) + QUIET), "counted from the last piece");
        tokio::time::advance(QUIET).await;
        assert_eq!(late.act(&mut control), LateStep::AskAgain(vec![part(1)]));
        // the second answer loses the other piece
        assert_eq!(control.feed(b"ROUTING:START:2"), None);
        assert_eq!(control.feed(format!("ROUTING:2:2:{second}").as_bytes()), Some(ControlMessage::Routing(rule.into())));
        late.seen(&control);
        assert!(late.due().is_none());
        // the rest of that answer begins no new wait
        assert_eq!(control.feed(b"ROUTING:FINISH:2"), None);
        late.seen(&control);
        assert!(late.due().is_none());

        // no answer brings the missing piece
        let began = tokio::time::Instant::now();
        let (mut control, mut late) = (ControlReassembler::new(), Late::default());
        control.feed(b"ROUTING:START:2");
        late.seen(&control);
        let mut steps = Vec::new();
        while let Some(at) = late.due() {
            tokio::time::advance(at.saturating_duration_since(tokio::time::Instant::now())).await;
            steps.push((began.elapsed(), late.act(&mut control)));
        }
        let asked = |n: u32| (QUIET * n, LateStep::AskAgain(vec![part(0)]));
        assert_eq!(steps, [asked(1), asked(2), asked(3), (SAY, LateStep::Unread(vec![part(0)]))]);
        assert!(SAY < Duration::from_secs(30));
    }

    /// Card p3-core-words (the review's 2): a rule lost with all its pieces is asked for and said to be lost where the connect
    /// line said that it follows; one that said none, or an older server's, waits for nothing.
    #[tokio::test(start_paused = true)]
    async fn a_rule_lost_with_all_its_pieces_is_missing_where_the_connect_line_said_it() {
        const LINE: &str = "10.66.67.2:1.1.1.1:0:stream-v1:workers=20:keep-v1:call-v1:rtp-v1:ice-v1";
        let none = |kind| Missing { kind, came: 0, of: 0, broken: None };
        let missing = |control: &ControlReassembler| control.missing().collect::<Vec<_>>();
        let mut control = ControlReassembler::new();
        control.announced(LINE);
        assert_eq!(missing(&control), [], "an older server");
        control.announced(&format!("{LINE}:says-set"));
        assert_eq!(missing(&control), [none("HASHES")]);
        control.announced(&format!("{LINE}:says-set:says-rule"));
        assert_eq!(missing(&control), [none("ROUTING"), none("HASHES")]);
        assert_eq!(connect_line_words(&format!("{LINE}:says-set:says-rule")), Some((true, true, true)));
        // the app gets every stream's line alike, so the run says it once (main.rs passes on a line that differs)
        for says in ["", ":says-set", ":says-set:says-rule"] {
            assert_eq!(without_says(&format!("{LINE}{says}")), LINE);
        }

        let mut late = Late::default();
        late.seen(&control);
        let mut steps = Vec::new();
        while let Some(at) = late.due() {
            tokio::time::advance(at.saturating_duration_since(tokio::time::Instant::now())).await;
            steps.push(late.act(&mut control));
        }
        let both = || vec![none("ROUTING"), none("HASHES")];
        assert_eq!(steps, [LateStep::AskAgain(both()), LateStep::AskAgain(both()), LateStep::AskAgain(both()), LateStep::Unread(both())]);

        // taken away on the server between two answers: what came of it is not waited for
        control.feed(b"ROUTING:START:2");
        control.announced(&format!("{LINE}:says-set"));
        assert_eq!(missing(&control), [none("HASHES")]);
    }

    /// Card p3-core-words (the review's 1): each answer's messages say the time they have left, so no two are the same: a lost
    /// piece is asked for and the next whole answer is read; with none whole the asks end.
    #[tokio::test(start_paused = true)]
    async fn messages_with_a_lost_piece_are_read_from_one_answer() {
        use base64::Engine;
        use std::io::Write;
        fn answer(left: u64) -> Vec<String> {
            let text = |n: u64| -> String {
                let mut state = n + 1;
                let mut next = || {
                    state = state.wrapping_mul(6_364_136_223_846_793_005).wrapping_add(1);
                    char::from(35 + ((state >> 40) % 56) as u8)
                };
                (0..1_500).map(|_| next()).collect()
            };
            let notices: Vec<_> = (0..3).map(|n| serde_json::json!({"id": n.to_string(), "text": text(n), "expires_in": left})).collect();
            let mut gz = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::default());
            gz.write_all(serde_json::json!({"notices": notices}).to_string().as_bytes()).unwrap();
            let encoded = base64::engine::general_purpose::STANDARD.encode(gz.finish().unwrap());
            let n = encoded.len().div_ceil(650);
            let mut lines = vec![format!("NOTICE:START:{n}")];
            lines.extend(encoded.as_bytes().chunks(650).enumerate().map(|(i, piece)| format!("NOTICE:{}:{n}:{}", i + 1, std::str::from_utf8(piece).unwrap())));
            lines.push(format!("NOTICE:FINISH:{n}"));
            lines
        }
        let pieces = answer(86_400).len() - 2;
        assert!(pieces > 3, "{pieces}");
        for lost in 1..=pieces {
            for every in [false, true] {
                let began = tokio::time::Instant::now();
                let (mut control, mut late) = (ControlReassembler::new(), Late::default());
                let (mut asks, mut read, mut unread, mut left) = (0, 0, 0, 86_400);
                // the two copies of a start fall in two seconds, and each lacks a piece of its own (or the one that never comes)
                for skip in [lost, if every { lost } else { lost % pieces + 1 }] {
                    left -= 1;
                    for (_, line) in answer(left).iter().enumerate().filter(|(i, _)| *i != skip) {
                        read += usize::from(control.feed(line.as_bytes()).is_some());
                        late.seen(&control);
                    }
                }
                while let Some(at) = late.due() {
                    tokio::time::advance(at.saturating_duration_since(tokio::time::Instant::now())).await;
                    match late.act(&mut control) {
                        LateStep::AskAgain(_) => {
                            (asks, left) = (asks + 1, left - 2);
                            // the answer's connect line and settings come ahead of its messages
                            late.seen(&control);
                            for (_, line) in answer(left).iter().enumerate().filter(|(i, _)| !every || *i != lost) {
                                read += usize::from(control.feed(line.as_bytes()).is_some());
                                late.seen(&control);
                            }
                        }
                        LateStep::Unread(_) => unread += 1,
                        LateStep::Nothing => {}
                    }
                    assert!(began.elapsed() <= SAY, "piece {lost}: it goes on after {:?}", began.elapsed());
                }
                // a piece that is the same in both answers joins: read with no ask
                let told = format!("piece {lost}, lost every time: {every}, asks {asks}");
                assert_eq!((read, unread), if every { (0, 1) } else { (1, 0) }, "{told}");
                assert!(if every { asks == ASKS } else { asks <= 1 }, "{told}");
            }
        }
    }

    #[test]
    fn test_wrap_key_derivation_isolation() {
        let key_device = crate::wrap::derive_wrap_key("device-unique-1234").unwrap();
        let key_client = crate::wrap::derive_wrap_key("client99").unwrap();
        assert_ne!(key_device, key_client);
        assert_ne!(key_device, [0u8; 32]);
        assert_ne!(key_client, [0u8; 32]);
        let key_client_again = crate::wrap::derive_wrap_key("client99").unwrap();
        assert_eq!(key_client, key_client_again);
    }

    #[test]
    fn test_early_tunconf_parsing() {
        let raw = b"TUNCONF:10.66.67.2:1.1.1.1:stream-v2";
        let parsed = crate::protocol::parse_config_response(raw).unwrap();
        match parsed {
            crate::protocol::ConfigResponse::Config(val) => {
                assert!(val.starts_with("TUNCONF:10.66.67.2"));
                assert!(val.ends_with(":stream-v2"));
            }
            _ => panic!("expected Config"),
        }
    }
}
