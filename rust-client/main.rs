//! The core. The program (program.rs) and, on the iPhone, the static library (face.rs) are its two fronts.

mod adb;
#[cfg(test)]
mod adb_tests;
mod auth;
#[path = "../shared/call_shape.rs"]
mod call_shape;
#[path = "../shared/ice.rs"]
mod ice;
mod call_traffic;
mod captcha;
mod captcha_slider;
mod clock;
mod cpu_task;
pub mod direct_relay;
mod dial;
mod diag;
mod dispatcher;
mod dpi_split;
mod dns;
mod dns_ask;
#[path = "../shared/dion.rs"]
mod dion;
#[path = "../shared/dtls.rs"]
pub mod dtls;
mod events;
#[cfg(feature = "ios")]
mod face;
mod ice_stream;
#[path = "../shared/ip_fragments.rs"]
mod ip_fragments;
mod logging;
#[path = "../shared/mss_clamp.rs"]
mod mss_clamp;
mod namegen;
mod obfs;
mod packet;
mod ping;
mod probe;
mod profiles;
mod protocol;
mod proxy;
mod repair;
#[path = "../shared/rtp_shape.rs"]
mod rtp_shape;
mod seats;
mod server_watch;
mod session;
mod settings;
mod share;
mod sni;
#[path = "../shared/spsc_ring.rs"]
mod spsc_ring;
mod srtp_mode;
mod stack;
mod stats;
mod stream_demand;
mod stun_codec;
mod tun;
mod turn;
mod turn_core;
mod turn_endpoint;
mod turn_ip_pool;
#[path = "../shared/dns_question.rs"]
mod dns_question;
#[path = "../shared/turn_logins.rs"]
mod turn_logins;
mod server_logins;
mod turn_stream;
mod vk_account;
#[path = "../shared/vk_calls.rs"]
mod vk_calls;
mod vk_guest;
mod vk_js_calls;
mod vk_link;
#[path = "../shared/vk_teams.rs"]
mod vk_teams;
#[path = "../shared/vk_web.rs"]
mod vk_web;
#[path = "../shared/wire_protocol.rs"]
mod wire_protocol;
#[cfg(test)]
mod tls_hello_tests;
#[cfg(test)]
mod web_shape_tests;
mod worker;
mod wrap;

use anyhow::{Context, Result, bail};
use auth::{VkAuth, VkHashCheck};
use base64::{Engine, engine::general_purpose::STANDARD};
use captcha::CaptchaSolver;
use clap::Parser;
use dispatcher::{Dispatcher, Termination};
use dpi_split::DpiSplit;
use events::Events;
use obfs::ObfsMode;
use packet::{PacketPool, packet_pool_size};
use repair::RepairState;
use session::ShutdownCoordinator;
use srtp_mode::SrtpMode;
use stats::Stats;
use std::{
    collections::HashSet,
    io::BufRead,
    net::SocketAddr,
    sync::{
        Arc,
        atomic::{AtomicBool, AtomicUsize, Ordering},
    },
    time::Duration,
};
use tokio_util::sync::CancellationToken;
use turn_endpoint::TurnTransportMode;
use turn_ip_pool::{TurnIpPool, parse_custom_turn_ips};
use worker::{
    DemandGate, GROUPS_PER_CREDENTIAL, GroupContext, PauseGate, RuntimeParams,
    WORKER_START_INTERVAL, WORKERS_PER_GROUP, WorkerStartPacer, parse_hashes, parse_links, run_groups,
};
use wrap::derive_wrap_key;

const EXIT_NORMAL: i32 = 0;
const EXIT_FATAL: i32 = 1;
const EXIT_TUN_LOST: i32 = 3;
const MAX_VK_HASHES: usize = 6;
pub const MAX_WORKERS: usize = 100;
const STREAMS_PER_RUNTIME_WORKER: usize = 8;
const STDIN_QUEUE_CAPACITY: usize = 64;
/// An `UPDATE_DOMAINS` carries the largest rule a server sends (card p3-core-words): a line past this ends the run.
const MAX_STDIN_LINE_BYTES: usize = 4 * 1024 * 1024;
type StdinLine = std::io::Result<String>;

#[derive(Parser)]
#[command(disable_help_flag = true)]
struct Arguments {
    #[arg(long, default_value = "")]
    turn: String,
    #[arg(long = "custom-turn-ips", default_value = "")]
    custom_turn_ips: String,
    #[arg(long, default_value = "")]
    port: String,
    #[arg(long, default_value = "127.0.0.1:9000")]
    listen: String,
    #[arg(long, default_value = "", allow_hyphen_values = true)]
    vk: String,
    #[arg(long, default_value = "manual")]
    vk_hash_mode: String,
    #[arg(long, default_value = "")]
    peer: String,
    #[arg(short = 'n', long, default_value_t = 18)]
    workers: usize,
    #[arg(long, default_value_t = 0)]
    runtime_threads: usize,
    #[arg(long, default_value = "vkcalls")]
    vk_auth_mode: String,
    /// «Свой звонок»'s «Авторизация» (card p3-teams-guests): `guest` — a VK Teams guest, never the account; `auto` — the
    /// guest first, the account when VK refuses the guest or does not answer; `account` — the account only (what a
    /// caller that does not say gets: the way before this card). Any other value refuses to start.
    #[arg(long = "vk-identity", default_value = "account")]
    vk_identity: String,
    /// «По ссылкам»'s main call provider (card p3-dion, plan CALL-PROVIDERS §17.3 K2, D37): `vk` (what a caller that does
    /// not say gets) or `dion`; the other is the reserve when the run holds its links. Read under «По ссылкам» only. Any
    /// other value refuses to start.
    #[arg(long = "provider", default_value = "vk")]
    provider: String,
    #[arg(long, default_value = "auto")]
    captcha_mode: String,
    #[arg(long, default_value = "chrome")]
    fingerprint: String,
    #[arg(long, default_value = "")]
    client_ids: String,
    #[arg(long, default_value = "unified")]
    obfs: String,
    #[arg(long, default_value = "udp")]
    turn_transport: String,
    /// TURN over TCP/TLS only: write the stream's setup bytes in pieces (off, light, medium, heavy).
    #[arg(long, default_value = "off")]
    dpi_split: String,
    /// Never send the TTL-1 first piece of the DPI split's ClientHello.
    #[arg(long, default_value_t = false)]
    dpi_no_low_ttl: bool,
    #[arg(long, default_value = "dtls")]
    srtp_mode: String,
    /// D2: this server and password answered with keys bound to the password before (the app's memory): no session of
    /// the run sends its GETCONF under a handshake's own keys
    #[arg(long, default_value_t = false)]
    require_bind: bool,
    /// Card p3-from-server-start: this run began as «С сервера» and goes on as «Свой звонок»; the server's logins are taken
    /// for the app to keep, so the next start is «С сервера» again
    #[arg(long, default_value_t = false)]
    keep_server_logins: bool,
    /// Card p3-dns-question: the resolvers of the network under the VPN, addresses with commas between. «С сервера» asks
    /// them when the server itself does not answer; without them it asks public ones.
    #[arg(long, default_value = "")]
    network_dns: String,
    #[arg(long = "gen", default_value_t = 0)]
    generation: u64,
    #[arg(long, default_value = "")]
    salt: String,
    #[arg(long, default_value = "")]
    tun_uds: String,
    /// Card p3-share-path («Раздать VPN»): the socket the app hands the share tun over, beside the VPN's (share.rs)
    #[arg(long, default_value = "")]
    share_uds: String,
    /// Card p3-proxy-core («Только прокси»): a SOCKS5 port in the TUN's place (proxy.rs)
    #[arg(long, default_value_t = false)]
    proxy: bool,
    #[arg(long, default_value_t = false)]
    validate_vk_hashes: bool,
    /// Card p3-ping-light: one press of «Пинг» (ping.rs) — the rows on stdin, a `PING` event each, no session
    #[arg(long, default_value_t = false)]
    ping: bool,
    /// Card p3-share-pairing: one job with the phone's own Wireless debugging (adb.rs) — on stdin, an `ADB` event back
    #[arg(long, default_value_t = false)]
    adb: bool,
    /// Card p3-create-links: «Создать ссылку» on the VK Teams tab — a guest makes one call with a join link and hangs up; a
    /// `TEAMS_LINK` event, no session
    #[arg(long = "make-teams-link", default_value_t = false)]
    make_teams_link: bool,
    /// Card p3-vk-link: «Создать ссылку» on the VK tab — the account on stdin plans one call; a `VK_LINK` event, no session
    #[arg(long = "make-vk-link", default_value_t = false)]
    make_vk_link: bool,
    #[arg(long = "domain-routing", default_value_t = false)]
    domain_routing: bool,
    #[arg(long = "template-domains", default_value_t = false)]
    template_domains: bool,
    #[arg(long = "domain-whitelist", default_value_t = false)]
    domain_whitelist: bool,
    #[arg(long = "direct-domains", default_value = "")]
    direct_domains: String,
    #[arg(long = "domains-file")]
    domains_file: Vec<String>,
    #[arg(long = "ip-routing", default_value_t = false)]
    ip_routing: bool,
    #[arg(long = "ip-whitelist", default_value_t = false)]
    ip_whitelist: bool,
    #[arg(long = "direct-ips", default_value = "")]
    direct_ips: String,
    #[arg(long = "exact-workers", default_value_t = false)]
    exact_workers: bool,
    /// «Динамически» (card p3-dynamic-streams): the run's count is its top; it holds 3 streams while the phone is
    /// quiet and grows to the top while something loads (stream_demand.rs)
    #[arg(long = "dynamic-workers", default_value_t = false)]
    dynamic_workers: bool,
    /// «По хешам» (`-vk-auth-mode account`): the streams on each hash, 1–10; the core makes the total itself
    #[arg(long = "streams-per-hash", default_value_t = DEFAULT_STREAMS_PER_HASH)]
    streams_per_hash: usize,
}

const DEFAULT_STREAMS_PER_HASH: usize = 3;
const MAX_STREAMS_PER_HASH: usize = 10;

/// The program's whole life: ends the process.
pub fn program() {
    std::panic::set_hook(Box::new(|info| {
        let msg = format!("[PANIC] Rust client task failed: {info}\n");
        #[cfg(unix)]
        unsafe {
            let _ = libc::write(libc::STDERR_FILENO, msg.as_ptr().cast(), msg.len());
        }
        #[cfg(not(unix))]
        {
            use std::io::Write;
            let mut stderr = std::io::stderr().lock();
            let _ = stderr.write_all(msg.as_bytes());
            let _ = stderr.flush();
        }
    }));
    std::process::exit(run_to_end(Arguments::parse_from(normalized_arguments(std::env::args()))));
}

/// One run from its arguments to its exit code. A process has one: the core keeps its state in globals.
fn run_to_end(mut arguments: Arguments) -> i32 {
    arguments.vk = resolve_vk_hashes(
        std::mem::take(&mut arguments.vk),
        settings::var(VK_HASHES_ENV),
    );
    let runtime = match build_runtime(runtime_worker_threads(
        arguments.workers,
        arguments.runtime_threads,
    )) {
        Ok(runtime) => runtime,
        Err(error) => {
            eprintln!("[ФАТАЛ] {error:#}");
            return EXIT_FATAL;
        }
    };
    let exit_code = runtime.block_on(async {
        let running = tokio::spawn(run(arguments));
        #[cfg(feature = "ios")]
        let running = async {
            let abort = running.abort_handle();
            tokio::select! {
                ended = running => ended,
                _ = face::stopped_at_start() => {
                    abort.abort();
                    Ok(Ok(EXIT_NORMAL))
                }
            }
        };
        match running.await {
            Ok(Ok(code)) => code,
            Ok(Err(error)) => {
                crate::log_error!("[ФАТАЛ] {error:#}");
                EXIT_FATAL
            }
            Err(error) => {
                crate::log_error!("[ФАТАЛ] паника верхнего уровня изолирована: {error}");
                EXIT_FATAL
            }
        }
    });
    runtime.shutdown_timeout(Duration::from_secs(2));
    let _ = logging::shutdown(Duration::from_secs(1));
    exit_code
}

fn build_runtime(default_worker_threads: usize) -> Result<tokio::runtime::Runtime> {
    let mut builder = tokio::runtime::Builder::new_multi_thread();
    builder.worker_threads(default_worker_threads);
    builder
        .enable_all()
        .build()
        .context("создание Tokio runtime")
}

fn runtime_worker_threads(requested_workers: usize, configured_threads: usize) -> usize {
    let available = std::thread::available_parallelism()
        .map(|parallelism| parallelism.get())
        .unwrap_or(1);
    runtime_worker_threads_with_limit(requested_workers, configured_threads, available)
}

fn runtime_worker_threads_with_limit(
    requested_workers: usize,
    configured_threads: usize,
    available_threads: usize,
) -> usize {
    let available = available_threads.max(1);
    if configured_threads != 0 {
        return configured_threads.clamp(1, available);
    }
    normalize_worker_count(requested_workers)
        .div_ceil(STREAMS_PER_RUNTIME_WORKER)
        .clamp(1, available)
}

async fn run(arguments: Arguments) -> Result<i32> {
    // the core's own lookups ask these too (dns.rs), in every mode
    #[cfg(feature = "ios")]
    dns_ask::set_network(&arguments.network_dns);
    // the ping reads STOP itself, to give its relays back
    #[cfg(feature = "ios")]
    face::starting(!arguments.ping);
    if arguments.validate_vk_hashes {
        run_vk_hash_validation(&arguments).await?;
        return Ok(EXIT_NORMAL);
    }
    if arguments.ping {
        let device_key = settings::var(crate::protocol::DEVICE_KEY_ENV).unwrap_or_default();
        let cancel = CancellationToken::new();
        let parent = start_parent_monitor(cancel.clone());
        let ended = ping::run(profiles::profile(&arguments.fingerprint, &device_key), Events::from_env(), cancel).await;
        parent.abort();
        return ended;
    }
    if arguments.make_teams_link {
        return run_make_teams_link(&arguments).await;
    }
    if arguments.make_vk_link {
        return run_make_vk_link(&arguments).await;
    }
    if arguments.adb {
        let cancel = CancellationToken::new();
        let parent = start_parent_monitor(cancel.clone());
        let ended = adb::run(Events::from_env(), cancel).await;
        parent.abort();
        return ended;
    }
    let js_hash_mode = arguments.vk_hash_mode == "auto_js";
    // «С сервера» (card p3-vk-server-calls): the server's logins, no VK account and no VK request of the core's own
    let server_mode = arguments.vk_hash_mode == "server";
    let mut vk_auth_mode = if server_mode { "server".to_owned() } else { arguments.vk_auth_mode.clone() };
    // «По ссылкам» (`-vk-auth-mode account`): VK hashes joined by the account, VK Teams links joined by guests — which
    // the run takes is decided at its start (card p3-teams-links, plan CALL-PROVIDERS §13 C2)
    let links_way = !js_hash_mode && !server_mode && vk_auth_mode.eq_ignore_ascii_case("account");
    let mut js_auth_mode = if vk_auth_mode == "auto_js" && !js_hash_mode {
        crate::log_error!(
            "[КЛИЕНТ] Предупреждение: режим «Свой звонок» неприменим без своего звонка, переключаем на vkcalls"
        );
        vk_auth_mode = "vkcalls".to_owned();
        false
    } else {
        vk_auth_mode == "auto_js"
    };
    if arguments.peer.is_empty() || (!js_hash_mode && !server_mode && arguments.vk.is_empty()) {
        bail!("[КЛИЕНТ] Нужны -peer и ссылки VK");
    }
    let identity = vk_guest::Identity::parse(&arguments.vk_identity)?;
    let dion_first = match arguments.provider.trim().to_ascii_lowercase().as_str() {
        "vk" => false,
        "dion" => true,
        other => bail!("[КЛИЕНТ] Неизвестный провайдер: «{other}» (vk или dion)"),
    };
    // a VK Teams guest cannot join a VK call (M-T4, 1114), nor an account a Teams one: each kind its own identity.
    // «Свой звонок» reads them too (card p3-dion-account, §20.5 K1): the phone's own Dion room, when the app gives one
    let call_links = if links_way || js_hash_mode { parse_links(&arguments.vk) } else { worker::CallLinks::default() };
    let own_room = own_room_of(js_hash_mode, identity, &call_links.dion);
    let teams_first = links_way && identity != vk_guest::Identity::Account && !call_links.teams.is_empty();
    let own_identity = if js_hash_mode || links_way { identity } else { vk_guest::Identity::Account };
    let password = settings::var("CSQTT_PASSWORD").unwrap_or_default();
    if password.is_empty() {
        bail!("[КЛИЕНТ] Нужен пароль в переменной CSQTT_PASSWORD");
    }
    // B6: the device id comes from the app's install key; a client without one (an old app, csq-socks) is the
    // password's one legacy device on the server
    let device_key = settings::var(crate::protocol::DEVICE_KEY_ENV).unwrap_or_default();
    let device_id = crate::protocol::device_id(&device_key, &password);
    if device_id.is_none() && !device_key.trim().is_empty() {
        crate::log_error!(
            "[КЛИЕНТ] Ключ устройства не разобран (нужны 32 шестнадцатеричных знака): подключаемся без id устройства"
        );
    }
    let proxy_password = settings::var(proxy::PASSWORD_ENV).unwrap_or_default();
    if arguments.proxy && proxy_password.is_empty() {
        // without one any app of the phone could use the tunnel
        bail!("[КЛИЕНТ] Нужен пароль прокси в переменной {}", proxy::PASSWORD_ENV);
    }
    let mut stdin = spawn_stdin_reader();
    let cancel = CancellationToken::new();
    let captcha = CaptchaSolver::new(&arguments.captcha_mode, cancel.clone());
    let session_profile = profiles::profile(&arguments.fingerprint, &device_key);
    let events = Events::from_env();
    // S9: a run the app reads says `n1` — it gets the server's messages, which the app stores and shows
    crate::protocol::READS_NOTICES.store(events.enabled(), std::sync::atomic::Ordering::Relaxed);
    dns_ask::set_network(&arguments.network_dns);
    server_logins::KEEPS_FOR_NEXT.store(arguments.keep_server_logins, std::sync::atomic::Ordering::Relaxed);
    crate::protocol::OWNER_CONTROLS.store(
        settings::var(crate::protocol::OWNER_CONTROLS_ENV).is_some_and(|value| value == "1"),
        std::sync::atomic::Ordering::Relaxed,
    );
    crate::protocol::CARRIES_NETWORKS.store(
        settings::var(crate::protocol::CARRIES_NETWORKS_ENV).is_some_and(|value| value == "1"),
        std::sync::atomic::Ordering::Relaxed,
    );
    // both ways run on the phone's VK account (plan VK-ACCOUNT-ENTRY §2): its token and the install's device id come
    // first on stdin, and the app's fresh tokens later (`VK_TOKEN:`, taken off the control lines). «Свой звонок» under
    // «Авто» starts with no token — its first is asked when the run moves to the account — and «Без входа» uses none
    // (card p3-teams-guests).
    let bootstrap = if js_hash_mode || links_way { Some(read_vk_js_bootstrap(&mut stdin).await?) } else { None };
    // card p3-dion (§17.3 K4): which provider's links the run holds — VK: Teams links a guest joins, VK hashes the account
    // joins; Dion: rooms a guest joins. The reserve is the other provider, taken only on a refusal and only with its links.
    let dion_rooms = (links_way && !call_links.dion.is_empty()) || own_room;
    let vk_links = links_way
        && ((identity != vk_guest::Identity::Account && !call_links.teams.is_empty())
            || (identity != vk_guest::Identity::Guest && !call_links.vk.is_empty()));
    if links_way && identity == vk_guest::Identity::Guest && call_links.teams.is_empty() && !dion_rooms {
        // «Без входа» joins Teams links only (the app's start check stops before this)
        events.error(vk_guest::EVENT_LINKS_DEAD, "Нет рабочих ссылок VK Teams", true);
        bail!("[КЛИЕНТ] Нет ссылок VK Teams: «По ссылкам» с -vk-identity guest");
    }
    let account = match bootstrap {
        Some(bootstrap) if own_identity != vk_guest::Identity::Guest => {
            let hook = vk_account::CaptchaHook {
                solver: captcha.clone(),
                client: auth::captcha_client_for_profile(
                    Arc::new(primp::cookie::Jar::default()),
                    &session_profile,
                )?,
            };
            // the app and the core say «first token» of the same thing: a token in the bootstrap is the account's, also
            // under «Авто» (a restart of a run whose first token was given; the guest is still tried first), and none is
            // asked at the switch (the review's F4)
            let account = if deferred_first_token(own_identity, &bootstrap.token, dion_rooms) {
                vk_account::Account::connect_later(&bootstrap.device_id, &session_profile, Some(hook))?
            } else {
                vk_account::Account::connect(bootstrap, &session_profile, Some(hook))?
            };
            stdin = route_token_answers(stdin, account.clone());
            Some(account)
        }
        _ => None,
    };
    let cached_logins = if server_mode { read_turn_logins_bootstrap(&mut stdin).await? } else { None };
    let peer = resolve_peer(&arguments.peer).await?;
    // «Свой звонок» may make its call from here on: it reads STOP when it has started, and leaves the call
    #[cfg(feature = "ios")]
    face::starting(!js_hash_mode);
    let mode = ObfsMode::parse(&arguments.obfs)?;
    let turn_transport = TurnTransportMode::parse(&arguments.turn_transport)?;
    let dpi_split = effective_dpi_split(
        turn_transport,
        DpiSplit::parse(&arguments.dpi_split, arguments.dpi_no_low_ttl)?,
    );
    let srtp_mode = SrtpMode::parse(&arguments.srtp_mode)?;
    let wrap_key = derive_wrap_key(&password)?;
    let client_wrap_key = wrap_key;
    let mut js_calls = None;
    // «Свой звонок» under its «Авторизация» (card p3-teams-guests): the first guest, or the account's call, before the
    // tunnel starts. A start that cannot go on says why in a fatal event (inside), so the app stops instead of
    // restarting forever (M-47, amurcanov #48).
    let own_call = if js_hash_mode {
        let guests = if own_identity == vk_guest::Identity::Account {
            None
        } else {
            Some(vk_guest::Guests::new(Box::new(vk_account::HttpTransport::new(&session_profile)?)))
        };
        Some(Arc::new(
            vk_guest::OwnCall::new(own_identity, guests, account.clone(), js_auth_mode, events.clone()).with_reserve(own_room),
        ))
    } else {
        None
    };
    // «По ссылкам» with VK Teams links under «Без входа» or «Авто»: the first guest joins before the tunnel starts; «Авто»
    // whose guest is refused, unanswered or meets only dead links goes on with the account on the VK hashes (§13 C2).
    // Card p3-dion: rule 2 ([rule_two]) — the main provider first, the reserve when the main REFUSES by every identity the
    // run allows and the run holds the reserve's links; no answer is the network's and never moves.
    let transport = || vk_account::HttpTransport::new(&session_profile).map(|transport| Box::new(transport) as Box<dyn vk_guest::GuestTransport>);
    let vk_path = |others: bool| {
        let (account, call_links, events, cancel, transport) = (account.as_ref(), &call_links, &events, &cancel, &transport);
        let device_id = device_id.as_deref();
        async move {
            if teams_first {
                let guests = vk_guest::Guests::joining(
                    transport()?,
                    vk_guest::Links::new(call_links.teams.clone(), link_turn(device_id), events.clone()),
                );
                // «Авто» has the account to go on with only where a VK link is (the review's F1): with none it runs as
                // «Без входа»
                let auto = links_auto(identity, &call_links.vk);
                let run = Arc::new(vk_guest::LinkRun::new(guests, auto, events.clone(), cancel.clone()).with_reserve(others));
                return match run.start().await {
                    Ok(()) => Ok(Took::Runs(Some(run))),
                    Err(error) if auto => {
                        if account_after_guest(&error, account, &call_links.vk, events, others && error.refuses()).await? {
                            crate::log_error!("[VK TEAMS] {error}. Переход на аккаунт VK: ссылки VK");
                            events.identity("account", error.reason());
                            Ok(Took::Runs(None))
                        } else {
                            Ok(Took::Refused { reason: "closed", why: error.to_string() })
                        }
                    }
                    Err(error) if others && error.refuses() => Ok(Took::Refused { reason: "closed", why: error.to_string() }),
                    Err(error) => bail!("[VK TEAMS] {error}"),
                };
            }
            // no VK Teams run: VK's path is the account's on the VK hashes. With another provider to go to it must be ready
            // at the start — a VK link, the phone's account, its first token (asked now) — or VK refuses by every identity
            // the run allows (the review's F1); alone, today's start goes on and says its own stop
            if others && !account_ready(account, &call_links.vk).await {
                return Ok(Took::Refused { reason: "closed", why: "нет входа в VK по ссылкам VK".to_owned() });
            }
            Ok(Took::Runs(None))
        }
    };
    let dion_path = |others: bool| {
        let (call_links, events, cancel, transport) = (&call_links, &events, &cancel, &transport);
        let device_id = device_id.as_deref();
        async move {
            let rooms = vk_guest::Links::rooms(call_links.dion.clone(), link_turn(device_id), events.clone());
            let run = vk_guest::LinkRun::new(vk_guest::Guests::joining_dion(transport()?, rooms), false, events.clone(), cancel.clone())
                .with_reserve(others);
            let run = Arc::new(if own_room { run.own_room() } else { run });
            match run.start().await {
                Ok(()) => Ok(Took::Runs(Some(run))),
                // the phone's own room is dead (its CALL_UNAVAILABLE said): the app's to replace, never rule 2's (K3)
                Err(vk_guest::GuestError::LinksDead) if own_room => Err(own_room_dead_at_start(cancel, events, OWN_ROOM_GUARD).await),
                Err(error) if others && error.refuses() => {
                    let reason = if matches!(error, vk_guest::GuestError::LinksDead) { "rooms" } else { "closed" };
                    Ok(Took::Refused { reason, why: error.to_string() })
                }
                Err(error) => {
                    let (code, text) = error.dion_event();
                    events.error(code, text, true);
                    bail!("[DION] {error}")
                }
            }
        }
    };
    // card p3-dion-account (§20.5 K2): «Свой звонок» with the phone's own room — rule 2 between VK's own call as built and
    // the room's guests; the own call VK's path starts is kept for the run (K7)
    let own_started = std::sync::Mutex::new(None);
    let own_vk_path = |_others: bool| {
        let (own_call, own_started) = (own_call.as_ref(), &own_started);
        async move { own_vk_path(own_call.context("свой звонок не создан")?, own_started).await }
    };
    let link_run = if links_way {
        rule_two(dion_first, vk_links, dion_rooms, &events, vk_path, dion_path).await?
    } else if own_room {
        rule_two(dion_first, true, true, &events, own_vk_path, dion_path).await?
    } else {
        None
    };
    let account_entry = links_way && link_run.is_none();
    let mut own_call = own_call;
    if link_run.is_some() {
        vk_auth_mode = "links".to_owned();
        // an own call on Dion (K7): no VK creator exists to hold or leave — no ready channel, no own call for VkAuth
        js_auth_mode = false;
        own_call = None;
    }
    let hash_source = if let Some(own_call) = own_call.as_ref() {
        let (hash, active) = match own_started.into_inner().unwrap_or_else(std::sync::PoisonError::into_inner) {
            Some(started) => started,
            None => own_call.start().await?,
        };
        js_calls = active;
        hash
    } else if let Some(run) = link_run.as_ref() {
        // one stand-in hash: every group's credentials are a guest's join of one of the links (vk_guest::Links), named by
        // its provider in the credential lines
        if run.dion() { vk_guest::DION_HASH } else { vk_guest::GUEST_HASH }.to_owned()
    } else if server_mode {
        // one stand-in hash: every group is the server's, its credentials the group's logins (server_logins::get)
        "server".to_owned()
    } else {
        arguments.vk.clone()
    };
    let hashes: Vec<_> = parse_hashes(&hash_source)
        .into_iter()
        .take(MAX_VK_HASHES)
        .collect();
    if hashes.is_empty() {
        bail!("[КЛИЕНТ] Нет ссылок VK");
    }
    let (workers, group_size) = run_streams(
        account_entry,
        arguments.streams_per_hash,
        hashes.len(),
        arguments.exact_workers,
        arguments.workers,
    );
    let (workers, configured_workers) = if server_mode {
        let device = device_id.as_deref().and_then(|hex| u128::from_str_radix(hex, 16).ok());
        let (logins, from_server) = match server_logins::for_start(
            cached_logins,
            peer,
            &password,
            device,
            workers as u32,
            server_logins::DIRECT_TIMEOUT,
        )
        .await
        {
            Ok(started) => started,
            Err((code, message)) => {
                events.error(&code, &message, true);
                bail!("[С СЕРВЕРА] {message}");
            }
        };
        if from_server && let Ok(json) = serde_json::to_string(&logins) {
            events.turn_logins(&json);
        }
        let held = server_logins::ServerLogins::new(
            &logins,
            peer,
            Arc::from(password.as_str()),
            device,
            workers as u32,
            events.clone(),
        );
        server_logins::install(held.clone());
        // the streams the server allows the run (its password's limit): announced to the server; the run starts the
        // groups it holds logins for, the rest when the tunnel's push brings theirs (server_logins::cap_agreed)
        let allowed = if logins.streams > 0 { workers.min(logins.streams as usize) } else { workers }.max(1);
        if allowed < workers {
            crate::log_error!("[С СЕРВЕРА] Сервер разрешает {allowed} потоков из {workers}");
        }
        (held.cap(allowed), allowed)
    } else {
        (workers, workers)
    };
    let groups = workers.div_ceil(group_size);
    let client_ids: Vec<_> = arguments
        .client_ids
        .split(',')
        .map(str::trim)
        .filter(|value| !value.is_empty())
        .map(str::to_owned)
        .collect();
    let auth = Arc::new(VkAuth::new(
        &vk_auth_mode,
        session_profile,
        &client_ids,
        captcha.clone(),
        own_call.clone(),
        account.clone().filter(|_| account_entry),
        link_run.clone(),
        events.clone(),
    ));
    let stats = Arc::new(Stats {
        diag: diag::Diagnostics::from_env(),
        ..Stats::default()
    });
    let paused = Arc::new(PauseGate::new());
    let finish_js_calls = Arc::new(AtomicBool::new(false));
    let parent_task = start_parent_monitor(cancel.clone());
    events.process(std::process::id());
    let pool = PacketPool::new(packet_pool_size(MAX_WORKERS));
    let tun_uds = (!arguments.tun_uds.is_empty()).then_some(arguments.tun_uds.clone());
    let share_uds = (!arguments.share_uds.is_empty()).then_some(arguments.share_uds.clone());
    let mut direct_domains = crate::sni::parse_direct_domains(&arguments.direct_domains);
    let mut seen: std::collections::HashSet<String> = direct_domains.iter().cloned().collect();
    for file_path in &arguments.domains_file {
        if let Ok(content) = std::fs::read_to_string(file_path) {
            let file_domains = crate::sni::parse_direct_domains(&content);
            for domain in file_domains {
                if seen.insert(domain.clone()) {
                    direct_domains.push(domain);
                }
            }
        }
    }
    direct_domains.truncate(crate::sni::DOMAINS_MAX);
    let (direct_domains, forced_domains) = crate::sni::split_forced_domains(direct_domains);
    let ip_rules = crate::sni::parse_ip_rules(&arguments.direct_ips);
    let domain_routing = dispatcher::DomainRoutingConfig {
        enabled: arguments.domain_routing,
        template_domains: arguments.template_domains,
        direct_domains: direct_domains.into(),
        forced_domains: forced_domains.into(),
        is_whitelist: arguments.domain_whitelist,
        ip_routing_enabled: arguments.ip_routing,
        ip_is_whitelist: arguments.ip_whitelist,
        ip_rules: Arc::new(ip_rules),
    };
    let proxy = arguments.proxy.then(|| proxy::Proxy::new(proxy_password, events.clone()));
    let dispatcher_result = Dispatcher::start_with_domain_routing(
        &arguments.listen,
        tun_uds,
        share_uds,
        proxy.clone(),
        pool.clone(),
        stats.clone(),
        cancel.clone(),
        domain_routing,
        // the run's whole count, not the groups it starts with: a «С сервера» run that starts on a direct answer grows
        // to it when the push lands, and its inbound queue is sized once (the verify 2's R1; the same count elsewhere)
        configured_workers,
    )
    .await;
    let (dispatcher, local_port) = match dispatcher_result {
        Ok(value) => value,
        Err(error) => {
            if let Some(active) = js_calls.take() {
                active.leave_creator().await;
            }
            return Err(error);
        }
    };
    let demand = dispatcher.demand.clone();
    let sleep_task = tokio::spawn(clock::watch_sleep({
        let demand = demand.clone();
        move |gap| demand.slept(gap)
    }));
    let control_task = start_control_input(
        cancel.clone(),
        paused.clone(),
        demand.clone(),
        captcha,
        events.clone(),
        finish_js_calls.clone(),
        dispatcher.clone(),
        proxy,
        stdin,
    );
    let local_port: Arc<str> = Arc::from(local_port);
    let raw_turn_ips = if !arguments.custom_turn_ips.is_empty() {
        &arguments.custom_turn_ips
    } else {
        &arguments.turn
    };
    let turn_ip_pool = Arc::new(TurnIpPool::new(
        parse_custom_turn_ips(raw_turn_ips),
        MAX_WORKERS,
    ));
    let initial_workers = workers;
    let scale_notify = Arc::new(tokio::sync::Notify::new());
    let params_workers = Arc::new(AtomicUsize::new(initial_workers));
    if arguments.dynamic_workers {
        // before any group starts and before the logins can rescale: the target starts quiet from here
        stream_demand::install(stream_demand::StreamDemand::new(
            configured_workers,
            initial_workers,
            params_workers.clone(),
            scale_notify.clone(),
        ));
        crate::log_error!(
            "[ПОТОКИ] Динамически: в простое {}, при загрузке до {configured_workers}",
            params_workers.load(Ordering::Acquire)
        );
    } else {
        // a fixed count says the numbers it lets go of: with a dead link's handover on «По ссылкам» (card p3-dynamic-backlog),
        // with a relay that went silent (card p3-relay-later)
        stream_demand::install(stream_demand::StreamDemand::fixed(
            configured_workers,
            params_workers.clone(),
            scale_notify.clone(),
        ));
    }
    if let Some(held) = server_logins::ACTIVE_LOGINS.get() {
        held.scale_with(params_workers.clone(), scale_notify.clone());
    }
    let params = Arc::new(RuntimeParams {
        peer,
        turn_host: (!arguments.turn.is_empty()).then(|| Arc::from(arguments.turn.as_str())),
        turn_port: (!arguments.port.is_empty()).then(|| Arc::from(arguments.port.as_str())),
        turn_ip_pool,
        turn_transport,
        dpi_split,
        srtp_mode,
        hashes: hashes.into(),
        wrap_key,
        client_wrap_key,
        bind: Arc::new(session::ServerBinding::new(arguments.require_bind)),
        mode,
        generation: arguments.generation,
        salt: Arc::from(arguments.salt.as_str()),
        local_port: local_port.clone(),
        password: Arc::from(password.as_str()),
        device_id: device_id.map(Arc::from),
        workers: params_workers,
        configured_workers,
        group_size,
        account_entry,
    });
    // card p3-silent-start: a TURN server of the user's own choice carries every login, a new one too
    server_watch::set_has_others(params.turn_host.is_none() && !params.turn_ip_pool.is_custom() && auth.has_others());
    print_configuration(
        &arguments,
        auth.client_ids(),
        workers,
        groups,
        group_size,
        &params,
        &local_port,
    );
    let repair = RepairState::new(MAX_WORKERS);
    let stats_task = tokio::spawn(stats.clone().run(events.clone(), demand.clone(), cancel.clone()));
    // card p3-server-gone: whether the run's server still answers, while the tunnel is wanted
    let watch_task = tokio::spawn(server_watch::watch(dispatcher.clone(), stats.clone(), paused.clone(), cancel.clone()));
    let (config_tx, mut config_rx) = tokio::sync::mpsc::channel::<String>(32);
    let config_events = events.clone();
    let config_dispatcher = dispatcher.clone();
    let config_task = tokio::spawn(async move {
        let mut last_config = None;
        while let Some(config) = config_rx.recv().await {
            if last_config.as_deref() == Some(config.as_str()) {
                continue;
            }
            if let Some(value) = config.strip_prefix("TUNCONF:") {
                dns::mark_tunnel_active();
                let mut fields = value.splitn(3, ':');
                let ip = fields.next().unwrap_or_default();
                let dns = fields.next().unwrap_or_default();
                config_dispatcher.share.set_tunnel(ip);
                crate::log_error!("[КЛИЕНТ] Tunnel IP: {ip}/32 | DNS: {dns}");
            }
            config_events.config(&config);
            last_config = Some(config);
        }
    });
    let (ready_credential_tx, ready_credential_rx) =
        if should_leave_js_creator(js_hash_mode, js_auth_mode) {
            let (tx, rx) = tokio::sync::mpsc::unbounded_channel();
            (Some(tx), Some(rx))
        } else {
            (None, None)
        };
    let context = Arc::new(GroupContext {
        params,
        auth,
        dispatcher: dispatcher.clone(),
        pool,
        stats,
        events: events.clone(),
        paused,
        demand,
        config_tx,
        start_pacer: Arc::new(WorkerStartPacer::new(WORKER_START_INTERVAL)),
        credential_pacer: Arc::new(tokio::sync::Mutex::new(())),
        ready_credential_tx,
        config_sent: Arc::new(AtomicBool::new(false)),
        config_in_flight: Arc::new(AtomicBool::new(false)),
        server_stream_repair: Arc::new(AtomicBool::new(false)),
        repair,
        // review B2: only the run's own stop says DISCONNECT
        shutdown: Arc::new(ShutdownCoordinator::for_run(cancel.clone())),
        cancel: cancel.clone(),
        scale_notify,
    });
    // «Динамически» starts quiet: the creator waits for the groups that start, a later group joins the call a bot holds
    let required_ready_bots = required_js_ready_bots(match stream_demand::active() {
        Some(demand) if demand.is_dynamic() => context.params.workers.load(Ordering::Acquire).div_ceil(group_size),
        _ => groups,
    });
    if js_auth_mode && js_calls.is_some() {
        crate::log_error!("[VK JS] Создатель удерживает звонок");
    }
    let creator_leave_task = match (js_calls.as_ref(), ready_credential_rx) {
        (Some(active), Some(receiver)) => Some(tokio::spawn(leave_js_creator_after_ready_workers(
            active.clone(),
            receiver,
            required_ready_bots,
            cancel.clone(),
        ))),
        // a guest start of «Авто»: the account's call, if the run moves to it later, leaves its creator by the same rule;
        // «Без входа» never makes one, and nothing reads its readies (the review's N9)
        (None, Some(receiver)) => {
            if let Some(own_call) = own_call.as_ref().filter(|_| own_identity == vk_guest::Identity::Auto) {
                own_call.arm_creator_leave(receiver, required_ready_bots, cancel.clone());
            }
            None
        }
        _ => None,
    };
    let shutdown_events = events.clone();
    let tun_lost_events = events.clone();
    let tun_io_lost = dispatcher.tun_io_lost.clone();
    tokio::spawn(async move {
        loop {
            tun_io_lost.notified().await;
            tun_lost_events.tun_lost();
        }
    });
    let groups_future = run_groups(context);
    tokio::pin!(groups_future);
    let groups_completed = tokio::select! {
        _ = &mut groups_future => true,
        _ = tokio::signal::ctrl_c() => {
            crate::log_error!("[КЛИЕНТ] Получен сигнал завершения");
            cancel.cancel();
            false
        }
        _ = cancel.cancelled() => false,
    };
    cancel.cancel();
    if !groups_completed {
        groups_future.await;
    }
    dispatcher.shutdown().await;
    stats_task.abort();
    watch_task.abort();
    config_task.abort();
    control_task.abort();
    parent_task.abort();
    sleep_task.abort();
    let _ = stats_task.await;
    let _ = watch_task.await;
    let _ = config_task.await;
    let _ = control_task.await;
    let _ = parent_task.await;
    // the account's call an «Авто» switch made in the middle of the run ends as one made at its start
    let (switched_call, switched_leave) = own_call.as_ref().map_or((None, None), |own_call| own_call.take_switched());
    let creator_leave_task = creator_leave_task.or(switched_leave);
    if js_calls.is_none() {
        js_calls = switched_call;
    }
    if let Some(mut task) = creator_leave_task
        && tokio::time::timeout(Duration::from_secs(9), &mut task)
            .await
            .is_err()
    {
        task.abort();
        let _ = task.await;
    }
    if let Some(active) = js_calls.take() {
        if finish_js_calls.load(Ordering::Acquire) {
            active.finish().await;
        } else {
            active.leave_creator().await;
        }
    }
    let termination = dispatcher.termination();
    shutdown_events.stopped();
    crate::log_error!("[КЛИЕНТ] Все воркеры завершены");
    match termination {
        None => Ok(EXIT_NORMAL),
        Some(Termination::TunLost) => Ok(EXIT_TUN_LOST),
        Some(Termination::Fatal) => bail!("аварийное завершение TUN или UDP задачи"),
    }
}

/// How long a start whose own Dion room is dead waits for the app's new room before it stops (card p3-dion-account, §20.5
/// K3): the app's remake is bounded to 30 s, under it (§20.4).
const OWN_ROOM_GUARD: Duration = Duration::from_secs(60);

/// What VK's own call started at a «Свой звонок» start: the run's hash and the account's call when one was made.
type OwnStart = (String, Option<vk_js_calls::ActiveCalls>);

/// «Свой звонок» on the phone's own Dion room (card p3-dion-account, §20.5 K1, K7): a room given under «Авто» or «Свой
/// аккаунт» — «Без входа» uses no account, and the room is an account's. No room: today's own call exactly.
fn own_room_of(js_hash_mode: bool, identity: vk_guest::Identity, rooms: &[String]) -> bool {
    js_hash_mode && identity != vk_guest::Identity::Guest && !rooms.is_empty()
}

/// VK's path of «Свой звонок» beside the phone's own room (card p3-dion-account, §20.5 K2, K4): the own call's start as
/// built, kept in `started` for the run; VK refusing by every identity the run allows comes back unsaid (`OwnRefused`) as
/// rule 2's refusal. Any other end is the own call's stop, said inside it.
async fn own_vk_path(own_call: &vk_guest::OwnCall, started: &std::sync::Mutex<Option<OwnStart>>) -> Result<Took> {
    match own_call.start().await {
        Ok(start) => {
            *started.lock().unwrap_or_else(std::sync::PoisonError::into_inner) = Some(start);
            Ok(Took::Runs(None))
        }
        Err(error) => match error.downcast::<vk_guest::OwnRefused>() {
            Ok(refused) => Ok(Took::Refused { reason: "closed", why: refused.0 }),
            Err(error) => Err(error),
        },
    }
}

/// The phone's own Dion room is dead at the start (card p3-dion-account, §20.5 K3): its `CALL_UNAVAILABLE` was said, and
/// the app makes a new room and replaces this process — so the start waits for that and never ends by itself (the app
/// starts a run that ended with no fatal word again on the SAME parameters, which would race its remake). The run's cancel
/// ends the wait quietly; the guard, with no replacement, ends it with the own room's stop.
async fn own_room_dead_at_start(cancel: &CancellationToken, events: &Events, guard: Duration) -> anyhow::Error {
    crate::log_error!("[DION] {}: ждём новую комнату от приложения", vk_guest::DION_OWN_ROOM_DEAD_TEXT);
    tokio::select! {
        _ = cancel.cancelled() => anyhow::anyhow!("[DION] {}", vk_guest::DION_OWN_ROOM_DEAD_TEXT),
        _ = tokio::time::sleep(guard) => {
            events.error(vk_guest::EVENT_PROVIDERS_REFUSED, "rooms", true);
            anyhow::anyhow!("[DION] {}: новой комнаты нет за {} с", vk_guest::DION_OWN_ROOM_DEAD_TEXT, guard.as_secs())
        }
    }
}

/// «По ссылкам» under «Авто» goes on with the account only where the run holds a VK link the account can join (§13 C2; the
/// review's F1): with none, a guest that gets nothing ends the run with the guest's own word — never a restart toward the
/// account, never a token asked for nothing to join.
fn links_auto(identity: vk_guest::Identity, vk_links: &[String]) -> bool {
    identity == vk_guest::Identity::Auto && !vk_links.is_empty()
}

/// Where a phone's backup list of VK Teams links starts (§13 C3): its device id read as a number, so a server's phones
/// spread over the server's links; 0 without one (an old app, csq-socks).
fn link_turn(device_id: Option<&str>) -> usize {
    device_id.and_then(|hex| u64::from_str_radix(hex.get(..12)?, 16).ok()).unwrap_or(0) as usize
}

/// «По ссылкам» under «Авто» whose guest gave nothing at the start (§13 C2): the account on the VK hashes, its first token
/// asked now when the app gave none. No VK hash, or no account on the phone, ends the run with the guest path's reason (a
/// stop the app shows, as «Свой звонок»'s card A does); a refused account with the account's words.
/// Card p3-dion: with `reserve` (a Dion room in the run, and the guest REFUSED) the account's absence is VK refusing by
/// every identity: no stop is said, `Ok(false)` — the caller goes on with Dion (rule 2). `Ok(true)`: the account is ready.
/// What one provider's path made of a «По ссылкам» start (card p3-dion, rule 2).
enum Took {
    /// It runs: a guest's link run, or `None` — VK's account path on the VK hashes.
    Runs(Option<Arc<vk_guest::LinkRun>>),
    /// It refused by every identity the run allows — `reason` `rooms` (every Dion room dead or none) or `closed` — unsaid:
    /// [rule_two] says the switch or the stop. Only a path told another provider has links returns it.
    Refused { reason: &'static str, why: String },
}

/// Rule 2 at a «По ссылкам» start (card p3-dion; plan CALL-PROVIDERS §17.3 K4, §17.5, §17.9): the main provider's path;
/// on its REFUSAL the reserve's — only where the run holds the reserve's links — with `PROVIDER` said; the reserve refusing
/// too ends in `PROVIDERS_REFUSED`. A main with nothing to use leaves the other as the run's one provider, its own stops
/// standing (no switch said). Each path is called once at most; its `bool`: another provider has links, so a refusal
/// comes back unsaid. Err: a stop the path said — no answer is never the reserve's turn.
async fn rule_two<V, VF, D, DF>(
    dion_first: bool,
    vk_has: bool,
    dion_has: bool,
    events: &Events,
    vk: V,
    dion: D,
) -> Result<Option<Arc<vk_guest::LinkRun>>>
where
    V: FnOnce(bool) -> VF,
    VF: std::future::Future<Output = Result<Took>>,
    D: FnOnce(bool) -> DF,
    DF: std::future::Future<Output = Result<Took>>,
{
    // the reserve's turn, or a provider alone: a refusal is the run's end
    let last = |took: Took| match took {
        Took::Runs(run) => Ok(run),
        Took::Refused { reason, why } => {
            events.error(vk_guest::EVENT_PROVIDERS_REFUSED, reason, true);
            bail!("[КЛИЕНТ] Ни VK, ни Dion не пускают: {why}")
        }
    };
    if dion_first && dion_has {
        match dion(vk_has).await? {
            Took::Runs(run) => Ok(run),
            Took::Refused { why, .. } => {
                crate::log_error!("[DION] {why}. Переход на запасного провайдера: VK");
                events.provider("vk", &why);
                last(vk(true).await?)
            }
        }
    } else if !dion_first && vk_has {
        match vk(dion_has).await? {
            Took::Runs(run) => Ok(run),
            Took::Refused { why, .. } => {
                crate::log_error!("[VK] {why}. Переход на запасного провайдера: Dion");
                events.provider("dion", &why);
                last(dion(true).await?)
            }
        }
    } else if dion_has {
        crate::log_error!("[VK] Нет ссылок VK для этой «Авторизации»: звонки через Dion");
        last(dion(false).await?)
    } else if vk_has || !dion_first {
        if dion_first {
            crate::log_error!("[DION] Нет комнаты Dion: звонки через VK");
        }
        last(vk(false).await?)
    } else {
        events.error(vk_guest::EVENT_PROVIDERS_REFUSED, "rooms", true);
        bail!("[DION] Нет комнаты Dion и ссылок VK")
    }
}

/// VK's account path can start (card p3-dion, the review's F1): a VK link, the phone's account, its first token — asked
/// now when the app gave none. Any failure is said in «Логи» and reads as VK refusing: another provider has links.
async fn account_ready(account: Option<&Arc<vk_account::Account>>, vk_hashes: &[String]) -> bool {
    if vk_hashes.is_empty() {
        return false;
    }
    let Some(account) = account else {
        return false;
    };
    match account.first_token().await {
        Ok(()) => true,
        Err(failure) => {
            crate::log_error!("[VK] Аккаунт VK не готов: {failure:#}");
            false
        }
    }
}

async fn account_after_guest(
    error: &vk_guest::GuestError,
    account: Option<&Arc<vk_account::Account>>,
    vk_hashes: &[String],
    events: &Events,
    reserve: bool,
) -> Result<bool> {
    let guest_stop = |why: &str| {
        let (code, text) = error.event();
        events.error(code, text, true);
        anyhow::anyhow!("[VK TEAMS] {error}: {why}")
    };
    if vk_hashes.is_empty() && !reserve {
        return Err(guest_stop("ссылок VK для аккаунта нет"));
    }
    if reserve {
        return Ok(account_ready(account, vk_hashes).await);
    }
    let Some(account) = account else {
        return Err(guest_stop("аккаунта VK нет"));
    };
    if let Err(failure) = account.first_token().await {
        if failure.downcast_ref::<vk_account::NoAccountGiven>().is_some() {
            return Err(guest_stop("аккаунта VK на телефоне нет"));
        }
        if let Some(unusable) = vk_account::unusable_of(&failure) {
            events.error(&unusable.event_code(), &unusable.user_message(), true);
        }
        return Err(failure);
    }
    Ok(true)
}

async fn leave_js_creator_after_ready_workers(
    active: vk_js_calls::ActiveCalls,
    receiver: tokio::sync::mpsc::UnboundedReceiver<usize>,
    required_ready_bots: usize,
    cancel: CancellationToken,
) {
    let all_ready = wait_for_js_credential_readiness(receiver, required_ready_bots, cancel).await;
    if all_ready {
        crate::log_error!("[VK JS] TURN-боты готовы, создатель выходит из звонка");
    }
    let _ = tokio::time::timeout(Duration::from_secs(8), active.leave_creator()).await;
}

async fn wait_for_js_credential_readiness(
    mut receiver: tokio::sync::mpsc::UnboundedReceiver<usize>,
    expected_credentials: usize,
    cancel: CancellationToken,
) -> bool {
    let mut ready = HashSet::with_capacity(expected_credentials);
    while ready.len() < expected_credentials {
        tokio::select! {
            biased;
            _ = cancel.cancelled() => break,
            credential = receiver.recv() => match credential {
                Some(credential) => {
                    ready.insert(credential);
                }
                None => break,
            },
        }
    }
    ready.len() == expected_credentials
}

fn required_js_ready_bots(groups: usize) -> usize {
    groups.div_ceil(GROUPS_PER_CREDENTIAL).clamp(1, 2)
}

/// The run's stream total and the streams of one group. «По хешам» by account: N on every hash, N × hashes, one
/// group per hash — neither `-exact-workers`' floor of 3 nor the tens apply (1 hash × 1 stream is a valid run).
fn run_streams(
    account_entry: bool,
    streams_per_hash: usize,
    hashes: usize,
    exact: bool,
    requested: usize,
) -> (usize, usize) {
    if account_entry {
        let per_hash = streams_per_hash.clamp(1, MAX_STREAMS_PER_HASH);
        return ((per_hash * hashes.max(1)).min(MAX_WORKERS), per_hash);
    }
    let workers = if exact {
        requested.clamp(3, MAX_WORKERS)
    } else {
        normalize_worker_count(requested)
    };
    (workers, WORKERS_PER_GROUP)
}

fn normalize_worker_count(requested: usize) -> usize {
    if requested <= 5 {
        return 5;
    }
    requested.clamp(WORKERS_PER_GROUP, MAX_WORKERS) / WORKERS_PER_GROUP * WORKERS_PER_GROUP
}

/// The split acts on TURN over TCP/TLS only; with UDP the setting is kept but unused.
fn effective_dpi_split(transport: TurnTransportMode, split: DpiSplit) -> DpiSplit {
    if transport == TurnTransportMode::TcpTls {
        split
    } else {
        DpiSplit::OFF
    }
}

/// «Авто»'s account takes its first token at the switch (`VK_TOKEN_NEEDED`) only when the app gave none: the app's own
/// rule of a first answer is the same — a run whose parameters hold no token (TunnelManager.answerTokenNeeded).
fn deferred_first_token(identity: vk_guest::Identity, token: &str, dion_rooms: bool) -> bool {
    (identity == vk_guest::Identity::Auto || dion_rooms) && token.trim().is_empty()
}

fn should_leave_js_creator(js_hash_mode: bool, js_auth_mode: bool) -> bool {
    js_hash_mode && js_auth_mode
}

/// The VK hashes come in this variable, never in argv, where any process of the box could read them (M-172).
/// `--vk` is still accepted, and wins, for wrappers that pass it.
const VK_HASHES_ENV: &str = "CSQTT_VK_HASHES";

fn resolve_vk_hashes(flag: String, env: Option<String>) -> String {
    if flag.is_empty() {
        env.unwrap_or_default()
    } else {
        flag
    }
}

fn normalized_arguments(given: impl Iterator<Item = String>) -> Vec<String> {
    given.map(normalize_cli_argument).collect()
}

fn normalize_cli_argument(argument: String) -> String {
    const LONG_FLAGS: &[&str] = &[
        "turn",
        "custom-turn-ips",
        "port",
        "listen",
        "vk",
        "vk-hash-mode",
        "peer",
        "client-ids",
        "vk-auth-mode",
        "vk-identity",
        "provider",
        "captcha-mode",
        "fingerprint",
        "obfs",
        "turn-transport",
        "dpi-split",
        "dpi-no-low-ttl",
        "srtp-mode",
        "require-bind",
        "gen",
        "salt",
        "tun-uds",
        "share-uds",
        "proxy",
        "validate-vk-hashes",
        "ping",
        "adb",
        "make-teams-link",
        "make-vk-link",
        "domain-routing",
        "template-domains",
        "domain-whitelist",
        "direct-domains",
        "domains-file",
        "ip-routing",
        "ip-whitelist",
        "direct-ips",
        "runtime-threads",
        "workers",
        "exact-workers",
        "dynamic-workers",
        "keep-server-logins",
        "network-dns",
        "streams-per-hash",
    ];
    let Some(rest) = argument.strip_prefix('-') else {
        return argument;
    };
    let name = rest.split_once('=').map_or(rest, |(name, _)| name);
    if !rest.starts_with('-') && LONG_FLAGS.contains(&name) {
        format!("-{argument}")
    } else {
        argument
    }
}

fn normalize_stdin_line(mut bytes: Vec<u8>) -> String {
    while bytes.last() == Some(&b'\n') || bytes.last() == Some(&b'\r') {
        bytes.pop();
    }
    String::from_utf8_lossy(&bytes).into_owned()
}

fn spawn_stdin_reader() -> tokio::sync::mpsc::Receiver<StdinLine> {
    #[cfg(feature = "ios")]
    if let Some(commands) = face::commands() {
        return commands;
    }
    let (sender, receiver) = tokio::sync::mpsc::channel(STDIN_QUEUE_CAPACITY);
    std::thread::spawn(move || {
        let stdin = std::io::stdin();
        let mut reader = stdin.lock();
        let mut line = Vec::new();
        loop {
            let available = match reader.fill_buf() {
                Ok(available) => available,
                Err(error) => {
                    let _ = sender.blocking_send(Err(error));
                    break;
                }
            };
            if available.is_empty() {
                if !line.is_empty() {
                    let _ = sender.blocking_send(Ok(normalize_stdin_line(line)));
                }
                break;
            }
            let mut chunk_end = available.len();
            let mut complete = false;
            if let Some(position) = available.iter().position(|&b| b == b'\n') {
                chunk_end = position;
                complete = true;
            }
            line.extend_from_slice(&available[..chunk_end]);
            let consumed = if complete {
                chunk_end + 1
            } else {
                available.len()
            };
            reader.consume(consumed);

            if line.len() > MAX_STDIN_LINE_BYTES {
                let _ = sender.blocking_send(Err(std::io::Error::new(
                    std::io::ErrorKind::InvalidData,
                    "stdin line too large",
                )));
                break;
            }
            if complete
                && sender
                    .blocking_send(Ok(normalize_stdin_line(std::mem::take(&mut line))))
                    .is_err()
            {
                break;
            }
        }
    });
    receiver
}

/// «С сервера»: the logins the app kept (`TURN_LOGINS_BOOTSTRAP:` + base64 of the server's JSON; empty: none kept).
async fn read_turn_logins_bootstrap(
    stdin: &mut tokio::sync::mpsc::Receiver<StdinLine>,
) -> Result<Option<turn_logins::Logins>> {
    let line = tokio::time::timeout(Duration::from_secs(15), stdin.recv())
        .await
        .context("тайм-аут передачи логинов с сервера")?
        .context("канал stdin закрыт до передачи логинов с сервера")?
        .context("чтение логинов с сервера")?;
    let encoded = line
        .trim()
        .strip_prefix(server_logins::BOOTSTRAP_PREFIX)
        .context("неверный формат логинов с сервера")?;
    if encoded.is_empty() {
        return Ok(None);
    }
    if encoded.len() > 64 * 1024 {
        bail!("слишком большие логины с сервера");
    }
    let decoded = STANDARD.decode(encoded).context("повреждены логины с сервера")?;
    // logins the app kept from an older format are none: the server gives new ones
    Ok(serde_json::from_slice(&decoded).ok())
}

async fn read_vk_js_bootstrap(
    stdin: &mut tokio::sync::mpsc::Receiver<StdinLine>,
) -> Result<vk_account::Bootstrap> {
    let line = tokio::time::timeout(Duration::from_secs(15), stdin.recv())
        .await
        .context("тайм-аут передачи данных аккаунта VK")?
        .context("канал stdin закрыт до передачи данных аккаунта VK")?
        .context("чтение данных аккаунта VK")?;
    let encoded = line
        .trim()
        .strip_prefix("VK_JS_BOOTSTRAP:")
        .context("неверный формат данных аккаунта VK")?;
    if encoded.len() > 32 * 1024 {
        bail!("слишком большие данные аккаунта VK");
    }
    let decoded = STANDARD
        .decode(encoded)
        .context("повреждены данные аккаунта VK")?;
    let bootstrap: vk_account::Bootstrap =
        serde_json::from_slice(&decoded).context("некорректные данные аккаунта VK")?;
    Ok(bootstrap)
}

/// The app's answers to `VK_TOKEN_NEEDED` go to the account; every other line, an error and the end of stdin go on, in
/// order, to whoever reads the control lines.
fn route_token_answers(
    mut stdin: tokio::sync::mpsc::Receiver<StdinLine>,
    account: Arc<vk_account::Account>,
) -> tokio::sync::mpsc::Receiver<StdinLine> {
    let (sender, receiver) = tokio::sync::mpsc::channel(STDIN_QUEUE_CAPACITY);
    tokio::spawn(async move {
        while let Some(line) = stdin.recv().await {
            if let Ok(text) = &line
                && let Some(answer) = text.trim().strip_prefix(vk_account::TOKEN_ANSWER_PREFIX)
            {
                if !account.submit_answer(answer) {
                    crate::log_error!("[VK] Ответ с токеном не принят");
                }
                continue;
            }
            if sender.send(line).await.is_err() {
                return;
            }
        }
    });
    receiver
}

/// «Создать ссылку» on the VK Teams tab (card p3-create-links): one guest's call with a join link, hung up at once.
async fn run_make_teams_link(arguments: &Arguments) -> Result<i32> {
    // the install's browser version, as on its runs
    let device_key = settings::var(crate::protocol::DEVICE_KEY_ENV).unwrap_or_default();
    let transport = vk_account::HttpTransport::new(&profiles::profile(&arguments.fingerprint, &device_key))?;
    let cancel = CancellationToken::new();
    let parent = start_parent_monitor(cancel.clone());
    let guests = vk_guest::Guests::new(Box::new(transport));
    let made = tokio::select! {
        _ = cancel.cancelled() => return Ok(EXIT_NORMAL),
        made = guests.make_link() => made,
    };
    parent.abort();
    Events::from_env().teams_link(match made {
        Ok(link) => serde_json::json!({"link": link}),
        Err(error) => serde_json::json!({"why": error.link_reason(), "detail": error.to_string()}),
    });
    Ok(EXIT_NORMAL)
}

/// «Создать ссылку» on the VK tab (card p3-vk-link): the account's token comes on stdin, as the links' check's does.
async fn run_make_vk_link(arguments: &Arguments) -> Result<i32> {
    let mut stdin = spawn_stdin_reader();
    let bootstrap = read_vk_js_bootstrap(&mut stdin).await?;
    let device_key = settings::var(crate::protocol::DEVICE_KEY_ENV).unwrap_or_default();
    let transport = vk_account::HttpTransport::new(&profiles::profile(&arguments.fingerprint, &device_key))?;
    let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |since| since.as_secs());
    let (made, tries) = vk_link::make(transport.web(), &bootstrap.token, now).await;
    Events::from_env().vk_link(match made {
        Ok(hash) => serde_json::json!({"link": hash, "tries": tries}),
        Err(none) => serde_json::json!({"why": none.why, "detail": none.detail, "tries": tries}),
    });
    Ok(EXIT_NORMAL)
}

/// The «Хеши» sheet's «Проверить» (§3.8): each hash's call asked with the account's token (`getCallPreview`, which
/// joins nothing); the token comes on stdin as at a start.
async fn run_vk_hash_validation(arguments: &Arguments) -> Result<()> {
    let hashes: Vec<_> = parse_hashes(&arguments.vk)
        .into_iter()
        .take(MAX_VK_HASHES)
        .collect();
    if hashes.is_empty() {
        bail!("[КЛИЕНТ] Нет ссылок VK для проверки");
    }
    let mut stdin = spawn_stdin_reader();
    let bootstrap = read_vk_js_bootstrap(&mut stdin).await?;
    // the install's browser version, as on its runs (the app hands the check its install key too)
    let device_key = settings::var(crate::protocol::DEVICE_KEY_ENV).unwrap_or_default();
    let profile = profiles::profile(&arguments.fingerprint, &device_key);
    let account = vk_account::Account::connect(bootstrap, &profile, None)?;
    for (index, hash) in hashes.iter().enumerate() {
        if index > 0 {
            tokio::time::sleep(Duration::from_millis(200)).await;
        }
        let payload = match account.preview(hash).await {
            VkHashCheck::Valid => serde_json::json!({
                "hash": hash,
                "status": "valid"
            }),
            VkHashCheck::Invalid { code, message } => serde_json::json!({
                "hash": hash,
                "status": "invalid",
                "code": code,
                "message": message
            }),
            VkHashCheck::Unavailable { message } => serde_json::json!({
                "hash": hash,
                "status": "unavailable",
                "message": message
            }),
        };
        crate::log_output!("HASH_CHECK:{payload}");
    }
    Ok(())
}

async fn resolve_peer(peer: &str) -> Result<SocketAddr> {
    let mut last_error = None;
    for _ in 0..15 {
        match dns::resolve_socket(peer).await {
            Ok(address) => return Ok(address),
            Err(error) => last_error = Some(error),
        }
        tokio::time::sleep(Duration::from_secs(1)).await;
    }
    Err(last_error.unwrap_or_else(|| anyhow::anyhow!("пустой DNS-ответ для пира")))
        .context("ошибка разбора пира")
}

fn start_control_input(
    cancel: CancellationToken,
    paused: Arc<PauseGate>,
    demand: Arc<DemandGate>,
    captcha: Arc<CaptchaSolver>,
    events: Events,
    finish_js_calls: Arc<AtomicBool>,
    dispatcher: Arc<Dispatcher>,
    proxy: Option<Arc<proxy::Proxy>>,
    mut stdin: tokio::sync::mpsc::Receiver<StdinLine>,
) -> tokio::task::JoinHandle<()> {
    #[cfg(feature = "ios")]
    face::starting(false);
    tokio::spawn(async move {
        let control_required = events.enabled();
        loop {
            let next = tokio::select! {
                _ = cancel.cancelled() => return,
                next = stdin.recv() => next,
            };
            let line = match next {
                Some(Ok(line)) => line,
                Some(Err(error)) => {
                    crate::log_error!("[КЛИЕНТ] Ошибка канала управления: {error}");
                    if control_required {
                        cancel.cancel();
                    }
                    return;
                }
                None => {
                    if control_required {
                        crate::log_error!("[КЛИЕНТ] Канал управления закрыт");
                        cancel.cancel();
                    }
                    return;
                }
            };
            let line = line.trim();
            if !line.contains("error:tunnel stopped") && line != "FINISH_VK_CALLS" {
                crate::log_error!("[STDIN] {}", loggable_stdin_line(line));
            }
            match line {
                "PAUSE" => paused.set_paused(true),
                "RESUME" => {
                    paused.set_paused(false);
                    demand.network_back();
                }
                // §1.9: the screen came on. Streams that did not survive the phone's sleep are made again now, not at
                // the first packet the user's tap sends
                "WAKE" => {
                    demand.screen_on();
                    crate::call_traffic::rest(true);
                }
                // card p3-rtcp-idle-like-call: the screen went off; the streams' silent audio stops (C5)
                "DIM" => crate::call_traffic::rest(false),
                "FINISH_VK_CALLS" => finish_js_calls.store(true, Ordering::Release),
                "STOP" => {
                    crate::log_error!("[КЛИЕНТ] Получена команда STOP");
                    cancel.cancel();
                    return;
                }
                _ => {
                    if let Some(result) = line.strip_prefix("CAPTCHA_RESULT|") {
                        if captcha.submit_result(result.to_owned()) {
                            crate::log_error!("[КАПЧА] Результат от Kotlin записан в канал");
                        } else {
                            crate::log_error!(
                                "[КАПЧА] Канал результата уже заполнен, устаревший ответ отклонён"
                            );
                        }
                    } else if let Some(payload) = line.strip_prefix("UPDATE_DOMAINS|") {
                        dispatcher.update_domain_routing(payload);
                    } else if let Some(args) = line.strip_prefix("PROBE|") {
                        crate::probe::start(dispatcher.clone(), args, events.clone());
                    } else if let Some(args) = line.strip_prefix("DIAL|") {
                        crate::dial::start(dispatcher.clone(), args, events.clone());
                    } else if let (Some(proxy), Some(args)) = (&proxy, line.strip_prefix("PROXY|")) {
                        proxy.command(args, dispatcher.share.tunnel(), &cancel);
                    }
                }
            }
        }
    })
}

fn loggable_stdin_line(line: &str) -> &str {
    if line.starts_with("CAPTCHA_RESULT|") {
        "CAPTCHA_RESULT|<скрыто>"
    } else if line.starts_with("VK_JS_BOOTSTRAP:") {
        "VK_JS_BOOTSTRAP:<скрыто>"
    } else if line.starts_with(vk_account::TOKEN_ANSWER_PREFIX) {
        "VK_TOKEN:<скрыто>"
    } else {
        line
    }
}

fn start_parent_monitor(cancel: CancellationToken) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        // the library's process is the system's own child
        #[cfg(feature = "ios")]
        if face::here().is_some() {
            return cancel.cancelled().await;
        }
        #[cfg(unix)]
        {
            let parent = unsafe { libc::getppid() };
            loop {
                tokio::select! {
                    _ = cancel.cancelled() => return,
                    _ = tokio::time::sleep(Duration::from_secs(2)) => {}
                }
                if unsafe { libc::getppid() } != parent {
                    cancel.cancel();
                    return;
                }
            }
        }
        #[cfg(not(unix))]
        cancel.cancelled().await;
    })
}

fn print_configuration(
    arguments: &Arguments,
    client_ids: String,
    workers: usize,
    groups: usize,
    group_size: usize,
    params: &RuntimeParams,
    local_port: &str,
) {
    let hashes = params.hashes.len();
    let turn_transport = params.turn_transport;
    let srtp_mode = params.srtp_mode;
    let captcha = match arguments.captcha_mode.as_str() {
        "wv" => "WBV selected in Android",
        "rjs" => "RJS Rust v2 with WBV Auto fallback",
        _ => "AUTO: Rust v2 x2 -> WBV Auto x2 -> Rust v2 x1 -> Manual WBV",
    };
    crate::log_error!("[КЛИЕНТ] ═══════════════════════════════════════");
    crate::log_error!("[КЛИЕНТ] VK Creds: Client IDs: {client_ids}");
    crate::log_error!("[КЛИЕНТ] VK Auth: {}", arguments.vk_auth_mode);
    crate::log_error!("[КЛИЕНТ] Авторизация VK: {}", arguments.vk_identity);
    crate::log_error!("[КЛИЕНТ] TLS: {} fingerprint", arguments.fingerprint);
    crate::log_error!("[КЛИЕНТ] Воркеров: {workers} (групп: {groups}, по {group_size})");
    crate::log_error!("[КЛИЕНТ] Ссылок VK: {hashes}");
    crate::log_error!(
        "[КЛИЕНТ] Слушаю: {} (порт {local_port}) | Пир: {}",
        arguments.listen,
        arguments.peer
    );
    crate::log_error!(
        "[КЛИЕНТ] TURN: {} | SRTP: {} | DTLS: 1.2 (ECDSA P-256) | WRAP: ON | obfs={}",
        turn_transport.as_str(),
        srtp_mode.as_str(),
        arguments.obfs,
    );
    if params.dpi_split.is_on() {
        crate::log_error!(
            "[КЛИЕНТ] Обход DPI: {} (TTL-1: {})",
            params.dpi_split.as_str(),
            if params.dpi_split.low_ttl { "ВКЛ" } else { "ВЫКЛ" }
        );
    } else if DpiSplit::parse(&arguments.dpi_split, false).is_ok_and(DpiSplit::is_on) {
        crate::log_error!("[КЛИЕНТ] Обход DPI: только для TCP, при UDP не применяется");
    }
    crate::log_error!("[WRAP] WRAP Ключ вычислен ✓");
    match params.device_id.as_deref() {
        Some(id) => crate::log_error!("[КЛИЕНТ] Id устройства: {}…", &id[..8]),
        None => crate::log_error!("[КЛИЕНТ] Id устройства: нет"),
    }
    crate::log_error!("[КЛИЕНТ] Captcha: {captcha}");
    if arguments.domain_routing {
        crate::log_error!(
            "[КЛИЕНТ] Доменная маршрутизация: ВКЛ (список RU: {}, кастомных доменов: {})",
            if arguments.template_domains {
                "ДА"
            } else {
                "НЕТ"
            },
            arguments
                .direct_domains
                .split(',')
                .filter(|s| !s.trim().is_empty())
                .count()
        );
    }
    crate::log_error!("[КЛИЕНТ] ═══════════════════════════════════════");
}

#[cfg(test)]
mod worker_count_tests {
    use super::*;

    #[test]
    fn every_supported_total_maps_to_complete_allocation_groups() {
        for groups in 1..=MAX_WORKERS / WORKERS_PER_GROUP {
            let workers = groups * WORKERS_PER_GROUP;
            assert_eq!(normalize_worker_count(workers), workers);
            assert_eq!(workers / WORKERS_PER_GROUP, groups);
        }
        assert_eq!(normalize_worker_count(MAX_WORKERS), 100);
    }

    #[test]
    fn invalid_totals_never_create_partial_or_excess_group() {
        for requested in 0..=1_000 {
            let workers = normalize_worker_count(requested);
            if requested <= 5 {
                assert_eq!(workers, 5);
            } else {
                assert!((WORKERS_PER_GROUP..=MAX_WORKERS).contains(&workers));
                assert_eq!(workers % WORKERS_PER_GROUP, 0);
            }
        }
    }

    #[test]
    fn runtime_thread_budget_follows_stream_budget_and_cpu_limit() {
        assert_eq!(runtime_worker_threads_with_limit(5, 0, 16), 1);
        assert_eq!(runtime_worker_threads_with_limit(10, 0, 16), 2);
        assert_eq!(runtime_worker_threads_with_limit(15, 0, 16), 2);
        assert_eq!(runtime_worker_threads_with_limit(20, 0, 16), 3);
        assert_eq!(runtime_worker_threads_with_limit(30, 0, 16), 4);
        assert_eq!(runtime_worker_threads_with_limit(50, 0, 16), 7);
        assert_eq!(runtime_worker_threads_with_limit(100, 0, 16), 13);
        assert_eq!(runtime_worker_threads_with_limit(100, 3, 16), 3);
        assert_eq!(runtime_worker_threads_with_limit(100, 32, 16), 16);
    }

    #[test]
    fn native_worker_normalization_is_bounded_and_group_aligned() {
        assert_eq!(normalize_worker_count(usize::MAX), MAX_WORKERS);
        assert_eq!(normalize_worker_count(usize::MAX - 1), MAX_WORKERS);
        assert_eq!(normalize_worker_count(48), 40);
        assert_eq!(normalize_worker_count(5), 5);
        assert_eq!(normalize_worker_count(4), 5);
        assert!(
            MAX_WORKERS.div_ceil(worker::WORKERS_PER_CREDENTIAL)
                <= vk_js_calls::MAX_ACCOUNT_CREDENTIALS
        );
    }

    #[test]
    fn auto_js_leaves_creator_only_when_both_modes_are_active() {
        assert!(!should_leave_js_creator(true, false));
        assert!(should_leave_js_creator(true, true));
        assert!(!should_leave_js_creator(false, false));
        assert!(!should_leave_js_creator(false, true));
    }

    #[test]
    fn auto_js_waits_for_at_most_two_independent_turn_bots() {
        assert_eq!(required_js_ready_bots(1), 1);
        assert_eq!(required_js_ready_bots(2), 2);
        assert_eq!(required_js_ready_bots(3), 2);
        assert_eq!(required_js_ready_bots(4), 2);
        assert_eq!(required_js_ready_bots(13), 2);
    }

    #[test]
    fn vk_hash_may_start_with_a_hyphen() {
        let arguments = Arguments::try_parse_from([
            "csqtt-client",
            "--vk",
            "-Wabc",
            "--peer",
            "127.0.0.1:9000",
        ])
        .unwrap();
        assert_eq!(arguments.vk, "-Wabc");
    }

    #[test]
    fn android_single_dash_flags_do_not_rewrite_hyphenated_hash_values() {
        assert_eq!(normalize_cli_argument("-vk".to_owned()), "--vk");
        // card p3-ping-light: the app's `-ping` is the mode, never -p -i -n -g
        assert_eq!(normalize_cli_argument("-ping".to_owned()), "--ping");
        assert_eq!(
            normalize_cli_argument("-client-ids".to_owned()),
            "--client-ids"
        );
        assert_eq!(normalize_cli_argument("-Wabc".to_owned()), "-Wabc");
    }

    #[test]
    fn removed_identity_flags_are_not_normalized_or_accepted() {
        assert_eq!(
            normalize_cli_argument("-client-id".to_owned()),
            "-client-id"
        );
        assert_eq!(
            normalize_cli_argument("-device-id".to_owned()),
            "-device-id"
        );
        assert_eq!(normalize_cli_argument("-password".to_owned()), "-password");
        assert!(
            Arguments::try_parse_from([
                "csqtt-client",
                "--peer",
                "127.0.0.1:9000",
                "--password",
                "secret",
            ])
            .is_err()
        );
    }

    #[test]
    fn vk_hashes_come_from_env_unless_the_flag_carries_them() {
        assert_eq!(
            resolve_vk_hashes(String::new(), Some("-Wabc,-Wdef".to_owned())),
            "-Wabc,-Wdef"
        );
        assert_eq!(
            resolve_vk_hashes("-Wflag".to_owned(), Some("-Wenv".to_owned())),
            "-Wflag"
        );
        assert_eq!(resolve_vk_hashes("-Wflag".to_owned(), None), "-Wflag");
        assert_eq!(resolve_vk_hashes(String::new(), None), "");
    }

    #[test]
    fn hyphenated_hash_values_parse_without_redistribution_flag() {
        let arguments = Arguments::try_parse_from([
            "csqtt-client",
            "--vk",
            "-Wabc,-Wdef",
            "--peer",
            "127.0.0.1:9000",
        ])
        .unwrap();
        assert_eq!(arguments.vk, "-Wabc,-Wdef");
    }

    #[tokio::test]
    async fn js_creator_waits_for_every_distinct_ready_credential() {
        let (sender, receiver) = tokio::sync::mpsc::unbounded_channel();
        sender.send(1).unwrap();
        sender.send(1).unwrap();
        sender.send(2).unwrap();
        assert!(wait_for_js_credential_readiness(receiver, 2, CancellationToken::new()).await);
    }

    #[tokio::test]
    async fn js_creator_wait_is_cancel_safe() {
        let (_sender, receiver) = tokio::sync::mpsc::unbounded_channel();
        let cancel = CancellationToken::new();
        cancel.cancel();
        assert!(!wait_for_js_credential_readiness(receiver, 1, cancel).await);
    }

    #[test]
    fn account_entry_makes_n_streams_on_each_hash() {
        // the core makes the total: N × hashes, one group per hash, neither the floor of 3 nor the tens
        assert_eq!(run_streams(true, 1, 1, false, 18), (1, 1));
        assert_eq!(run_streams(true, 3, 2, true, 40), (6, 3));
        assert_eq!(run_streams(true, 10, 6, false, 0), (60, 10));
        assert_eq!(run_streams(true, 0, 2, false, 0), (2, 1));
        assert_eq!(run_streams(true, 99, 2, false, 0), (20, 10));
        // the other ways as before
        assert_eq!(run_streams(false, 3, 2, false, 48), (40, 10));
        assert_eq!(run_streams(false, 3, 2, true, 1), (3, 10));
    }

    #[test]
    fn an_exact_total_off_the_tens_starts_every_one_of_its_streams_and_no_more() {
        // card p3-controls-app: a server's owner sets «Потоки» as a total of 3–100, and the app starts the core with it
        for total in [3, 25, 47, 99] {
            let (workers, group_size) = run_streams(false, 3, 1, true, total);
            assert_eq!((workers, group_size), (total, WORKERS_PER_GROUP));
            let started: Vec<usize> =
                (1..=workers.div_ceil(group_size)).flat_map(|group| worker::group_worker_ids(group, workers, group_size)).collect();
            assert_eq!(started, (1..=total).collect::<Vec<_>>(), "{total}");
        }
    }

    #[test]
    fn the_streams_per_hash_flag_parses_with_one_dash() {
        let arguments = Arguments::parse_from(
            ["client", "-vk-auth-mode", "account", "-streams-per-hash", "7"]
                .into_iter()
                .map(|argument| normalize_cli_argument(argument.to_owned())),
        );
        assert_eq!(arguments.streams_per_hash, 7);
        assert_eq!(arguments.vk_auth_mode, "account");
        let default = Arguments::parse_from(["client"]);
        assert_eq!(default.streams_per_hash, DEFAULT_STREAMS_PER_HASH);
    }

    #[test]
    fn the_require_bind_flag_parses_with_one_dash_as_the_app_sends_it() {
        // card p3-dtls-password-binding: its live check found the core refusing «-require-bind» and exiting at once
        let arguments = Arguments::parse_from(
            ["client", "-require-bind", "-srtp-mode", "auto"]
                .into_iter()
                .map(|argument| normalize_cli_argument(argument.to_owned())),
        );
        assert!(arguments.require_bind);
        assert!(!arguments.keep_server_logins);
        assert_eq!(SrtpMode::parse(&arguments.srtp_mode).unwrap(), SrtpMode::Dtls);
        // card p3-from-server-start: the app gives it to a «С сервера» run that goes on as «Свой звонок»
        let keeps = Arguments::parse_from(["client", "-keep-server-logins"].into_iter().map(|argument| normalize_cli_argument(argument.to_owned())));
        assert!(keeps.keep_server_logins);
        let named = Arguments::parse_from(["client", "-network-dns", "10.0.0.1,10.0.0.2"].into_iter().map(|argument| normalize_cli_argument(argument.to_owned())));
        assert_eq!(named.network_dns, "10.0.0.1,10.0.0.2");
        assert_eq!(keeps.network_dns, "");
        let default = Arguments::parse_from(["client"]);
        assert!(!default.require_bind);
        assert_eq!(SrtpMode::parse(&default.srtp_mode).unwrap(), SrtpMode::Dtls);
    }

    #[test]
    fn auto_on_links_has_the_account_only_where_a_vk_link_is() {
        assert!(links_auto(vk_guest::Identity::Auto, &["vkhash0123456789".to_owned()]));
        assert!(!links_auto(vk_guest::Identity::Auto, &[]), "nothing for the account to join: as «Без входа»");
        assert!(!links_auto(vk_guest::Identity::Guest, &["vkhash0123456789".to_owned()]));
    }

    #[test]
    fn a_phones_turn_is_its_device_id_and_none_is_zero() {
        assert_eq!(link_turn(None), 0);
        assert_eq!(link_turn(Some("not hex at all, no")), 0);
        assert_eq!(link_turn(Some("00000000000b0123456789abcdef0123")), 11);
        assert_ne!(link_turn(Some("a1b2c3d4e5f60718293a4b5c6d7e8f90")) % 2, link_turn(Some("a1b2c3d4e5f70718293a4b5c6d7e8f90")) % 2);
    }

    #[tokio::test(start_paused = true)]
    async fn auto_on_links_moves_to_the_account_only_with_vk_links_and_an_account() {
        use crate::vk_account::tests::{Script, answer_line, deferred_account_with};
        let refused = vk_guest::GuestError::Refused(crate::vk_teams::Refusal::Closed("x".into()));
        let fatal_of = |events: &Events| -> Vec<String> {
            events.captured().into_iter().filter(|(kind, _)| kind == "ERROR").map(|(_, json)| json).collect()
        };
        // no VK link for the account: the guest path's stop
        let events = Events::new(true);
        let (account, _) = deferred_account_with(&Arc::new(Script::default()));
        assert!(account_after_guest(&refused, Some(&account), &[], &events, false).await.is_err());
        assert!(fatal_of(&events)[0].contains(vk_guest::EVENT_GUEST_CLOSED));
        // the phone holds no account: asked once, «» → the guest path's stop
        let events = Events::new(true);
        let (account, asked) = deferred_account_with(&Arc::new(Script::default()));
        let answer = {
            let (account, asked) = (account.clone(), asked.clone());
            tokio::spawn(async move {
                while asked.load(Ordering::SeqCst) == 0 {
                    tokio::time::sleep(Duration::from_millis(10)).await;
                }
                account.submit_answer(&answer_line(""));
            })
        };
        let dead = vk_guest::GuestError::LinksDead;
        assert!(account_after_guest(&dead, Some(&account), &["hash1".into()], &events, false).await.is_err());
        answer.await.unwrap();
        assert_eq!(asked.load(Ordering::SeqCst), 1);
        assert!(fatal_of(&events)[0].contains(vk_guest::EVENT_LINKS_DEAD), "dead links' own words: {:?}", fatal_of(&events));
        // a token given: the run goes on with the account, nothing said
        let events = Events::new(true);
        let (account, asked) = deferred_account_with(&Arc::new(Script::default()));
        let answer = {
            let (account, asked) = (account.clone(), asked.clone());
            tokio::spawn(async move {
                while asked.load(Ordering::SeqCst) == 0 {
                    tokio::time::sleep(Duration::from_millis(10)).await;
                }
                account.submit_answer(&answer_line("vk1.a.fresh"));
            })
        };
        assert!(account_after_guest(&refused, Some(&account), &["hash1".into()], &events, false).await.unwrap());
        answer.await.unwrap();
        assert_eq!(&*account.current_token(), "vk1.a.fresh");
        assert!(fatal_of(&events).is_empty());
        // card p3-dion: with a Dion room in the run, no VK link or no account is VK refusing — no stop said, Dion's turn
        let events = Events::new(true);
        let (account, _) = deferred_account_with(&Arc::new(Script::default()));
        assert!(!account_after_guest(&refused, Some(&account), &[], &events, true).await.unwrap());
        assert!(!account_after_guest(&refused, None, &["hash1".into()], &events, true).await.unwrap());
        assert!(fatal_of(&events).is_empty());
    }

    // card p3-dion: rule 2 at the start ([rule_two]) — which path runs, told what, and what the app hears (the review's F14)
    type Calls = Arc<std::sync::Mutex<Vec<(&'static str, bool)>>>;
    type Outcome = Result<Option<&'static str>, ()>;

    fn path(name: &'static str, calls: &Calls, outcome: Outcome) -> impl FnOnce(bool) -> std::future::Ready<Result<Took>> {
        let calls = calls.clone();
        move |others| {
            calls.lock().unwrap().push((name, others));
            std::future::ready(match outcome {
                Ok(None) => Ok(Took::Runs(None)),
                Ok(Some(reason)) => Ok(Took::Refused { reason, why: format!("{name} отказал") }),
                Err(()) => Err(anyhow::anyhow!("{name}: нет ответа")),
            })
        }
    }

    const RUNS: Outcome = Ok(None);
    const CLOSED: Outcome = Ok(Some("closed"));
    const ROOMS: Outcome = Ok(Some("rooms"));
    const NO_ANSWER: Outcome = Err(());

    /// One start: (Dion first, VK has links, a room held, VK's outcome, Dion's) → (the paths called, the events, ok).
    fn start(dion_first: bool, vk_has: bool, dion_has: bool, vk: Outcome, dion: Outcome) -> (Vec<(&'static str, bool)>, Vec<String>, bool) {
        let calls: Calls = Default::default();
        let events = Events::new(true);
        let runtime = tokio::runtime::Builder::new_current_thread().build().unwrap();
        let ok = runtime
            .block_on(rule_two(dion_first, vk_has, dion_has, &events, path("vk", &calls, vk), path("dion", &calls, dion)))
            .is_ok();
        let said = events.captured().into_iter().map(|(kind, json)| format!("{kind} {json}")).collect();
        (calls.lock().unwrap().clone(), said, ok)
    }

    fn none() -> Vec<String> {
        Vec::new()
    }

    #[test]
    fn rule_two_dion_first_refused_moves_to_vk_and_both_refused_is_the_one_stop() {
        // Dion runs: VK is never asked
        assert_eq!(start(true, true, true, CLOSED, RUNS), (vec![("dion", true)], none(), true));
        // Dion refuses: VK, told it is the reserve's turn, runs; the app hears the switch
        let (calls, said, ok) = start(true, true, true, RUNS, CLOSED);
        assert_eq!(calls, vec![("dion", true), ("vk", true)]);
        assert!(ok && said.len() == 1 && said[0].starts_with("PROVIDER ") && said[0].contains(r#""provider":"vk""#), "{said:?}");
        // the review's F5 and F1: VK refusing after it (its guests closed, or its account not ready) is «both refused»
        let (calls, said, ok) = start(true, true, true, CLOSED, CLOSED);
        assert_eq!(calls, vec![("dion", true), ("vk", true)]);
        assert!(!ok && said.len() == 2 && said[1].contains(r#""code":"PROVIDERS_REFUSED""#) && said[1].contains(r#""fatal":true"#), "{said:?}");
        // no answer from Dion: never the reserve's turn — Dion's own stop, VK not asked
        assert_eq!(start(true, true, true, RUNS, NO_ANSWER), (vec![("dion", true)], none(), false));
        // no VK link for the identity: Dion alone, its refusals its own (told no other provider has links)
        assert_eq!(start(true, false, true, RUNS, RUNS), (vec![("dion", false)], none(), true));
    }

    #[test]
    fn rule_two_vk_first_refused_moves_to_dion_and_a_room_never_asks_vk_alone() {
        assert_eq!(start(false, true, true, RUNS, CLOSED), (vec![("vk", true)], none(), true));
        let (calls, said, ok) = start(false, true, true, CLOSED, RUNS);
        assert_eq!(calls, vec![("vk", true), ("dion", true)]);
        assert!(ok && said.len() == 1 && said[0].contains(r#""provider":"dion""#), "{said:?}");
        // Dion's rooms all dead on the reserve's turn: «both refused», its reason the rooms'
        let (calls, said, ok) = start(false, true, true, CLOSED, ROOMS);
        assert_eq!(calls, vec![("vk", true), ("dion", true)]);
        assert!(!ok && said[1].contains(r#""code":"PROVIDERS_REFUSED""#) && said[1].contains("rooms"), "{said:?}");
        assert_eq!(start(false, true, true, NO_ANSWER, RUNS), (vec![("vk", true)], none(), false));
        // no room: today's VK-only start — VK alone, told no other provider has links, never a switch
        assert_eq!(start(false, true, false, RUNS, RUNS), (vec![("vk", false)], none(), true));
        assert_eq!(start(false, false, false, RUNS, RUNS), (vec![("vk", false)], none(), true));
        // VK with nothing for the identity and a room: Dion alone, no switch said
        assert_eq!(start(false, false, true, RUNS, RUNS), (vec![("dion", false)], none(), true));
    }

    #[test]
    fn rule_two_dion_first_with_no_room_is_vk_alone_and_with_nothing_the_rooms_stop() {
        // the server says Dion, the profile holds no room yet: VK alone, its own stops — no switch, so no «both refused»
        assert_eq!(start(true, true, false, RUNS, RUNS), (vec![("vk", false)], none(), true));
        let (calls, said, ok) = start(true, false, false, RUNS, RUNS);
        assert!(calls.is_empty() && !ok && said.len() == 1 && said[0].contains(r#""code":"PROVIDERS_REFUSED""#) && said[0].contains("rooms"), "{said:?}");
    }

    fn errors_said(events: &Events) -> Vec<String> {
        events.captured().into_iter().filter(|(kind, _)| kind == "ERROR").map(|(_, json)| json).collect()
    }

    #[test]
    fn an_own_call_holds_the_room_only_under_auto_or_its_own_account() {
        // card p3-dion-account (§20.5 K1, K7): «Без входа» may use no account — the room is one; no room, today's own call
        let room = vec!["https://dion.vc/event/abc-def-ghi".to_owned()];
        assert!(own_room_of(true, vk_guest::Identity::Auto, &room));
        assert!(own_room_of(true, vk_guest::Identity::Account, &room));
        assert!(!own_room_of(true, vk_guest::Identity::Guest, &room));
        assert!(!own_room_of(true, vk_guest::Identity::Auto, &[]));
        assert!(!own_room_of(false, vk_guest::Identity::Auto, &room), "«По ссылкам»'s rooms are the server's");
        // the room arrives in the run's links env, read by kind (a VK hash beside it stays a VK hash)
        let links = parse_links("https://dion.vc/event/abc-def-ghi");
        assert_eq!((links.dion, links.vk.len(), links.teams.len()), (room.clone(), 0, 0));
        // its account's first VK token is asked only if VK's path is taken (deferred under «Свой аккаунт» too)
        assert!(deferred_first_token(vk_guest::Identity::Account, "", own_room_of(true, vk_guest::Identity::Account, &room)));
    }

    #[tokio::test(start_paused = true)]
    async fn the_own_calls_vk_path_keeps_its_start_and_hands_a_refusal_to_rule_two_unsaid() {
        use vk_guest::tests::{Fake, Teams};
        let events = Events::new(true);
        // a guest that gets in: VK runs, the own call's start kept for the run's hash
        let call = vk_guest::OwnCall::new(
            vk_guest::Identity::Auto,
            Some(vk_guest::Guests::new(Box::new(Fake(Teams::healthy())))),
            None,
            true,
            events.clone(),
        )
        .with_reserve(true);
        let started = std::sync::Mutex::new(None);
        assert!(matches!(own_vk_path(&call, &started).await.unwrap(), Took::Runs(None)));
        assert_eq!(started.lock().unwrap().as_ref().map(|(hash, _)| hash.as_str()), Some(vk_guest::GUEST_HASH));
        // the guest refused and the phone has no account (the app answers the first token's ask with none): rule 2's
        // refusal, nothing said by the path
        let teams = Teams::healthy();
        teams.answer("rapi/auth/guest", 200, serde_json::json!({"status": {"code": 40300}}));
        let (account, asked) = crate::vk_account::tests::deferred_account_with(&Arc::new(crate::vk_account::tests::Script::default()));
        let events = Events::new(true);
        let guests = Some(vk_guest::Guests::new(Box::new(Fake(teams))));
        let call = vk_guest::OwnCall::new(vk_guest::Identity::Auto, guests, Some(account.clone()), true, events.clone()).with_reserve(true);
        let answer = tokio::spawn(async move {
            while asked.load(Ordering::SeqCst) == 0 {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
            account.submit_answer(&crate::vk_account::tests::answer_line(""));
        });
        let started = std::sync::Mutex::new(None);
        match own_vk_path(&call, &started).await.unwrap() {
            Took::Refused { reason, why } => assert!(reason == "closed" && why.contains("VK закрыл вход гостям"), "{why}"),
            Took::Runs(_) => panic!("VK refused"),
        }
        answer.await.unwrap();
        assert!(started.lock().unwrap().is_none() && errors_said(&events).is_empty());
    }

    #[tokio::test(start_paused = true)]
    async fn a_start_on_a_dead_own_room_waits_for_the_apps_new_room_then_stops() {
        // card p3-dion-account (§20.5 K3): no exit before the guard — the app replaces the process with a new room
        let (events, cancel) = (Events::new(true), CancellationToken::new());
        let started = tokio::time::Instant::now();
        let error = own_room_dead_at_start(&cancel, &events, OWN_ROOM_GUARD).await;
        assert_eq!(started.elapsed(), Duration::from_secs(60));
        let fatal = errors_said(&events);
        assert!(fatal.len() == 1 && fatal[0].contains(r#""code":"PROVIDERS_REFUSED""#) && fatal[0].contains("rooms"), "{fatal:?}");
        assert!(error.to_string().contains("Своя комната Dion не работает"));
        // the run's cancel ends the wait quietly
        let (events, cancel) = (Events::new(true), CancellationToken::new());
        let waiting = tokio::spawn({
            let (events, cancel) = (events.clone(), cancel.clone());
            async move { own_room_dead_at_start(&cancel, &events, OWN_ROOM_GUARD).await }
        });
        tokio::time::sleep(Duration::from_secs(5)).await;
        cancel.cancel();
        waiting.await.unwrap();
        assert!(errors_said(&events).is_empty());
    }

    #[test]
    fn the_provider_flag_is_vk_or_dion_and_reaches_the_run() {
        // card p3-dion: a flag missing from LONG_FLAGS makes the core exit with code 2 (card p3-teams-guests' lesson)
        let arguments = Arguments::parse_from(["client", "-provider", "dion", "-vk-identity", "guest"].into_iter().map(|argument| normalize_cli_argument(argument.to_owned())));
        assert_eq!(arguments.provider, "dion");
        assert_eq!(Arguments::parse_from(["client"]).provider, "vk", "a caller that says nothing gets VK");
    }

    #[test]
    fn auto_asks_its_first_token_only_when_the_app_gave_none() {
        // the review's F4: a restart of an «Авто» run that holds a token goes on with it, as the app's answers expect
        assert!(deferred_first_token(vk_guest::Identity::Auto, "", false));
        assert!(deferred_first_token(vk_guest::Identity::Auto, "  ", false));
        assert!(!deferred_first_token(vk_guest::Identity::Auto, "vk1.a.token", false));
        assert!(!deferred_first_token(vk_guest::Identity::Account, "", false));
        assert!(!deferred_first_token(vk_guest::Identity::Guest, "", false));
        // card p3-dion (the review's F3 F4): with a Dion room in the run the account is at most VK's path, its first
        // token asked when that path is taken — under «Аккаунт VK» too; a token given is used as given
        assert!(deferred_first_token(vk_guest::Identity::Account, "", true));
        assert!(!deferred_first_token(vk_guest::Identity::Account, "vk1.a.token", true));
    }

    #[test]
    fn the_identity_flag_parses_with_one_dash_and_says_the_account_when_absent() {
        // card p3-teams-guests: a flag missing from LONG_FLAGS makes the core exit with code 2 (the dtls card's live run)
        for value in ["auto", "guest", "account"] {
            let arguments = Arguments::parse_from(
                ["client", "-vk-identity", value, "-vk-hash-mode", "auto_js"]
                    .into_iter()
                    .map(|argument| normalize_cli_argument(argument.to_owned())),
            );
            assert_eq!(vk_guest::Identity::parse(&arguments.vk_identity).unwrap(), vk_guest::Identity::parse(value).unwrap());
        }
        let default = Arguments::parse_from(["client"]);
        assert_eq!(vk_guest::Identity::parse(&default.vk_identity).unwrap(), vk_guest::Identity::Account);
        let unknown = Arguments::parse_from(["client", "--vk-identity", "anon"]);
        assert!(vk_guest::Identity::parse(&unknown.vk_identity).is_err());
    }

    #[tokio::test]
    async fn token_answers_go_to_the_account_and_every_other_line_goes_on() {
        let script = Arc::new(vk_account::tests::Script::default());
        let (account, _) = vk_account::tests::account_with(&script, "d", None);
        let (sender, receiver) = tokio::sync::mpsc::channel(8);
        let mut routed = route_token_answers(receiver, account);
        let answer = STANDARD.encode(r#"{"token":"fresh"}"#);
        sender.send(Ok("PAUSE".to_owned())).await.unwrap();
        sender.send(Ok(format!("VK_TOKEN:{answer}"))).await.unwrap();
        sender.send(Ok("RESUME".to_owned())).await.unwrap();
        drop(sender);
        let mut passed = Vec::new();
        while let Some(line) = routed.recv().await {
            passed.push(line.unwrap());
        }
        assert_eq!(passed, ["PAUSE", "RESUME"]);
    }

    #[tokio::test]
    async fn bootstrap_keeps_control_lines_that_follow_it() {
        let (sender, mut receiver) = tokio::sync::mpsc::channel(4);
        let encoded = STANDARD.encode(r#"{"token":"t","device_id":"install"}"#);
        sender
            .send(Ok(format!("VK_JS_BOOTSTRAP:{encoded}")))
            .await
            .unwrap();
        sender.send(Ok("PAUSE".to_owned())).await.unwrap();
        let bootstrap = read_vk_js_bootstrap(&mut receiver).await.unwrap();
        assert_eq!(bootstrap.token, "t");
        assert_eq!(bootstrap.device_id, "install");
        assert_eq!(receiver.recv().await.unwrap().unwrap(), "PAUSE");
    }

    /// §1.9: the app's WAKE (the screen came on) and RESUME (a network came back) end the tunnel's rest.
    #[tokio::test]
    async fn wake_and_resume_make_the_tunnel_wanted() {
        let cancel = CancellationToken::new();
        let dispatcher = Arc::new(Dispatcher::for_test(PacketPool::new(4), 4));
        let demand = dispatcher.demand.clone();
        let (sender, receiver) = tokio::sync::mpsc::channel(4);
        let task = start_control_input(
            cancel.clone(),
            Arc::new(PauseGate::new()),
            demand.clone(),
            CaptchaSolver::new("auto", cancel.clone()),
            Events::new(false),
            Arc::new(AtomicBool::new(false)),
            dispatcher,
            None,
            receiver,
        );
        for command in ["RESUME", "WAKE"] {
            // (a sleep said within 10 s after either leaves the tunnel wanted by itself: the phone's clock moves on)
            clock::tests::sleep(Duration::from_secs(60));
            demand.slept(Duration::from_secs(60));
            assert!(!demand.is_wanted());
            sender.send(Ok(command.to_owned())).await.unwrap();
            tokio::time::timeout(Duration::from_secs(2), async {
                while !demand.is_wanted() {
                    tokio::time::sleep(Duration::from_millis(5)).await;
                }
            })
            .await
            .unwrap_or_else(|_| panic!("{command} left the tunnel at rest"));
        }
        cancel.cancel();
        task.await.unwrap();
    }

    /// Card p3-rtcp-idle-like-call (C5): the rest traffic starts off; the app's WAKE turns it on, its DIM off.
    #[tokio::test]
    async fn wake_and_dim_turn_the_rest_traffic_on_and_off() {
        let cancel = CancellationToken::new();
        let dispatcher = Arc::new(Dispatcher::for_test(PacketPool::new(4), 4));
        let (sender, receiver) = tokio::sync::mpsc::channel(4);
        let task = start_control_input(
            cancel.clone(),
            Arc::new(PauseGate::new()),
            dispatcher.demand.clone(),
            CaptchaSolver::new("auto", cancel.clone()),
            Events::new(false),
            Arc::new(AtomicBool::new(false)),
            dispatcher,
            None,
            receiver,
        );
        let mut rest = crate::call_traffic::words().rest;
        assert!(!*rest.borrow_and_update(), "on at start");
        for (command, on) in [("WAKE", true), ("DIM", false), ("WAKE", true), ("DIM", false)] {
            sender.send(Ok(command.to_owned())).await.unwrap();
            tokio::time::timeout(Duration::from_secs(2), rest.changed()).await.unwrap().unwrap();
            assert_eq!(*rest.borrow_and_update(), on, "{command}");
        }
        cancel.cancel();
        task.await.unwrap();
    }

    #[test]
    fn captcha_and_bootstrap_payloads_are_redacted_in_stdin_logs() {
        assert_eq!(
            loggable_stdin_line("CAPTCHA_RESULT|secret-token"),
            "CAPTCHA_RESULT|<скрыто>"
        );
        assert_eq!(
            loggable_stdin_line("VK_JS_BOOTSTRAP:abc"),
            "VK_JS_BOOTSTRAP:<скрыто>"
        );
        assert_eq!(loggable_stdin_line("VK_TOKEN:abc"), "VK_TOKEN:<скрыто>");
        assert_eq!(loggable_stdin_line("PAUSE"), "PAUSE");
    }

    #[test]
    fn single_dash_domain_flags_and_files_parse_correctly() {
        assert_eq!(
            normalize_cli_argument("-template-domains".to_owned()),
            "--template-domains"
        );
        assert_eq!(
            normalize_cli_argument("-domains-file".to_owned()),
            "--domains-file"
        );
        let raw_args = [
            "csqtt-client",
            "--vk",
            "abc",
            "--peer",
            "127.0.0.1:9000",
            "-template-domains",
            "-domains-file",
            "domains.txt",
        ];
        let normalized = raw_args
            .iter()
            .map(|s| normalize_cli_argument(s.to_string()));
        let arguments = Arguments::try_parse_from(normalized).unwrap();
        assert!(arguments.template_domains);
        assert_eq!(arguments.domains_file, vec!["domains.txt"]);
    }

    #[test]
    fn single_dash_dpi_split_flags_parse() {
        let raw_args = [
            "csqtt-client",
            "-turn-transport",
            "tcp_tls",
            "-dpi-split",
            "heavy",
            "-dpi-no-low-ttl",
        ];
        let arguments = Arguments::try_parse_from(
            raw_args.iter().map(|s| normalize_cli_argument(s.to_string())),
        )
        .unwrap();
        let split = DpiSplit::parse(&arguments.dpi_split, arguments.dpi_no_low_ttl).unwrap();
        assert_eq!(split.as_str(), "heavy");
        assert!(!split.low_ttl);
        let defaults = Arguments::try_parse_from(["csqtt-client"]).unwrap();
        assert_eq!(
            DpiSplit::parse(&defaults.dpi_split, defaults.dpi_no_low_ttl).unwrap(),
            DpiSplit::OFF
        );
    }

    #[test]
    fn udp_transport_ignores_split() {
        let split = DpiSplit::parse("medium", false).unwrap();
        assert_eq!(effective_dpi_split(TurnTransportMode::Udp, split), DpiSplit::OFF);
        assert_eq!(effective_dpi_split(TurnTransportMode::TcpTls, split), split);
    }
}
