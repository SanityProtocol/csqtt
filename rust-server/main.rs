#![recursion_limit = "256"]
#![allow(linker_messages)]

#[cfg(target_os = "linux")]
#[global_allocator]
static GLOBAL_ALLOCATOR: snmalloc_rs::SnMalloc = snmalloc_rs::SnMalloc;

pub const fn allocator_name() -> &'static str {
    #[cfg(target_os = "linux")]
    {
        "snmalloc"
    }
    #[cfg(not(target_os = "linux"))]
    {
        "system"
    }
}

pub(crate) fn collect_allocator_thread_heap() -> bool {
    false
}

#[path = "../shared/call_shape.rs"]
mod call_shape;
#[path = "../shared/ice.rs"]
mod ice;
#[path = "../shared/rtp_shape.rs"]
mod rtp_shape;
mod dataplane;
#[path = "../shared/dion.rs"]
mod dion;
mod dion_server;
#[path = "../shared/dtls.rs"]
pub mod dtls;
#[path = "../shared/ip_fragments.rs"]
mod ip_fragments;
mod model;
#[path = "../shared/mss_clamp.rs"]
mod mss_clamp;
mod net_setup;
mod networks;
mod owner_controls;
mod packet;
mod panel_cert;
mod path_probe;
mod protocol;
mod proxy_route;
mod swgpanel;
mod swgpanel_desired;
mod teams_links;
mod tokio_io;
mod tproxy;
mod tun_device;
mod dns_listener;
#[path = "../shared/dns_question.rs"]
mod dns_question;
#[path = "../shared/turn_logins.rs"]
mod turn_logins;
#[path = "../shared/vk_calls.rs"]
mod vk_calls;
mod vk_http;
mod vk_server;
#[path = "../shared/vk_teams.rs"]
mod vk_teams;
#[path = "../shared/vk_web.rs"]
mod vk_web;
mod watchdog;
mod web_panel;
#[path = "../shared/wire_protocol.rs"]
mod wire_protocol;

const WIRE_PROTOCOL_REVISION: &str = "CSQTT-WIRE-3";
const VERSION_LINE: &str = concat!(env!("CARGO_PKG_VERSION"), " CSQTT-WIRE-3");

use anyhow::{Context, Result, bail};
use clap::Parser;
use dashmap::DashMap;
use model::{
    DEFAULT_AUTO_RESTART_INTERVAL_HOURS, Database, DatabasePersistence, load_database, now,
    random_password, save_database,
};
use protocol::Session;
use std::{
    io::Read,
    net::SocketAddr,
    sync::{
        Arc,
        atomic::{AtomicBool, AtomicU64, Ordering},
    },
    time::Duration,
};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    sync::RwLock,
};

#[derive(Parser, Debug)]
// S6 / M-12: `csqtt --version` prints `csqtt <version> CSQTT-WIRE-3`, the staged binary's self-test (deploy v3)
#[command(name = "csqtt", version = VERSION_LINE, about = "Сервер и консоль управления CSQTT")]
struct Args {
    #[arg(long, hide = true)]
    protocol_revision: bool,

    #[arg(long, default_value = "0.0.0.0:46000", help = "UDP-адрес сервера")]
    listen: SocketAddr,

    #[arg(long, default_value_t = 46002, help = "HTTPS-порт веб-панели")]
    web_port: u16,

    // D22 / M-17: 127.0.0.1 serves the panel only to a reverse proxy on the same host (amurcanov #32)
    #[arg(long, default_value = "0.0.0.0", help = "Адрес веб-панели (127.0.0.1 — только для своего прокси на этом сервере; для HTTP-прокси, который пишет X-Forwarded-For, задайте CSQTT_TRUST_XFF=1)")]
    web_bind: std::net::IpAddr,

    #[arg(long, default_value = "/etc/csqtt", help = "Каталог конфигурации")]
    config_dir: std::path::PathBuf,

    #[arg(
        long,
        env = "CSQTT_MAIN_PASSWORD",
        default_value = "",
        help = "Основной пароль CSQTT"
    )]
    password: String,

    #[arg(
        long,
        env = "CSQTT_WEB_USER",
        default_value = "admin",
        help = "Логин веб-панели"
    )]
    web_user: String,

    #[arg(
        long,
        env = "CSQTT_WEB_PASS",
        default_value = "",
        help = "Пароль веб-панели"
    )]
    web_pass: String,

    #[arg(
        long,
        env = "CSQTT_PUBLIC_IP",
        default_value = "",
        help = "Внешний адрес сервера для клиентских ссылок: IP-адрес или домен"
    )]
    public_ip: String,

    #[arg(
        long,
        env = "CSQTT_DNS",
        help = "Один или два DNS IPv4-адреса через запятую"
    )]
    dns: Option<String>,

    #[arg(
        long,
        env = "CSQTT_WEB_SECRET_PATH",
        default_value = "",
        help = "Секретный префикс пути к веб-панели"
    )]
    web_secret_path: String,

    #[arg(
        long,
        env = "CSQTT_SECURE_COOKIE",
        default_value_t = false,
        help = "Выдавать cookie только по HTTPS"
    )]
    secure_cookie: bool,

    #[arg(long, help = "Запустить службу CSQTT")]
    start: bool,

    #[arg(long, help = "Остановить службу CSQTT")]
    stop: bool,

    #[arg(long, help = "Перезапустить службу CSQTT")]
    restart: bool,

    #[arg(long, short = 'd', help = "Открыть DPI-монитор")]
    dpi: bool,

    #[arg(long, hide = true)]
    tproxy_child: bool,

    #[arg(long, hide = true)]
    tproxy_port: Option<u16>,

    #[arg(long, hide = true)]
    tproxy_status: Option<std::path::PathBuf>,

    #[arg(
        long,
        short = 's',
        default_value_t = 0,
        help = "Число последних DPI-записей"
    )]
    samples: usize,

    // ── swg-panel integration flags (all optional; absent → stock csqtt behaviour) ──
    #[arg(long, help = "swg-panel: TUN interface name for multi-instance (stock: csqtt1)")]
    iface: Option<String>,
    #[arg(
        long = "tun-addr",
        help = "swg-panel: TUN gateway CIDR /24, e.g. 10.66.68.1/24 (stock: 10.66.67.1/24)"
    )]
    tun_addr: Option<String>,
    #[arg(
        long = "no-nat",
        default_value_t = false,
        help = "swg-panel: the node owns forwarding, NAT and the firewall — set no host sysctls and install no FORWARD/MASQUERADE rules"
    )]
    no_nat: bool,
    #[arg(
        long = "no-web",
        default_value_t = false,
        help = "swg-panel: run headless — no web admin panel (it binds 0.0.0.0), no TLS cert, and no DPI/syscalls monitor sockets; the panel owns all state via --desired"
    )]
    headless: bool,
    #[arg(
        long,
        help = "swg-panel: declarative desired-passwords JSON, panel-owned (SIGHUP/mtime reload, no restart)"
    )]
    desired: Option<std::path::PathBuf>,
    #[arg(
        long = "max-passwords",
        help = "swg-panel: accepted but inert since 2.5 (no password cap; the address pool bounds it); kept so installed units keep starting"
    )]
    max_passwords: Option<usize>,
    #[arg(
        long,
        help = "this server's name on the host (stock: csqtt) — its systemd unit, netfilter tags, local-proxy table/mark and session cookie; a second server next to a stock one runs as e.g. csqtt25"
    )]
    instance: Option<String>,
    #[arg(
        long = "instance-slot",
        help = "S4: the row of per-instance values (policy table, fwmark, TPROXY ports) a named instance takes, 1-7 (default 1, 2.5.3's side-instance values); the deployer picks a free one"
    )]
    instance_slot: Option<usize>,
    #[arg(
        long = "host-tuning",
        value_enum,
        default_value_t = swgpanel::HostTuning::Auto,
        help = "S5: auto = forwarding, rp_filter, fq/bbr and the TCP knobs host-wide (2.5.3's set without IPv6 forwarding); off = only this server's own TUN. --no-nat implies off"
    )]
    host_tuning: swgpanel::HostTuning,

    // P2 (deploy v3's read-back): print the main password of the store in this directory as one marker line, then exit. The
    // deploy points it only at a private copy it took of a store, so loading may migrate or repair the copy, never a server's
    // own; it reads a 2.5 store, a 2.1 one and 2.0.0's passwords.json alike, with no sqlite3 or python3 on the box.
    #[arg(long = "read-store", hide = true)]
    read_store: Option<std::path::PathBuf>,

    // Card p3-backup: make the store of a new server from the copy its install left in --config-dir (web_panel/backup.rs), then
    // exit. Before anything runs there; the other flags are the ones the server will be started with.
    #[arg(long = "restore-in", hide = true)]
    restore_in: bool,

    // Card p3-own-cert (panel_cert.rs): the panel's certificate from the owner's own files. The first says whether the panel
    // could use a pair; the second puts in place the pair a state dir names. Both touch no running server.
    #[arg(long = "check-cert", hide = true, num_args = 3, value_names = ["CERT", "KEY", "HOST"])]
    check_cert: Option<Vec<String>>,
    #[arg(long = "take-cert", hide = true)]
    take_cert: Option<std::path::PathBuf>,
}

/// A field of deploy v3's line protocol (deploy-bundle/lib/marker.sh).
fn marker_field(text: &str) -> String {
    text.replace('%', "%25").replace('|', "%7C").replace('\r', "%0D").replace('\n', "%0A")
}

/// `--read-store`'s report in deploy v3's line protocol (deploy-bundle/lib/marker.sh): the main password, escaped like every
/// marker field, the server's «Звонки VK» (`own` | `hashes`), its main call provider (`vk` | `dion`, card p3-dion: the
/// deploy's new profile takes it as the link's `prov`; a bundle before the card greps the lines it knows), then the end line. A directory with no store is an error (no end line, a non-zero exit), never an empty
/// password that would read like a server's.
fn read_store_report(dir: &std::path::Path) -> Result<String> {
    if !model::holds_store(dir) {
        bail!("no csqtt store in {}", dir.display());
    }
    let db = load_database(dir)?;
    let password = marker_field(&db.main_password);
    // «Звонки VK» of the server (plan VK-ACCOUNT-ENTRY §4a.5): the deploy's profile takes the server's way from it
    Ok(format!("CSQTT_RB|main_password|{password}\nCSQTT_RB|vk_calls|{}\nCSQTT_RB|prov|{}\nCSQTT_END|1\n", db.vk_calls(), db.prov()))
}

#[derive(Debug, Default, serde::Deserialize)]
struct DeployOverrides {
    #[serde(default)]
    main_password: String,
}

fn normalize_dns(value: &str) -> Result<String> {
    let addresses: Vec<_> = value
        .split(',')
        .map(str::trim)
        .filter(|part| !part.is_empty())
        .collect();
    if addresses.is_empty() || addresses.len() > 2 {
        bail!("DNS must contain one or two IPv4 addresses");
    }
    for address in &addresses {
        address
            .parse::<std::net::Ipv4Addr>()
            .with_context(|| format!("invalid DNS IPv4 address: {address}"))?;
    }
    Ok(addresses.join(","))
}

fn is_public_ipv4(ip: std::net::Ipv4Addr) -> bool {
    !ip.is_unspecified() && !ip.is_loopback() && !ip.is_private()
}

async fn detect_public_ipv4() -> Option<String> {
    if let Ok(output) = tokio::process::Command::new("ip")
        .args(["-4", "route", "get", "77.88.8.8"])
        .output()
        .await
        && output.status.success()
    {
        let text = String::from_utf8_lossy(&output.stdout);
        let words: Vec<&str> = text.split_whitespace().collect();
        for i in 0..words.len().saturating_sub(1) {
            if words[i] == "src"
                && let Ok(ip) = words[i + 1].parse::<std::net::Ipv4Addr>()
                && is_public_ipv4(ip)
            {
                return Some(ip.to_string());
            }
        }
    }
    if let Ok(output) = tokio::process::Command::new("ip")
        .args(["-4", "-o", "addr", "show", "scope", "global"])
        .output()
        .await
        && output.status.success()
    {
        let text = String::from_utf8_lossy(&output.stdout);
        for line in text.lines() {
            let words: Vec<&str> = line.split_whitespace().collect();
            if let Some(pos) = words.iter().position(|&w| w == "inet")
                && let Some(cidr) = words.get(pos + 1)
                && let Some(addr) = cidr.split('/').next()
                && let Ok(ip) = addr.parse::<std::net::Ipv4Addr>()
                && is_public_ipv4(ip)
            {
                return Some(ip.to_string());
            }
        }
    }
    if let Ok(output) = tokio::process::Command::new("curl")
        .args([
            "-4",
            "-fsS",
            "--connect-timeout",
            "3",
            "--max-time",
            "5",
            "https://api.ipify.org",
        ])
        .output()
        .await
        && output.status.success()
    {
        let text = String::from_utf8_lossy(&output.stdout).trim().to_string();
        if let Ok(ip) = text.parse::<std::net::Ipv4Addr>()
            && is_public_ipv4(ip)
        {
            return Some(text);
        }
    }
    for host in ["api.ipify.org", "ipv4.icanhazip.com"] {
        if let Ok(Ok(mut stream)) = tokio::time::timeout(
            Duration::from_secs(3),
            tokio::net::TcpStream::connect((host, 80)),
        )
        .await
        {
            let req = format!(
                "GET / HTTP/1.1\r\nHost: {host}\r\nUser-Agent: curl/7.88.1\r\nConnection: close\r\n\r\n"
            );
            if stream.write_all(req.as_bytes()).await.is_ok() {
                let mut buf = Vec::new();
                if stream.read_to_end(&mut buf).await.is_ok() {
                    let text = String::from_utf8_lossy(&buf);
                    if let Some(body) = text.split("\r\n\r\n").nth(1) {
                        let ip_str = body.trim();
                        if let Ok(ip) = ip_str.parse::<std::net::Ipv4Addr>()
                            && is_public_ipv4(ip)
                        {
                            return Some(ip_str.to_string());
                        }
                    }
                }
            }
        }
    }
    None
}

pub struct App {
    pub db: RwLock<Database>,
    pub db_persistence: DatabasePersistence,
    pub dns: RwLock<String>,
    pub startup_main_password: String,
    pub config_dir: std::path::PathBuf,
    pub listen: SocketAddr,
    pub web_port: u16,
    pub web_bind: std::net::IpAddr,
    pub web_user: String,
    pub web_pass: String,
    pub web_secret_path: String,
    pub public_ip: Arc<RwLock<String>>,
    /// `--public-ip` / CSQTT_PUBLIC_IP as the server was started with it (empty: none; `public_ip` then holds what was
    /// detected). A configured address is what client links name, whatever address the panel was opened at
    /// (web_panel::client_host).
    pub configured_public_ip: String,
    pub secure_cookie: bool,
    pub sessions: DashMap<u64, Arc<Session>>,
    pub password_epochs: DashMap<String, Arc<protocol::PasswordEpochSlot>>,
    pub web_sessions: DashMap<String, i64>,
    pub login_limits: DashMap<String, (u32, i64)>,
    pub web_auth_admission: std::sync::Mutex<()>,
    pub ended_traffic: Arc<protocol::EndedTraffic>,
    pub bytes_from_client: Arc<AtomicU64>,
    pub bytes_to_client: Arc<AtomicU64>,
    pub total_connections: AtomicU64,
    pub cpu_percent: AtomicU64,
    pub cpu_cores: AtomicU64,
    pub started: i64,
    pub derived_keys: DashMap<String, [u8; 32]>,
    pub logs: std::sync::Mutex<std::collections::VecDeque<String>>,
    pub logging_active: std::sync::atomic::AtomicBool,
    pub stream_debug_active: Arc<AtomicBool>,
    /// Card p3-ice-in-channel (plan §3b.2): «Только приложения с проверкой» as the dataplane reads it each tick — set from the store at
    /// start and by its one writer after the store has it (the panel standalone, desired.json under `--desired`)
    pub ice_lock: Arc<AtomicBool>,
    /// Card p3-server-panel-fixes: «Без WRAP» (WRAP refused), the same way
    pub dtls_only: Arc<AtomicBool>,
    /// Card p3-ice-in-channel: addresses no key could be tied to since the server started (the dataplane counts them)
    pub ice_unknown: Arc<AtomicU64>,
    pub log_file_path: std::path::PathBuf,
    pub proxy_route: RwLock<Option<Arc<proxy_route::ProxyRoute>>>,
    pub proxy_operation: tokio::sync::Mutex<()>,
    pub proxy_trigger: tokio::sync::Notify,
    pub proxy_port_listening: std::sync::atomic::AtomicBool,
    pub proxy_health_error: std::sync::RwLock<Option<String>>,
    pub memory_trim_gate: tokio::sync::Mutex<()>,
    pub memory_trim_count: AtomicU64,
    pub memory_trim_last_unix: AtomicU64,
    pub auto_restart_interval_tx: tokio::sync::watch::Sender<u8>,
    pub restart_pending: AtomicBool,
    pub(crate) dataplane:
        std::sync::OnceLock<dataplane::DataplaneHandle<protocol::ProtocolCommand>>,
    /// «С сервера»: the server's VK account and the TURN logins it hands out (vk_server.rs)
    pub vk: vk_server::VkServer,
    /// Card p3-networks: the home networks behind its clients that are routers
    pub networks: Arc<networks::Networks>,
}

#[inline]
pub fn lock_unpoison<T>(mutex: &std::sync::Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

#[inline]
pub fn read_unpoison<T>(lock: &std::sync::RwLock<T>) -> std::sync::RwLockReadGuard<'_, T> {
    lock.read()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

#[inline]
pub fn write_unpoison<T>(lock: &std::sync::RwLock<T>) -> std::sync::RwLockWriteGuard<'_, T> {
    lock.write()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

pub async fn trim_memory(app: &Arc<App>) -> Result<bool> {
    let _trim_guard = app.memory_trim_gate.lock().await;
    let allocator_collected = protocol::compact_memory(app).await?;
    app.memory_trim_count.fetch_add(1, Ordering::Relaxed);
    app.memory_trim_last_unix
        .store(now().max(0) as u64, Ordering::Relaxed);
    Ok(allocator_collected)
}

fn schedule_proxy_shutdown_compaction(app: &Arc<App>) {
    let app = app.clone();
    tokio::spawn(async move {
        tokio::time::sleep(Duration::from_secs(3)).await;
        if app.proxy_route.read().await.is_none() {
            let _ = trim_memory(&app).await;
        }
    });
}

pub(crate) const MAX_LOG_RECORD_BYTES: usize = 2_048;
pub(crate) const LOG_RING_CAPACITY: usize = 600;
const LOG_TRUNCATION_SUFFIX: &str = "...[truncated]";

fn utf8_prefix(value: &str, max_bytes: usize) -> &str {
    let mut end = value.len().min(max_bytes);
    while end > 0 && !value.is_char_boundary(end) {
        end -= 1;
    }
    &value[..end]
}

fn append_utf8_prefix(target: &mut String, value: &str) {
    let remaining = MAX_LOG_RECORD_BYTES.saturating_sub(target.len());
    target.push_str(utf8_prefix(value, remaining));
}

fn format_log_record(time_str: &str, level: &str, msg: &str) -> String {
    let mut formatted = String::with_capacity(MAX_LOG_RECORD_BYTES);
    append_utf8_prefix(&mut formatted, "[");
    append_utf8_prefix(&mut formatted, time_str);
    append_utf8_prefix(&mut formatted, "] [");
    append_utf8_prefix(&mut formatted, level);
    append_utf8_prefix(&mut formatted, "] ");

    let remaining = MAX_LOG_RECORD_BYTES.saturating_sub(formatted.len());
    if msg.len() <= remaining {
        formatted.push_str(msg);
    } else if remaining > LOG_TRUNCATION_SUFFIX.len() {
        formatted.push_str(utf8_prefix(msg, remaining - LOG_TRUNCATION_SUFFIX.len()));
        formatted.push_str(LOG_TRUNCATION_SUFFIX);
    } else {
        formatted.push_str(utf8_prefix(msg, remaining));
    }

    debug_assert!(formatted.len() <= MAX_LOG_RECORD_BYTES);
    formatted
}

fn enqueue_log_write(path: std::path::PathBuf, line: String) {
    static SENDER: std::sync::OnceLock<std::sync::mpsc::SyncSender<(std::path::PathBuf, String)>> =
        std::sync::OnceLock::new();
    let sender = SENDER.get_or_init(|| {
        let (sender, receiver) = std::sync::mpsc::sync_channel(512);
        let _ = std::thread::Builder::new()
            .name("csqtt-log-writer".to_owned())
            .spawn(move || {
                while let Ok((path, line)) = receiver.recv() {
                    use std::io::Write;
                    if let Ok(metadata) = std::fs::metadata(&path)
                        && metadata.len() > 8 * 1024 * 1024
                    {
                        let _ = std::fs::remove_file(&path);
                    }
                    if let Ok(mut file) = std::fs::OpenOptions::new()
                        .create(true)
                        .append(true)
                        .open(&path)
                    {
                        let _ = writeln!(file, "{line}");
                    }
                }
            });
        sender
    });
    let _ = sender.try_send((path, line));
}

pub fn log_event(app: &Arc<App>, level: &str, _module: &str, msg: &str) {
    if !app.logging_active.load(Ordering::Relaxed) {
        return;
    }
    let time_str = chrono::Local::now().format("%d %b %y %H:%M").to_string();
    let formatted = format_log_record(&time_str, level, msg);

    eprintln!("{}", formatted);

    let mut logs = lock_unpoison(&app.logs);
    logs.push_back(formatted.clone());
    if logs.len() > LOG_RING_CAPACITY {
        logs.pop_front();
    }
    drop(logs);

    let path = app.log_file_path.clone();
    enqueue_log_write(path, formatted);
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct CpuSnapshot {
    total: u64,
    process: u64,
    cores: u64,
}

fn parse_cpu_total(line: &str) -> Option<u64> {
    let mut values = line.split_whitespace().skip(1);
    let mut total = 0_u64;
    for _ in 0..4 {
        total = total.checked_add(values.next()?.parse().ok()?)?;
    }
    for value in values {
        total = total.checked_add(value.parse().ok()?)?;
    }
    Some(total)
}

fn parse_host_cpu(stat: &str) -> Option<(u64, u64)> {
    let aggregate = stat.lines().next()?;
    if !aggregate.starts_with("cpu ") {
        return None;
    }
    let total = parse_cpu_total(aggregate)?;
    let cores = stat
        .lines()
        .skip(1)
        .filter(|line| {
            line.strip_prefix("cpu")
                .and_then(|suffix| suffix.split_whitespace().next())
                .is_some_and(|cpu| !cpu.is_empty() && cpu.bytes().all(|byte| byte.is_ascii_digit()))
        })
        .count()
        .max(1) as u64;
    Some((total, cores))
}

fn parse_process_cpu(stat: &str) -> Option<u64> {
    let mut fields = stat.get(stat.rfind(')')? + 1..)?.split_whitespace();
    let user: u64 = fields.nth(11)?.parse().ok()?;
    let system: u64 = fields.next()?.parse().ok()?;
    Some(user.saturating_add(system))
}

fn read_proc_text<'a>(path: &str, buffer: &'a mut [u8]) -> Option<&'a str> {
    let mut file = std::fs::File::open(path).ok()?;
    let len = file.read(buffer).ok()?;
    std::str::from_utf8(&buffer[..len]).ok()
}

fn cpu_percentage(previous: CpuSnapshot, current: CpuSnapshot) -> Option<u64> {
    let total_delta = current.total.checked_sub(previous.total)?;
    if total_delta == 0 {
        return None;
    }
    let process_delta = current.process.saturating_sub(previous.process);
    let process =
        (process_delta as f64 * current.cores as f64 * 100.0 / total_delta as f64).round() as u64;
    Some(process.min(current.cores.saturating_mul(100)))
}

async fn cpu_loop(app: Arc<App>) {
    let mut timer = tokio::time::interval(Duration::from_secs(1));
    let mut previous = None;
    let mut host_stat_buffer = [0_u8; 8192];
    let mut process_stat_buffer = [0_u8; 1024];
    loop {
        timer.tick().await;
        model::refresh_cached_now();
        protocol::refresh_monotonic_millis();
        watchdog::beat_main();
        if let (Some(host_stat), Some(process_stat)) = (
            read_proc_text("/proc/stat", &mut host_stat_buffer),
            read_proc_text("/proc/self/stat", &mut process_stat_buffer),
        ) && let Some((total, cores)) = parse_host_cpu(host_stat)
            && let Some(process) = parse_process_cpu(process_stat)
        {
            let current = CpuSnapshot {
                total,
                process,
                cores,
            };
            if let Some(previous) = previous
                && let Some(process_percent) = cpu_percentage(previous, current)
            {
                app.cpu_percent.store(process_percent, Ordering::Relaxed);
            }
            app.cpu_cores.store(cores, Ordering::Relaxed);
            previous = Some(current);
        }
    }
}

/// Card p3-ice-in-channel (the review's F2): a start more than this long after the last sign of a build that counts starts
/// the count again — the panel then says from when, so an empty list after a rollback to an older build (which counts
/// nothing) never reads as «no old apps»
const ICE_COUNT_GAP_SECS: i64 = 86_400;

fn ice_counting_starts(db: &mut model::Database, now: i64) {
    if db.ice_count_since == 0 || now.saturating_sub(db.ice_count_seen) > ICE_COUNT_GAP_SECS {
        db.ice_count_since = now;
    }
    db.ice_count_seen = now;
}

/// Once an hour the store says this build is counting (`ice_count_seen`; the start wrote it first).
async fn ice_count_heartbeat(app: Arc<App>) {
    let mut ticker = tokio::time::interval(Duration::from_secs(3_600));
    ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    ticker.tick().await;
    loop {
        ticker.tick().await;
        let mut db = app.db.write().await;
        db.ice_count_seen = now();
        app.db_persistence.submit(db.clone());
    }
}

const PASSWORD_EPOCH_IDLE_TTL_MS: u64 = 60 * 60 * 1_000;
const PASSWORD_EPOCH_SWEEP_INTERVAL: Duration = Duration::from_secs(5 * 60);

async fn password_epoch_sweeper(app: Arc<App>) {
    let mut ticker = tokio::time::interval(PASSWORD_EPOCH_SWEEP_INTERVAL);
    ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    ticker.tick().await;
    loop {
        ticker.tick().await;
        let now_ms = protocol::unix_time_ms();
        let candidates: Vec<String> = app
            .password_epochs
            .iter()
            .filter(|entry| {
                now_ms.saturating_sub(entry.value().last_used_ms.load(Ordering::Relaxed))
                    >= PASSWORD_EPOCH_IDLE_TTL_MS
            })
            .map(|entry| entry.key().clone())
            .collect();
        for password in candidates {
            app.password_epochs.remove_if(&password, |_, slot| {
                if now_ms.saturating_sub(slot.last_used_ms.load(Ordering::Relaxed))
                    < PASSWORD_EPOCH_IDLE_TTL_MS
                {
                    return false;
                }
                !app.sessions
                    .iter()
                    .any(|session| session.password == password)
            });
        }
        if app.password_epochs.len().saturating_mul(4) < app.password_epochs.capacity() {
            app.password_epochs.shrink_to_fit();
        }
    }
}

async fn shutdown_signal() {
    #[cfg(unix)]
    {
        use tokio::signal::unix::{SignalKind, signal};
        match signal(SignalKind::terminate()) {
            Ok(mut terminate) => {
                tokio::select! {
                    _ = tokio::signal::ctrl_c() => {}
                    _ = terminate.recv() => {}
                }
            }
            Err(error) => {
                eprintln!("[SIGNAL] SIGTERM handler unavailable: {error}");
                let _ = tokio::signal::ctrl_c().await;
            }
        }
    }
    #[cfg(not(unix))]
    {
        let _ = tokio::signal::ctrl_c().await;
    }
}

/// Days the panel's own certificate is valid for: ten years, as `openssl req -x509 -days 3650` (and run.sh's fallback)
/// makes one. Not one year: once the leaf a phone pinned has expired, the app takes any new self-signed one, and nothing
/// renews this one, so a short one would open every pinned phone's subscription refresh to an interceptor.
const PANEL_CERT_DAYS: u64 = 3650;

/// The address the panel's own certificate names: the panel's address as our runs write it («Адрес панели»,
/// CSQTT_PANEL_HOST in the instance's env, the one run.sh's le_keep names too), else the one the box routes out from. Never
/// `--public-ip` («Адрес подключения»): clients dial it, and it may be a forwarder in front of this box, whose address a
/// certificate of this box must not carry (card p3-panel-no-fingerprint, the review's F1).
fn panel_cert_address(panel_host: Option<String>, routed: impl FnOnce() -> Option<std::net::IpAddr>) -> String {
    match panel_host.map(|host| host.trim().to_string()) {
        Some(host) if !host.is_empty() => host,
        _ => routed().map(|ip| ip.to_string()).unwrap_or_default(),
    }
}

/// One DER element: `tag`, the length in its short or long form, `content`.
fn der(tag: u8, content: &[u8]) -> Vec<u8> {
    let mut out = vec![tag];
    match content.len() {
        len @ 0..=0x7f => out.push(len as u8),
        len @ 0x80..=0xff => out.extend([0x81, len as u8]),
        len => out.extend([0x82, (len >> 8) as u8, len as u8]),
    }
    out.extend(content);
    out
}

/// The web panel's self-signed certificate when it has none (card p3-panel-no-fingerprint, O2 of the DPI audit): what
/// `openssl req -x509 -days 3650 -subj /CN=<address> -addext subjectAltName=<address>` makes, as run.sh's le_keep does —
/// subject and issuer `CN=<address>`, ECDSA P-256, valid from now for [`PANEL_CERT_DAYS`], 20 random bytes of serial,
/// and openssl's extensions in openssl's order: the key identifier (SHA-1 of the key), the authority's (the same), a
/// critical CA:TRUE, then the address as the only name. rcgen writes none of its own: its order, and its serial (a hash of
/// the key, which anyone recomputes), would say which tool made the certificate (the reviews' F2 and V1). Never rcgen's
/// default (`CN=rcgen self signed cert`, 1975 to 4096) nor the box's hostname. No address known: `CN=localhost`, no name;
/// an address that is no IP: a DNS name when it is printable ASCII of at most 253 bytes (as rcgen took one before), else
/// the CN alone.
fn panel_self_signed(address: &str) -> anyhow::Result<rcgen::CertifiedKey> {
    let address = address.trim();
    let mut params = rcgen::CertificateParams::new(Vec::<String>::new())?;
    params.distinguished_name = rcgen::DistinguishedName::new();
    params.distinguished_name.push(
        rcgen::DnType::CommonName,
        if address.is_empty() { "localhost" } else { address },
    );
    let since_epoch = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default();
    params.not_before = rcgen::date_time_ymd(1970, 1, 1) + Duration::from_secs(since_epoch.as_secs());
    params.not_after = params.not_before + Duration::from_secs(PANEL_CERT_DAYS * 86_400);
    let mut serial = [0u8; 20];
    aws_lc_rs::rand::fill(&mut serial).map_err(|_| anyhow::anyhow!("no randomness for a certificate serial"))?;
    serial[0] &= 0x7f;
    params.serial_number = Some(rcgen::SerialNumber::from_slice(&serial));
    let key_pair = rcgen::KeyPair::generate()?;
    let key_id = aws_lc_rs::digest::digest(&aws_lc_rs::digest::SHA1_FOR_LEGACY_USE_ONLY, key_pair.public_key_raw());
    let mut basic_constraints =
        rcgen::CustomExtension::from_oid_content(&[2, 5, 29, 19], der(0x30, &der(0x01, &[0xff])));
    basic_constraints.set_criticality(true);
    params.custom_extensions = vec![
        rcgen::CustomExtension::from_oid_content(&[2, 5, 29, 14], der(0x04, key_id.as_ref())),
        rcgen::CustomExtension::from_oid_content(&[2, 5, 29, 35], der(0x30, &der(0x80, key_id.as_ref()))),
        basic_constraints,
    ];
    let name = match address.trim_matches(['[', ']']).parse::<std::net::IpAddr>() {
        Ok(std::net::IpAddr::V4(ip)) => Some(der(0x87, &ip.octets())),
        Ok(std::net::IpAddr::V6(ip)) => Some(der(0x87, &ip.octets())),
        Err(_) if !address.is_empty() && address.len() <= 253 && address.bytes().all(|b| b.is_ascii_graphic()) => {
            Some(der(0x82, address.as_bytes()))
        }
        Err(_) => None,
    };
    if let Some(name) = name {
        params.custom_extensions.push(rcgen::CustomExtension::from_oid_content(&[2, 5, 29, 17], der(0x30, &name)));
    }
    let cert = params.self_signed(&key_pair)?;
    Ok(rcgen::CertifiedKey { cert, key_pair })
}

#[cfg(unix)]
async fn web_tls_reload_loop(
    tls_config: axum_server::tls_rustls::RustlsConfig,
    cert_path: std::path::PathBuf,
    key_path: std::path::PathBuf,
) {
    use tokio::signal::unix::{SignalKind, signal};

    let Ok(mut reload) = signal(SignalKind::user_defined1()) else {
        eprintln!("[WEB] SIGUSR1 TLS reload handler unavailable");
        return;
    };
    while reload.recv().await.is_some() {
        match tls_config.reload_from_pem_file(&cert_path, &key_path).await {
            Ok(()) => println!("[WEB] TLS certificate reloaded"),
            Err(error) => eprintln!("[WEB] TLS certificate reload failed: {error}"),
        }
    }
}

fn run_systemctl(action: &str) -> Result<()> {
    if std::env::var("CSQTT_SERVICE_MANAGER").is_ok_and(|value| value == "docker") {
        if action != "restart" {
            bail!("для управления контейнером используйте docker start/stop {}", swgpanel::instance());
        }
        #[cfg(unix)]
        {
            let init_exe = std::fs::read_link("/proc/1/exe").ok();
            if init_exe.is_none() || init_exe != std::env::current_exe().ok() {
                bail!(
                    "PID 1 контейнера не является этим процессом; выполните docker restart {}",
                    swgpanel::instance()
                );
            }
            if unsafe { libc::kill(1, libc::SIGTERM) } == 0 {
                println!("[CLI] Docker-контейнер перезапускается");
                return Ok(());
            }
            return Err(std::io::Error::last_os_error().into());
        }
        #[cfg(not(unix))]
        bail!("Docker service manager поддерживается только на Unix");
    }
    #[cfg(unix)]
    {
        if unsafe { libc_geteuid() } != 0 {
            bail!("для управления службой {} нужны права root", swgpanel::instance());
        }
    }
    // the unit THIS server runs as: a side instance's restart must never restart the stock server next to it
    let unit = swgpanel::instance();
    println!("[CLI] Выполняется systemctl {action} {unit}...");
    let mut command = std::process::Command::new("systemctl");
    if action == "restart" {
        command.arg("--no-block");
    }
    let status = command.args([action, unit]).status();
    match status {
        Ok(s) if s.success() => {
            println!("[CLI] Готово");
            Ok(())
        }
        Ok(s) => {
            bail!("[CLI] systemctl завершился с ошибкой: {}", s);
        }
        Err(e) => {
            bail!("[CLI] не удалось запустить systemctl: {}", e);
        }
    }
}

const PANEL_RESTART_DELAY_MILLIS: u64 = 750;
static PANEL_RESTART_SEQUENCE: AtomicU64 = AtomicU64::new(1);

pub(crate) fn request_service_restart() -> Result<()> {
    if std::env::var("CSQTT_SERVICE_MANAGER").is_ok_and(|value| value == "systemd") {
        let sequence = PANEL_RESTART_SEQUENCE.fetch_add(1, Ordering::Relaxed);
        let unit = format!("{}-panel-restart-{}-{sequence}", swgpanel::instance(), std::process::id());
        let status = std::process::Command::new("systemd-run")
            .arg("--quiet")
            .arg(format!("--unit={unit}"))
            .arg(format!("--on-active={PANEL_RESTART_DELAY_MILLIS}ms"))
            .arg("--timer-property=AccuracySec=100ms")
            .arg("--collect")
            .arg("/usr/bin/systemctl")
            .args(["--no-block", "restart", swgpanel::instance()])
            .status()
            .context("schedule delayed systemd restart with systemd-run")?;
        if status.success() {
            return Ok(());
        }
        bail!("systemd-run delayed restart failed: {status}");
    }
    #[cfg(unix)]
    {
        std::thread::Builder::new()
            .name("csqtt-panel-restart".to_owned())
            .spawn(|| {
                std::thread::sleep(Duration::from_millis(PANEL_RESTART_DELAY_MILLIS));
                let pid = unsafe { libc::getpid() };
                if unsafe { libc::kill(pid, libc::SIGTERM) } != 0 {
                    eprintln!(
                        "[SYSTEM] delayed self-restart signal failed: {}",
                        std::io::Error::last_os_error()
                    );
                }
            })
            .context("schedule delayed self restart")?;
        Ok(())
    }
    #[cfg(not(unix))]
    bail!("managed restart is supported only on Unix");
}

pub(crate) fn request_managed_restart(app: &Arc<App>, source: &str) -> Result<()> {
    if let Err(error) = protocol::notify_panel_restart(app) {
        log_event(
            app,
            "WARN",
            "SYSTEM",
            &format!("Restart notification was not queued: {error:#}"),
        );
    }

    match request_service_restart() {
        Ok(()) => {
            log_event(
                app,
                "INFO",
                "SYSTEM",
                &format!("Managed restart scheduled from {source}"),
            );
            Ok(())
        }
        Err(error) => {
            log_event(
                app,
                "ERROR",
                "SYSTEM",
                &format!("Managed restart request from {source} failed: {error:#}"),
            );
            Err(error)
        }
    }
}

async fn auto_restart_loop(app: Arc<App>, mut interval_rx: tokio::sync::watch::Receiver<u8>) {
    const RETRY_DELAY: Duration = Duration::from_secs(5 * 60);

    loop {
        let hours = *interval_rx.borrow_and_update();
        if hours == 0 {
            if interval_rx.changed().await.is_err() {
                return;
            }
            continue;
        }

        let interval = Duration::from_secs(u64::from(hours) * 60 * 60);
        let uptime_seconds = now().saturating_sub(app.started) as u64;
        let wait = interval.saturating_sub(Duration::from_secs(uptime_seconds));

        tokio::select! {
            _ = tokio::time::sleep(wait) => {
                if app.restart_pending.swap(true, Ordering::AcqRel) {
                    return;
                }

                log_event(
                    &app,
                    "INFO",
                    "SYSTEM",
                    &format!(
                        "Automatic restart interval reached: {hours}h uptime target"
                    ),
                );
                if request_managed_restart(&app, "automatic uptime interval").is_ok() {
                    return;
                }

                app.restart_pending.store(false, Ordering::Release);
                tokio::select! {
                    _ = tokio::time::sleep(RETRY_DELAY) => {}
                    changed = interval_rx.changed() => {
                        if changed.is_err() {
                            return;
                        }
                    }
                }
            }
            changed = interval_rx.changed() => {
                if changed.is_err() {
                    return;
                }
            }
        }
    }
}

fn acquire_instance_lock(config_dir: &std::path::Path) -> Result<std::fs::File> {
    let path = config_dir.join(".server.lock");
    let file = std::fs::OpenOptions::new()
        .create(true)
        .read(true)
        .write(true)
        .truncate(false)
        .open(&path)
        .with_context(|| format!("open instance lock {}", path.display()))?;
    #[cfg(unix)]
    {
        use std::os::fd::AsRawFd;
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600))?;
        if unsafe { libc::flock(file.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } != 0 {
            bail!("another CSQTT server instance owns {}", path.display());
        }
    }
    Ok(file)
}

fn diagnostic_heartbeat(
    mut writer: tokio::net::tcp::OwnedWriteHalf,
) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        use tokio::io::AsyncWriteExt;

        let mut timer = tokio::time::interval_at(
            tokio::time::Instant::now() + Duration::from_secs(60),
            Duration::from_secs(60),
        );
        timer.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        loop {
            timer.tick().await;
            if writer.write_all(b"PING\n").await.is_err() {
                break;
            }
        }
    })
}

async fn run_dpi_client(samples: usize) -> Result<()> {
    if !cfg!(feature = "diagnostics") {
        bail!("csqtt was built without diagnostics; rebuild with --diagnostics");
    }
    use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};

    println!(
        "\x1b[1;36m════════════════════════════════════════════════════════════════════════════════════\x1b[0m"
    );
    println!(
        "\x1b[1;33m               CSQTT DEEP PACKET INSPECTION (DPI) LIVE TRAFFIC SNIFFER               \x1b[0m"
    );
    println!(
        "\x1b[1;36m════════════════════════════════════════════════════════════════════════════════════\x1b[0m"
    );

    let mut stream = match tokio::net::TcpStream::connect("127.0.0.1:46003").await {
        Ok(s) => s,
        Err(e) => {
            bail!(
                "Could not connect to running CSQTT server DPI socket (127.0.0.1:46003): {e}. Ensure csqtt is active!"
            );
        }
    };

    let req = format!("GET_DPI:{samples}\n");
    stream.write_all(req.as_bytes()).await?;

    let (reader, writer) = stream.into_split();
    let _heartbeat = diagnostic_heartbeat(writer);
    let mut buf_reader = BufReader::new(reader);
    let mut line = String::new();
    loop {
        line.clear();
        match buf_reader.read_line(&mut line).await {
            Ok(0) | Err(_) => break,
            Ok(_) => {
                if line.trim().is_empty() {
                    continue;
                }
                if let Ok(frame) = serde_json::from_str::<protocol::DpiFrame>(&line) {
                    let dt =
                        chrono::DateTime::from_timestamp((frame.timestamp_ms / 1000) as i64, 0)
                            .map(|t| t.format("%H:%M:%S").to_string())
                            .unwrap_or_else(|| "00:00:00".to_string());

                    let dir_str = if frame.direction == "INBOUND" {
                        "\x1b[1;32m▲ INBOUND \x1b[0m"
                    } else {
                        "\x1b[1;34m▼ OUTBOUND\x1b[0m"
                    };

                    let pt_str = if frame.pt == 111 {
                        "\x1b[1;33mRTP-Audio (PT=111)\x1b[0m".to_string()
                    } else if frame.pt == 96 {
                        "\x1b[1;35mRTP-Video (PT=96)\x1b[0m".to_string()
                    } else {
                        format!("\x1b[1;36m{}\x1b[0m", frame.proto)
                    };

                    println!(
                        "[\x1b[2m{}\x1b[0m] {} | \x1b[1;33m{}\x1b[0m -> \x1b[1;36m{}\x1b[0m | Size: {} B (Wire: {} B)",
                        dt, dir_str, frame.src, frame.dst, frame.len, frame.wire_len
                    );
                    println!(
                        "  Proto: {} | Seq: #\x1b[1m{}\x1b[0m | Pass: \x1b[1;32m{}\x1b[0m | Gen: \x1b[1;33m{}\x1b[0m | Salt: \x1b[1;35m{}\x1b[0m",
                        pt_str, frame.seq, frame.password, frame.gen_id, frame.salt
                    );
                    println!("  Detail: \x1b[1;37m{}\x1b[0m", frame.detail);
                    if !frame.hex_preview.is_empty() {
                        println!(
                            "  Hex & ASCII Preview:\n\x1b[2m{}\x1b[0m",
                            frame.hex_preview
                        );
                    }
                    println!(
                        "\x1b[2m────────────────────────────────────────────────────────────────────────────────────\x1b[0m"
                    );
                }
            }
        }
    }

    Ok(())
}

fn print_cli_help() {
    println!(
        "CSQTT — сервер и консоль управления\n\n\
Использование:\n  \
  csqtt start                 Запустить службу\n  \
  csqtt stop                  Остановить службу\n  \
  csqtt restart               Перезапустить службу\n  \
  csqtt dpi                   Открыть DPI-монитор\n  \
  csqtt dpi s 50              Показать последние 50 DPI-записей и выйти\n  \
  csqtt help                  Показать эту справку\n\n\
Ручной запуск сервера:\n  \
  --listen АДРЕС              UDP-адрес, по умолчанию 0.0.0.0:46000\n  \
  --web-port ПОРТ             HTTPS-порт панели, по умолчанию 46002\n  \
  --config-dir ПУТЬ           Каталог конфигурации, по умолчанию /etc/csqtt\n  \
  --password ПАРОЛЬ           Основной пароль CSQTT\n  \
  --web-user ЛОГИН            Логин веб-панели\n  \
  --web-pass ПАРОЛЬ           Пароль веб-панели\n  \
  --dns IP[,IP]               Один или два DNS IPv4-адреса\n  \
  --secure-cookie             Выдавать cookie только по HTTPS\n"
    );
}

fn main() -> Result<()> {
    // M-176: whatever the server creates (database, logs, keys) is its owner's alone
    #[cfg(unix)]
    unsafe {
        libc::umask(0o077);
    }
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .context("create tokio runtime")?;
    let result = runtime.block_on(async_main());
    runtime.shutdown_timeout(Duration::from_secs(1));
    result
}

async fn async_main() -> Result<()> {
    rustls::crypto::aws_lc_rs::default_provider()
        .install_default()
        .ok();

    let args_vec: Vec<String> = std::env::args().collect();
    if args_vec.len() == 1
        || (args_vec.len() == 2 && matches!(args_vec[1].as_str(), "help" | "--help" | "-h"))
    {
        print_cli_help();
        return Ok(());
    }

    if args_vec.len() >= 2 {
        let cmd = args_vec[1].as_str();
        match cmd {
            "start" | "stop" | "restart" => {
                // The short form names no instance, so it is the stock server's: only a binary installed as `csqtt`
                // takes it. A second server's binary (csqtt25) running `systemctl restart csqtt` would restart the
                // stock server next to it.
                let exe = std::path::Path::new(&args_vec[0])
                    .file_name()
                    .and_then(|n| n.to_str())
                    .unwrap_or_default();
                if exe != swgpanel::DEFAULT_INSTANCE {
                    bail!("укажите сервер: {exe} --instance <имя> --{cmd}");
                }
                return run_systemctl(cmd);
            }
            "dpi" => {
                let mut samples = 0;
                if args_vec.len() >= 4 && args_vec[2] == "s" {
                    samples = args_vec[3].parse::<usize>().unwrap_or(0);
                }
                return run_dpi_client(samples).await;
            }
            _ => {}
        }
    }

    let args = Args::parse();

    if args.protocol_revision {
        println!("{}", WIRE_PROTOCOL_REVISION);
        return Ok(());
    }

    // before any instance config, lock, socket or TUN: the read-back touches nothing but the copy it is given
    if let Some(dir) = &args.read_store {
        print!("{}", read_store_report(dir)?);
        return Ok(());
    }
    if let Some([cert, key, host]) = args.check_cert.as_deref() {
        print!("{}", panel_cert::check_report(cert, key, host).await);
        return Ok(());
    }
    if let Some(dir) = &args.take_cert {
        print!("{}", panel_cert::take_report(dir).await?);
        return Ok(());
    }

    // swg-panel: lock in the per-instance config (instance/iface/subnet/desired) before anything reads it — the
    // --start/--stop/--restart below act on this instance's unit, so it must be known before them.
    let _ = args.max_passwords;
    swgpanel::init(swgpanel::build(
        args.iface.clone(),
        args.tun_addr.clone(),
        args.no_nat,
        args.headless,
        args.desired.clone(),
        args.instance.clone(),
        args.instance_slot,
        args.host_tuning,
    )?);

    // (after init: whose addresses are this server's is its --tun-addr's to say)
    if args.restore_in {
        let [own, panel] = ["CSQTT_OWN_IP", "CSQTT_PANEL_HOST"].map(|name| std::env::var(name).unwrap_or_default());
        print!("{}", web_panel::backup::restore_in(&args.config_dir, &args.public_ip, &own, &panel, args.listen.port(), args.web_port).await?);
        return Ok(());
    }

    // As the short form above: without --instance the flag names the stock server's unit, which only a binary
    // installed as `csqtt` may act on (`csqtt25 --restart` restarted the stock server next to it).
    if (args.start || args.stop || args.restart) && args.instance.is_none() {
        let exe = std::env::args()
            .next()
            .and_then(|a| std::path::Path::new(&a).file_name().and_then(|n| n.to_str()).map(str::to_owned))
            .unwrap_or_default();
        if exe != swgpanel::DEFAULT_INSTANCE {
            bail!("укажите сервер: {exe} --instance <имя> --start|--stop|--restart");
        }
    }
    if args.start {
        return run_systemctl("start");
    }
    if args.stop {
        return run_systemctl("stop");
    }
    if args.restart {
        return run_systemctl("restart");
    }

    if args.dpi || args.samples > 0 {
        return run_dpi_client(args.samples).await;
    }

    if unsafe { libc_geteuid() } != 0 {
        bail!("csqtt-server must run as root");
    }

    if args.tproxy_child {
        let tproxy_status = args.tproxy_status.clone();
        return match run_tproxy_child(args.tproxy_port, args.tproxy_status).await {
            Ok(()) => Ok(()),
            Err(error) => {
                if let Some(path) = tproxy_status.as_deref() {
                    proxy_route::write_tproxy_child_error(path, &format!("{error:#}"));
                }
                Err(error)
            }
        };
    }

    tokio::fs::create_dir_all(&args.config_dir).await?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        tokio::fs::set_permissions(&args.config_dir, std::fs::Permissions::from_mode(0o700))
            .await?;
    }

    let _instance_lock = acquire_instance_lock(&args.config_dir)?;
    match tokio::time::timeout(
        Duration::from_secs(1),
        proxy_route::ProxyRoute::cleanup_orphaned_policy(),
    )
    .await
    {
        Ok(Ok(())) => {}
        Ok(Err(error)) => eprintln!("[PROXY] startup policy cleanup: {error:#}"),
        Err(_) => eprintln!("[PROXY] startup policy cleanup timed out"),
    }

    let mut db = load_database(&args.config_dir)?;
    // card p3-backup: a restore's accounts and certificate take their place before anything reads them
    web_panel::backup::finish_restore(&args.config_dir, db.restored.as_ref());
    db.admin_id.clear();
    db.bot_token.clear();
    db.web_sessions.clear();
    // S9: a standalone server's expired messages go at its start (under --desired they are swg-panel's: it removes them)
    if swgpanel::desired_path().is_none() {
        db.drop_expired_notices(model::now());
    }

    let deploy_overrides_path = args.config_dir.join("deploy-overrides.json");
    let deploy_overrides_present = deploy_overrides_path.exists();
    let deploy_overrides = if deploy_overrides_present {
        let text = std::fs::read_to_string(&deploy_overrides_path)
            .with_context(|| format!("read {}", deploy_overrides_path.display()))?;
        serde_json::from_str::<DeployOverrides>(&text)
            .with_context(|| format!("parse {}", deploy_overrides_path.display()))?
    } else {
        DeployOverrides::default()
    };

    if !args.password.is_empty() {
        db.main_password = args.password.clone();
    } else if !deploy_overrides.main_password.is_empty() {
        db.main_password = deploy_overrides.main_password.clone();
    }
    if db.main_password.is_empty() {
        db.main_password = random_password();
        println!("[INIT] generated main password: {}", db.main_password);
    }

    let runtime_dns = if let Some(configured) =
        args.dns.as_deref().filter(|value| !value.trim().is_empty())
    {
        normalize_dns(configured)?
    } else if let Some(known_dns) = web_panel::provider_dns_by_id(&db.dns_provider) {
        known_dns
    } else if (deploy_overrides_present && db.dns_provider != "custom") || !db.dns.trim().is_empty()
    {
        web_panel::deploy_dns_profile_or_yandex(&db.dns)
    } else {
        "77.88.8.8,77.88.8.1".to_owned()
    };
    db.dns = runtime_dns.clone();
    db.dns_provider =
        if db.dns_provider == "custom" || web_panel::dns_provider_is_known(&db.dns_provider) {
            db.dns_provider.clone()
        } else {
            web_panel::dns_provider_id(&db.dns)
                .unwrap_or("custom")
                .to_owned()
        };
    if !matches!(db.auto_restart_interval_hours(), 0 | 12 | 24 | 48 | 72) {
        db.set_auto_restart_interval_hours(DEFAULT_AUTO_RESTART_INTERVAL_HOURS);
    }

    let web_pass = if args.web_pass.is_empty() {
        let value = random_password() + &random_password();
        // swg-panel: headless runs no web panel, so this password opens nothing — and a secret has no place in the journal.
        if !swgpanel::headless() {
            println!("[INIT] generated web password: {value}");
        }
        value
    } else {
        args.web_pass
    };

    // card p3-ice-in-channel (plan §3b.2): the lock's counts start with the first start of a build that keeps them (and
    // again after a gap, the review's F2), the unknown count with each start
    let started = now();
    ice_counting_starts(&mut db, started);
    db.read_stored_default_limits_once();
    // card p3-bind-per-key: 2.6.1, run on the store in between, follows its own switch alone and binds a key that is off here
    db.forget_unbound();
    // card p3-controls-server: since when the keys the owner's two switches would cut are noted
    if db.words_since == 0 {
        db.words_since = started;
    }
    db.ice_unknown = format!("0 {started}");
    let (ice_lock, dtls_only) = (!db.ice_lock_off, !db.dtls_only_off);

    save_database(&args.config_dir, &db)?;
    if deploy_overrides_path.exists() {
        std::fs::remove_file(&deploy_overrides_path).with_context(|| {
            format!(
                "remove consumed deploy overrides {}",
                deploy_overrides_path.display()
            )
        })?;
    }

    let web_sessions = DashMap::new();

    let logging_active_val = db.logging_active.unwrap_or(true);
    let (auto_restart_interval_tx, auto_restart_interval_rx) =
        tokio::sync::watch::channel(db.auto_restart_interval_hours());
    let startup_main_password = db.main_password.clone();
    let initial_public_ip = args.public_ip.trim().to_string();
    let configured_public_ip = initial_public_ip.clone();
    let public_ip_arc = Arc::new(RwLock::new(initial_public_ip));
    let app = Arc::new(App {
        db_persistence: DatabasePersistence::new(args.config_dir.clone())?,
        db: RwLock::new(db),
        dns: RwLock::new(runtime_dns.clone()),
        startup_main_password,
        config_dir: args.config_dir.clone(),
        listen: args.listen,
        web_port: args.web_port,
        web_bind: args.web_bind,
        web_user: args.web_user,
        web_pass,
        web_secret_path: args.web_secret_path.trim().trim_matches('/').to_string(),
        public_ip: public_ip_arc.clone(),
        configured_public_ip,
        secure_cookie: args.secure_cookie,
        sessions: DashMap::new(),
        password_epochs: DashMap::new(),
        web_sessions,
        login_limits: DashMap::new(),
        web_auth_admission: std::sync::Mutex::new(()),
        ended_traffic: Default::default(),
        bytes_from_client: Arc::new(AtomicU64::new(0)),
        bytes_to_client: Arc::new(AtomicU64::new(0)),
        total_connections: AtomicU64::new(0),
        cpu_percent: AtomicU64::new(0),
        cpu_cores: AtomicU64::new(1),
        started,
        derived_keys: DashMap::new(),
        logs: std::sync::Mutex::new(std::collections::VecDeque::with_capacity(LOG_RING_CAPACITY)),
        logging_active: std::sync::atomic::AtomicBool::new(logging_active_val),
        stream_debug_active: Arc::new(AtomicBool::new(false)),
        ice_lock: Arc::new(AtomicBool::new(ice_lock)),
        dtls_only: Arc::new(AtomicBool::new(dtls_only)),
        ice_unknown: Arc::new(AtomicU64::new(0)),
        log_file_path: args.config_dir.join("csqtt.log"),
        proxy_route: RwLock::new(None),
        proxy_operation: tokio::sync::Mutex::new(()),
        proxy_trigger: tokio::sync::Notify::new(),
        proxy_port_listening: std::sync::atomic::AtomicBool::new(true),
        proxy_health_error: std::sync::RwLock::new(None),
        memory_trim_gate: tokio::sync::Mutex::new(()),
        memory_trim_count: AtomicU64::new(0),
        memory_trim_last_unix: AtomicU64::new(0),
        auto_restart_interval_tx,
        restart_pending: AtomicBool::new(false),
        networks: Default::default(),
        dataplane: std::sync::OnceLock::new(),
        vk: vk_server::VkServer::new(args.config_dir.clone(), Box::new(vk_http::Https::new(&args.config_dir))),
    });

    {
        let app_ip = app.public_ip.clone();
        tokio::spawn(async move {
            if app_ip.read().await.is_empty()
                && let Some(detected) = detect_public_ipv4().await
            {
                *app_ip.write().await = detected;
            }
        });
    }

    {
        let app_dns = app.clone();
        tokio::spawn(async move {
            let configured = protocol::effective_dns(&app_dns).await;
            log_event(
                &app_dns,
                "INFO",
                "DNS",
                &format!("DNS active: [{configured}]"),
            );
        });
    }

    log_event(&app, "INFO", "SYSTEM", " CSQTT Server 2.6.1 (SanityProtocol build of amurcanov 2.5.0)");
    log_event(
        &app,
        "INFO",
        "SYSTEM",
        &format!(" RTP AEAD: {}", app.listen),
    );
    log_event(&app, "INFO", "SYSTEM", " Tunnel: Userspace TUN (CSQTT)");
    // swg-panel: headless binds no web port — say so rather than name an address nothing listens on.
    let web_line = if swgpanel::headless() {
        " Web: off (--no-web)".to_owned()
    } else {
        format!(" Web: {}", SocketAddr::new(app.web_bind, app.web_port))
    };
    log_event(&app, "INFO", "SYSTEM", &web_line);

    let web_app = app.clone();

    // swg-panel: the DPI (46003) + syscalls (46004) sockets only serve csqtt's own `dpi`/`syscalls` monitor
    // CLIs, which we never use; their fixed loopback ports also collide on a multi-instance node (S4: off for a named
    // instance too).
    if swgpanel::diag_sockets() {
        let diagnostic_app = app.clone();
        tokio::spawn(async move {
            if let Err(e) = protocol::run_dpi_server().await {
                eprintln!("[DPI] Server listener error: {e}");
            }
        });

        tokio::spawn(async move {
            if let Err(e) = protocol::run_syscalls_server(diagnostic_app).await {
                eprintln!("[SYSCALLS] Server listener error: {e}");
            }
        });
    }

    // swg-panel: headless has no web panel to set the interval, and its unit (swg-noded's) restarts only on failure —
    // a scheduled self-restart (a clean exit 0) from a copied or adopted store would leave the server down for good
    if !swgpanel::headless() {
        tokio::spawn(auto_restart_loop(app.clone(), auto_restart_interval_rx));
    }

    // swg-panel: headless (--no-web) runs no web admin panel, so skip its self-signed cert generation,
    // the TLS config it loads and the reload loop that watches it — all three exist only to serve that
    // panel, which binds 0.0.0.0 and is redundant where the swg-panel owns state via --desired.
    let tls_config = if swgpanel::headless() {
        None
    } else {
        let cert_path = app.config_dir.join("web_cert.pem");
        let key_path = app.config_dir.join("web_key.pem");
        let own_address = || {
            panel_cert_address(std::env::var("CSQTT_PANEL_HOST").ok(), || {
                let probe = std::net::UdpSocket::bind("0.0.0.0:0").ok()?;
                let _ = probe.set_nonblocking(true);
                probe.connect("8.8.8.8:53").ok()?;
                let ip = probe.local_addr().ok()?.ip();
                (!ip.is_loopback()).then_some(ip)
            })
        };
        if !cert_path.exists() && !key_path.exists() {
            if let Ok(cert) = panel_self_signed(&own_address()) {
                let cert_pem = cert.cert.pem();
                let key_pem = cert.key_pair.serialize_pem();
                let _ = tokio::fs::write(&cert_path, cert_pem).await;
                let _ = tokio::fs::write(&key_path, key_pem).await;
                #[cfg(unix)]
                {
                    use std::os::unix::fs::PermissionsExt;
                    let _ =
                        tokio::fs::set_permissions(&key_path, std::fs::Permissions::from_mode(0o600))
                            .await;
                }
            }
        }

        // a pair that does not load (one of the two files lost, or half of a new pair after a power cut) never stops the VPN:
        // the panel opens with a certificate made in memory until a good pair is in place and the server is told to read it
        let tls_config = match axum_server::tls_rustls::RustlsConfig::from_pem_file(&cert_path, &key_path).await {
            Ok(loaded) => loaded,
            Err(error) => {
                eprintln!("[WEB] web_cert.pem and web_key.pem cannot be used ({error}): the panel opens with a certificate of its own until they are replaced");
                let made = panel_self_signed(&own_address())?;
                axum_server::tls_rustls::RustlsConfig::from_pem(made.cert.pem().into_bytes(), made.key_pair.serialize_pem().into_bytes())
                    .await
                    .context("load web cert")?
            }
        };

        #[cfg(unix)]
        tokio::spawn(web_tls_reload_loop(
            tls_config.clone(),
            cert_path.clone(),
            key_path.clone(),
        ));

        Some(tls_config)
    };

    if swgpanel::run_by_swg() {
        networks::forget_file(&app.config_dir);
    }
    let protocol_runtime = protocol::start(app.clone()).await?;
    // S2: from here on both loops tick, and a stall of either exits the process so its supervisor restarts it
    watchdog::spawn();
    let mut protocol_status = protocol_runtime.status_receiver();
    let mut web_task = match tls_config {
        // swg-panel: a never-completing task fills the web_task slot under --no-web so the select! below
        // keeps its shape — its "web server stopped" arm simply never fires.
        None => tokio::spawn(async { std::future::pending::<anyhow::Result<()>>().await }),
        Some(tls_config) => tokio::spawn(async move { web_panel::run(web_app, tls_config).await }),
    };
    tokio::spawn(protocol::session_janitor(app.clone()));
    tokio::spawn(protocol::turn_logins_sweep(app.clone()));
    tokio::spawn(teams_links::keeper(app.clone()));
    tokio::spawn(dns_listener::keeper(app.clone()));
    // swg-panel: under --desired the panel owns expiry (it rewrites desired.json), and the loop below ends the sessions of a key
    // whose term is over; without --desired a watch of its own does
    if let Some(desired) = swgpanel::desired_path().cloned() {
        tokio::spawn(swgpanel_desired_loop(app.clone(), desired));
    } else {
        tokio::spawn(protocol::expiry_watch(app.clone()));
        tokio::spawn(web_panel::backup::copies_loop(app.clone()));
    }
    tokio::spawn(password_epoch_sweeper(app.clone()));
    tokio::spawn(ice_count_heartbeat(app.clone()));

    tokio::spawn(cpu_loop(app.clone()));

    let monitor_app = app.clone();
    tokio::spawn(local_proxy_monitor_loop(monitor_app));

    let mut web_completed = false;
    let mut terminal_error = None;
    tokio::select! {
        // card p3-server-gone: a stop by a signal says so to every session while the dataplane still runs
        _ = shutdown_signal() => protocol::notify_stop(&app).await,
        result = &mut web_task => {
            web_completed = true;
            terminal_error = Some(match result {
                Ok(Ok(())) => anyhow::anyhow!("web server stopped unexpectedly"),
                Ok(Err(error)) => anyhow::anyhow!("web server failed: {error:#}"),
                Err(error) => anyhow::anyhow!("web server task failed: {error}"),
            });
        }
        changed = protocol_status.changed() => {
            terminal_error = Some(match changed {
                Ok(()) => protocol_status
                    .borrow()
                    .clone()
                    .map(anyhow::Error::msg)
                    .unwrap_or_else(|| anyhow::anyhow!("tokio dataplane stopped unexpectedly")),
                Err(_) => anyhow::anyhow!("tokio dataplane status channel closed"),
            });
        }
    }

    if !web_completed {
        web_task.abort();
        let _ = web_task.await;
    }
    if let Err(error) = protocol_runtime.shutdown().await
        && terminal_error.is_none()
    {
        terminal_error = Some(error);
    }

    log_event(&app, "INFO", "SHUTDOWN", "Stopping server...");
    let _ = tokio::time::timeout(Duration::from_secs(3), dns_listener::stop()).await;

    let proxy_cleanup = async {
        let _proxy_operation = app.proxy_operation.lock().await;
        let proxy_route = app.proxy_route.write().await.take();
        if let Some(route) = proxy_route {
            route.deactivate().await;
        }
        // the TUN goes with the process; a rule keyed on its name must not outlive it (a downgrade, another server)
        let _ = proxy_route::apply_egress(None, false).await;
    };
    if tokio::time::timeout(Duration::from_secs(6), proxy_cleanup)
        .await
        .is_err()
    {
        eprintln!("[PROXY] shutdown cleanup timed out");
    }

    protocol::flush_traffic(&app).await;
    let final_revision = {
        let db = app.db.read().await;
        app.db_persistence.submit(db.clone())
    };
    match tokio::time::timeout(
        Duration::from_secs(1),
        app.db_persistence.wait(final_revision),
    )
    .await
    {
        Ok(Err(error)) => eprintln!("[DB] final save: {error:#}"),
        Err(_) => eprintln!("[DB] final save timed out"),
        Ok(Ok(())) => {}
    }

    protocol::drop_all_sessions(&app);
    match terminal_error {
        Some(error) => Err(error),
        None => Ok(()),
    }
}

// ── swg-panel: declarative desired-passwords reconcile (panel owns the set; csqtt owns address/traffic) ──
#[derive(serde::Deserialize, Default)]
struct SwgDesiredFile {
    #[serde(default)]
    passwords: Vec<SwgDesiredPw>,
    // One routing rule for every password of this server (the panel's App routing). Absent → no rule.
    #[serde(default)]
    app_routing: Option<SwgAppRouting>,
    // card p3-ice-in-channel (plan §3b.4): the panel's «Только приложения с проверкой» for this instance; card p3-server-panel-fixes
    // (the operator, 2026-12-13: «Everywhere, swg too»): absent → on, `false` → off
    #[serde(default)]
    ice_lock: Option<bool>,
    // card p3-server-panel-fixes: «Без WRAP» (WRAP refused) the same way; absent → on
    #[serde(default)]
    dtls_only: Option<bool>,
    // card p3-controls-server: «only apps that follow the restrictions» and «bind to device», absent → off (off also forgets the
    // bindings of the passwords with no choice of their own); the client settings the owner fixed, absent → none
    #[serde(default)]
    strict_apps: Option<bool>,
    #[serde(default)]
    bind_devices: Option<bool>,
    // read on its own: a set of a shape this core does not know fixes nothing and never holds back the passwords
    #[serde(default)]
    client_set: serde_json::Value,
    // card p3-dns-swg: where the node hands over the DNS questions for this server; absent, or of a shape this server does not
    // know → the way through DNS is closed
    #[serde(default)]
    net_dns: serde_json::Value,
    // card p3-swg-vk-calls (swg card csqtt-26, CALL-PROVIDERS §6.2): «Звонки» — own | hashes | server. Under --desired there is
    // no web panel, so the swg panel sets the way only here; absent or unknown → «Свой звонок», as the store reads it
    #[serde(default)]
    vk_calls: Option<String>,
    // card p3-swg-server: «Провайдер» — "dion", else VK (absent: a panel before card calls writes none)
    #[serde(default)]
    prov: Option<String>,
    // card p3-swg-server: the server's own VK / Dion account, given once per `id` (swgpanel_desired.rs). Each read on its own
    // there, so a give of a wrong shape is ignored and never holds back the passwords, as a strict field would
    #[serde(default)]
    vk_account: Option<serde_json::Value>,
    #[serde(default)]
    dion_account: Option<serde_json::Value>,
    // card p3-links-server: a link the swg panel asks this server to make with its own account, once per `id`; read as a give
    #[serde(default)]
    make_link: Option<serde_json::Value>,
    // S9 (card p3-b8-notices): the messages to the clients — the file is the whole set (absent or empty: none). Read raw and
    // parsed one by one (swgpanel_notices), so a malformed message, or a `notices` that is no list, never refuses the file
    // and with it every password's reconcile
    #[serde(default)]
    notices: serde_json::Value,
}

// One message of desired.json's `notices` (docs/CSQTT-B8-NOTICES-PLAN.md §4): the panel's id and rev (it raises rev when
// the text changes, only then — a failover copy gets the same ids and revs), `to` = "all" or a list of the file's passwords
#[derive(serde::Deserialize)]
struct SwgNotice {
    id: String,
    rev: u32,
    text: String,
    created_at: i64,
    expires_at: i64,
    to: serde_json::Value,
}

// The messages desired.json asks for at `now`: each valid one (an id of [A-Za-z0-9_-]{1,32}, the first of a repeated id, a
// rev ≥ 1, a clean text, a `to` the server reads, shown at most 90 days), unexpired, the 20 newest by created_at. What is
// skipped is said once a reconcile in the log; the rest of the file is read as always.
fn swgpanel_notices(desired: &SwgDesiredFile, now: i64) -> std::collections::BTreeMap<String, model::Notice> {
    let mut wanted: Vec<model::Notice> = Vec::new();
    let mut skipped = 0usize;
    let items = match &desired.notices {
        serde_json::Value::Array(items) => items.as_slice(),
        serde_json::Value::Null => &[],
        _ => {
            eprintln!("[DESIRED] notices: not a list, no messages");
            &[]
        }
    };
    for item in items {
        let parsed = serde_json::from_value::<SwgNotice>(item.clone()).ok().and_then(|n| {
            let to = match &n.to {
                serde_json::Value::String(all) if all == "all" => model::NoticeTo::All,
                serde_json::Value::Array(list) => model::NoticeTo::Passwords(
                    list.iter().filter_map(|p| p.as_str().filter(|p| !p.is_empty()).map(str::to_owned)).collect(),
                ),
                _ => return None,
            };
            let text = model::clean_notice_text(&n.text).ok()?;
            let ok = model::valid_notice_id(&n.id)
                && n.rev > 0
                && n.expires_at > n.created_at
                && n.expires_at - n.created_at <= model::NOTICE_DAYS_MAX * 86_400
                && !wanted.iter().any(|w| w.id == n.id);
            ok.then(|| model::Notice { id: n.id, rev: n.rev, text, created_at: n.created_at, expires_at: n.expires_at, to, ..Default::default() })
        });
        match parsed {
            Some(notice) if notice.expires_at > now => wanted.push(notice),
            Some(_) => {}
            None => skipped += 1,
        }
    }
    if skipped > 0 {
        eprintln!("[DESIRED] notices: {skipped} malformed message(s) skipped");
    }
    wanted.sort_by(|a, b| b.created_at.cmp(&a.created_at).then_with(|| a.id.cmp(&b.id)));
    if wanted.len() > model::NOTICES_LIVE_MAX {
        eprintln!("[DESIRED] notices: {} live, the {} newest kept", wanted.len(), model::NOTICES_LIVE_MAX);
        wanted.truncate(model::NOTICES_LIVE_MAX);
    }
    wanted.into_iter().map(|n| (n.id.clone(), n)).collect()
}

// The store's messages made what desired.json asks: a new rev replaces its message and drops its acks; a change of anything
// else keeps them; a message the file no longer holds goes. Returns whether the store changed.
fn swgpanel_apply_notices(db: &mut model::Database, wanted: std::collections::BTreeMap<String, model::Notice>) -> bool {
    let mut changed = false;
    let before = db.notices.len();
    db.notices.retain(|id, _| wanted.contains_key(id));
    changed |= db.notices.len() != before;
    for (id, notice) in wanted {
        match db.notices.get_mut(&id) {
            Some(held) if held.rev == notice.rev => {
                if held.text != notice.text || held.created_at != notice.created_at || held.expires_at != notice.expires_at || held.to != notice.to {
                    held.text = notice.text;
                    held.created_at = notice.created_at;
                    held.expires_at = notice.expires_at;
                    held.to = notice.to;
                    changed = true;
                }
            }
            _ => {
                db.notices.insert(id, notice);
                changed = true;
            }
        }
    }
    changed
}

// The panel's App routing, in its own words; mapped onto csqtt's RoutingRule by swgpanel_app_rule. The panel validates it
// (a "tunnel"/"only" mode always carries a list) — upstream validates nothing.
#[derive(serde::Deserialize, Default, Clone)]
struct SwgAppRouting {
    #[serde(default)]
    apps_mode: String, // "all" | "except" | "only"
    #[serde(default)]
    packages: Vec<String>,
    #[serde(default)]
    domains_mode: String, // "direct" (blacklist: the listed bypass the tunnel) | "tunnel" (whitelist: only the listed use it)
    #[serde(default)]
    domains: Vec<String>,
    #[serde(default)]
    template_domains: bool,
    #[serde(default)]
    ips_mode: String, // "direct" | "tunnel"
    #[serde(default)]
    ips: Vec<String>,
    // card p3-controls-server: the rule is in force whatever the user chose; of a rule that asks for nothing there is nothing to force
    #[serde(default)]
    forced: bool,
}

const SWG_RULE_ID: &str = "swg";

// A per-password rule's id: "swg-" + 16 hex of SHA-256 over the rule's content, so passwords asking for the same rule share
// one row, and an unchanged rule keeps its id across reconciles (no churn in the store).
fn swgpanel_rule_id(rule: &model::RoutingRule) -> String {
    use sha2::{Digest, Sha256};
    let mut keyed = rule.clone();
    keyed.id.clear();
    let digest = Sha256::digest(serde_json::to_vec(&keyed).unwrap_or_default());
    format!("swg-{}", hex::encode(&digest[..8]))
}

// The rule the panel's App routing asks for, or None when it asks for nothing (no rule is sent at all then).
fn swgpanel_app_rule(r: &SwgAppRouting) -> Option<model::RoutingRule> {
    let only_apps = r.apps_mode == "only";
    let packages = if r.apps_mode == "except" || only_apps { r.packages.clone() } else { Vec::new() };
    let domains_whitelist = r.domains_mode == "tunnel";
    let template = r.template_domains && !domains_whitelist; // the built-in list is a direct list
    let ips_whitelist = r.ips_mode == "tunnel";
    if packages.is_empty() && !only_apps && r.domains.is_empty() && !template && !domains_whitelist
        && r.ips.is_empty() && !ips_whitelist
    {
        return None;
    }
    Some(model::RoutingRule {
        id: SWG_RULE_ID.to_owned(),
        name: "swg-panel".to_owned(),
        is_whitelist: only_apps,
        packages,
        template_domains: template,
        direct_domains: r.domains.clone(),
        domains_is_whitelist: domains_whitelist,
        ip_is_whitelist: ips_whitelist,
        ips: r.ips.clone(),
        forced: r.forced,
        // swg-panel sends the names of its own ready list
        template_apps: false,
    })
}

#[derive(serde::Deserialize)]
struct SwgDesiredPw {
    password: String,
    #[serde(default)]
    expires_at: i64,
    #[serde(default)]
    vk_hash: String,
    #[serde(default)]
    name: String,
    #[serde(default)]
    is_deactivated: bool,
    // card p3-limits-server: the streams cap (3–100; absent or 0: «Без ограничения») and how many of the password's devices
    // may be on at once (1–100). Absent is 1 and is WRITTEN as 1: only a panel or node before the card leaves it out, and one
    // device per password is what they know; the store's own empty value would mean 3
    #[serde(default)]
    workers: Option<u32>,
    #[serde(default)]
    device_limit: Option<u32>,
    // card p3-bind-per-key: the password's own «bind to device», over the server's; absent → it follows the server's
    #[serde(default)]
    bind_devices: Option<bool>,
    // card p3-controls-server: the bindings to take away, each `<device id>@<bound_at>`. The panel repeats one until the node no
    // longer reports it; one the store does not hold changes nothing
    #[serde(default)]
    unbind: Vec<String>,
    // card p3-networks: the networks behind this password's router; read on its own, so a wrong shape holds back no password
    #[serde(default)]
    nets: serde_json::Value,
    // This password's own App routing, overriding the server's: absent → the server's rule; present → its own rule, and
    // one with everything at its default means NO rule for it, whatever the server's says.
    #[serde(default)]
    app_routing: Option<SwgAppRouting>,
}

// Watch desired.json and reconcile on start, on SIGHUP, and on mtime change (3s poll). desired.json is the
// panel's INPUT (sole writer); the csqtt.db store is csqtt's OUTPUT (sole writer) → no write race.
async fn swgpanel_desired_loop(app: Arc<App>, path: std::path::PathBuf) {
    // card p3-swg-server: the accounts' gives go to a task of their own (a VK or Dion check takes seconds), and the live
    // streams are written for the panel
    let (gives, wanted) = tokio::sync::watch::channel(swgpanel_desired::Gives::default());
    tokio::spawn(swgpanel_desired::accounts_loop(app.clone(), wanted));
    tokio::spawn(swgpanel_desired::streams_loop(app.clone()));
    if let Some(given) = swgpanel_reconcile_desired(&app, &path).await {
        gives.send_replace(given);
    }
    tokio::spawn(networks::run(app.clone()));
    let mut last = std::fs::metadata(&path).and_then(|m| m.modified()).ok();
    let mut sighup = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::hangup()).ok();
    let mut ticker = tokio::time::interval(Duration::from_secs(3));
    ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    let mut ticks = 0u32;
    loop {
        let hup = async {
            match sighup.as_mut() {
                Some(s) => {
                    s.recv().await;
                }
                None => std::future::pending::<()>().await,
            }
        };
        tokio::select! {
            _ = ticker.tick() => {
                swgpanel_desired::take_rules_at(&app).await;
                // once a minute: an expiry passes with no change to the file, and its live sessions must end
                ticks = ticks.wrapping_add(1);
                if ticks % 20 == 0 {
                    protocol::cut_expired_password_sessions(&app).await;
                }
                let m = std::fs::metadata(&path).and_then(|md| md.modified()).ok();
                if m != last {
                    last = m;
                    if let Some(given) = swgpanel_reconcile_desired(&app, &path).await {
                        gives.send_replace(given);
                    }
                }
            }
            _ = hup => {
                if let Some(given) = swgpanel_reconcile_desired(&app, &path).await {
                    gives.send_replace(given);
                }
                last = std::fs::metadata(&path).and_then(|md| md.modified()).ok();
            }
        }
    }
}

// App routing onto the store: the server's rule ("swg") for every password, unless a password carries its own (a rule shared by
// content, "swg-<hash>"), or its own empty one (no rule). Every "swg*" rule no password uses any more is dropped. Returns
// whether the store changed.
fn swgpanel_apply_routing(db: &mut model::Database, desired: &SwgDesiredFile, main_pw: &str) -> bool {
    let mut changed = false;
    let server_rule = desired.app_routing.as_ref().and_then(swgpanel_app_rule);
    let mut wanted: std::collections::BTreeMap<String, model::RoutingRule> = std::collections::BTreeMap::new();
    for d in desired.passwords.iter().filter(|p| !p.password.is_empty() && p.password != main_pw) {
        let rule = match &d.app_routing {
            Some(own) => swgpanel_app_rule(own).map(|mut r| {
                r.id = swgpanel_rule_id(&r);
                r
            }),
            None => server_rule.clone(),
        };
        let id = rule.as_ref().map(|r| r.id.clone()).unwrap_or_default();
        if let Some(r) = rule {
            wanted.insert(r.id.clone(), r);
        }
        if let Some(entry) = db.passwords.get_mut(&d.password)
            && entry.routing_rule_id != id
        {
            entry.routing_rule_id = id;
            changed = true;
        }
    }
    let stale: Vec<String> = db
        .routing_rules
        .keys()
        .filter(|k| (k.as_str() == SWG_RULE_ID || k.starts_with("swg-")) && !wanted.contains_key(*k))
        .cloned()
        .collect();
    for k in stale {
        db.routing_rules.remove(&k);
        changed = true;
    }
    for (id, rule) in wanted {
        if db.routing_rules.get(&id) != Some(&rule) {
            db.routing_rules.insert(id, rule);
            changed = true;
        }
    }
    changed
}

// Returns the accounts' gives the file holds (card p3-swg-server), None when it could not be read — the gives then stay
// as they were.
async fn swgpanel_reconcile_desired(app: &Arc<App>, path: &std::path::Path) -> Option<swgpanel_desired::Gives> {
    let text = match std::fs::read_to_string(path) {
        Ok(t) => t,
        Err(_) => return None, // absent/unreadable → never wipe live passwords on a transient read error
    };
    let desired: SwgDesiredFile = match serde_json::from_str(&text) {
        Ok(d) => d,
        Err(error) => {
            eprintln!("[DESIRED] parse {}: {error}", path.display());
            return None;
        }
    };
    let want: std::collections::HashMap<&str, &SwgDesiredPw> = desired
        .passwords
        .iter()
        .filter(|p| !p.password.is_empty())
        .map(|p| (p.password.as_str(), p))
        .collect();
    // Passwords whose live sessions must end: removed, or just deactivated — what the stock web panel's
    // client_delete / client_toggle do. A session of a password that stays usable is never touched.
    let mut cut: Vec<String> = Vec::new();
    let mut removed: Vec<String> = Vec::new();
    let mut unbound: Vec<(&str, u128)> = Vec::new();
    let mut changed = false;
    let notices_changed;
    let strict_goes_on;
    {
        let mut db = app.db.write().await;
        let main_pw = db.main_password.clone();
        removed.extend(
            db.passwords
                .keys()
                .filter(|k| **k != main_pw && !want.contains_key(k.as_str()))
                .cloned(),
        );
        for k in &removed {
            db.passwords.remove(k);
            changed = true;
        }
        // add new / update the panel-owned fields (never ip / up_bytes / down_bytes — csqtt owns those). In file
        // order, so new passwords take addresses in the order the panel lists them.
        for d in desired.passwords.iter().filter(|p| !p.password.is_empty()) {
            let pw = &d.password.as_str();
            if *pw == main_pw {
                continue;
            }
            let workers = d.workers.filter(|workers| (3..=100).contains(workers));
            let device_limit = Some(model::device_limit_in_range(d.device_limit).unwrap_or(model::DESIRED_DEVICE_LIMIT));
            match db.passwords.get_mut(*pw) {
                Some(entry) => {
                    if entry.expires_at != d.expires_at
                        || entry.vk_hash != d.vk_hash
                        || entry.vk_hashes != d.vk_hash
                        || entry.name != d.name
                        || entry.is_deactivated != d.is_deactivated
                        || entry.workers != workers
                        || entry.device_limit != device_limit
                        || entry.bind_devices != d.bind_devices
                    {
                        if d.is_deactivated && !entry.is_deactivated {
                            cut.push((*pw).to_owned());
                        }
                        entry.expires_at = d.expires_at;
                        entry.vk_hash = d.vk_hash.clone();
                        entry.vk_hashes = d.vk_hash.clone();
                        entry.name = d.name.clone();
                        entry.is_deactivated = d.is_deactivated;
                        entry.workers = workers;
                        entry.device_limit = device_limit;
                        entry.bind_devices = d.bind_devices;
                        changed = true;
                    }
                }
                None => {
                    // as the stock web panel's client_create: the address and the subscription id are given here. Skips
                    // the addresses in use, but for those of the passwords removed above, whose sessions end below: a peer
                    // deleted and another added in one update still gives the freed address at once
                    let ip = model::get_next_ip(&db, &protocol::held_addresses_without(app, &removed)).unwrap_or_default();
                    db.passwords.insert(
                        (*pw).to_owned(),
                        model::PasswordEntry {
                            ip,
                            expires_at: d.expires_at,
                            vk_hash: d.vk_hash.clone(),
                            vk_hashes: d.vk_hash.clone(),
                            name: d.name.clone(),
                            is_deactivated: d.is_deactivated,
                            workers,
                            device_limit,
                            bind_devices: d.bind_devices,
                            sub_uuid: model::random_uuid_v4(),
                            ..Default::default()
                        },
                    );
                    changed = true;
                }
            }
        }
        // card p3-controls-server: the two switches and the client settings; the bindings first, so that off has nothing to unbind
        let mut controls_changed = db.set_bind_devices(desired.bind_devices.unwrap_or(false));
        for (password, wanted) in &want {
            for (device, bound_at) in wanted.unbind.iter().filter_map(|text| owner_controls::parse_unbind(text)) {
                if db.unbind_device(password, device, bound_at, now()) {
                    unbound.push((password, device));
                }
            }
        }
        controls_changed |= !unbound.is_empty();
        let strict_apps = desired.strict_apps.unwrap_or(false);
        strict_goes_on = strict_apps && !db.strict_apps;
        let client_set = owner_controls::ClientSet::from_desired(&desired.client_set);
        controls_changed |= db.strict_apps != strict_apps || db.client_set != client_set;
        db.strict_apps = strict_apps;
        db.client_set = client_set;
        let net_dns = dns_listener::Given::of(&desired.net_dns);
        let dns_changed = db.swg_net_dns != net_dns;
        db.swg_net_dns = net_dns;
        // card p3-limits-server: the further addresses a lowered limit left over go back, those in use once they are free
        changed |= db.settle_extra_ips(&protocol::held_addresses_without(app, &removed), true);
        changed |= swgpanel_apply_routing(&mut db, &desired, &main_pw);
        notices_changed = swgpanel_apply_notices(&mut db, swgpanel_notices(&desired, model::now()));
        // card p3-ice-in-channel: the switches are the panel's here — kept in the store as standalone, the dataplane told
        // after; they change no credential. Absent = on (card p3-server-panel-fixes)
        let (ice_lock, dtls_only) = (desired.ice_lock.unwrap_or(true), desired.dtls_only.unwrap_or(true));
        let switches_changed = db.ice_lock_off != !ice_lock || db.dtls_only_off != !dtls_only;
        db.ice_lock_off = !ice_lock;
        db.dtls_only_off = !dtls_only;
        // card p3-swg-vk-calls: the way is the panel's too — stored as the web panel stores it ("" = own); a change wakes the
        // keeper at once (its Teams links exist only under «По ссылкам», D21; «С сервера» logins only under its way). No
        // «С сервера only while logins work» check here (the web panel's D8): the panel decides, and a run that gets no
        // login falls back to its own call (CALL-PROVIDERS §2.2 rule 3)
        let vk_calls = match desired.vk_calls.as_deref() {
            Some(model::VK_CALLS_HASHES) => model::VK_CALLS_HASHES,
            Some(model::VK_CALLS_SERVER) => model::VK_CALLS_SERVER,
            _ => "",
        };
        let calls_changed = db.vk_calls != vk_calls;
        if calls_changed {
            db.vk_calls = vk_calls.to_owned();
        }
        // card p3-swg-server: the provider the same way ("" = VK, as the web panel stores it); the mint reads it at once,
        // and a change wakes the keeper as the web panel's settings do
        let prov = if desired.prov.as_deref() == Some(model::PROV_DION) { model::PROV_DION } else { "" };
        let prov_changed = db.prov != prov;
        if prov_changed {
            db.prov = prov.to_owned();
        }
        if changed || controls_changed || switches_changed || calls_changed || prov_changed || notices_changed {
            app.db_persistence.submit(db.clone());
        }
        app.ice_lock.store(ice_lock, Ordering::Relaxed);
        app.dtls_only.store(dtls_only, Ordering::Relaxed);
        if calls_changed || prov_changed {
            app.vk.teams_wake.notify_one();
        }
        if calls_changed || dns_changed {
            dns_listener::look();
        }
    }
    for pw in &removed {
        app.derived_keys.remove(pw);
    }
    for pw in removed.iter().chain(&cut) {
        protocol::drop_password_sessions(app, pw);
    }
    for (password, device) in unbound {
        protocol::cut_unbound_device(app, password, device);
    }
    if strict_goes_on {
        protocol::drop_unfollowing_sessions(app).await;
    }
    if changed
        && let Err(error) = protocol::refresh_credentials(app).await
    {
        eprintln!("[DESIRED] refresh credentials: {error:#}");
    }
    let main_pw = app.db.read().await.main_password.clone();
    networks::take_desired(
        app,
        desired.passwords.iter().filter(|p| !p.password.is_empty() && p.password != main_pw && !p.is_deactivated).map(|p| (p.password.as_str(), &p.nets)),
    );
    // S9: a change of the messages reaches the phones that are connected now (a removed or switched-off password's sessions
    // are dropped above; a new one has none yet)
    if notices_changed {
        protocol::push_notices(app);
    }
    Some(swgpanel_desired::Gives {
        make: swgpanel_desired::make_of(desired.make_link.as_ref()),
        ..swgpanel_desired::Gives::of(desired.vk_account.as_ref(), desired.dion_account.as_ref())
    })
}

async fn run_tproxy_child(
    port: Option<u16>,
    status_path: Option<std::path::PathBuf>,
) -> Result<()> {
    let port = port.context("TPROXY child port is missing")?;
    let status_path = status_path.context("TPROXY child status path is missing")?;
    let mut payload = String::new();
    std::io::stdin()
        .read_to_string(&mut payload)
        .context("read TPROXY child bootstrap")?;
    let proxy_route::TproxyBootstrap { parent_pid, profile } =
        serde_json::from_str(&payload).context("decode TPROXY child bootstrap")?;
    proxy_route::validate_config(&profile)?;
    arm_tproxy_child_parent_death(parent_pid)?;
    let sockets =
        tproxy::bind_sockets(port).with_context(|| format!("bind TPROXY child {port}"))?;
    let cancel = tokio_util::sync::CancellationToken::new();
    let child_log: proxy_route::LogFn = Arc::new(|level: &str, message: &str| {
        eprintln!("[TPROXY] [{level}] {message}");
    });
    let stats = Arc::new(tproxy::TproxyStats::default());
    let quotas = tproxy::DeviceQuotaRegistry::new();
    let mut status = tokio::spawn(serve_tproxy_status(
        status_path,
        cancel.clone(),
        stats.clone(),
    ));
    let engine = tproxy::run(
        sockets,
        Arc::new(profile),
        cancel.clone(),
        child_log,
        stats,
        quotas,
    );
    tokio::pin!(engine);
    let result = tokio::select! {
        result = &mut engine => {
            cancel.cancel();
            let _ = (&mut status).await;
            result
        },
        result = &mut status => {
            cancel.cancel();
            let _ = engine.await;
            result.context("TPROXY child status worker")??;
            bail!("TPROXY child status worker stopped")
        },
        _ = shutdown_signal() => {
            cancel.cancel();
            let result = engine.await;
            let _ = (&mut status).await;
            result
        }
    };
    let (tcp_sessions, udp_flows, udp_datagrams) = result;
    eprintln!(
        "[TPROXY] child exited ({tcp_sessions} TCP sessions, {udp_flows} UDP flows, {udp_datagrams} UDP datagrams served)"
    );
    Ok(())
}

#[cfg(unix)]
async fn serve_tproxy_status(
    path: std::path::PathBuf,
    cancel: tokio_util::sync::CancellationToken,
    stats: Arc<tproxy::TproxyStats>,
) -> Result<()> {
    let _ = std::fs::remove_file(&path);
    let listener = tokio::net::UnixListener::bind(&path).context("bind TPROXY status socket")?;
    loop {
        tokio::select! {
            _ = cancel.cancelled() => break,
            accepted = listener.accept() => {
                let Ok((mut stream, _)) = accepted else {
                    continue;
                };
                let mut request = [0u8; 1];
                let received = tokio::time::timeout(Duration::from_millis(100), stream.read_exact(&mut request)).await;
                if !matches!(received, Ok(Ok(_))) || request[0] != 0x53 {
                    continue;
                }
                let Ok(payload) = serde_json::to_vec(&stats.snapshot()) else {
                    continue;
                };
                let _ = tokio::time::timeout(Duration::from_millis(100), stream.write_all(&payload)).await;
            }
        }
    }
    let _ = std::fs::remove_file(path);
    Ok(())
}

#[cfg(not(unix))]
async fn serve_tproxy_status(
    _path: std::path::PathBuf,
    _cancel: tokio_util::sync::CancellationToken,
    _stats: Arc<tproxy::TproxyStats>,
) -> Result<()> {
    bail!("TPROXY status socket is supported only on Unix")
}

#[cfg(target_os = "linux")]
fn arm_tproxy_child_parent_death(parent_pid: u32) -> Result<()> {
    let result = unsafe { libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGTERM) };
    if result != 0 {
        return Err(std::io::Error::last_os_error()).context("arm TPROXY parent-death signal");
    }
    if tproxy_parent_gone(parent_pid) {
        bail!("TPROXY parent exited before child startup");
    }
    Ok(())
}

/// Whether the parent that wrote the bootstrap died before the signal above was armed: this process then belongs to
/// whoever took it over (pid 1 or a subreaper), and its getppid() is no longer the pid that parent gave.
#[cfg(target_os = "linux")]
fn tproxy_parent_gone(parent_pid: u32) -> bool {
    u32::try_from(unsafe { libc::getppid() }) != Ok(parent_pid)
}

#[cfg(not(target_os = "linux"))]
fn arm_tproxy_child_parent_death(_parent_pid: u32) -> Result<()> {
    Ok(())
}

#[cfg(target_os = "linux")]
unsafe fn libc_geteuid() -> u32 {
    unsafe extern "C" {
        fn geteuid() -> u32;
    }
    unsafe { geteuid() }
}

#[cfg(not(target_os = "linux"))]
unsafe fn libc_geteuid() -> u32 {
    0
}

async fn local_proxy_monitor_loop(app: Arc<App>) {
    const PORT_CHECK: Duration = Duration::from_secs(3);
    const STRIKES_BEFORE_PAUSE: u32 = 5;
    const PAUSE_SCHEDULE: [u64; 4] = [30, 90, 120, 120];

    let mut port_failures: u32 = 0;
    let mut pause_round: u32 = 0;
    let mut wait = Some(Duration::from_millis(200));

    loop {
        if let Some(delay) = wait {
            let until = tokio::time::Instant::now() + delay;
            loop {
                let left = until.saturating_duration_since(tokio::time::Instant::now());
                tokio::select! {
                    _ = tokio::time::sleep(left.min(proxy_route::PLACE_CHECK)) => {
                        if left <= proxy_route::PLACE_CHECK {
                            break;
                        }
                        // a long pause with the proxy down: a tunnel raised in it puts its routing rules before the block's
                        proxy_route::keep_egress_block().await;
                    }
                    _ = app.proxy_trigger.notified() => {
                        port_failures = 0;
                        pause_round = 0;
                        break;
                    }
                }
            }
        } else {
            app.proxy_trigger.notified().await;
            port_failures = 0;
            pause_round = 0;
        }

        let _operation = app.proxy_operation.lock().await;
        let profile = {
            let db = app.db.read().await;
            db.local_proxy.active_profile().cloned()
        };

        let Some(profile) = profile else {
            note_egress(&app, proxy_route::apply_egress(None, false).await);
            *write_unpoison(&app.proxy_health_error) = None;
            let old = app.proxy_route.write().await.take();
            if let Some(route) = old {
                route.deactivate().await;
                log_event(
                    &app,
                    "INFO",
                    "PROXY",
                    "Local SOCKS5 routing disabled; direct VPS route restored",
                );
                schedule_proxy_shutdown_compaction(&app);
            }
            port_failures = 0;
            pause_round = 0;
            wait = None;
            continue;
        };

        let current = {
            let guard = app.proxy_route.read().await;
            guard.clone()
        };
        if let Some(route) = current {
            if route.is_alive() && route.matches(&profile) {
                if !proxy_route::port_is_listening(profile.socks_addr()).await {
                    *write_unpoison(&app.proxy_health_error) =
                        Some(format!("SOCKS5 {} не отвечает", profile.socks_addr()));
                    app.proxy_port_listening
                        .store(false, std::sync::atomic::Ordering::Release);
                    // block first: deactivate removes the TPROXY rules, and a packet between the two would leave direct
                    note_egress(&app, proxy_route::apply_egress(Some(&profile), false).await);
                    let failed = app.proxy_route.write().await.take();
                    if let Some(failed) = failed {
                        failed.deactivate().await;
                    }
                    log_event(
                        &app,
                        "WARNING",
                        "PROXY",
                        &format!(
                            "SOCKS5 {} is no longer listening; {}",
                            profile.socks_addr(),
                            egress_words(&profile)
                        ),
                    );
                    schedule_proxy_shutdown_compaction(&app);
                    port_failures = 1;
                    pause_round = 0;
                    wait = Some(PORT_CHECK);
                } else {
                    app.proxy_port_listening
                        .store(true, std::sync::atomic::Ordering::Release);
                    *write_unpoison(&app.proxy_health_error) = None;
                    port_failures = 0;
                    pause_round = 0;
                    wait = Some(PORT_CHECK);
                }
                continue;
            }

            // a profile edit or a dead TPROXY child: block before the old route goes, until the new one is up
            note_egress(&app, proxy_route::apply_egress(Some(&profile), false).await);
            let stale = app.proxy_route.write().await.take();
            if let Some(stale) = stale {
                stale.deactivate().await;
                schedule_proxy_shutdown_compaction(&app);
            }
            wait = Some(Duration::from_millis(100));
            continue;
        }

        let listening = proxy_route::port_is_listening(profile.socks_addr()).await;
        app.proxy_port_listening
            .store(listening, std::sync::atomic::Ordering::Release);
        if !listening {
            *write_unpoison(&app.proxy_health_error) =
                Some(format!("SOCKS5 {} не отвечает", profile.socks_addr()));
            note_egress(&app, proxy_route::apply_egress(Some(&profile), false).await);
            if port_failures == 0 {
                log_event(
                    &app,
                    "WARNING",
                    "PROXY",
                    &format!(
                        "SOCKS5 {} is not listening; {}, port re-check every 3s",
                        profile.socks_addr(),
                        egress_words(&profile)
                    ),
                );
            }
            port_failures = port_failures.saturating_add(1);
            if port_failures >= STRIKES_BEFORE_PAUSE {
                port_failures = 0;
                let pause = PAUSE_SCHEDULE[(pause_round as usize).min(PAUSE_SCHEDULE.len() - 1)];
                pause_round = pause_round.saturating_add(1);
                wait = Some(Duration::from_secs(pause));
            } else {
                wait = Some(PORT_CHECK);
            }
            continue;
        }

        port_failures = 0;
        pause_round = 0;
        // also at start with the port up: nothing carries the clients until the route is ready
        note_egress(&app, proxy_route::apply_egress(Some(&profile), false).await);
        log_event(
            &app,
            "INFO",
            "PROXY",
            &format!(
                "Connecting SOCKS5 forwarder to SOCKS5 {}...",
                profile.socks_addr()
            ),
        );
        let proxy_log_app = app.clone();
        let proxy_log: proxy_route::LogFn = Arc::new(move |level: &str, msg: &str| {
            log_event(&proxy_log_app, level, "PROXY", msg);
        });
        match proxy_route::ProxyRoute::connect(&profile, proxy_log).await {
            Ok(route) => {
                *write_unpoison(&app.proxy_health_error) = None;
                app.proxy_route.write().await.replace(route);
                note_egress(&app, proxy_route::apply_egress(Some(&profile), true).await);
                log_event(
                    &app,
                    "INFO",
                    "PROXY",
                    &format!(
                        "SOCKS5 route {} is active (TCP and UDP)",
                        profile.socks_addr()
                    ),
                );
                wait = Some(PORT_CHECK);
            }
            Err(error) => {
                *write_unpoison(&app.proxy_health_error) = Some(format!("{error:#}"));
                note_egress(&app, proxy_route::apply_egress(Some(&profile), false).await);
                log_event(
                    &app,
                    "ERROR",
                    "PROXY",
                    &format!(
                        "Local SOCKS5 is not ready: {error:#}. {}; retry in 3s",
                        egress_words(&profile)
                    ),
                );
                wait = Some(PORT_CHECK);
            }
        }
    }
}

/// The log's words for what the clients' traffic does while `profile`'s exit is down (D7).
fn egress_words(profile: &model::LocalProxyProfile) -> &'static str {
    if profile.fail_closed {
        "client traffic is blocked until it is up (fail-closed)"
    } else {
        "client traffic goes direct from the VPS (the profile allows it)"
    }
}

fn note_egress(app: &Arc<App>, result: Result<Option<bool>>) {
    match result {
        Ok(Some(true)) => log_event(app, "WARNING", "PROXY", "Egress block ON: client traffic is dropped, not sent direct"),
        Ok(Some(false)) => log_event(app, "INFO", "PROXY", "Egress block OFF"),
        Ok(None) => {}
        Err(error) => log_event(app, "ERROR", "PROXY", &format!("Egress block could not be applied: {error:#}")),
    }
}

#[cfg(test)]
mod lock_tests {
    use super::{
        CpuSnapshot, LOG_TRUNCATION_SUFFIX, MAX_LOG_RECORD_BYTES, cpu_percentage,
        format_log_record, normalize_dns, parse_host_cpu, parse_process_cpu,
    };

    #[cfg(target_os = "linux")]
    #[test]
    fn a_tproxy_child_knows_its_parent_by_the_pid_it_was_given() {
        // the test process's own parent stands for the server; in a container that pid may well be 1
        let parent = u32::try_from(unsafe { libc::getppid() }).unwrap();
        assert!(!super::tproxy_parent_gone(parent), "the parent that wrote the bootstrap is alive");
        assert!(super::tproxy_parent_gone(parent + 1), "taken over by another process: the parent died");
    }

    #[test]
    fn log_record_is_utf8_safe_and_byte_bounded() {
        let record =
            format_log_record("22 Aug 26 12:00", "INFO", &"\u{0451}\u{0436}".repeat(2_000));

        assert!(record.len() <= MAX_LOG_RECORD_BYTES);
        assert!(std::str::from_utf8(record.as_bytes()).is_ok());
        assert!(record.ends_with(LOG_TRUNCATION_SUFFIX));
    }

    #[test]
    fn log_record_caps_an_oversized_level() {
        let record = format_log_record("22 Aug 26 12:00", &"\u{041b}".repeat(2_000), "ok");

        assert!(record.len() <= MAX_LOG_RECORD_BYTES);
        assert!(std::str::from_utf8(record.as_bytes()).is_ok());
    }

    #[test]
    fn dns_override_accepts_one_or_two_ipv4_addresses() {
        assert_eq!(normalize_dns("8.8.8.8").unwrap(), "8.8.8.8");
        assert_eq!(
            normalize_dns(" 8.8.8.8, 8.8.4.4 ").unwrap(),
            "8.8.8.8,8.8.4.4"
        );
    }

    #[test]
    fn dns_override_rejects_invalid_or_excess_addresses() {
        assert!(normalize_dns("").is_err());
        assert!(normalize_dns("example.org").is_err());
        assert!(normalize_dns("1.1.1.1,1.0.0.1,8.8.8.8").is_err());
    }

    #[test]
    fn poisoned_mutex_recovers_without_process_failure() {
        let mutex = std::sync::Arc::new(std::sync::Mutex::new(1u64));
        let poisoned = mutex.clone();
        let _ = std::thread::spawn(move || {
            let _guard = poisoned
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner);
            panic!("poison");
        })
        .join();
        *super::lock_unpoison(&mutex) = 2;
        assert_eq!(*super::lock_unpoison(&mutex), 2);
    }

    #[test]
    fn parses_linux_cpu_counters_and_process_name_with_spaces() {
        let host = "cpu  100 2 30 400 10 0 0 0 0 0\ncpu0 50 1 15 200\ncpu1 50 1 15 200\n";
        assert_eq!(parse_host_cpu(host), Some((542, 2)));
        let process = "77 (csqtt worker) R 1 2 3 4 5 6 7 8 9 10 11 12 13 14";
        assert_eq!(parse_process_cpu(process), Some(23));
    }

    #[test]
    fn calculates_process_cpu_in_one_core_percent() {
        let previous = CpuSnapshot {
            total: 2_000,
            process: 100,
            cores: 4,
        };
        let current = CpuSnapshot {
            total: 2_100,
            process: 120,
            cores: 4,
        };
        assert_eq!(cpu_percentage(previous, current), Some(80));
    }
}

#[cfg(test)]
mod swg_app_routing_tests {
    use super::*;

    fn r(apps: &str, pk: &[&str], dm: &str, d: &[&str], tpl: bool, im: &str, ips: &[&str]) -> SwgAppRouting {
        let v = |x: &[&str]| x.iter().map(|s| s.to_string()).collect::<Vec<_>>();
        SwgAppRouting { apps_mode: apps.into(), packages: v(pk), domains_mode: dm.into(), domains: v(d),
                        template_domains: tpl, ips_mode: im.into(), ips: v(ips), forced: false }
    }

    #[test]
    fn nothing_asked_is_no_rule() {
        assert!(swgpanel_app_rule(&r("all", &["com.x"], "direct", &[], false, "direct", &[])).is_none());
        assert!(swgpanel_app_rule(&SwgAppRouting::default()).is_none());
    }

    #[test]
    fn each_mode_maps_onto_the_rule() {
        let x = swgpanel_app_rule(&r("except", &["org.telegram.messenger"], "direct", &["ya.ru"], true, "direct", &["10.0.0.0/8"])).unwrap();
        assert_eq!(x.id, SWG_RULE_ID);
        assert!(!x.is_whitelist && x.packages == vec!["org.telegram.messenger"]);
        assert!(!x.domains_is_whitelist && x.direct_domains == vec!["ya.ru"] && x.template_domains);
        assert!(!x.ip_is_whitelist && x.ips == vec!["10.0.0.0/8"]);
        let o = swgpanel_app_rule(&r("only", &["com.a"], "tunnel", &["b.com"], true, "tunnel", &["1.1.1.1"])).unwrap();
        assert!(o.is_whitelist && o.domains_is_whitelist && o.ip_is_whitelist);
        assert!(!o.template_domains, "the built-in list is a direct list: dropped in tunnel mode");
        // "all" never carries packages, whatever the list says
        let a = swgpanel_app_rule(&r("all", &["com.a"], "direct", &["c.com"], false, "direct", &[])).unwrap();
        assert!(a.packages.is_empty() && !a.is_whitelist);
        // the built-in list alone is a rule
        assert!(swgpanel_app_rule(&r("all", &[], "direct", &[], true, "direct", &[])).unwrap().template_domains);
    }

    fn pw(p: &str, own: Option<SwgAppRouting>) -> SwgDesiredPw {
        SwgDesiredPw { password: p.into(), expires_at: 0, vk_hash: String::new(), name: String::new(), is_deactivated: false, workers: None, device_limit: None, bind_devices: None, unbind: Vec::new(), nets: Default::default(), app_routing: own }
    }

    fn db_with(pws: &[&str]) -> model::Database {
        let mut db = model::Database { main_password: "owner".into(), ..Default::default() };
        for p in pws {
            db.passwords.insert((*p).into(), model::PasswordEntry::default());
        }
        db
    }

    #[test]
    fn per_password_overrides_the_server_rule() {
        let mut db = db_with(&["a", "b", "c", "d"]);
        let tg = r("except", &["org.telegram.messenger"], "direct", &[], false, "direct", &[]);
        let desired = SwgDesiredFile {
            app_routing: Some(r("all", &[], "direct", &["ya.ru"], false, "direct", &[])),
            passwords: vec![pw("a", None), pw("b", Some(tg.clone())), pw("c", Some(tg)), pw("d", Some(SwgAppRouting::default()))],
            ice_lock: None,
            dtls_only: None,
            strict_apps: None,
            bind_devices: None,
            client_set: Default::default(),
            net_dns: Default::default(),
            vk_calls: None,
            prov: None,
            vk_account: None,
            dion_account: None, make_link: None, notices: serde_json::Value::Null,
        };
        assert!(swgpanel_apply_routing(&mut db, &desired, "owner"));
        let id = |p: &str| db.passwords[p].routing_rule_id.clone();
        assert_eq!(id("a"), SWG_RULE_ID, "no override: the server's rule");
        assert!(id("b").starts_with("swg-") && id("b") == id("c"), "the same override shares one rule");
        assert_eq!(id("d"), "", "an empty override: no rule at all");
        assert_eq!(db.routing_rules.len(), 2);
        assert_eq!(db.routing_rules[&id("b")].packages, vec!["org.telegram.messenger"]);
        // the same desired again changes nothing (stable ids, no churn)
        assert!(!swgpanel_apply_routing(&mut db, &desired, "owner"));
        // the server rule and the overrides gone: every swg rule dropped, every password cleared
        let bare = SwgDesiredFile { app_routing: None, ice_lock: None, dtls_only: None, strict_apps: None, bind_devices: None, client_set: Default::default(), net_dns: Default::default(), vk_calls: None, prov: None, vk_account: None, dion_account: None, make_link: None, notices: serde_json::Value::Null, passwords: vec![pw("a", None), pw("b", None), pw("c", None), pw("d", None)] };
        assert!(swgpanel_apply_routing(&mut db, &bare, "owner"));
        assert!(db.routing_rules.is_empty());
        assert!(db.passwords.values().all(|e| e.routing_rule_id.is_empty()));
    }

    #[test]
    fn a_forced_rule_is_another_rule_and_every_other_keeps_its_id() {
        let plain = swgpanel_app_rule(&r("except", &["org.telegram.messenger"], "direct", &["ya.ru"], true, "direct", &["10.0.0.0/8"])).unwrap();
        // the id 2.6.0 gave this rule: a changed one would rewrite every stored rule at the update
        let before = r#"{"id":"","name":"swg-panel","is_whitelist":false,"packages":["org.telegram.messenger"],"template_domains":true,"direct_domains":["ya.ru"],"domains_is_whitelist":false,"ip_is_whitelist":false,"ips":["10.0.0.0/8"]}"#;
        assert_eq!(serde_json::to_string(&model::RoutingRule { id: String::new(), ..plain.clone() }).unwrap(), before);
        let wanted = SwgAppRouting { forced: true, ..r("except", &["org.telegram.messenger"], "direct", &["ya.ru"], true, "direct", &["10.0.0.0/8"]) };
        let forced = swgpanel_app_rule(&wanted).unwrap();
        assert!(forced.forced && swgpanel_rule_id(&forced) != swgpanel_rule_id(&plain));
        assert!(swgpanel_app_rule(&SwgAppRouting { forced: true, ..Default::default() }).is_none(), "nothing to force");
    }

    #[test]
    fn desired_takes_the_owners_controls_and_absent_is_off() {
        let none: SwgDesiredFile = serde_json::from_str(r#"{"passwords": [{"password": "a"}]}"#).unwrap();
        assert!(none.strict_apps.is_none() && none.bind_devices.is_none() && none.client_set.is_null() && none.passwords[0].unbind.is_empty());
        let some: SwgDesiredFile = serde_json::from_str(
            r#"{"strict_apps": true, "bind_devices": true, "client_set": {"calls": true, "streams": 101, "lan": true, "later": 1},
                "app_routing": {"domains": ["ya.ru"], "forced": true}, "passwords": [{"password": "a", "unbind": ["x@1"]}]}"#,
        )
        .unwrap();
        assert_eq!((some.strict_apps, some.bind_devices), (Some(true), Some(true)));
        assert!(some.app_routing.unwrap().forced && some.passwords[0].unbind == ["x@1"]);
        let set = owner_controls::ClientSet::from_desired(&some.client_set);
        assert_eq!(set, owner_controls::ClientSet { calls: true, lan: Some(true), ..Default::default() }, "101 streams are no setting");
        // a set of another shape fixes nothing, and the passwords still come
        for other in [r#"null"#, r#"[1]"#, r#"{"streams": "many"}"#] {
            let file: SwgDesiredFile = serde_json::from_str(&format!(r#"{{"client_set": {other}, "passwords": [{{"password": "a"}}]}}"#)).unwrap();
            assert_eq!(owner_controls::ClientSet::from_desired(&file.client_set), Default::default());
            assert_eq!(file.passwords.len(), 1);
        }
    }

    #[test]
    fn a_desired_server_takes_its_messages_from_the_file_and_a_bad_one_never_costs_the_rest() {
        let now = 1_765_800_000;
        let day = 86_400;
        let file = serde_json::json!({
            "passwords": [{"password": "a"}, {"password": "b"}],
            "notices": [
                {"id": "m1", "rev": 1, "text": "Работы в субботу\r\n", "created_at": now - 10, "expires_at": now + 7 * day, "to": "all"},
                {"id": "m2", "rev": 3, "text": "Только вам", "created_at": now - 5, "expires_at": now + day, "to": ["a", "", "nobody"]},
                {"id": "m1", "rev": 9, "text": "a repeated id", "created_at": now, "expires_at": now + day, "to": "all"},
                {"id": "bad id", "rev": 1, "text": "x", "created_at": now, "expires_at": now + day, "to": "all"},
                {"id": "m3", "rev": 0, "text": "x", "created_at": now, "expires_at": now + day, "to": "all"},
                {"id": "m4", "rev": 1, "text": "bell\u{7}", "created_at": now, "expires_at": now + day, "to": "all"},
                {"id": "m5", "rev": 1, "text": "x", "created_at": now, "expires_at": now + day, "to": "everyone"},
                {"id": "m6", "rev": 1, "text": "x", "created_at": now, "expires_at": now + 91 * day, "to": "all"},
                {"id": "m7", "rev": 1, "text": "expired", "created_at": now - 2 * day, "expires_at": now - day, "to": "all"},
                {"id": "m8", "rev": "1", "text": "x", "created_at": now, "expires_at": now + day, "to": "all"},
                "not an object"
            ]
        });
        let desired: SwgDesiredFile = serde_json::from_value(file).unwrap();
        assert_eq!(desired.passwords.len(), 2, "the passwords read as always");
        let wanted = swgpanel_notices(&desired, now);
        assert_eq!(wanted.keys().collect::<Vec<_>>(), ["m1", "m2"]);
        assert_eq!(wanted["m1"].text, "Работы в субботу");
        assert_eq!(wanted["m1"].to, model::NoticeTo::All);
        assert_eq!(wanted["m2"].to, model::NoticeTo::Passwords(vec!["a".into(), "nobody".into()]));
        assert_eq!(wanted["m2"].rev, 3);

        // a `notices` that is not a list, or none: no messages, and the file still read
        for notices in [serde_json::json!({"id": "m1"}), serde_json::json!("all"), serde_json::Value::Null] {
            let desired: SwgDesiredFile = serde_json::from_value(serde_json::json!({"passwords": [{"password": "a"}], "notices": notices})).unwrap();
            assert!(swgpanel_notices(&desired, now).is_empty());
            assert_eq!(desired.passwords.len(), 1);
        }
        let absent: SwgDesiredFile = serde_json::from_value(serde_json::json!({"passwords": []})).unwrap();
        assert!(swgpanel_notices(&absent, now).is_empty());

        // more than 20 live: the 20 newest
        let many: Vec<serde_json::Value> = (0..23)
            .map(|i| serde_json::json!({"id": format!("n{i:02}"), "rev": 1, "text": "x", "created_at": now - 100 + i, "expires_at": now + day, "to": "all"}))
            .collect();
        let desired: SwgDesiredFile = serde_json::from_value(serde_json::json!({"notices": many})).unwrap();
        let wanted = swgpanel_notices(&desired, now);
        assert_eq!(wanted.len(), model::NOTICES_LIVE_MAX);
        assert!(!wanted.contains_key("n00") && !wanted.contains_key("n02") && wanted.contains_key("n03"));
    }

    #[test]
    fn the_store_follows_the_files_messages_and_a_new_rev_drops_its_acks() {
        let now = 1_765_800_000;
        let mut db = db_with(&["a", "b"]);
        let one = |rev: u32, text: &str, expires_at: i64| {
            let notice = model::Notice { id: "m1".into(), rev, text: text.into(), created_at: now, expires_at, to: model::NoticeTo::All, ..Default::default() };
            std::collections::BTreeMap::from([("m1".to_owned(), notice)])
        };
        assert!(swgpanel_apply_notices(&mut db, one(1, "x", now + 100)));
        assert!(!swgpanel_apply_notices(&mut db, one(1, "x", now + 100)), "the same file again: no change");
        assert!(db.record_notice_ack("m1", 1, "a", now, false).is_some());
        // the expiry moves: the acks stay
        assert!(swgpanel_apply_notices(&mut db, one(1, "x", now + 200)));
        assert_eq!(db.notices["m1"].acks.len(), 1);
        // a new rev: the new text, no acks
        assert!(swgpanel_apply_notices(&mut db, one(2, "y", now + 200)));
        assert_eq!((db.notices["m1"].rev, db.notices["m1"].text.as_str(), db.notices["m1"].acks.len()), (2, "y", 0));
        // gone from the file: gone from the store
        assert!(swgpanel_apply_notices(&mut db, Default::default()));
        assert!(db.notices.is_empty());
        // under --desired «all» is the users' alone
        swgpanel_apply_notices(&mut db, one(1, "x", now + 100));
        assert_eq!(db.notice_counts(&db.notices["m1"], now, false), (0, 2));
    }

    #[test]
    fn a_rule_nobody_uses_any_more_is_dropped_and_others_are_kept() {
        let mut db = db_with(&["a"]);
        db.routing_rules.insert("user-made".into(), model::RoutingRule { id: "user-made".into(), ..Default::default() });
        let one = SwgDesiredFile { app_routing: None, ice_lock: None, dtls_only: None, strict_apps: None, bind_devices: None, client_set: Default::default(), net_dns: Default::default(), vk_calls: None, prov: None, vk_account: None, dion_account: None, make_link: None, notices: serde_json::Value::Null, passwords: vec![pw("a", Some(r("only", &["com.x"], "direct", &[], false, "direct", &[])))] };
        swgpanel_apply_routing(&mut db, &one, "owner");
        let first = db.passwords["a"].routing_rule_id.clone();
        let two = SwgDesiredFile { app_routing: None, ice_lock: None, dtls_only: None, strict_apps: None, bind_devices: None, client_set: Default::default(), net_dns: Default::default(), vk_calls: None, prov: None, vk_account: None, dion_account: None, make_link: None, notices: serde_json::Value::Null, passwords: vec![pw("a", Some(r("only", &["com.y"], "direct", &[], false, "direct", &[])))] };
        swgpanel_apply_routing(&mut db, &two, "owner");
        assert!(!db.routing_rules.contains_key(&first), "the old override's rule is gone");
        assert!(db.routing_rules.contains_key("user-made"), "a rule the panel did not make is never touched");
    }
}

#[cfg(test)]
mod version_tests {
    use super::*;
    use clap::CommandFactory;

    #[test]
    fn version_flag_output() {
        let line = Args::command().render_version();
        assert_eq!(line.trim_end(), format!("csqtt {} {}", env!("CARGO_PKG_VERSION"), WIRE_PROTOCOL_REVISION));
        // `--version` is clap's own exit path: it answers before any root check, config or socket
        let err = Args::try_parse_from(["csqtt", "--version"]).unwrap_err();
        assert_eq!(err.kind(), clap::error::ErrorKind::DisplayVersion);
    }

    #[test]
    fn web_bind_default_unchanged() {
        let args = Args::try_parse_from(["csqtt"]).unwrap();
        assert_eq!(SocketAddr::new(args.web_bind, args.web_port), "0.0.0.0:46002".parse::<SocketAddr>().unwrap());
    }

    #[test]
    fn web_bind_loopback() {
        let args = Args::try_parse_from(["csqtt", "--web-bind", "127.0.0.1", "--web-port", "8443"]).unwrap();
        assert_eq!(SocketAddr::new(args.web_bind, args.web_port), "127.0.0.1:8443".parse::<SocketAddr>().unwrap());
        let v6 = Args::try_parse_from(["csqtt", "--web-bind", "::1"]).unwrap();
        assert_eq!(SocketAddr::new(v6.web_bind, v6.web_port), "[::1]:46002".parse::<SocketAddr>().unwrap());
        assert!(Args::try_parse_from(["csqtt", "--web-bind", "localhost"]).is_err());
    }

    #[test]
    fn aria_label_once() {
        // every detector (deploy.sh binary_version_label, swg-panel) reads this label out of the binary: it must carry
        // the crate's version, so a bump cannot leave it stale (2.5.2 said 2.5.0), and appear exactly once
        let label = format!("aria-label=\"v{} by amurcanov\"", env!("CARGO_PKG_VERSION"));
        let source = include_str!("web_panel.rs");
        assert_eq!(source.matches(&label).count(), 1, "{label}");
        assert_eq!(source.matches("by amurcanov\"").count(), 1);
    }

    fn scratch(name: &str) -> std::path::PathBuf {
        let unique = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default().as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-read-store-{name}-{unique}"));
        std::fs::create_dir_all(&directory).unwrap();
        directory
    }

    #[test]
    fn read_store_prints_the_main_password_as_one_marker_line() {
        // P2: every character the line protocol escapes, so the deploy's parser gets the password back exactly
        let directory = scratch("sqlite");
        let db = model::Database { main_password: "p|a%ss\r\nwörd".into(), ..Default::default() };
        save_database(&directory, &db).unwrap();
        assert_eq!(read_store_report(&directory).unwrap(), "CSQTT_RB|main_password|p%7Ca%25ss%0D%0Awörd\nCSQTT_RB|vk_calls|own\nCSQTT_RB|prov|vk\nCSQTT_END|1\n");
        let _ = std::fs::remove_dir_all(directory);
    }

    #[test]
    fn read_store_says_the_servers_vk_calls() {
        // plan VK-ACCOUNT-ENTRY §4a.5: the deploy's profile takes the server's way; stored and read back through the store
        let directory = scratch("calls");
        let db = model::Database { main_password: "main-pass-0001".into(), vk_calls: "hashes".into(), ..Default::default() };
        save_database(&directory, &db).unwrap();
        assert_eq!(
            read_store_report(&directory).unwrap(),
            "CSQTT_RB|main_password|main-pass-0001\nCSQTT_RB|vk_calls|hashes\nCSQTT_RB|prov|vk\nCSQTT_END|1\n"
        );
        // «С сервера»: the deploy's own profile is made on it too (its account stays on the box, never in the store)
        let db = model::Database { main_password: "main-pass-0001".into(), vk_calls: "server".into(), ..Default::default() };
        save_database(&directory, &db).unwrap();
        assert!(read_store_report(&directory).unwrap().contains("CSQTT_RB|vk_calls|server\n"));
        // card p3-dion: the main provider
        let db = model::Database { main_password: "main-pass-0001".into(), prov: "dion".into(), ..Default::default() };
        save_database(&directory, &db).unwrap();
        assert!(read_store_report(&directory).unwrap().contains("CSQTT_RB|prov|dion\n"));
        let _ = std::fs::remove_dir_all(directory);
    }

    #[test]
    fn read_store_reads_a_200_passwords_json_too() {
        // a 2.0.0 server never had csqtt.db: its store is passwords.json, 2.0.0's own Database serialised
        // (v2.0.0:csqtt-uring/model.rs: main_password, main_device_id, passwords with device_id, devices…), which loading
        // imports into the copy
        let directory = scratch("json");
        let json = r#"{"main_password":"old-20-main","main_device_id":"d0","dns":"","main_up_bytes":1,"main_down_bytes":2,
            "admin_id":"","bot_token":"","passwords":{"client-20":{"device_id":"d1","expires_at":0,"down_bytes":3,
            "up_bytes":4,"dtls_port":0,"wg_port":0,"local_port":0}},"devices":{"d1":{"device_id":"d1","ip":"10.66.67.3",
            "priv_key":"k","pub_key":"p","up_bytes":0,"down_bytes":0,"last_generation_id":0}},"web_sessions":{},
            "logging_active":null}"#;
        std::fs::write(directory.join("passwords.json"), json).unwrap();
        assert_eq!(read_store_report(&directory).unwrap(), "CSQTT_RB|main_password|old-20-main\nCSQTT_RB|vk_calls|own\nCSQTT_RB|prov|vk\nCSQTT_END|1\n");
        let _ = std::fs::remove_dir_all(directory);
    }

    #[test]
    fn read_store_reads_a_219_store() {
        // a 2.1.9 server's csqtt.db: its own schema (v2.1.9:rust-server/model.rs), the main password in meta, a client
        // with a device id and no address; loading migrates the copy to today's schema first
        let directory = scratch("sqlite21");
        let conn = rusqlite::Connection::open(directory.join("csqtt.db")).unwrap();
        conn.execute_batch(
            "CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);
             CREATE TABLE counters (id INTEGER PRIMARY KEY CHECK (id = 1), main_up_bytes INTEGER NOT NULL DEFAULT 0,
                 main_down_bytes INTEGER NOT NULL DEFAULT 0);
             CREATE TABLE passwords (password TEXT PRIMARY KEY, device_id TEXT NOT NULL DEFAULT '',
                 expires_at INTEGER NOT NULL DEFAULT 0, down_bytes INTEGER NOT NULL DEFAULT 0, up_bytes INTEGER NOT NULL DEFAULT 0,
                 vk_hash TEXT NOT NULL DEFAULT '', ports TEXT NOT NULL DEFAULT '', is_deactivated INTEGER NOT NULL DEFAULT 0,
                 name TEXT NOT NULL DEFAULT '', vk_hashes TEXT NOT NULL DEFAULT '', dtls_port INTEGER NOT NULL DEFAULT 0,
                 wg_port INTEGER NOT NULL DEFAULT 0, local_port INTEGER NOT NULL DEFAULT 0);
             CREATE TABLE devices (device_id TEXT PRIMARY KEY, ip TEXT NOT NULL, priv_key TEXT NOT NULL, pub_key TEXT NOT NULL,
                 up_bytes INTEGER NOT NULL DEFAULT 0, down_bytes INTEGER NOT NULL DEFAULT 0);
             CREATE TABLE local_proxy_profiles (id TEXT PRIMARY KEY, sort_order INTEGER NOT NULL, name TEXT NOT NULL,
                 port INTEGER NOT NULL, username TEXT NOT NULL DEFAULT '', password TEXT NOT NULL DEFAULT '');
             CREATE TABLE local_proxy_state (id INTEGER PRIMARY KEY CHECK (id = 1), active_profile_id TEXT NOT NULL DEFAULT '');
             INSERT INTO meta (key, value) VALUES ('main_password', 'old-21-main');
             INSERT INTO counters (id, main_up_bytes, main_down_bytes) VALUES (1, 5, 6);
             INSERT INTO passwords (password, device_id, name) VALUES ('client-21', 'd1', 'a client');
             INSERT INTO devices (device_id, ip, priv_key, pub_key) VALUES ('d1', '10.66.67.3', 'k', 'p');",
        )
        .unwrap();
        drop(conn);
        assert_eq!(read_store_report(&directory).unwrap(), "CSQTT_RB|main_password|old-21-main\nCSQTT_RB|vk_calls|own\nCSQTT_RB|prov|vk\nCSQTT_END|1\n");
        let _ = std::fs::remove_dir_all(directory);
    }

    #[test]
    fn read_store_refuses_a_directory_without_a_store() {
        // the deploy copied the wrong directory, or a server that never started: an error, not an empty password
        let directory = scratch("empty");
        assert!(read_store_report(&directory).is_err());
        assert!(read_store_report(&directory.join("absent")).is_err());
        let _ = std::fs::remove_dir_all(directory);
    }

    #[test]
    fn read_store_is_hidden_and_takes_a_directory() {
        let args = Args::try_parse_from(["csqtt", "--read-store", "/var/lib/sanityprotocol/csqtt-deploy/r1/store"]).unwrap();
        assert_eq!(args.read_store.as_deref(), Some(std::path::Path::new("/var/lib/sanityprotocol/csqtt-deploy/r1/store")));
        assert!(!Args::command().render_help().to_string().contains("read-store"));
    }
}

#[cfg(test)]
mod panel_cert_tests {
    /// The certificate's DER holds `needle` somewhere.
    fn holds(der: &[u8], needle: &[u8]) -> bool {
        der.windows(needle.len()).any(|window| window == needle)
    }

    /// The certificate extensions' OIDs (2.5.29.x: the last number) in the order the DER writes them.
    fn extension_order(der: &[u8]) -> Vec<u8> {
        der.windows(5).filter(|w| w[..4] == [0x06, 3, 0x55, 0x1d]).map(|w| w[4]).collect()
    }

    #[test]
    fn the_panels_own_certificate_names_its_address_alone_for_ten_years() {
        // Card p3-panel-no-fingerprint, O2 of the DPI audit: rcgen's default named the library (subject and issuer
        // `CN=rcgen self signed cert`), ran from 1975 to 4096 and listed localhost, 127.0.0.1 and the box's hostname.
        let made = super::panel_self_signed("203.0.113.7").unwrap();
        let params = made.cert.params();
        let mut subject = rcgen::DistinguishedName::new();
        subject.push(rcgen::DnType::CommonName, "203.0.113.7");
        assert_eq!(params.distinguished_name, subject);
        assert_eq!((params.not_after - params.not_before).whole_days(), 3650);
        let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_secs() as i64;
        let from = (params.not_before - rcgen::date_time_ymd(1970, 1, 1)).whole_seconds();
        assert!((now - 60..=now).contains(&from), "valid from now: {from} against {now}");
        let der = made.cert.der();
        assert!(!holds(der, b"rcgen") && !holds(der, b"localhost"));
        // self-signed: the issuer is the subject, so the address is written twice (and the SAN holds its four bytes)
        assert_eq!(der.windows(11).filter(|window| *window == b"203.0.113.7").count(), 2);
        assert!(holds(der, &[0x87, 4, 203, 0, 113, 7]));
        // its names are the address alone (the box's hostname is never read, nor localhost written)
        assert_eq!(params.distinguished_name.iter().count(), 1);
        // the review's F2: a random 20-byte serial, never rcgen's own (SHA-256 of the key, which anyone recomputes), and
        // the extensions openssl req -x509 writes: a key identifier by SHA-1 of the key, the authority's the same, CA:TRUE
        let serial = params.serial_number.as_ref().unwrap().to_bytes();
        assert_eq!(serial.len(), 20);
        assert!(serial[0] < 0x80);
        let key = made.key_pair.public_key_raw();
        assert_ne!(&serial[1..], &aws_lc_rs::digest::digest(&aws_lc_rs::digest::SHA256, key).as_ref()[1..20]);
        assert!(holds(der, &serial[2..]), "the serial is the one written (its leading zeros may be dropped)");
        let other = super::panel_self_signed("203.0.113.7").unwrap();
        assert_ne!(other.cert.params().serial_number, params.serial_number);
        let sha1 = aws_lc_rs::digest::digest(&aws_lc_rs::digest::SHA1_FOR_LEGACY_USE_ONLY, key).as_ref().to_vec();
        // the subject key identifier, the authority's keyid (the same 20 bytes), a critical CA:TRUE, the address: in
        // openssl's order, which a fingerprint of the certificate (JA4X) hashes (the verify's V1); nothing of rcgen's own
        assert_eq!(extension_order(der), [0x0e, 0x23, 0x13, 0x11]);
        assert!(holds(der, &[[0x04, 22, 0x04, 20].as_slice(), &sha1].concat()));
        assert!(holds(der, &[[0x04, 24, 0x30, 22, 0x80, 20].as_slice(), &sha1].concat()));
        assert!(holds(der, &[0x06, 3, 0x55, 0x1d, 0x13, 0x01, 0x01, 0xff, 0x04, 0x05, 0x30, 0x03, 0x01, 0x01, 0xff]));
        assert!(holds(der, &[0x06, 3, 0x55, 0x1d, 0x11, 0x04, 8, 0x30, 6, 0x87, 4, 203, 0, 113, 7]));
        // a domain is a DNS name, IPv6 an IP; no address at all, `CN=localhost` and no name; a name of more than 127
        // bytes takes DER's long form
        let domain = super::panel_self_signed("panel.example.net").unwrap();
        assert!(holds(domain.cert.der(), &[[0x30, 19, 0x82, 17].as_slice(), b"panel.example.net"].concat()));
        let six = super::panel_self_signed("2001:db8::7").unwrap();
        assert!(holds(six.cert.der(), &[0x30, 18, 0x87, 16, 0x20, 0x01, 0x0d, 0xb8]));
        let bare = super::panel_self_signed("").unwrap();
        assert_eq!(extension_order(bare.cert.der()), [0x0e, 0x23, 0x13]);
        assert!(holds(bare.cert.der(), b"localhost"));
        let odd = super::panel_self_signed("bad name").unwrap();
        assert_eq!(extension_order(odd.cert.der()), [0x0e, 0x23, 0x13]);
        let long = format!("{}.example.net", ["a".repeat(60), "b".repeat(60), "c".repeat(60)].join("."));
        let long_made = super::panel_self_signed(&long).unwrap();
        assert!(holds(long_made.cert.der(), &[[0x30, 0x81, 197, 0x82, 0x81, 194].as_slice(), long.as_bytes()].concat()));
        assert_eq!(super::der(0x04, &[0; 300])[..4], [0x04, 0x82, 1, 44]);
        // and what the server writes loads as a TLS pair
        assert!(made.cert.pem().starts_with("-----BEGIN CERTIFICATE-----"));
        assert!(made.key_pair.serialize_pem().contains("PRIVATE KEY"));
    }

    #[test]
    fn the_certificate_names_the_panels_address_never_the_connections() {
        // the review's F1: «Адрес подключения» (--public-ip) may be a forwarder in front of the box; the panel's address is
        // CSQTT_PANEL_HOST, which our runs write and le_keep names; without it, the address the box routes out from
        let routed = || Some("10.0.0.5".parse().unwrap());
        assert_eq!(super::panel_cert_address(Some("panel.example.net".into()), routed), "panel.example.net");
        assert_eq!(super::panel_cert_address(Some(" 203.0.113.7\n".into()), routed), "203.0.113.7");
        assert_eq!(super::panel_cert_address(Some("  ".into()), routed), "10.0.0.5");
        assert_eq!(super::panel_cert_address(None, routed), "10.0.0.5");
        assert_eq!(super::panel_cert_address(None, || None), "");
        // a panel host given, the routed address is never asked
        assert_eq!(super::panel_cert_address(Some("203.0.113.7".into()), || -> Option<std::net::IpAddr> { panic!("asked") }), "203.0.113.7");
    }
}

#[cfg(test)]
mod ice_count_tests {
    /// Card p3-ice-in-channel, the review's F2: the count's date is set at the first start, kept over a restart within a
    /// day of the last heartbeat, and set again after a longer gap — a rollback to an older build counted nothing, so an
    /// empty list then must read «counting since today», not «no old apps».
    #[test]
    fn counting_starts_again_after_a_day_with_no_build_that_counts() {
        let mut db = crate::model::Database::default();
        super::ice_counting_starts(&mut db, 1_000_000);
        assert_eq!((db.ice_count_since, db.ice_count_seen), (1_000_000, 1_000_000));
        // five days of heartbeats, then a restart an hour after the last one: the date stays
        db.ice_count_seen = 1_000_000 + 5 * 86_400;
        super::ice_counting_starts(&mut db, 1_000_000 + 5 * 86_400 + 3_600);
        assert_eq!(db.ice_count_since, 1_000_000);
        // eight days on an older build (no heartbeat), then this one again: counting starts over
        let back = 1_000_000 + 13 * 86_400 + 3_600;
        super::ice_counting_starts(&mut db, back);
        assert_eq!((db.ice_count_since, db.ice_count_seen), (back, back));
    }
}
