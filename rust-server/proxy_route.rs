use crate::model::LocalProxyProfile;
use anyhow::{Context, Result, bail};
use serde::{Deserialize, Serialize};
use std::io::{Read, Write};
use std::net::{Ipv4Addr, SocketAddr};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

const LEGACY_POLICY_TABLE: &str = "1066";
const LEGACY_POLICY_PRIORITY: &str = "1066";
const NAT_COMMENT: &str = "CSQTT_LOCAL_SOCKS";
const MARK_COMMENT: &str = "CSQTT_LOCAL_SOCKS_MARK";
const POLICY_MARK: &str = "0x422";
const LEGACY_NAT_COMMENT: &str = "CSQTT_SOCKS";
const LEGACY_QUIC_COMMENT: &str = "CSQTT_CASCADE_NO_QUIC";
// Table, priority and fwmark are the INSTANCE's (crate::swgpanel::tproxy_table/tproxy_mark): stock 30001 / 0x7531.
const TPROXY_START_ATTEMPTS: u64 = 8;
const COMMAND_TIMEOUT: Duration = Duration::from_secs(2);
const SOCKS_COMMAND_TIMEOUT: Duration = Duration::from_secs(8);

static RUNTIME_COUNTER: AtomicU64 = AtomicU64::new(1);
static ACTIVE_RUNTIME: AtomicU64 = AtomicU64::new(0);
static POLICY_LOCK: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());
pub type LogFn = Arc<dyn Fn(&str, &str) + Send + Sync>;

pub struct ProxyRoute {
    config: LocalProxyProfile,
    runtime_id: u64,
    port: u16,
    status_path: PathBuf,
    pub cancel: tokio_util::sync::CancellationToken,
    child: Mutex<Option<Child>>,
}

impl Drop for ProxyRoute {
    fn drop(&mut self) {
        self.cancel.cancel();
        if let Some(mut child) = self
            .child
            .get_mut()
            .unwrap_or_else(|error| error.into_inner())
            .take()
        {
            let _ = child.kill();
        }
        remove_tproxy_status_file(&self.status_path);
    }
}

impl ProxyRoute {
    pub async fn connect(config: &LocalProxyProfile, log: LogFn) -> Result<Arc<Self>> {
        validate_config(config)?;
        ensure_linux_platform()?;
        if !port_is_listening(config.socks_addr()).await {
            bail!("SOCKS5 {} is not listening", config.socks_addr());
        }
        verify_socks5_udp_associate(config).await?;

        let (runtime_id, port, status_path, child) = start_tproxy_child_with_retry(config).await?;

        if let Err(error) = activate_tproxy(runtime_id, port).await {
            stop_tproxy_child(child).await;
            remove_tproxy_status_file(&status_path);
            let _guard = POLICY_LOCK.lock().await;
            cleanup_shared_policy().await;
            // stock's legacy rule/table (fwmark 0x422, table 1066) are the default instance's to clear, as at its other
            // call sites — a second server's failed activation must not touch them
            if crate::swgpanel::is_default_instance() {
                cleanup_legacy_proxy_policy().await;
            }
            return Err(error);
        }

        let cancel = tokio_util::sync::CancellationToken::new();
        let route = Arc::new(Self {
            config: config.clone(),
            runtime_id,
            port,
            status_path,
            cancel,
            child: Mutex::new(Some(child)),
        });
        spawn_rule_watchdog(port, route.cancel.clone(), log.clone());
        println!(
            "[LOCAL-PROXY] SOCKS5 route ready on {} via TPROXY port {}",
            route.config.socks_addr(), route.port
        );
        Ok(route)
    }

    pub fn is_alive(&self) -> bool {
        if self.cancel.is_cancelled() {
            return false;
        }
        let mut child = self.child.lock().unwrap_or_else(|error| error.into_inner());
        let alive = child
            .as_mut()
            .is_some_and(|child| child.try_wait().is_ok_and(|status| status.is_none()));
        if !alive {
            child.take();
            self.cancel.cancel();
        }
        alive
    }

    pub fn matches(&self, config: &LocalProxyProfile) -> bool {
        self.config == *config
    }

    pub fn stats_snapshot(&self) -> (usize, usize) {
        let stats = self.diagnostic_snapshot();
        (stats.tcp_active, stats.udp_active)
    }

    pub fn diagnostic_snapshot(&self) -> crate::tproxy::TproxyStatsSnapshot {
        request_tproxy_status(&self.status_path).unwrap_or_default()
    }

    pub async fn deactivate(&self) {
        self.cancel.cancel();
        let child = self
            .child
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .take();
        if let Some(child) = child {
            stop_tproxy_child(child).await;
        }
        remove_tproxy_status_file(&self.status_path);
        let _guard = POLICY_LOCK.lock().await;
        if ACTIVE_RUNTIME
            .compare_exchange(self.runtime_id, 0, Ordering::AcqRel, Ordering::Acquire)
            .is_ok()
        {
            cleanup_shared_policy().await;
        }
    }

    pub async fn cleanup_orphaned_policy() -> Result<()> {
        let _guard = POLICY_LOCK.lock().await;
        ACTIVE_RUNTIME.store(0, Ordering::Release);
        // first (before the iptables work, which can wait on a busy xtables lock past the caller's timeout at boot): a
        // block a previous process left (it stopped, crashed or was killed while the exit was down). This process
        // starts unblocked and installs its own when its profile calls for it
        let _ = egress_block_locked(false).await;
        EGRESS_BLOCKED.store(false, Ordering::Release);
        cleanup_shared_policy().await;
        // 1066 / 0x422 / CSQTT_LOCAL_SOCKS*: stock's own legacy, never installed by 2.1.9 or 2.5 — a side instance
        // leaves it to stock (its ip rule / table deletes are not subnet-scoped)
        if crate::swgpanel::is_default_instance() {
            cleanup_legacy_proxy_policy().await;
        }
        verify_proxy_policy_clean().await
    }
}

async fn start_tproxy_child_with_retry(
    config: &LocalProxyProfile,
) -> Result<(u64, u16, PathBuf, Child)> {
    let mut last_retry_error = None;
    for _ in 0..TPROXY_START_ATTEMPTS {
        let runtime_id = RUNTIME_COUNTER.fetch_add(1, Ordering::Relaxed);
        let port = crate::tproxy::tproxy_port(runtime_id);
        let status_path = tproxy_status_path(runtime_id);
        remove_tproxy_status_file(&status_path);
        let mut child = spawn_tproxy_child(config, port, &status_path)?;
        match wait_for_tproxy_child(&mut child, &status_path).await {
            Ok(()) => return Ok((runtime_id, port, status_path, child)),
            Err(error) => {
                let message = format!("{error:#}");
                stop_tproxy_child(child).await;
                remove_tproxy_status_file(&status_path);
                if tproxy_start_error_is_retryable(&message) {
                    last_retry_error = Some(message);
                    continue;
                }
                return Err(error);
            }
        }
    }
    bail!(
        "TPROXY child could not reserve an internal listener after {TPROXY_START_ATTEMPTS} attempts: {}",
        last_retry_error.unwrap_or_else(|| "unknown startup error".to_owned())
    )
}

/// What the server writes to its TPROXY child's stdin: its own pid beside the profile. The child holds it against
/// getppid() once its parent-death signal is armed (main.rs). A parent whose pid is 1 is no sign of a dead one: in a
/// container the server itself is pid 1 (issue #1).
#[derive(Serialize, Deserialize)]
pub(crate) struct TproxyBootstrap {
    pub parent_pid: u32,
    pub profile: LocalProxyProfile,
}

fn spawn_tproxy_child(config: &LocalProxyProfile, port: u16, status_path: &Path) -> Result<Child> {
    let executable =
        std::env::current_exe().context("resolve csqtt executable for TPROXY child")?;
    let bootstrap = TproxyBootstrap { parent_pid: std::process::id(), profile: config.clone() };
    let payload = serde_json::to_vec(&bootstrap).context("serialize TPROXY child configuration")?;
    let mut child = Command::new(executable)
        .arg("--tproxy-child")
        .arg("--tproxy-port")
        .arg(port.to_string())
        .arg("--tproxy-status")
        .arg(status_path)
        // the child's own swgpanel config (it re-parses the CLI): same instance, iface and subnet as its parent
        .arg("--instance")
        .arg(crate::swgpanel::instance())
        .arg("--iface")
        .arg(crate::swgpanel::iface())
        .arg("--tun-addr")
        .arg(format!("{}/24", crate::swgpanel::gw_addr()))
        .stdin(Stdio::piped())
        .stdout(Stdio::inherit())
        .stderr(Stdio::inherit())
        .spawn()
        .context("start TPROXY child")?;
    let write_result = child
        .stdin
        .as_mut()
        .context("open TPROXY child bootstrap pipe")?
        .write_all(&payload)
        .context("send TPROXY child configuration");
    drop(child.stdin.take());
    if let Err(error) = write_result {
        let _ = child.kill();
        return Err(error);
    }
    Ok(child)
}

fn tproxy_start_error_is_retryable(error: &str) -> bool {
    error.contains("Address already in use") || error.contains("os error 98")
}

async fn wait_for_tproxy_child(child: &mut Child, status_path: &Path) -> Result<()> {
    let deadline = Instant::now() + Duration::from_secs(3);
    loop {
        if request_tproxy_status(status_path).is_some() {
            return Ok(());
        }
        if let Some(status) = child.try_wait().context("check TPROXY child status")? {
            if let Some(error) = read_tproxy_child_error(status_path) {
                bail!("TPROXY child exited before readiness: {status}; {error}");
            }
            bail!("TPROXY child exited before readiness: {status}");
        }
        if Instant::now() >= deadline {
            if let Some(error) = read_tproxy_child_error(status_path) {
                bail!("TPROXY child did not report readiness before deadline; {error}");
            }
            bail!("TPROXY child did not report readiness before deadline");
        }
        tokio::time::sleep(Duration::from_millis(25)).await;
    }
}

fn tproxy_status_path(runtime_id: u64) -> PathBuf {
    // runtime ids restart at 1 in every process: two servers on one host would share csqtt-tproxy-1.sock
    std::env::temp_dir().join(format!("{}-tproxy-{runtime_id}.sock", crate::swgpanel::instance()))
}

fn remove_tproxy_status_file(path: &Path) {
    let _ = std::fs::remove_file(path);
    let _ = std::fs::remove_file(tproxy_error_path(path));
}

fn tproxy_error_path(status_path: &Path) -> PathBuf {
    let mut path = status_path.to_path_buf();
    path.set_extension("err");
    path
}

pub(crate) fn write_tproxy_child_error(status_path: &Path, error: &str) {
    let error = trim_tproxy_child_error(error);
    if error.is_empty() {
        return;
    }
    let _ = std::fs::write(tproxy_error_path(status_path), error);
}

fn read_tproxy_child_error(status_path: &Path) -> Option<String> {
    let error = std::fs::read_to_string(tproxy_error_path(status_path)).ok()?;
    let error = trim_tproxy_child_error(&error);
    (!error.is_empty()).then_some(error)
}

fn trim_tproxy_child_error(error: &str) -> String {
    const MAX_ERROR_BYTES: usize = 1536;
    let mut compact = error
        .lines()
        .map(str::trim)
        .filter(|line| !line.is_empty())
        .collect::<Vec<_>>()
        .join("; ");
    if compact.len() <= MAX_ERROR_BYTES {
        return compact;
    }
    let mut end = MAX_ERROR_BYTES;
    while end > 0 && !compact.is_char_boundary(end) {
        end -= 1;
    }
    compact.truncate(end);
    compact.push_str("...");
    compact
}

#[cfg(unix)]
fn request_tproxy_status(path: &Path) -> Option<crate::tproxy::TproxyStatsSnapshot> {
    use std::os::unix::net::UnixStream;

    let mut stream = UnixStream::connect(path).ok()?;
    stream
        .set_read_timeout(Some(Duration::from_millis(100)))
        .ok()?;
    stream
        .set_write_timeout(Some(Duration::from_millis(100)))
        .ok()?;
    stream.write_all(&[0x53]).ok()?;
    let mut payload = Vec::with_capacity(256);
    stream.read_to_end(&mut payload).ok()?;
    serde_json::from_slice(&payload).ok()
}

#[cfg(not(unix))]
fn request_tproxy_status(_path: &Path) -> Option<crate::tproxy::TproxyStatsSnapshot> {
    None
}

async fn stop_tproxy_child(mut child: Child) {
    if child.try_wait().ok().flatten().is_some() {
        return;
    }
    let _ = child.kill();
    let deadline = Instant::now() + Duration::from_secs(3);
    loop {
        if child.try_wait().ok().flatten().is_some() || Instant::now() >= deadline {
            return;
        }
        tokio::time::sleep(Duration::from_millis(25)).await;
    }
}

/// Whether the SOCKS5 server answers a TCP connect at `target` (the profile's host and port, M-19).
pub(crate) async fn port_is_listening(target: SocketAddr) -> bool {
    matches!(
        tokio::time::timeout(Duration::from_millis(1500), TcpStream::connect(target)).await,
        Ok(Ok(_))
    )
}

async fn verify_socks5_udp_associate(config: &LocalProxyProfile) -> Result<()> {
    let destination = SocketAddr::from((Ipv4Addr::UNSPECIFIED, 0));
    let (_control_stream, relay_addr) = socks_command(config, 0x03, destination)
        .await
        .context("SOCKS5 UDP ASSOCIATE preflight failed")?;
    if !matches!(relay_addr, SocketAddr::V4(_)) {
        bail!("SOCKS5 UDP ASSOCIATE returned an IPv6 relay address; CSQTT TPROXY is IPv4-only");
    }
    Ok(())
}

pub fn validate_config(config: &LocalProxyProfile) -> Result<()> {
    if config.port == 0 {
        bail!("SOCKS5 port must be in range 1-65535");
    }
    // M-19: an IPv4 address (the TPROXY path is IPv4-only and the forwarder has no resolver), one a SOCKS5 server can
    // have: not 0.0.0.0, broadcast or multicast
    match config.host.trim().parse::<Ipv4Addr>() {
        Ok(ip) if !ip.is_unspecified() && !ip.is_broadcast() && !ip.is_multicast() => {}
        _ => bail!("SOCKS5 host must be an IPv4 address, e.g. 127.0.0.1 (got {:?})", config.host),
    }
    if config.username.len() > u8::MAX as usize || config.password.len() > u8::MAX as usize {
        bail!("SOCKS5 username and password must not exceed 255 bytes");
    }
    if config.username.is_empty() && !config.password.is_empty() {
        bail!("SOCKS5 username is required when a password is set");
    }
    if config
        .username
        .chars()
        .chain(config.password.chars())
        .any(char::is_control)
    {
        bail!("SOCKS5 credentials must not contain control characters");
    }
    Ok(())
}

fn ensure_linux_platform() -> Result<()> {
    #[cfg(not(target_os = "linux"))]
    bail!("local SOCKS5 policy routing is supported only on Linux servers");
    #[cfg(target_os = "linux")]
    Ok(())
}

pub(crate) async fn socks_command(
    config: &LocalProxyProfile,
    command: u8,
    destination: SocketAddr,
) -> Result<(TcpStream, SocketAddr)> {
    let proxy = config.socks_addr();
    let mut stream = tokio::time::timeout(SOCKS_COMMAND_TIMEOUT, TcpStream::connect(proxy))
        .await
        .context("local SOCKS5 connection timed out")??;
    stream.set_nodelay(true).ok();

    let method = if config.username.is_empty() {
        0x00
    } else {
        0x02
    };
    stream.write_all(&[0x05, 0x01, method]).await?;
    let mut greeting = [0u8; 2];
    stream.read_exact(&mut greeting).await?;
    if greeting != [0x05, method] {
        bail!("SOCKS5 authentication method was rejected");
    }

    if method == 0x02 {
        let username = config.username.as_bytes();
        let password = config.password.as_bytes();
        let mut auth = Vec::with_capacity(3 + username.len() + password.len());
        auth.extend_from_slice(&[0x01, username.len() as u8]);
        auth.extend_from_slice(username);
        auth.push(password.len() as u8);
        auth.extend_from_slice(password);
        stream.write_all(&auth).await?;
        let mut response = [0u8; 2];
        stream.read_exact(&mut response).await?;
        if response != [0x01, 0x00] {
            bail!("SOCKS5 username or password is incorrect");
        }
    }

    let mut request = vec![0x05, command, 0x00];
    append_socks_address(&mut request, destination);
    stream.write_all(&request).await?;
    let mut response = [0u8; 4];
    stream.read_exact(&mut response).await?;
    if response[0] != 0x05 || response[1] != 0x00 || response[2] != 0x00 {
        bail!("SOCKS5 command {command} failed with reply {}", response[1]);
    }
    let mut bound = read_socks_address(&mut stream, response[3]).await?;
    if bound.ip().is_unspecified() {
        bound.set_ip(proxy.ip());
    }
    Ok((stream, bound))
}

pub(crate) fn append_socks_address(target: &mut Vec<u8>, address: SocketAddr) {
    match address {
        SocketAddr::V4(value) => {
            target.push(0x01);
            target.extend_from_slice(&value.ip().octets());
        }
        SocketAddr::V6(value) => {
            target.push(0x04);
            target.extend_from_slice(&value.ip().octets());
        }
    }
    target.extend_from_slice(&address.port().to_be_bytes());
}

async fn read_socks_address(stream: &mut TcpStream, atyp: u8) -> Result<SocketAddr> {
    match atyp {
        0x01 => {
            let mut bytes = [0u8; 6];
            stream.read_exact(&mut bytes).await?;
            Ok(SocketAddr::from((
                Ipv4Addr::new(bytes[0], bytes[1], bytes[2], bytes[3]),
                u16::from_be_bytes([bytes[4], bytes[5]]),
            )))
        }
        0x04 => {
            let mut bytes = [0u8; 18];
            stream.read_exact(&mut bytes).await?;
            let mut ip = [0u8; 16];
            ip.copy_from_slice(&bytes[..16]);
            Ok(SocketAddr::from((
                std::net::Ipv6Addr::from(ip),
                u16::from_be_bytes([bytes[16], bytes[17]]),
            )))
        }
        0x03 => {
            let length = stream.read_u8().await? as usize;
            let mut bytes = vec![0u8; length + 2];
            stream.read_exact(&mut bytes).await?;
            let host =
                std::str::from_utf8(&bytes[..length]).context("invalid SOCKS5 relay host")?;
            let port = u16::from_be_bytes([bytes[length], bytes[length + 1]]);
            tokio::net::lookup_host((host, port))
                .await?
                .next()
                .context("SOCKS5 relay host did not resolve")
        }
        _ => bail!("invalid SOCKS5 address type {atyp}"),
    }
}

pub(crate) fn socks_udp_response(packet: &[u8]) -> Result<(SocketAddr, &[u8])> {
    if packet.len() < 4 || packet[0] != 0 || packet[1] != 0 || packet[2] != 0 {
        bail!("invalid SOCKS5 UDP response header");
    }
    let address_len = match packet[3] {
        0x01 => 4usize,
        0x04 => 16,
        0x03 => bail!("SOCKS5 UDP responses must carry an IP address"),
        atyp => bail!("invalid SOCKS5 UDP address type {atyp}"),
    };
    let header_end = 4 + address_len + 2;
    if header_end > packet.len() {
        bail!("short SOCKS5 UDP response");
    }
    let address = &packet[4..4 + address_len];
    let ip = if address_len == 4 {
        std::net::IpAddr::V4(Ipv4Addr::new(
            address[0], address[1], address[2], address[3],
        ))
    } else {
        let mut bytes = [0u8; 16];
        bytes.copy_from_slice(address);
        std::net::IpAddr::V6(std::net::Ipv6Addr::from(bytes))
    };
    let port = u16::from_be_bytes([packet[4 + address_len], packet[5 + address_len]]);
    Ok((SocketAddr::new(ip, port), &packet[header_end..]))
}

/// What an exit coming up writes. The host-wide three only when the server tunes the host (S5: `--host-tuning=auto`
/// without `--no-nat`); the TUN's own reverse-path filter always (stock: csqtt1), which is the one the TPROXY path needs:
/// the kernel takes the larger of `all` and the interface's value.
pub(crate) fn tproxy_sysctls(
    tuning: crate::swgpanel::HostTuning,
    no_nat: bool,
    iface: &str,
) -> Vec<String> {
    let mut settings = Vec::new();
    if crate::swgpanel::tunes_host_for(tuning, no_nat) {
        settings.extend(
            ["net.ipv4.ip_forward=1", "net.ipv4.conf.all.rp_filter=2", "net.ipv4.conf.default.rp_filter=2"]
                .map(str::to_owned),
        );
    }
    settings.push(format!("net.ipv4.conf.{iface}.rp_filter=2"));
    settings
}

async fn activate_tproxy(runtime_id: u64, port: u16) -> Result<()> {
    let _guard = POLICY_LOCK.lock().await;
    if crate::swgpanel::is_default_instance() {
        cleanup_legacy_proxy_policy().await; // stock's legacy 1066/0x422 — not a side instance's to touch (see startup)
    }
    for setting in tproxy_sysctls(
        crate::swgpanel::host_tuning(),
        crate::swgpanel::no_nat(),
        crate::swgpanel::iface(),
    ) {
        let _ = command_output("sysctl", &["-w", &setting]).await;
    }
    add_tproxy_shared_rules().await?;
    add_tproxy_rules(port).await?;
    let _ = command_output("ip", &["route", "flush", "cache"]).await;
    ACTIVE_RUNTIME.store(runtime_id, Ordering::Release);
    Ok(())
}

/// D7 / M-179: whether the clients' traffic must be blackholed. Only one state leaves from the VPS's own address: no exit
/// configured, or an exit whose owner chose «напрямую». A configured fail-closed exit that is not up blocks.
pub fn egress_blocked(profile: Option<&LocalProxyProfile>, route_up: bool) -> bool {
    matches!(profile, Some(p) if p.fail_closed) && !route_up
}

/// Installs (or removes) the block: `iif <tun> → table T`, T holding only `blackhole default`, IPv4 and IPv6. Packets to
/// the server's own addresses still match the local table first. Installing is idempotent and also repairs a missing
/// blackhole route (a rule into an empty table would fall through to main, i.e. direct).
async fn set_egress_block(on: bool) -> Result<()> {
    let _guard = POLICY_LOCK.lock().await;
    egress_block_locked(on).await
}

/// The caller holds POLICY_LOCK. While on, the blackhole route is replaced in place and the rule is added only when missing
/// or no longer in front (place_rule), so a re-assert never opens a moment in which client packets fall through to main.
async fn egress_block_locked(on: bool) -> Result<()> {
    let table = crate::swgpanel::egress_block_table();
    let iface = crate::swgpanel::iface();
    for family in ["-4", "-6"] {
        if !on {
            while command_success("ip", &[family, "rule", "del", "iif", iface, "table", table]).await {}
            let _ = command_output("ip", &[family, "route", "flush", "table", table]).await;
            continue;
        }
        let route = [family, "route", "replace", "blackhole", "default", "table", table];
        if family == "-4" {
            command_required("ip", &route).await?;
            place_rule(family, &["iif", iface], table, 0).await?;
        } else {
            // a host without IPv6 refuses these; its clients have no IPv6 to leak
            let _ = command_output("ip", &route).await;
            let _ = place_rule(family, &["iif", iface], table, 0).await;
        }
    }
    let _ = command_output("ip", &["route", "flush", "cache"]).await;
    Ok(())
}

static EGRESS_BLOCKED: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

/// How often our routing rules' place is looked at.
pub const PLACE_CHECK: Duration = Duration::from_secs(10);

/// The block, while it is on, put in front again.
pub async fn keep_egress_block() {
    if EGRESS_BLOCKED.load(Ordering::Acquire)
        && let Err(error) = set_egress_block(true).await
    {
        eprintln!("[LOCAL-PROXY] the block of the clients' traffic: {error:#}");
    }
}

/// Brings the block to the state `profile` and `route_up` call for. While blocked it is re-asserted on every call (the
/// proxy loop's pass), which repairs a route or rule someone removed. Returns the new state when it changed.
pub async fn apply_egress(profile: Option<&LocalProxyProfile>, route_up: bool) -> Result<Option<bool>> {
    let on = egress_blocked(profile, route_up);
    let was = EGRESS_BLOCKED.load(Ordering::Acquire);
    if on || was {
        set_egress_block(on).await?;
    }
    EGRESS_BLOCKED.store(on, Ordering::Release);
    Ok((on != was).then_some(on))
}

/// Whether `rule`, a line of `ip rule`, can take a packet that came in by `iface` with `mark`. An address, a port or
/// anything else it asks for counts as «can».
fn rule_can_take(rule: &str, iface: &str, mark: u32) -> bool {
    let words: Vec<&str> = rule.split_whitespace().skip(1).collect();
    if words.first() == Some(&"not") {
        return true;
    }
    let after = |word: &str| words.iter().position(|w| *w == word).and_then(|at| words.get(at + 1)).copied();
    let number = |text: &str| match text.strip_prefix("0x") {
        Some(hex) => u32::from_str_radix(hex, 16).ok(),
        None => text.parse().ok(),
    };
    if after("iif").is_some_and(|name| name != iface) || after("oif").is_some() {
        return false;
    }
    let Some(asked) = after("fwmark") else { return true };
    let (value, mask) = asked.split_once('/').unwrap_or((asked, "0xffffffff"));
    match (number(value), number(mask)) {
        (Some(value), Some(mask)) => mark & mask == value,
        _ => true,
    }
}

fn rule_priority(rule: &str) -> Option<u32> {
    rule.split(':').next()?.trim().parse().ok()
}

fn rule_leads_to(rule: &str, table: &str) -> bool {
    rule.split_whitespace().skip_while(|word| *word != "lookup").nth(1) == Some(table)
}

/// The lowest priority past the local table's of another's rule in `rules` that can take our packets.
fn others_in_front(rules: &str, table: &str, iface: &str, mark: u32) -> Option<u32> {
    rules
        .lines()
        .filter(|rule| !rule_leads_to(rule, table) && rule_can_take(rule, iface, mark))
        .filter_map(rule_priority)
        .filter(|priority| *priority > 0)
        .min()
}

/// Puts `selector → table` in front of every other rule that can take the same packets (`mark`: theirs, 0 for none): at the
/// table's own number, where 2.5 and 2.6 had it, unless another's stands there or earlier. A rule added with no priority goes
/// in front of all that are there (wg-quick's two for a full tunnel do), so the place is looked at again and again. The new
/// rule is added before the old one goes. True when something had to be done.
async fn place_rule(family: &str, selector: &[&str], table: &str, mark: u32) -> Result<bool> {
    let rules = command_output("ip", &[family, "rule", "show"]).await?;
    let ahead = others_in_front(&rules, table, crate::swgpanel::iface(), mark);
    let ours: Vec<u32> = rules.lines().filter(|rule| rule_leads_to(rule, table)).filter_map(rule_priority).collect();
    if let [only] = ours[..]
        && ahead.is_none_or(|priority| only < priority)
    {
        return Ok(false);
    }
    let own: u32 = table.parse().context("policy table number")?;
    let place = match ahead {
        Some(priority) if priority <= own => (priority - 1).max(1),
        _ => own,
    };
    let rule = |act: &'static str, priority: &str| -> Vec<String> {
        let mut args: Vec<String> = [family, "rule", act].map(str::to_owned).to_vec();
        args.extend(selector.iter().map(|word| (*word).to_owned()));
        args.extend(["priority", priority, "table", table].map(str::to_owned));
        args
    };
    for priority in std::iter::once(place).chain(ours) {
        let act = if priority == place { "add" } else { "del" };
        let args = rule(act, &priority.to_string());
        let args: Vec<&str> = args.iter().map(String::as_str).collect();
        if act == "add" {
            // (there already when only another of ours had to go)
            if !rules.lines().any(|rule| rule_leads_to(rule, table) && rule_priority(rule) == Some(place)) {
                command_required("ip", &args).await?;
            }
        } else {
            let _ = command_output("ip", &args).await;
        }
    }
    Ok(true)
}

/// `fwmark M iif <tun> → table T`, T holding only `local default dev lo`: the packets TPROXY marked reach its socket.
/// With net.ipv4.conf.all.src_valid_mark=1 (wg-quick sets it for a full tunnel) the kernel looks up the way BACK to a
/// packet's source under the packet's mark too. A rule by the mark alone answers that lookup with T's `local default`, the
/// source then reads as an address of our own, and every TCP and UDP packet of every client is dropped. That lookup comes in
/// by the loopback, so the rule names the tunnel.
async fn place_tproxy_rule() -> Result<bool> {
    let mark = crate::swgpanel::tproxy_mark();
    let value = mark.split('/').next().and_then(|hex| u32::from_str_radix(hex.trim_start_matches("0x"), 16).ok());
    place_rule(
        "-4",
        &["fwmark", mark, "iif", crate::swgpanel::iface()],
        crate::swgpanel::tproxy_table(),
        value.context("TPROXY mark")?,
    )
    .await
}

/// Every rule to the proxy's table: ours at any place, and an older server's without the `iif`.
async fn remove_tproxy_rule() {
    while command_success(
        "ip",
        &["rule", "del", "fwmark", crate::swgpanel::tproxy_mark(), "table", crate::swgpanel::tproxy_table()],
    )
    .await
    {}
}

async fn add_tproxy_shared_rules() -> Result<()> {
    remove_tproxy_rule().await;
    place_tproxy_rule().await?;
    set_tproxy_route().await
}

async fn set_tproxy_route() -> Result<()> {
    command_required(
        "ip",
        &[
            "route",
            "replace",
            "local",
            "0.0.0.0/0",
            "dev",
            "lo",
            "table",
            crate::swgpanel::tproxy_table(),
        ],
    )
    .await?;
    Ok(())
}

fn tproxy_comment(port: u16) -> String {
    format!("{}:{port}", crate::swgpanel::tproxy_tag())
}

async fn tproxy_interception_present(port: u16) -> bool {
    let port_arg = port.to_string();
    let comment = tproxy_comment(port);
    let iface = crate::swgpanel::iface();
    let subnet = crate::swgpanel::subnet_cidr();
    for protocol in ["tcp", "udp"] {
        if !command_success(
            "iptables",
            &[
                "-t",
                "mangle",
                "-C",
                "PREROUTING",
                "-i",
                iface,
                "-s",
                subnet,
                "-p",
                protocol,
                "-m",
                "comment",
                "--comment",
                &comment,
                "-j",
                "TPROXY",
                "--tproxy-mark",
                crate::swgpanel::tproxy_mark(),
                "--on-port",
                &port_arg,
            ],
        )
        .await
        {
            return false;
        }
    }
    true
}

fn spawn_rule_watchdog(port: u16, engine: tokio_util::sync::CancellationToken, log: LogFn) {
    tokio::spawn(async move {
        // our place among the routing rules every 10 s (one `ip rule`), the iptables rules every minute
        let mut ticker = tokio::time::interval(PLACE_CHECK);
        ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        ticker.tick().await;
        let mut ticks = 0u32;
        loop {
            tokio::select! {
                _ = engine.cancelled() => break,
                _ = ticker.tick() => {
                    let _guard = POLICY_LOCK.lock().await;
                    if engine.is_cancelled() {
                        break;
                    }
                    match place_tproxy_rule().await {
                        Ok(true) => {
                            println!("[LOCAL-PROXY] the proxy's routing rule put in front again");
                            let _ = set_tproxy_route().await;
                        }
                        Ok(false) => {}
                        Err(error) => eprintln!("[LOCAL-PROXY] the proxy's routing rule: {error:#}"),
                    }
                    ticks += 1;
                    if ticks % 6 == 0 && !tproxy_interception_present(port).await {
                        log(
                            "WARNING",
                            "TPROXY interception rules vanished (firewalld reload?); re-installing",
                        );
                        let reinstalled: Result<()> = async {
                            add_tproxy_shared_rules().await?;
                            add_tproxy_rules(port).await
                        }
                        .await;
                        if let Err(error) = reinstalled {
                            log(
                                "ERROR",
                                &format!("Failed to re-install TPROXY interception rules: {error:#}"),
                            );
                        }
                    }
                }
            }
        }
    });
}

async fn add_tproxy_rules(port: u16) -> Result<()> {
    cleanup_stale_tproxy_rules().await?;
    let port_arg = port.to_string();
    let comment = tproxy_comment(port);
    for protocol in ["tcp", "udp"] {
        command_required(
            "iptables",
            &[
                "-t",
                "mangle",
                "-I",
                "PREROUTING",
                "1",
                "-i",
                crate::swgpanel::iface(),
                "-s",
                crate::swgpanel::subnet_cidr(),
                "-p",
                protocol,
                "-m",
                "comment",
                "--comment",
                &comment,
                "-j",
                "TPROXY",
                "--tproxy-mark",
                crate::swgpanel::tproxy_mark(),
                "--on-port",
                &port_arg,
            ],
        )
        .await?;
    }
    // wg-quick's own chain, which can run after ours, gives every UDP packet the mark of its connection (0 for a client's):
    // the connection has TPROXY's mark too, then
    command_required(
        "iptables",
        &[
            "-t",
            "mangle",
            "-I",
            "PREROUTING",
            "1",
            "-i",
            crate::swgpanel::iface(),
            "-s",
            crate::swgpanel::subnet_cidr(),
            "-p",
            "udp",
            "-m",
            "comment",
            "--comment",
            &comment,
            "-j",
            "CONNMARK",
            "--set-xmark",
            crate::swgpanel::tproxy_mark(),
        ],
    )
    .await?;
    command_required(
        "iptables",
        &[
            "-t",
            "filter",
            "-I",
            "INPUT",
            "1",
            "-i",
            crate::swgpanel::iface(),
            "-s",
            crate::swgpanel::subnet_cidr(),
            "-m",
            "comment",
            "--comment",
            &comment,
            "-j",
            "ACCEPT",
        ],
    )
    .await?;
    Ok(())
}

async fn cleanup_stale_tproxy_rules() -> Result<()> {
    for (table, chain) in [
        ("mangle", "PREROUTING"),
        ("raw", "PREROUTING"),
        ("filter", "INPUT"),
    ] {
        let mut cleared = false;
        for _ in 0..8 {
            let rules = command_output("iptables", &["-t", table, "-S", chain]).await?;
            // this instance's tag only: stock and a side instance both clean up at every start
            let specs = marked_rule_specs(&rules, chain, &[crate::swgpanel::tproxy_tag()]);
            if specs.is_empty() {
                cleared = true;
                break;
            }
            for spec in specs {
                let mut args = vec!["-t", table, "-D", chain];
                args.extend(spec.iter().map(String::as_str));
                command_output("iptables", &args).await?;
            }
        }
        if !cleared {
            bail!("stale TPROXY rules remain in {table} {chain}");
        }
    }
    Ok(())
}

fn marked_rule_specs(rules: &str, chain: &str, markers: &[&str]) -> Vec<Vec<String>> {
    let prefix = format!("-A {chain}");
    rules
        .lines()
        .filter_map(|line| {
            let rest = line.strip_prefix(prefix.as_str())?;
            if !(rest.is_empty() || rest.starts_with(' ')) {
                return None;
            }
            markers
                .iter()
                .any(|marker| line.contains(marker))
                .then(|| iptables_spec_tokens(rest))
        })
        .collect()
}

fn iptables_spec_tokens(spec: &str) -> Vec<String> {
    let mut tokens = Vec::new();
    let mut current = String::new();
    let mut in_quotes = false;
    let mut in_token = false;
    for ch in spec.chars() {
        match ch {
            '"' => {
                in_quotes = !in_quotes;
                in_token = true;
            }
            ch if ch.is_whitespace() && !in_quotes => {
                if in_token {
                    tokens.push(std::mem::take(&mut current));
                    in_token = false;
                }
            }
            ch => {
                current.push(ch);
                in_token = true;
            }
        }
    }
    if in_token {
        tokens.push(current);
    }
    tokens
}

async fn remove_from_subnet_rule() {
    while command_success(
        "ip",
        &[
            "rule",
            "del",
            "from",
            crate::swgpanel::subnet_cidr(),
            "priority",
            LEGACY_POLICY_PRIORITY,
            "table",
            LEGACY_POLICY_TABLE,
        ],
    )
    .await
    {}
}

async fn drop_new_flow_mark_rules() {
    while command_success(
        "iptables",
        &[
            "-t",
            "mangle",
            "-D",
            "PREROUTING",
            "-s",
            crate::swgpanel::subnet_cidr(),
            "-m",
            "conntrack",
            "--ctstate",
            "NEW",
            "-m",
            "comment",
            "--comment",
            MARK_COMMENT,
            "-j",
            "CONNMARK",
            "--set-xmark",
            POLICY_MARK,
        ],
    )
    .await
    {}
}

async fn cleanup_mark_rules() {
    drop_new_flow_mark_rules().await;
    while command_success(
        "iptables",
        &[
            "-t",
            "mangle",
            "-D",
            "PREROUTING",
            "-s",
            crate::swgpanel::subnet_cidr(),
            "-m",
            "comment",
            "--comment",
            MARK_COMMENT,
            "-j",
            "CONNMARK",
            "--restore-mark",
        ],
    )
    .await
    {}
    while command_success(
        "ip",
        &[
            "rule",
            "del",
            "fwmark",
            POLICY_MARK,
            "priority",
            LEGACY_POLICY_PRIORITY,
            "table",
            LEGACY_POLICY_TABLE,
        ],
    )
    .await
    {}
}

async fn cleanup_nat_exemption(tun_name: &str) {
    for comment in [NAT_COMMENT, LEGACY_NAT_COMMENT] {
        while command_success(
            "iptables",
            &[
                "-t",
                "nat",
                "-D",
                "POSTROUTING",
                "-s",
                crate::swgpanel::subnet_cidr(),
                "-o",
                tun_name,
                "-m",
                "comment",
                "--comment",
                comment,
                "-j",
                "ACCEPT",
            ],
        )
        .await
        {}
    }
}

async fn cleanup_all_nat_exemptions() {
    let rules = command_output("iptables", &["-t", "nat", "-S", "POSTROUTING"])
        .await
        .unwrap_or_default();
    let mut interfaces = std::collections::BTreeSet::new();
    for line in rules.lines() {
        if (line.contains(NAT_COMMENT) || line.contains(LEGACY_NAT_COMMENT))
            && let Some(index) = line.find(" -o ")
            && let Some(interface) = line[index + 4..].split_whitespace().next()
        {
            interfaces.insert(interface.to_owned());
        }
    }
    for interface in interfaces {
        cleanup_nat_exemption(&interface).await;
    }
}

async fn cleanup_legacy_quic_rule() {
    while command_success(
        "iptables",
        &[
            "-D",
            "FORWARD",
            "-s",
            crate::swgpanel::subnet_cidr(),
            "-p",
            "udp",
            "--dport",
            "443",
            "-m",
            "comment",
            "--comment",
            LEGACY_QUIC_COMMENT,
            "-j",
            "REJECT",
            "--reject-with",
            "icmp-port-unreachable",
        ],
    )
    .await
    {}
}

async fn cleanup_legacy_proxy_policy() {
    tokio::join!(
        cleanup_legacy_quic_rule(),
        cleanup_mark_rules(),
        remove_from_subnet_rule(),
        cleanup_all_nat_exemptions()
    );
    let _ = command_output("ip", &["route", "flush", "table", LEGACY_POLICY_TABLE]).await;
}

async fn cleanup_shared_policy() {
    let stale_rules = cleanup_stale_tproxy_rules();
    let (stale_result, ()) = tokio::join!(stale_rules, remove_tproxy_rule());
    if let Err(error) = stale_result {
        eprintln!("[LOCAL-PROXY] stale TPROXY rule cleanup failed: {error:#}");
    }
    let _ = command_output("ip", &["route", "flush", "table", crate::swgpanel::tproxy_table()]).await;
    let _ = command_output("ip", &["route", "flush", "cache"]).await;
}

async fn verify_proxy_policy_clean() -> Result<()> {
    let mut rules = String::new();
    for (table, chain) in [
        ("filter", "INPUT"),
        ("filter", "FORWARD"),
        ("mangle", "PREROUTING"),
        ("mangle", "FORWARD"),
        ("raw", "PREROUTING"),
        ("nat", "POSTROUTING"),
    ] {
        if let Ok(chunk) = command_output("iptables", &["-t", table, "-S", chain]).await {
            rules.push_str(&chunk);
        }
    }
    let legacy: &[&str] = if crate::swgpanel::is_default_instance() {
        &[NAT_COMMENT, MARK_COMMENT, LEGACY_NAT_COMMENT, LEGACY_QUIC_COMMENT]
    } else {
        &[]
    };
    for marker in std::iter::once(crate::swgpanel::tproxy_tag()).chain(legacy.iter().copied()) {
        if rules.contains(marker) {
            bail!("stale netfilter rule remains: {marker}");
        }
    }
    let rules = command_output("ip", &["-4", "rule", "show"]).await?;
    for line in rules.lines() {
        let table = crate::swgpanel::tproxy_table();
        let mark = crate::swgpanel::tproxy_mark().split('/').next().unwrap_or_default();
        let owned_tproxy = line.contains(&format!("fwmark {mark}"))
            && line.contains(&format!("lookup {table}"));
        let owned_legacy = crate::swgpanel::is_default_instance()
            && line.trim_start().starts_with("1066:")
            && (line.contains("lookup 1066") || line.contains("fwmark 0x422"));
        if owned_tproxy || owned_legacy {
            bail!("stale policy rule remains: {}", line.trim());
        }
    }
    Ok(())
}

async fn command_success(program: &str, args: &[&str]) -> bool {
    command_output(program, args).await.is_ok()
}

async fn command_output(program: &str, args: &[&str]) -> Result<String> {
    let mut command = tokio::process::Command::new(program);
    command.kill_on_drop(true);
    if program == "iptables" {
        command.args(["-w", "2"]);
    }
    let output = tokio::time::timeout(COMMAND_TIMEOUT, command.args(args).output())
        .await
        .with_context(|| format!("timeout running {program} {}", args.join(" ")))?
        .with_context(|| format!("run {program}"))?;
    if !output.status.success() {
        bail!(
            "{} {} failed: {}",
            program,
            args.join(" "),
            String::from_utf8_lossy(&output.stderr).trim()
        );
    }
    Ok(String::from_utf8_lossy(&output.stdout).into_owned())
}

async fn command_required(program: &str, args: &[&str]) -> Result<()> {
    command_output(program, args).await.map(|_| ())
}

#[cfg(test)]
mod tests {
    use super::{
        marked_rule_specs, read_tproxy_child_error, remove_tproxy_status_file, socks_udp_response,
        tproxy_error_path, tproxy_start_error_is_retryable, validate_config,
        write_tproxy_child_error,
    };
    use crate::model::LocalProxyProfile;

    fn config() -> LocalProxyProfile {
        LocalProxyProfile {
            id: "test".to_owned(),
            name: "Test".to_owned(),
            port: 45000,
            username: String::new(),
            password: String::new(),
            fail_closed: true,
            host: "127.0.0.1".to_owned(),
        }
    }

    #[test]
    fn proxy_host_must_be_ipv4() {
        for ok in ["127.0.0.1", "172.20.0.7", " 10.0.0.1 "] {
            let value = LocalProxyProfile { host: ok.to_owned(), ..config() };
            assert!(validate_config(&value).is_ok(), "{ok}");
        }
        for bad in ["", "localhost", "::1", "0.0.0.0", "255.255.255.255", "224.0.0.1", "10.0.0.256", "10.0.0.1:1080"] {
            let value = LocalProxyProfile { host: bad.to_owned(), ..config() };
            assert!(validate_config(&value).is_err(), "{bad}");
        }
    }

    #[test]
    fn our_rule_goes_in_front_of_those_that_can_take_our_packets() {
        let front = |rules: &str| super::others_in_front(rules, "30001", "csqtt1", 0x7531);
        // a stock box: main and default stand behind 30001
        let stock = "0:\tfrom all lookup local\n32766:\tfrom all lookup main\n32767:\tfrom all lookup default\n";
        assert_eq!(front(stock), Some(32766));
        // wg-quick's full tunnel raised over our rule
        let raised = "0:\tfrom all lookup local\n29999:\tfrom all lookup main suppress_prefixlength 0\n\
            30000:\tnot from all fwmark 0xca6c lookup 51820\n30001:\tfrom all fwmark 0x7531/0x7531 iif csqtt1 lookup 30001\n";
        assert_eq!(front(raised), Some(29999));
        // never another csqtt server's: two would go in front of each other for ever
        for other in ["fwmark 0x7532/0x7532 iif csqttb1", "fwmark 0x7532/0x7532", "iif csqttb1"] {
            assert_eq!(front(&format!("0:\tfrom all lookup local\n30000:\tfrom all {other} lookup 30002\n")), None, "{other}");
        }
        // nor one that asks for another mark or for a packet of the box's own
        assert_eq!(front("100:\tfrom all fwmark 0xca6c lookup 7\n101:\tfrom all oif eth0 lookup 7\n"), None);
        assert_eq!(front("100:\tfrom 10.66.67.0/24 lookup 7\n"), Some(100));
        assert_eq!(front("100:\tfrom all fwmark 0x1/0x1 lookup 7\n"), Some(100), "our mark has that bit");
        assert_eq!(super::others_in_front("100:\tfrom all fwmark 0x1/0x1 lookup 7\n", "30011", "csqtt1", 0), None);
    }

    #[test]
    fn egress_blocks_when_proxy_down() {
        // D7 / M-179: a configured fail-closed exit that is not up blocks — whatever made it go down (no route yet,
        // the port stopped answering, the forwarder failed to connect): all of them reach apply_egress with route_up false
        let profile = config();
        assert!(super::egress_blocked(Some(&profile), false));
        assert!(!super::egress_blocked(Some(&profile), true), "unlocked only once the TPROXY route is up");
    }

    #[test]
    fn egress_direct_only_when_chosen() {
        let direct = LocalProxyProfile { fail_closed: false, ..config() };
        assert!(!super::egress_blocked(Some(&direct), false), "the owner chose «напрямую»");
        assert!(!super::egress_blocked(None, false), "no exit configured: the VPS's own route, as always");
    }

    #[test]
    fn validates_proxy_credentials() {
        assert!(validate_config(&config()).is_ok());
        let mut value = config();
        value.password = "password".to_owned();
        assert!(validate_config(&value).is_err());
        value.username = "user\nname".to_owned();
        assert!(validate_config(&value).is_err());
    }

    #[test]
    fn parses_socks5_udp_ipv4_response() {
        let mut packet = vec![0, 0, 0, 1, 1, 1, 1, 1, 0, 53];
        packet.extend_from_slice(b"dns");
        let (source, payload) = socks_udp_response(&packet).unwrap();
        assert_eq!(payload, b"dns");
        assert_eq!(source, "1.1.1.1:53".parse().unwrap());
    }

    #[test]
    fn locates_quoted_tproxy_rules_by_chain_position() {
        let rules = concat!(
            "-P PREROUTING ACCEPT\n",
            "-A PREROUTING -i csqtt1 -p udp -m comment --comment \"CSQTT_TPROXY:10669\" -j TPROXY\n",
            "-A PREROUTING -p tcp -j ACCEPT\n",
            "-A PREROUTING -i csqtt1 -p tcp -m comment --comment \"CSQTT_TPROXY:10669\" -j TPROXY\n",
        );
        let specs = marked_rule_specs(rules, "PREROUTING", &["CSQTT_TPROXY"]);
        assert_eq!(specs.len(), 2);
        assert_eq!(
            specs[0],
            [
                "-i",
                "csqtt1",
                "-p",
                "udp",
                "-m",
                "comment",
                "--comment",
                "CSQTT_TPROXY:10669",
                "-j",
                "TPROXY"
            ]
        );
        assert_eq!(specs[1][3], "tcp");
    }

    #[test]
    fn ignores_other_chains_and_empty_output() {
        let rules = concat!(
            "-A INPUT -m comment --comment \"CSQTT_TPROXY:10669\" -j ACCEPT\n",
            "-A PREROUTING -p tcp -j ACCEPT\n",
        );
        assert!(marked_rule_specs(rules, "PREROUTING", &["CSQTT_TPROXY"]).is_empty());
        assert!(marked_rule_specs("", "PREROUTING", &["CSQTT_TPROXY"]).is_empty());
    }

    #[test]
    fn tproxy_child_startup_error_is_compact_and_cleaned_with_status() {
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let status_path = std::env::temp_dir().join(format!("csqtt-tproxy-test-{unique}.sock"));
        let error_path = tproxy_error_path(&status_path);

        write_tproxy_child_error(
            &status_path,
            "bind TPROXY child 10667\n\nCaused by:\n    transparent UDP socket: Address already in use",
        );
        let error = read_tproxy_child_error(&status_path).unwrap();
        assert!(error.contains("bind TPROXY child 10667"));
        assert!(error.contains("transparent UDP socket: Address already in use"));
        assert!(!error.contains("\n"));

        std::fs::write(&status_path, b"status").unwrap();
        remove_tproxy_status_file(&status_path);
        assert!(!status_path.exists());
        assert!(!error_path.exists());
    }

    #[test]
    fn tproxy_start_retry_is_limited_to_busy_internal_ports() {
        assert!(tproxy_start_error_is_retryable(
            "bind TPROXY child 10667: Address already in use (os error 98)"
        ));
        assert!(!tproxy_start_error_is_retryable(
            "bind TPROXY child 10667: Operation not permitted (os error 1)"
        ));
    }
}
