//! «Свой звонок» under the connection's «Авторизация» (plan CALL-PROVIDERS §2.2.1, §3.2–§3.4; card p3-teams-guests):
//! a VK Teams guest's own call (`vk_teams.rs`), the phone's VK account's own call (`vk_js_calls.rs`, as built), or the
//! guest first and the account when VK refuses the guest or does not answer — `-vk-identity auto|guest|account`.
//!
//! - **A guest a pair of groups.** A guest's login names two relay hosts with ten allocations on each (M-T1). The run
//!   deals ten streams a credential set, and a set spreads over every host its login names; so credential sets 2k−1 and
//!   2k share one guest, each on one of its hosts — twenty streams a guest, ⌈N/20⌉ guests for N streams. Any later fetch
//!   of a set (a 486 on a reconnect, ten allocations used) takes a NEW guest, its whole login: a guest costs no account.
//! - **The creator hangs up at once** (the login lives on, M-T2, M-T3); a lost creation answer hangs up the id it sent.
//! - **One gate a process** for guest registrations: ≥ 400 ms apart, no cap; a limit pauses 30 s doubling to 5 min.
//! - **«Авто»**: the guest first; the account for the rest of the run when the guest path refuses (guests closed) or
//!   gets no answer (three transport tries, or 20 s). The account's first token is asked then with `VK_TOKEN_NEEDED`;
//!   none ends the run with the guest path's reason. A limit or a captcha is the gate's, never a reason to switch.
//!   «Без входа» never switches; «Аккаунт VK» never tries the guest. `VK_IDENTITY` says which the run is on.
//!
//! «По ссылкам» as a guest (card p3-teams-links, plan CALL-PROVIDERS §13): the run's VK Teams links, each joined by fresh
//! guests (`calls/<code>`, `joinConversationByLink`, a hang-up after the join) — the same pairs, gate and 20 s as the own
//! call, a join in place of a creation ([`LinkRun`]). A link that cannot be joined is dead for the run (said once as a dead
//! hash is) and the pair takes the next working link.

use crate::auth::{TurnCredentials, VkRateLimitError, VkRateLimitType, parse_turn_credentials};
use crate::events::Events;
use crate::vk_account::{Account, HttpTransport};
use crate::vk_calls::Gate;
use crate::vk_js_calls::{ActiveCalls, CredentialBroker};
use crate::vk_teams::{self, Post, Refusal};
use anyhow::{Context, Result, bail};
use serde_json::Value;
use std::collections::HashMap;
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex as StdMutex};
use std::time::Duration;
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

/// The fatal events a run that cannot go on as a guest ends with (the app's stop causes, D15 / D16).
pub const EVENT_GUEST_CLOSED: &str = "VK_GUEST_CLOSED";
pub const EVENT_GUEST_UNREACHABLE: &str = "VK_GUEST_UNREACHABLE";
/// «По ссылкам» as a guest: no VK Teams link of the run can be joined (none given, or every one dead).
pub const EVENT_LINKS_DEAD: &str = "VK_TEAMS_LINKS_DEAD";
/// «По ссылкам» under «Авто»: the guest's run ends with no fatal word so the app starts it again on the account — said in
/// «Логи» by a word that is not fatal (the canvas, teams-links/logs, #5).
pub const EVENT_LINK_RUN_RESTARTS: &str = "VK_TEAMS_RESTART";
/// «По ссылкам» on two providers (card p3-dion, plan CALL-PROVIDERS §17.5): the reserve refused too, or the only provider
/// refused (`closed`) or had no working room (`rooms`) — the app's stops.
pub const EVENT_PROVIDERS_REFUSED: &str = "PROVIDERS_REFUSED";
/// Dion's API did not answer from this network: no switch (rule 2) — the stop says what to do.
pub const EVENT_DION_UNREACHABLE: &str = "DION_UNREACHABLE";
const DION_UNREACHABLE_TEXT: &str = "Из этой сети Dion не отвечает";
const DION_ROOMS_DEAD_TEXT: &str = "Комната Dion не работает";
pub const DION_OWN_ROOM_DEAD_TEXT: &str = "Своя комната Dion не работает";
const GUEST_CLOSED_TEXT: &str = "VK закрыл вход гостям";
const GUEST_UNREACHABLE_TEXT: &str = "Из этой сети нет входа гостем";
const LINKS_DEAD_TEXT: &str = "Нет рабочих ссылок VK Teams";
/// The run's stand-in hash for a guest own call: its groups' credentials are the guests' (`OwnCall::credentials`).
pub const GUEST_HASH: &str = "teams";
/// How long «Создать ссылку» waits for its guest to leave the call it made.
const LINK_LEAVE_WITHIN: Duration = Duration::from_secs(4);
/// A Dion link run's stand-in hash (card p3-dion): the credential lines name the provider they ask.
pub const DION_HASH: &str = "dion";

/// «Авторизация» of the connection: `-vk-identity`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Identity {
    Auto,
    Guest,
    Account,
}

impl Identity {
    /// An unknown value refuses to start: a mode string the core does not know falls to the dead guest path in
    /// `VkAuth::new` (plan §6.5) — the identity never does.
    pub fn parse(value: &str) -> Result<Self> {
        match value.trim().to_ascii_lowercase().as_str() {
            "auto" => Ok(Self::Auto),
            "guest" => Ok(Self::Guest),
            "account" => Ok(Self::Account),
            other => bail!("неизвестная авторизация VK: «{other}» (auto, guest или account)"),
        }
    }
}

type BoxFuture<'a, T> = Pin<Box<dyn Future<Output = T> + Send + 'a>>;

/// One POST of the guest path: the answer's HTTP status and its body as JSON. An error is a transport failure — no
/// connection, a timeout, a body that is not JSON (a block page): «no answer», never a refusal.
pub trait GuestTransport: Send + Sync {
    fn send<'a>(&'a self, post: &'a Post) -> BoxFuture<'a, Result<(u16, Value)>>;

    /// One request of dion.vc's page (card p3-dion): its status and JSON body.
    fn dion<'a>(&'a self, _call: &'a crate::dion::Call) -> BoxFuture<'a, Result<(u16, Value)>> {
        Box::pin(async { bail!("Dion недоступен") })
    }

    /// A Dion guest's websocket (`crate::dion`): the decisive frame after the subscription, `Value::Null` when the socket
    /// closed first; an error is a transport failure.
    fn dion_join<'a>(&'a self, _url: &'a str, _subscribe: String) -> BoxFuture<'a, Result<Value>> {
        Box::pin(async { bail!("Dion недоступен") })
    }

    /// A relay host's IPv4 address (a Dion login names its relay by name; the run connects to it by address).
    fn resolve<'a>(&'a self, host: &'a str) -> BoxFuture<'a, Result<std::net::Ipv4Addr>> {
        Box::pin(async move { bail!("адрес {host} не найден") })
    }
}

impl GuestTransport for HttpTransport {
    /// As VK Teams' web page sends it (`Post::request`, card p3-request-shape-like-web), the preflight before JSON too.
    fn send<'a>(&'a self, post: &'a Post) -> BoxFuture<'a, Result<(u16, Value)>> {
        Box::pin(async move {
            let answer = self.web().send(&post.request()).await?;
            let status = answer.status;
            match serde_json::from_slice(&answer.body) {
                Ok(value) => Ok((status, value)),
                Err(_) if status == 429 => Ok((status, Value::Null)),
                Err(_) => bail!("ответ VK Teams не JSON (HTTP {status})"),
            }
        })
    }

    /// As dion.vc's page sends it (card p3-dion): a desktop Chrome's fetch, its preflight too. An answer with no JSON body
    /// (a 404 page, an empty 201) reads as `null`; a block page's status says what it is.
    fn dion<'a>(&'a self, call: &'a crate::dion::Call) -> BoxFuture<'a, Result<(u16, Value)>> {
        Box::pin(async move {
            let (web, browser) = self.dion_web().await?;
            let answer = web.send(&call.request(browser, &Uuid::new_v4().to_string())).await?;
            let value = serde_json::from_slice(&answer.body).unwrap_or(Value::Null);
            Ok((answer.status, value))
        })
    }

    fn dion_join<'a>(&'a self, url: &'a str, subscribe: String) -> BoxFuture<'a, Result<Value>> {
        Box::pin(async move {
            let user_agent = self.dion_web().await?.0.user_agent().to_owned();
            let (host, path) = crate::dion::ws_host(url).context("адрес websocket не Dion")?;
            let address = crate::dns::resolve_socket(&format!("{host}:443")).await?;
            let tcp = tokio::time::timeout(Duration::from_secs(8), tokio::net::TcpStream::connect(address))
                .await
                .context("websocket Dion: соединение не установлено")??;
            let name = turn_rustls::pki_types::ServerName::try_from(host.to_owned()).context("имя сервера Dion")?;
            let mut stream = turn_tokio_rustls::TlsConnector::from(crate::turn_stream::tls_config())
                .connect(name, tcp)
                .await
                .context("TLS websocket Dion")?;
            let mut random = |bytes: &mut [u8]| {
                let _ = getrandom::fill(bytes);
            };
            let mut pending = crate::dion::ws_open(&mut stream, host, path, &user_agent, &mut random).await?;
            let decisive = async {
                if crate::dion::ws_read(&mut stream, &mut pending, &mut random).await?.is_none() {
                    return Ok(Value::Null);
                }
                crate::dion::ws_send(&mut stream, &subscribe, &mut random).await?;
                for _ in 0..crate::dion::FRAMES_BEFORE_JOIN {
                    let Some(text) = crate::dion::ws_read(&mut stream, &mut pending, &mut random).await? else {
                        return Ok(Value::Null);
                    };
                    let frame: Value = serde_json::from_str(&text).unwrap_or(Value::Null);
                    if crate::dion::joined(&frame).is_some() {
                        return Ok(frame);
                    }
                }
                Ok::<_, anyhow::Error>(Value::Null)
            }
            .await;
            crate::dion::ws_close(&mut stream, &mut random).await;
            decisive
        })
    }

    fn resolve<'a>(&'a self, host: &'a str) -> BoxFuture<'a, Result<std::net::Ipv4Addr>> {
        Box::pin(async move {
            match crate::dns::resolve_socket(&format!("{host}:3478")).await?.ip() {
                std::net::IpAddr::V4(ip) => Ok(ip),
                std::net::IpAddr::V6(_) => bail!("у {host} нет адреса IPv4"),
            }
        })
    }
}

/// Why a guest gave no login.
#[derive(Debug, Clone)]
pub enum GuestError {
    Refused(Refusal),
    /// Dion refused the guest (card p3-dion, §15.6): a 401/403, a websocket error, `you_kicked`, no TURN login.
    DionRefused(String),
    /// The guest path did not answer: three transport tries of one request failed, or the whole mint took 20 s.
    NoAnswer(String),
    /// «По ссылкам»: every VK Teams link of the run is dead — no guest can get a login from them.
    LinksDead,
}

impl GuestError {
    /// A reason «Авто» moves to the account for: guests closed, no answer, or no working link left. A limit and a
    /// captcha are the gate's.
    pub fn switches(&self) -> bool {
        matches!(self, Self::Refused(Refusal::Closed(_)) | Self::NoAnswer(_) | Self::LinksDead | Self::DionRefused(_))
    }

    /// A refusal of the provider (rule 2, plan §2.2.2): the reserve's turn. No answer is the network's — never.
    pub fn refuses(&self) -> bool {
        matches!(self, Self::Refused(Refusal::Closed(_)) | Self::LinksDead | Self::DionRefused(_))
    }

    /// The fatal event a run that cannot go on without the guest path ends with, and its words.
    pub fn event(&self) -> (&'static str, &'static str) {
        match self {
            Self::NoAnswer(_) => (EVENT_GUEST_UNREACHABLE, GUEST_UNREACHABLE_TEXT),
            Self::LinksDead => (EVENT_LINKS_DEAD, LINKS_DEAD_TEXT),
            _ => (EVENT_GUEST_CLOSED, GUEST_CLOSED_TEXT),
        }
    }

    /// A Dion run's stop (card p3-dion, §17.5): no answer from this network, else Dion refused — `rooms` when no room of
    /// the run works, `closed` otherwise (the event's message is the reason the app reads).
    pub fn dion_event(&self) -> (&'static str, &'static str) {
        match self {
            Self::NoAnswer(_) => (EVENT_DION_UNREACHABLE, DION_UNREACHABLE_TEXT),
            Self::LinksDead => (EVENT_PROVIDERS_REFUSED, "rooms"),
            _ => (EVENT_PROVIDERS_REFUSED, "closed"),
        }
    }

    /// Why «Создать ссылку» made none, in the app's words for it (card p3-create-links, `TEAMS_LINK`).
    pub fn link_reason(&self) -> &'static str {
        match self {
            Self::NoAnswer(_) => "no_answer",
            Self::Refused(Refusal::RateLimited(_) | Refusal::Captcha) => "wait",
            _ => "closed",
        }
    }

    /// `VK_IDENTITY`'s reason for a switch: none for dead links, whose own `CALL_UNAVAILABLE` lines said it (plan §13 C5).
    pub fn reason(&self) -> &'static str {
        match self {
            Self::NoAnswer(_) => "no_answer",
            Self::LinksDead => "",
            _ => "closed",
        }
    }
}

impl std::fmt::Display for GuestError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Refused(Refusal::Closed(detail)) => write!(formatter, "{GUEST_CLOSED_TEXT} ({detail})"),
            Self::Refused(Refusal::RateLimited(detail)) => write!(formatter, "лимит VK для гостей ({detail})"),
            Self::Refused(Refusal::Captcha) => write!(formatter, "VK просит капчу у гостя"),
            Self::Refused(Refusal::DeadLink(code, message)) => write!(formatter, "ссылка VK Teams не работает ({code} {message})"),
            Self::NoAnswer(detail) => write!(formatter, "нет ответа ({detail})"),
            Self::LinksDead => write!(formatter, "{LINKS_DEAD_TEXT}"),
            Self::DionRefused(detail) => write!(formatter, "Dion не пустил гостя ({detail})"),
        }
    }
}

impl std::error::Error for GuestError {}

/// Card p3-dion-account (plan CALL-PROVIDERS §20.5 K4): VK refused «Свой звонок» at its start by every identity the run
/// allows — its guest refused and the phone has no account, or the account refused — in a run that holds the phone's own
/// Dion room: nothing is said here, rule 2 says the switch or the stop. No answer is never one (its own stop stands).
#[derive(Debug)]
pub struct OwnRefused(pub String);

impl std::fmt::Display for OwnRefused {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(formatter, "{}", self.0)
    }
}

impl std::error::Error for OwnRefused {}

/// The guests of a run: the gate, and each pair of credential sets' guest split by relay host. A guest makes its own call
/// («Свой звонок»), or joins one of the run's VK Teams links («По ссылкам», [`Links`]).
pub struct Guests {
    transport: Box<dyn GuestTransport>,
    gate: Gate,
    pairs: tokio::sync::Mutex<HashMap<usize, Pair>>,
    timeout: Duration,
    links: Option<Links>,
    /// The links are Dion rooms (card p3-dion): a guest of a room, one relay host a login that holds ≥ 120 relays
    /// (D-M4) — both sets of a pair take it, where a VK Teams login's two hosts are split one a set
    dion: bool,
}

/// «По ссылкам»'s VK Teams links of a run, whole (`https://calls.myteam.mail.ru/join/<code>`), and which are dead.
///
/// **A backup list (D19, M-T12 2026-12-11: no gain from several links at once — VK caps an allocation, not a relay
/// host):** one link carries the run; the next takes over when it dies. The list starts at link `turn` mod k, so the
/// phones of one server, each turning by its own device id, start on different links of the server's set instead of all
/// on its first (plan §13 C3).
pub struct Links {
    links: Vec<String>,
    dead: StdMutex<Vec<bool>>,
    /// where the run's order starts: moved on by a start the server does not answer (card p3-silent-start)
    turn: AtomicUsize,
    events: Events,
    label: &'static str,
}

impl Links {
    pub fn new(links: Vec<String>, turn: usize, events: Events) -> Self {
        let dead = StdMutex::new(vec![false; links.len()]);
        Self { links, dead, turn: AtomicUsize::new(turn), events, label: "VK TEAMS" }
    }

    /// The run's Dion rooms (card p3-dion): a backup list too, turned by the device id as Teams links are.
    pub fn rooms(links: Vec<String>, turn: usize, events: Events) -> Self {
        Self { label: "DION", ..Self::new(links, turn, events) }
    }

    /// The link every guest of the run joins: the first working one in the run's order. None: every link is dead.
    fn place(&self) -> Option<usize> {
        let dead = self.dead.lock().unwrap_or_else(|error| error.into_inner());
        let count = self.links.len();
        let turn = self.turn.load(Ordering::Acquire);
        (0..count).map(|step| (turn + step) % count).find(|index| !dead[*index])
    }

    /// The next working link after the one that carries the run. None: it is the only one.
    fn after(&self) -> Option<usize> {
        let current = self.place()?;
        let dead = self.dead.lock().unwrap_or_else(|error| error.into_inner());
        let count = self.links.len();
        (1..count).map(|step| (current + step) % count).find(|index| !dead[*index])
    }

    /// Link `index` cannot be joined: dead for the rest of the run, said once (as a dead hash is: `CALL_UNAVAILABLE`).
    fn died(&self, index: usize, code: i64, message: &str) {
        let first = !std::mem::replace(&mut self.dead.lock().unwrap_or_else(|error| error.into_inner())[index], true);
        if first {
            crate::log_error!("[{}] Ссылка {} не работает: {code} {message}", self.label, index + 1);
            self.events.call_unavailable(&self.links[index], code);
        }
    }
}

#[derive(Default)]
struct Pair {
    /// the pair's guest's login, one entry a relay host, in the order the login names them
    halves: Vec<TurnCredentials>,
    served: [bool; 2],
}

impl Guests {
    pub fn new(transport: Box<dyn GuestTransport>) -> Self {
        Self::with_timeout(transport, vk_teams::NO_ANSWER_WITHIN)
    }

    fn with_timeout(transport: Box<dyn GuestTransport>, timeout: Duration) -> Self {
        Self { transport, gate: Gate::default(), pairs: tokio::sync::Mutex::new(HashMap::new()), timeout, links: None, dion: false }
    }

    /// «По ссылкам»: guests that join the run's VK Teams links.
    pub fn joining(transport: Box<dyn GuestTransport>, links: Links) -> Self {
        Self { links: Some(links), ..Self::new(transport) }
    }

    /// «По ссылкам» on Dion (card p3-dion): guests of the run's Dion rooms.
    pub fn joining_dion(transport: Box<dyn GuestTransport>, rooms: Links) -> Self {
        Self { links: Some(rooms), dion: true, ..Self::with_timeout(transport, crate::dion::NO_ANSWER_WITHIN) }
    }

    /// A pair's halves of a login: one a relay host for VK Teams (ten relays a host and identity), both on Dion's one host.
    fn halves(&self, credentials: TurnCredentials) -> Vec<TurnCredentials> {
        if self.dion { vec![credentials.clone(), credentials] } else { split_by_host(&credentials) }
    }

    /// The credentials of credential set `id` (1-based, as the worker numbers them): its half of its pair's guest the
    /// first time, a new guest's whole login every time after.
    pub async fn credentials(&self, id: usize) -> Result<TurnCredentials, GuestError> {
        let pair = id.saturating_sub(1) / 2;
        let half = id.saturating_sub(1) % 2;
        let mut pairs = self.pairs.lock().await;
        let entry = pairs.entry(pair).or_default();
        if !entry.served[half] {
            if entry.halves.is_empty() {
                entry.halves = self.halves(self.mint().await?);
            }
            entry.served[half] = true;
            if let Some(credentials) = entry.halves.get(half) {
                crate::log_error!("[{}] Набор {id}: гость пары {}, место {} из {}", self.label(), pair + 1, half + 1, entry.halves.len());
                return Ok(credentials.clone());
            }
        }
        drop(pairs);
        let credentials = self.mint().await?;
        crate::log_error!("[{}] Набор {id}: новый гость", self.label());
        Ok(credentials)
    }

    fn label(&self) -> &'static str {
        if self.dion { "DION" } else { "VK TEAMS" }
    }

    /// The first guest of a start, made before any group asks (a refusal is known before the tunnel starts): it is
    /// the first pair's.
    pub async fn first(&self) -> Result<(), GuestError> {
        let mut pairs = self.pairs.lock().await;
        let entry = pairs.entry(0).or_default();
        if entry.halves.is_empty() {
            entry.halves = self.halves(self.mint().await?);
        }
        Ok(())
    }

    /// One guest's login: its own call, or a join of the run's link — a dead link's guest takes the next working link at
    /// once, a guest of its own each. None left: [`GuestError::LinksDead`], with no request.
    async fn mint(&self) -> Result<TurnCredentials, GuestError> {
        let Some(links) = self.links.as_ref() else {
            return self.guest(None).await;
        };
        loop {
            let Some(index) = links.place() else {
                return Err(GuestError::LinksDead);
            };
            match self.guest(Some(&links.links[index])).await {
                Err(GuestError::Refused(Refusal::DeadLink(code, message))) => links.died(index, code, &message),
                result => return result,
            }
        }
    }

    /// Card p3-silent-start: another guest's whole login. A VK Teams link gives every guest of it the same relays (M-T9), so
    /// the guest joins the NEXT working link, which then carries the run. The only link is joined again: its first guest's login
    /// was split, a relay a group ([`Guests::halves`]), and a new one's whole login brings the other relay too. A Dion room's
    /// guests land on different relays (D-M4), and a guest of one's own call makes a new call: a new guest is enough.
    ///
    /// Not `onward` (card p3-one-group): the run works on the link that carries it, and another guest joins that one, for a whole
    /// login where its groups had half of one each. A Dion room gone by now is a refusal, not said to the app: it would make a
    /// new one of its own and start the run again.
    async fn other(&self, onward: bool) -> Result<Option<TurnCredentials>, GuestError> {
        if !onward && self.dion && let Some(links) = self.links.as_ref() {
            let Some(index) = links.place() else {
                return Ok(None);
            };
            return self.guest(Some(&links.links[index])).await.map(Some);
        }
        let Some(links) = self.links.as_ref().filter(|_| onward && !self.dion) else {
            return self.mint().await.map(Some);
        };
        while let Some(index) = links.after() {
            match self.guest(Some(&links.links[index])).await {
                Err(GuestError::Refused(Refusal::DeadLink(code, message))) => links.died(index, code, &message),
                Err(error) => return Err(error),
                Ok(credentials) => {
                    links.turn.store(index, Ordering::Release);
                    return Ok(Some(credentials));
                }
            }
        }
        self.mint().await.map(Some)
    }

    /// One guest, after the gate: its whole login. No answer within 20 s is «no answer».
    async fn guest(&self, link: Option<&str>) -> Result<TurnCredentials, GuestError> {
        self.gate.pass().await;
        let steps = async {
            match link {
                Some(link) if self.dion => self.dion_steps(link).await,
                Some(link) => self.join_steps(link).await,
                None => self.steps().await,
            }
        };
        let result = match tokio::time::timeout(self.timeout, steps).await {
            // card p3-ice-in-channel: a guest's login is a browser guest's — VK Teams', or Dion's
            Ok(result) => result.map(|credentials| TurnCredentials {
                look: if self.dion { crate::ice::Look::Dion } else { crate::ice::Look::Teams },
                ..credentials
            }),
            Err(_) => Err(GuestError::NoAnswer(format!("гость не получен за {} с", self.timeout.as_secs()))),
        };
        match &result {
            Ok(_) => self.gate.succeeded(),
            Err(GuestError::Refused(Refusal::RateLimited(_) | Refusal::Captcha)) => {
                let pause = self.gate.hold();
                crate::log_error!("[{}] Пауза гостей {} с", self.label(), pause.as_secs());
            }
            Err(_) => {}
        }
        result
    }

    /// A guest registered with `scope`, to OK's calls session: (its session key, its call token).
    async fn session(&self, scope: &str) -> Result<(String, String), GuestError> {
        let hex = |count: usize| Uuid::new_v4().simple().to_string()[..count].to_owned();
        let device_id = Uuid::new_v4().simple().to_string();
        let (http, value) = self.send(&vk_teams::guest_post(&Uuid::new_v4().to_string(), &vk_teams::guest_name(&hex(5)), scope)).await?;
        let guest = vk_teams::guest_of(&value, http, crate::server_logins::now_secs()).map_err(GuestError::Refused)?;
        let (http, value) = self.send(&vk_teams::session_post(&guest, &device_id)).await?;
        let aimsid = vk_teams::aimsid_of(&value, http).map_err(GuestError::Refused)?;
        let (http, value) = self.send(&vk_teams::call_token_post(&Uuid::new_v4().to_string(), &aimsid)).await?;
        let call_token = vk_teams::call_token_of(&value, http).map_err(GuestError::Refused)?;
        let (http, value) = self.send(&vk_teams::anonym_login_post(&call_token, &device_id)).await?;
        let session_key = vk_teams::session_key_of(&value, http).map_err(GuestError::Refused)?;
        Ok((session_key, call_token))
    }

    /// A fresh guest joins `link` and hangs up the conversation the answer names (none named: nothing to hang up — a join
    /// sends no id of its own); its login is the answer's.
    async fn join_steps(&self, link: &str) -> Result<TurnCredentials, GuestError> {
        let code = vk_teams::link_code(link).ok_or_else(|| GuestError::Refused(Refusal::DeadLink(0, "не ссылка VK Teams".to_owned())))?;
        let (session_key, call_token) = self.session(&vk_teams::join_scope(code)).await?;
        let joined = self.send(&vk_teams::join_post(&session_key, &call_token, code)).await;
        if let Ok((_, value)) = &joined
            && let Some(id) = value.get("id").and_then(Value::as_str).filter(|id| !id.is_empty())
            && self.send(&vk_teams::hangup_post(&session_key, id)).await.is_err()
        {
            crate::log_error!("[VK TEAMS] Гость ссылки не вышел из звонка: ответа нет");
        }
        let (http, value) = joined?;
        vk_teams::joined(&value, http).map_err(GuestError::Refused)?;
        parse_turn_credentials(&value).map_err(|error| GuestError::Refused(Refusal::Closed(format!("{error:#}"))))
    }

    /// A fresh guest of the Dion room `link` (card p3-dion, plan §17.3 K3): the room by its slug (gone: a dead link), the
    /// guest's registration and websocket ticket, the subscription read to `you_joined`, the socket closed at once (D-M3:
    /// the login outlives it); the login's relay named by its host's address, as every VK login names it.
    async fn dion_steps(&self, link: &str) -> Result<TurnCredentials, GuestError> {
        use crate::dion::{self, Refusal as Dion};
        let to_error = |refusal: Dion| match refusal {
            Dion::RoomGone(why) => GuestError::Refused(Refusal::DeadLink(404, why)),
            Dion::Limited(why) => GuestError::Refused(Refusal::RateLimited(why)),
            Dion::Refused(why) | Dion::SessionLost(why) => GuestError::DionRefused(why),
        };
        let slug = dion::link_slug(link).ok_or_else(|| GuestError::Refused(Refusal::DeadLink(0, "не комната Dion".to_owned())))?;
        let (http, value) = self.dion_call(&dion::room_get(slug)).await?;
        let event = dion::room_of(&value, http).map_err(to_error)?;
        let name = vk_teams::guest_name(&Uuid::new_v4().simple().to_string()[..5]);
        let (http, value) = self.dion_call(&dion::guest_register(&event, &name)).await?;
        let token = dion::guest_token_of(&value, http).map_err(to_error)?;
        let session = Uuid::new_v4().to_string();
        let (http, value) = self.dion_call(&dion::ticket(&session, &token)).await?;
        let url = dion::ticket_of(&value, http).map_err(to_error)?;
        let frame = self
            .transport
            .dion_join(&url, dion::subscribe_frame(&event, &session))
            .await
            .map_err(|error| GuestError::NoAnswer(format!("websocket Dion: {error:#}")))?;
        let params = match dion::joined(&frame) {
            Some(joined) => joined.map_err(to_error)?,
            None => return Err(GuestError::DionRefused("websocket закрыт до входа".to_owned())),
        };
        let (username, password, urls) = dion::login_of(params).map_err(to_error)?;
        let host = crate::vk_calls::turn_url_host(&urls[0]).unwrap_or_default().to_owned();
        let ip = self.transport.resolve(&host).await.map_err(|error| GuestError::NoAnswer(format!("{error:#}")))?;
        let addresses: Vec<Arc<str>> = urls
            .iter()
            .filter(|url| crate::vk_calls::turn_url_host(url) == Some(host.as_str()))
            .filter_map(|url| dion::with_ip(url, ip))
            .map(Arc::from)
            .collect();
        Ok(TurnCredentials {
            username: Arc::from(username),
            password: Arc::from(password),
            server_addresses: addresses.into(),
            look: crate::ice::Look::Dion,
        })
    }

    /// One Dion request, its transport failures and 5xx tried three times (as [send]).
    async fn dion_call(&self, call: &crate::dion::Call) -> Result<(u16, Value), GuestError> {
        let mut last = String::new();
        for attempt in 0..crate::dion::TRANSPORT_TRIES {
            match self.transport.dion(call).await {
                Ok((status, _)) if status >= 500 => last = format!("HTTP {status}"),
                Ok(answer) => return Ok(answer),
                Err(error) => last = format!("{error:#}"),
            }
            if attempt + 1 < crate::dion::TRANSPORT_TRIES {
                tokio::time::sleep(Duration::from_millis(250 * (attempt as u64 + 1))).await;
            }
        }
        Err(GuestError::NoAnswer(last))
    }

    async fn steps(&self) -> Result<TurnCredentials, GuestError> {
        let (started, leave) = self.create_call().await?;
        self.leave_call(&leave).await;
        let value = started?;
        parse_turn_credentials(&value).map_err(|error| GuestError::Refused(Refusal::Closed(format!("{error:#}"))))
    }

    /// «Создать ссылку» (card p3-create-links): a fresh guest's own call, hung up at once; its join link stays, for the user
    /// to keep. A repeat of the creation carries the same conversation id ([send]), so one press never makes two calls. The
    /// hang-up has a time of its own: a slow one does not throw away a link that is made.
    pub async fn make_link(&self) -> Result<String, GuestError> {
        let (started, leave) = tokio::time::timeout(self.timeout, self.create_call())
            .await
            .map_err(|_| GuestError::NoAnswer(format!("ссылка не получена за {} с", self.timeout.as_secs())))??;
        let _ = tokio::time::timeout(LINK_LEAVE_WITHIN, self.leave_call(&leave)).await;
        let link = vk_teams::link_of(started?.get("join_link").and_then(Value::as_str).unwrap_or_default());
        if vk_teams::link_code(&link).is_none() {
            return Err(GuestError::Refused(Refusal::Closed("vchat.startConversation: нет join_link".to_owned())));
        }
        Ok(link)
    }

    /// A fresh guest's own call: what the creation answered — its answer, or the refusal it is — and the hang-up owed for it.
    async fn create_call(&self) -> Result<(Result<Value, GuestError>, Post), GuestError> {
        let hex = |count: usize| Uuid::new_v4().simple().to_string()[..count].to_owned();
        let (session_key, call_token) = self.session(&vk_teams::own_call_scope(&hex(12))).await?;
        let conversation_id = Uuid::new_v4().to_string();
        let started = self.send(&vk_teams::start_post(&session_key, &call_token, &conversation_id)).await;
        // the creator leaves at once, whatever came back: a lost answer leaves the id it sent (anton48's lesson)
        let leave = match &started {
            Ok((_, value)) => vk_teams::conversation_of(value, &conversation_id).to_owned(),
            Err(_) => conversation_id.clone(),
        };
        let started = started.and_then(|(http, value)| vk_teams::started(&value, http).map(|()| value).map_err(GuestError::Refused));
        Ok((started, vk_teams::hangup_post(&session_key, &leave)))
    }

    async fn leave_call(&self, leave: &Post) {
        if self.send(leave).await.is_err() {
            crate::log_error!("[VK TEAMS] Создатель гостевого звонка не вышел: ответа нет");
        }
    }

    /// One request, its transport failures — and an HTTP 5xx, the server's own trouble, whatever its body — tried three
    /// times (250, 500 ms apart), as the server's guest path tries them (the review's N2).
    async fn send(&self, post: &Post) -> Result<(u16, Value), GuestError> {
        let mut last = String::new();
        for attempt in 0..vk_teams::TRANSPORT_TRIES {
            match self.transport.send(post).await {
                Ok((status, _)) if status >= 500 => last = format!("HTTP {status}"),
                Ok(answer) => return Ok(answer),
                Err(error) => last = format!("{error:#}"),
            }
            if attempt + 1 < vk_teams::TRANSPORT_TRIES {
                tokio::time::sleep(Duration::from_millis(250 * (attempt as u64 + 1))).await;
            }
        }
        Err(GuestError::NoAnswer(last))
    }
}

/// A login as one set a relay host: each keeps the login's URLs of its host (every transport of it).
fn split_by_host(credentials: &TurnCredentials) -> Vec<TurnCredentials> {
    let urls: Vec<&str> = credentials.server_addresses.iter().map(AsRef::as_ref).collect();
    let hosts = vk_teams::hosts_in_order(urls.iter().copied());
    if hosts.len() < 2 {
        return vec![credentials.clone()];
    }
    hosts
        .iter()
        .map(|host| TurnCredentials {
            look: credentials.look,
            username: credentials.username.clone(),
            password: credentials.password.clone(),
            server_addresses: urls
                .iter()
                .filter(|url| crate::vk_calls::turn_url_host(url) == Some(*host))
                .map(|url| Arc::from(*url))
                .collect::<Vec<Arc<str>>>()
                .into(),
        })
        .collect()
}

/// The account's own call of a run (made at its start under «Аккаунт VK», at the switch under «Авто»).
struct AccountCall {
    active: ActiveCalls,
    broker: Arc<CredentialBroker>,
}

/// «Свой звонок» of a run under its «Авторизация».
pub struct OwnCall {
    identity: Identity,
    guests: Option<Guests>,
    account: Option<Arc<Account>>,
    multiple_devices: bool,
    events: Events,
    on_account: tokio::sync::Mutex<Option<AccountCall>>,
    switched: AtomicBool,
    /// what the creator's leave waits for after a switch in the middle of a run (main's wiring at a start)
    leave: StdMutex<Option<CreatorLeave>>,
    leave_task: StdMutex<Option<tokio::task::JoinHandle<()>>>,
    /// the account's call made by a switch, for the run's end (main finishes or leaves it)
    switched_active: StdMutex<Option<ActiveCalls>>,
    /// «Без входа»: the guests-closed refusal is said once
    closed_said: AtomicBool,
    /// «Авто» asked the app for the account's first token and the phone had none: the run goes on as «Без входа» (a
    /// guest only, no further ask) — a moment with no answer in the middle of a run never stops it (the review's F2)
    no_account: AtomicBool,
    /// The credential sets the account's call served: only their readies let its creator leave (the review's F3)
    account_ids: Arc<StdMutex<std::collections::HashSet<usize>>>,
    /// Card p3-dion-account: the run holds the phone's own Dion room — a refusal at the start comes back as [OwnRefused]
    reserve: bool,
}

struct CreatorLeave {
    /// the readies of the sets the account served, and nothing else ([forward_account_readies])
    ready: tokio::sync::mpsc::UnboundedReceiver<usize>,
    required: AtomicUsize,
    cancel: CancellationToken,
}

/// Every ready the run's workers report goes on only when the account's call served its set: a guest set's ready (a
/// worker still starting, a stream reconnecting on its guest login) is not the account's call, and counting it let the
/// creator leave before any account set had its params (the review's F3; M16: a lone creator's hang-up ends the call).
/// It reads for the whole run, so nothing piles up while the run is a guest's (the review's N9).
pub(crate) async fn forward_account_readies(
    mut ready: tokio::sync::mpsc::UnboundedReceiver<usize>,
    account_ids: Arc<StdMutex<std::collections::HashSet<usize>>>,
    to: tokio::sync::mpsc::UnboundedSender<usize>,
) {
    while let Some(id) = ready.recv().await {
        let served = account_ids.lock().unwrap_or_else(|error| error.into_inner()).contains(&id);
        if served && to.send(id).is_err() {
            return;
        }
    }
}

impl OwnCall {
    /// `account`: the phone's account — its token under «Аккаунт VK», none yet under «Авто» (asked at the switch); none
    /// under «Без входа».
    pub fn new(
        identity: Identity,
        guests: Option<Guests>,
        account: Option<Arc<Account>>,
        multiple_devices: bool,
        events: Events,
    ) -> Self {
        Self {
            identity,
            guests,
            account,
            multiple_devices,
            events,
            on_account: tokio::sync::Mutex::new(None),
            switched: AtomicBool::new(false),
            leave: StdMutex::new(None),
            leave_task: StdMutex::new(None),
            switched_active: StdMutex::new(None),
            closed_said: AtomicBool::new(false),
            no_account: AtomicBool::new(false),
            account_ids: Arc::new(StdMutex::new(std::collections::HashSet::new())),
            reserve: false,
        }
    }

    /// Card p3-dion-account (§20.5 K4): the run holds the phone's own Dion room, so VK's refusal at the start is rule 2's
    /// to say ([OwnRefused]), whether VK is the main or the reserve. In the middle of a run VK's refusals stay as built.
    pub fn with_reserve(mut self, reserve: bool) -> Self {
        self.reserve = reserve;
        self
    }

    /// The run's start: under «Аккаунт VK» the account's call; else the first guest — and under «Авто», when the guest
    /// path refuses or does not answer, the account's call now. Returns the run's hash and the account's call when one
    /// was made (main leaves its creator as it always did). An error ends the run before the tunnel starts.
    pub async fn start(&self) -> Result<(String, Option<ActiveCalls>)> {
        if self.identity == Identity::Account {
            return self.start_account(None, true).await.map(|(hash, active)| (hash, Some(active)));
        }
        let guests = self.guests.as_ref().expect("a guest identity has guests");
        match guests.first().await {
            Ok(()) => {
                self.events.identity("guest", "");
                crate::log_error!("[VK TEAMS] Вход: гость");
                Ok((GUEST_HASH.to_owned(), None))
            }
            Err(error) if self.identity == Identity::Auto && error.switches() => {
                crate::log_error!("[VK TEAMS] Гость не получен: {error}. Переход на аккаунт VK");
                let (hash, active) = self.start_account(Some(&error), true).await?;
                Ok((hash, Some(active)))
            }
            Err(error) if error.switches() => {
                let (code, text) = error.event();
                self.events.error(code, text, true);
                bail!("{error}")
            }
            // a limit or a captcha: the gate waits it out, the groups ask again
            Err(error) => {
                crate::log_error!("[VK TEAMS] Первый гость: {error}");
                self.events.identity("guest", "");
                Ok((GUEST_HASH.to_owned(), None))
            }
        }
    }

    /// The account's own call, made now: under «Авто» its first token asked from the app (`VK_TOKEN_NEEDED`). None given
    /// ends the run with the guest path's reason at its start, or in its middle when VK refused the guest; a guest with no
    /// answer in the middle of a run goes on as «Без входа» (the review's F2). A refused account ends it with the account's
    /// words — said here at the start, and by VkAuth in the middle, where every refused set is said once (the review's N10).
    async fn start_account(&self, because: Option<&GuestError>, at_start: bool) -> Result<(String, ActiveCalls)> {
        let Some(account) = self.account.clone() else {
            bail!("аккаунт VK не передан");
        };
        let mut held = self.on_account.lock().await;
        if let Some(call) = held.as_ref() {
            return Ok((String::new(), call.active.clone()));
        }
        // the phone said it holds no account: sets that met the guest's trouble together ask the app once (the verify's V2)
        if self.no_account.load(Ordering::Acquire) {
            return Err(crate::vk_account::NoAccountGiven.into());
        }
        match crate::vk_js_calls::start(account, self.multiple_devices).await {
            Ok(started) => {
                self.switched.store(true, Ordering::Release);
                let reason = because.map_or("", GuestError::reason);
                self.events.identity("account", reason);
                crate::log_error!("[VK] Вход: аккаунт VK");
                let hash = started.hashes.join(",");
                *held = Some(AccountCall { active: started.active.clone(), broker: started.credential_broker });
                Ok((hash, started.active))
            }
            Err(error) => {
                if error.downcast_ref::<crate::vk_account::NoAccountGiven>().is_some() {
                    // «Авто» with no account on the phone: a guest only from here
                    self.no_account.store(true, Ordering::Release);
                    // card p3-dion-account: in a run with the phone's own Dion room, no account after a REFUSED guest (or
                    // under «Свой аккаунт», with no guest) is VK refusing — rule 2's to say; a guest with no answer keeps
                    // its own stop below
                    if self.reserve && at_start && because.is_none_or(GuestError::refuses) {
                        let why = because.map_or_else(|| error.to_string(), |guest| format!("{guest}; {error}"));
                        return Err(OwnRefused(why).into());
                    }
                    if let Some(guest) = because
                        && (at_start || !matches!(guest, GuestError::NoAnswer(_)))
                    {
                        let (code, text) = guest.event();
                        self.events.error(code, text, true);
                    } else {
                        crate::log_error!("[VK TEAMS] Аккаунта VK на телефоне нет: дальше только гостем");
                    }
                } else if at_start && let Some(unusable) = crate::vk_account::unusable_of(&error) {
                    if self.reserve {
                        return Err(OwnRefused(unusable.user_message()).into());
                    }
                    self.events.error(&unusable.event_code(), &unusable.user_message(), true);
                }
                Err(error)
            }
        }
    }

    /// What the creator of a call a switch makes in the middle of the run waits for before it leaves: the same rule
    /// main keeps for a call made at the start, counted over the sets the account served ([forward_account_readies]).
    pub fn arm_creator_leave(&self, ready: tokio::sync::mpsc::UnboundedReceiver<usize>, required: usize, cancel: CancellationToken) {
        let (to, filtered) = tokio::sync::mpsc::unbounded_channel();
        tokio::spawn(forward_account_readies(ready, self.account_ids.clone(), to));
        *self.leave.lock().unwrap_or_else(|error| error.into_inner()) =
            Some(CreatorLeave { ready: filtered, required: AtomicUsize::new(required), cancel });
    }

    /// The call a switch made, for the run's end (finished or left as main does), and its creator's leave.
    pub fn take_switched(&self) -> (Option<ActiveCalls>, Option<tokio::task::JoinHandle<()>>) {
        (
            self.switched_active.lock().unwrap_or_else(|error| error.into_inner()).take(),
            self.leave_task.lock().unwrap_or_else(|error| error.into_inner()).take(),
        )
    }

    /// The credentials of credential set `credential_id`.
    pub async fn credentials(&self, credential_id: usize) -> Result<TurnCredentials> {
        if self.identity == Identity::Account || self.switched.load(Ordering::Acquire) {
            return self.account_credentials(credential_id).await;
        }
        let guests = self.guests.as_ref().expect("a guest identity has guests");
        // «Авто» with no account given (F2) goes on as «Без входа»
        let auto = self.identity == Identity::Auto && !self.no_account.load(Ordering::Acquire);
        match guests.credentials(credential_id).await {
            Ok(credentials) => Ok(credentials),
            Err(error) if auto && error.switches() => {
                crate::log_error!("[VK TEAMS] Набор {credential_id}: {error}. Переход на аккаунт VK до конца запуска");
                self.switch(&error).await?;
                self.account_credentials(credential_id).await
            }
            Err(GuestError::Refused(Refusal::Closed(detail))) => {
                // «Без входа»: nothing new can come in — the run ends, said once
                if !self.closed_said.swap(true, Ordering::AcqRel) {
                    self.events.error(EVENT_GUEST_CLOSED, GUEST_CLOSED_TEXT, true);
                }
                bail!("{GUEST_CLOSED_TEXT} ({detail})")
            }
            Err(GuestError::Refused(refusal @ (Refusal::RateLimited(_) | Refusal::Captcha))) => {
                let captcha = refusal == Refusal::Captcha;
                Err(VkRateLimitError {
                    limit_type: if captcha { VkRateLimitType::CaptchaLimit } else { VkRateLimitType::RateLimit },
                    code: if captcha { 14 } else { 0 },
                    message: GuestError::Refused(refusal).to_string(),
                    cooldown: Duration::from_secs(30),
                }
                .into())
            }
            // «Без входа» in the middle of a run: the streams up stay up, this set is asked again later
            Err(error) => Err(error.into()),
        }
    }

    /// Card p3-silent-start: other logins of set `credential_id` — a new guest's own call, or a fresh session of the account in
    /// its call, on another relay (M2, M17). As the run comes in now: a refusal moves and ends nothing, and VK's captcha is
    /// left unsolved.
    pub async fn other(&self, credential_id: usize) -> Result<TurnCredentials> {
        if self.identity == Identity::Account || self.switched.load(Ordering::Acquire) {
            return crate::vk_account::without_captcha(self.account_credentials(credential_id)).await;
        }
        let guests = self.guests.as_ref().expect("a guest identity has guests");
        guests.other(true).await?.context("нового гостя нет")
    }

    async fn switch(&self, because: &GuestError) -> Result<()> {
        if self.switched.load(Ordering::Acquire) {
            return Ok(());
        }
        let (_, active) = self.start_account(Some(because), false).await?;
        *self.switched_active.lock().unwrap_or_else(|error| error.into_inner()) = Some(active.clone());
        if let Some(leave) = self.leave.lock().unwrap_or_else(|error| error.into_inner()).take() {
            let required = leave.required.load(Ordering::Acquire);
            let task = tokio::spawn(crate::leave_js_creator_after_ready_workers(active, leave.ready, required, leave.cancel));
            *self.leave_task.lock().unwrap_or_else(|error| error.into_inner()) = Some(task);
        }
        Ok(())
    }

    async fn account_credentials(&self, credential_id: usize) -> Result<TurnCredentials> {
        let broker = self.on_account.lock().await.as_ref().map(|call| call.broker.clone());
        let Some(broker) = broker else {
            bail!("свой звонок аккаунта не создан");
        };
        let credentials = broker.get_credentials(credential_id).await?;
        self.account_ids.lock().unwrap_or_else(|error| error.into_inner()).insert(credential_id);
        Ok(credentials)
    }
}

/// «По ссылкам» as a guest (card p3-teams-links, plan CALL-PROVIDERS §13 C2–C6): the run's VK Teams links, joined by
/// guests. Under «Авто» the start's refusal goes on with the account on the VK hashes (main), and one in the middle of a
/// run ends the run without a stop: the app starts it again (its restart of a run that ended with no fatal word), and that
/// start goes to the account — a live move between the two runs' shapes (ten streams a guest's group, one held set a VK
/// hash) is not made inside a run. «Без входа» stops with the guest path's words.
pub struct LinkRun {
    guests: Guests,
    auto: bool,
    events: Events,
    cancel: CancellationToken,
    /// the run's end, or its stop, is said once
    ended: AtomicBool,
    /// card p3-dion: the other provider has links of the run to go on with (rule 2, plan §17.3 K4–K5): a refusal goes
    /// there, at the start through main and in the middle through a restart
    reserve: bool,
    /// card p3-dion-account (§20.5 K3): the one room is the phone's own («Свой звонок» on Dion) — its death is said by its
    /// `CALL_UNAVAILABLE` alone, and the app makes a new room and starts the run again on it
    own_room: bool,
}

impl LinkRun {
    pub fn new(guests: Guests, auto: bool, events: Events, cancel: CancellationToken) -> Self {
        Self { guests, auto, events, cancel, ended: AtomicBool::new(false), reserve: false, own_room: false }
    }

    /// Card p3-dion-account: the run's room is the phone's own.
    pub fn own_room(mut self) -> Self {
        self.own_room = true;
        self
    }

    /// Card p3-dion: the run has a reserve provider (its links are in the run).
    pub fn with_reserve(mut self, reserve: bool) -> Self {
        self.reserve = reserve;
        self
    }

    pub(crate) fn dion(&self) -> bool {
        self.guests.dion
    }

    /// Card p3-silent-start: whether a silent start has another guest to try: while a link or a room works.
    pub fn has_others(&self) -> bool {
        self.guests.links.as_ref().is_some_and(|links| links.place().is_some())
    }

    /// Another guest's login ([`Guests::other`]). A refusal ends nothing: the run waits on with the logins it has.
    pub async fn other(&self, onward: bool) -> Result<Option<TurnCredentials>> {
        Ok(self.guests.other(onward).await?)
    }

    /// The run's start: the first link's first guest, before the tunnel starts. Ok: the run is a guest's. An error that
    /// moves «Авто» comes back for main to go on with the account; under «Без входа» it is said here as the stop it is.
    /// A limit or a captcha: the gate waits it out and the groups ask again.
    pub async fn start(&self) -> Result<(), GuestError> {
        match self.guests.first().await {
            Ok(()) => {
                self.events.identity("guest", "");
                if self.own_room {
                    // never the room's link: it lets anyone make guests on the phone's account (§20.5 K6)
                    crate::log_error!("[DION] Вход: гость, своя комната");
                } else if self.dion() {
                    crate::log_error!("[DION] Вход: гость, комната Dion");
                } else {
                    crate::log_error!("[VK TEAMS] Вход: гость, ссылки VK Teams");
                }
                Ok(())
            }
            Err(error) if error.switches() => {
                // a Dion run's start is main's to end or to move to VK; a Teams run's goes on with the account under
                // «Авто», or with Dion when it refuses and a room is in the run (card p3-dion), else it stops here
                if !self.dion() && !self.auto && !(self.reserve && error.refuses()) {
                    let (code, text) = error.event();
                    self.events.error(code, text, true);
                }
                Err(error)
            }
            Err(error) => {
                crate::log_error!("[{}] Первый гость: {error}", self.guests.label());
                self.events.identity("guest", "");
                Ok(())
            }
        }
    }

    /// The credentials of credential set `credential_id`.
    pub async fn credentials(&self, credential_id: usize) -> Result<TurnCredentials> {
        match self.guests.credentials(credential_id).await {
            Ok(credentials) => Ok(credentials),
            // the phone's own room died: its CALL_UNAVAILABLE was said, the app makes a new room and replaces this process
            // (an end of the run now would race it); the streams up stay up
            Err(GuestError::LinksDead) if self.own_room => bail!("{DION_OWN_ROOM_DEAD_TEXT}"),
            Err(error @ (GuestError::Refused(Refusal::Closed(_)) | GuestError::LinksDead | GuestError::DionRefused(_))) => {
                if !self.ended.swap(true, Ordering::AcqRel) {
                    let dion = self.dion();
                    if self.auto || self.reserve {
                        // the next start moves on: to the account under «Авто», else to the reserve provider (card p3-dion)
                        let next = if self.auto && !dion { "через аккаунт VK" } else if dion { "через VK" } else { "через Dion" };
                        let why = match &error {
                            GuestError::LinksDead if dion => DION_ROOMS_DEAD_TEXT,
                            GuestError::LinksDead => LINKS_DEAD_TEXT,
                            GuestError::DionRefused(_) => "Dion не пустил гостя",
                            _ => GUEST_CLOSED_TEXT,
                        };
                        crate::log_error!("[{}] {error}: запуск заканчивается, новый войдёт {next}", self.guests.label());
                        let tag = if dion { "[DION]" } else { "[VK]" };
                        self.events.error(EVENT_LINK_RUN_RESTARTS, &format!("{tag} {why} — переподключение {next}"), false);
                        self.cancel.cancel();
                    } else {
                        let (code, text) = if dion { error.dion_event() } else { error.event() };
                        self.events.error(code, text, true);
                    }
                }
                bail!("{error}")
            }
            Err(GuestError::Refused(refusal @ (Refusal::RateLimited(_) | Refusal::Captcha))) => {
                let captcha = refusal == Refusal::Captcha;
                Err(VkRateLimitError {
                    limit_type: if captcha { VkRateLimitType::CaptchaLimit } else { VkRateLimitType::RateLimit },
                    code: if captcha { 14 } else { 0 },
                    message: GuestError::Refused(refusal).to_string(),
                    cooldown: Duration::from_secs(30),
                }
                .into())
            }
            // no answer in the middle of a run (card A's F2): this set is asked again later, the streams up stay up
            Err(error) => Err(error.into()),
        }
    }
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use crate::vk_account::tests::{Script, call_token_ok, failed, login_ok};
    use serde_json::json;
    use std::collections::VecDeque;

    /// The Teams API and OK's calls backend as a local fake: each POST is answered by the step it is (its URL, else its
    /// `method`), from a queue a test fills; every POST is recorded, its headers with it.
    #[derive(Default)]
    pub(crate) struct Teams {
        answers: StdMutex<VecDeque<(String, Result<(u16, Value), String>)>>,
        pub(crate) sent: StdMutex<Vec<(String, Post)>>,
        /// every step answers as a healthy Teams does, unless a queued answer says otherwise
        pub(crate) healthy: AtomicBool,
        pub(crate) hosts: StdMutex<Vec<&'static str>>,
        pub(crate) delay: StdMutex<Option<Duration>>,
        /// this one step never answers
        silent: StdMutex<Option<&'static str>>,
        minted: AtomicUsize,
        /// a joined link's relay pair, by its code (card B: every guest of one link gets that link's pair, M-T9)
        pub(crate) link_hosts: StdMutex<HashMap<String, Vec<&'static str>>>,
    }

    pub(crate) fn step_of(post: &Post) -> String {
        if let Some(path) = post.url.strip_prefix(vk_teams::API) {
            return path.to_owned();
        }
        post.body
            .split('&')
            .find_map(|pair| pair.strip_prefix("method="))
            .unwrap_or("?")
            .to_owned()
    }

    impl Teams {
        pub(crate) fn healthy() -> Arc<Self> {
            let teams = Arc::new(Self::default());
            teams.healthy.store(true, Ordering::SeqCst);
            *teams.hosts.lock().unwrap() = vec!["198.51.100.1", "198.51.100.2"];
            teams
        }

        pub(crate) fn answer(&self, step: &str, http: u16, value: Value) {
            self.answers.lock().unwrap().push_back((step.to_owned(), Ok((http, value))));
        }

        pub(crate) fn fail(&self, step: &str) {
            self.answers.lock().unwrap().push_back((step.to_owned(), Err("connection refused".to_owned())));
        }

        pub(crate) fn steps(&self) -> Vec<String> {
            self.sent.lock().unwrap().iter().map(|(step, _)| step.clone()).collect()
        }

        pub(crate) fn field(&self, index: usize, key: &str) -> Option<String> {
            let sent = self.sent.lock().unwrap();
            let body = &sent[index].1.body;
            body.split('&').find_map(|pair| pair.strip_prefix(&format!("{key}="))).map(str::to_owned)
        }

        fn healthy_answer(&self, step: &str, post: &Post) -> (u16, Value) {
            match step {
                "rapi/auth/guest" => (200, json!({"status": {"code": 20000}, "results": {"token": "gt", "sn": "g1", "ts": 1765000000}})),
                "wim/aim/startSession" => (200, json!({"response": {"statusCode": 200, "data": {"aimsid": "aim"}}})),
                "rapi/okcalls/getAuthToken" => (200, json!({"status": {"code": 20000}, "results": {"token": "ct", "apiServer": "https://calls.okcdn.ru"}})),
                "auth.anonymLogin" => (200, json!({"session_key": "sk"})),
                "vchat.startConversation" => {
                    let n = self.minted.fetch_add(1, Ordering::SeqCst);
                    let urls: Vec<String> = self.hosts.lock().unwrap().iter().map(|host| format!("turn:{host}:19302")).collect();
                    (200, json!({"id": "answered", "turn_server": {"username": format!("1765028800:guest{n}"), "credential": "c", "urls": urls}}))
                }
                "vchat.joinConversationByLink" => {
                    let n = self.minted.fetch_add(1, Ordering::SeqCst);
                    let code = post.body.split('&').find_map(|pair| pair.strip_prefix("joinLink=")).unwrap_or_default();
                    let hosts = self.link_hosts.lock().unwrap().get(code).cloned().unwrap_or_else(|| self.hosts.lock().unwrap().clone());
                    let urls: Vec<String> = hosts.iter().map(|host| format!("turn:{host}:19302")).collect();
                    (200, json!({"id": "joined", "turn_server": {"username": format!("1765028800:joiner{n}"), "credential": "c", "urls": urls}}))
                }
                _ => (200, json!({})),
            }
        }
    }

    pub(crate) struct Fake(pub(crate) Arc<Teams>);

    impl GuestTransport for Fake {
        fn send<'a>(&'a self, post: &'a Post) -> BoxFuture<'a, Result<(u16, Value)>> {
            Box::pin(async move {
                let step = step_of(post);
                self.0.sent.lock().unwrap().push((step.clone(), post.clone()));
                let delay = *self.0.delay.lock().unwrap();
                if let Some(delay) = delay {
                    tokio::time::sleep(delay).await;
                }
                if *self.0.silent.lock().unwrap() == Some(step.as_str()) {
                    std::future::pending::<()>().await;
                }
                let queued = {
                    let mut answers = self.0.answers.lock().unwrap();
                    answers.iter().position(|(expected, _)| *expected == step).map(|at| answers.remove(at).unwrap().1)
                };
                match queued {
                    Some(Ok(answer)) => Ok(answer),
                    Some(Err(error)) => Err(anyhow::anyhow!(error)),
                    None if self.0.healthy.load(Ordering::SeqCst) => Ok(self.0.healthy_answer(&step, post)),
                    None => panic!("no answer for {step}"),
                }
            })
        }
    }

    /// The error of a guest's result (its value carries a login: no Debug).
    fn refused<T>(result: Result<T, GuestError>) -> GuestError {
        match result {
            Ok(_) => panic!("expected a refusal"),
            Err(error) => error,
        }
    }

    fn guests(teams: &Arc<Teams>) -> Guests {
        Guests::new(Box::new(Fake(teams.clone())))
    }

    const MINT: [&str; 6] = [
        "rapi/auth/guest",
        "wim/aim/startSession",
        "rapi/okcalls/getAuthToken",
        "auth.anonymLogin",
        "vchat.startConversation",
        "vchat.hangupConversation",
    ];

    fn hosts_of(credentials: &TurnCredentials) -> Vec<String> {
        credentials.server_addresses.iter().map(|url| url.to_string()).collect()
    }

    #[tokio::test(start_paused = true)]
    async fn a_guest_is_minted_in_the_measured_order_and_its_creator_hangs_up_the_answered_call() {
        let teams = Teams::healthy();
        let guests = guests(&teams);
        let credentials = guests.credentials(1).await.unwrap();
        assert_eq!(teams.steps(), MINT);
        assert_eq!(hosts_of(&credentials), vec!["turn:198.51.100.1:19302"]);
        // card p3-ice-in-channel: a VK Teams guest's streams check as a browser guest of Teams
        assert_eq!(credentials.look, crate::ice::Look::Teams);
        // the hang-up names the call the answer named
        assert_eq!(teams.field(5, "conversationId").as_deref(), Some("answered"));
        // the session's device id is the anonymLogin's, and each guest gets its own
        let device = teams.field(1, "deviceId").unwrap();
        assert_eq!(device.len(), 32);
        guests.credentials(3).await.unwrap();
        assert_ne!(teams.field(7, "deviceId").unwrap(), device);
    }

    #[tokio::test(start_paused = true)]
    async fn two_sets_share_a_guest_one_host_each_and_a_later_fetch_takes_a_new_guest() {
        let teams = Teams::healthy();
        let guests = guests(&teams);
        let first = guests.credentials(1).await.unwrap();
        let second = guests.credentials(2).await.unwrap();
        assert_eq!(teams.steps().len(), MINT.len(), "one guest for sets 1 and 2");
        assert_eq!(first.username, second.username);
        assert_eq!((hosts_of(&first), hosts_of(&second)), (vec!["turn:198.51.100.1:19302".to_owned()], vec!["turn:198.51.100.2:19302".to_owned()]));
        // 70 streams = 7 sets = 4 guests
        for id in 3..=7 {
            guests.credentials(id).await.unwrap();
        }
        assert_eq!(teams.steps().iter().filter(|step| *step == "rapi/auth/guest").count(), 4);
        // a reconnect's new fetch of set 1 (its host answered 486): a NEW guest, its whole login
        let again = guests.credentials(1).await.unwrap();
        assert_eq!(teams.steps().iter().filter(|step| *step == "rapi/auth/guest").count(), 5);
        assert_ne!(again.username, first.username);
        assert_eq!(again.server_addresses.len(), 2);
    }

    #[tokio::test(start_paused = true)]
    async fn a_login_on_one_host_serves_its_first_set_and_the_second_takes_its_own_guest() {
        let teams = Teams::healthy();
        *teams.hosts.lock().unwrap() = vec!["198.51.100.1"];
        let guests = guests(&teams);
        guests.credentials(1).await.unwrap();
        guests.credentials(2).await.unwrap();
        assert_eq!(teams.steps().iter().filter(|step| *step == "rapi/auth/guest").count(), 2);
    }

    #[tokio::test(start_paused = true)]
    async fn a_lost_creation_answer_hangs_up_the_sent_id() {
        let teams = Teams::healthy();
        for _ in 0..3 {
            teams.fail("vchat.startConversation");
        }
        let guests = guests(&teams);
        let error = refused(guests.credentials(1).await);
        assert!(matches!(error, GuestError::NoAnswer(_)));
        let sent = teams.field(4, "conversationId").unwrap();
        let hung = teams.steps().iter().position(|step| step == "vchat.hangupConversation").unwrap();
        assert_eq!(teams.field(hung, "conversationId").unwrap(), sent);
    }

    #[tokio::test(start_paused = true)]
    async fn an_api_server_that_is_not_oks_is_refused_before_anything_is_sent_to_it() {
        let teams = Teams::healthy();
        teams.answer("rapi/okcalls/getAuthToken", 200, json!({"status": {"code": 20000}, "results": {"token": "ct", "apiServer": "https://evil.example"}}));
        let error = refused(guests(&teams).credentials(1).await);
        assert!(matches!(error, GuestError::Refused(Refusal::Closed(_))), "{error}");
        assert_eq!(teams.steps(), MINT[..3]);
    }

    #[tokio::test(start_paused = true)]
    async fn the_gate_spaces_guests_by_400_ms_and_a_limit_pauses_them_doubling() {
        let teams = Teams::healthy();
        let guests = guests(&teams);
        let started = tokio::time::Instant::now();
        guests.credentials(1).await.unwrap();
        guests.credentials(3).await.unwrap();
        assert!(started.elapsed() >= crate::vk_calls::FETCH_SPACING);
        teams.answer("rapi/auth/guest", 200, json!({"status": {"code": 42900, "reason": "Too many requests"}}));
        let limited = refused(guests.credentials(5).await);
        assert!(matches!(limited, GuestError::Refused(Refusal::RateLimited(_))));
        let before = tokio::time::Instant::now();
        guests.credentials(5).await.unwrap();
        assert!(before.elapsed() >= crate::vk_calls::LIMIT_PAUSE_FIRST, "the next guest waits out the pause");
        // a success brings the pause back to its first 30 s; two limits in a row double it
        teams.answer("rapi/auth/guest", 429, Value::Null);
        assert!(guests.credentials(7).await.is_err());
        teams.answer("rapi/auth/guest", 429, Value::Null);
        assert!(guests.credentials(7).await.is_err());
        let before = tokio::time::Instant::now();
        guests.credentials(7).await.unwrap();
        assert!(before.elapsed() >= crate::vk_calls::LIMIT_PAUSE_FIRST * 2);
    }

    #[tokio::test(start_paused = true)]
    async fn three_transport_failures_or_20_s_are_no_answer() {
        let teams = Teams::healthy();
        for _ in 0..3 {
            teams.fail("rapi/auth/guest");
        }
        assert!(matches!(guests(&teams).credentials(1).await, Err(GuestError::NoAnswer(_))));
        let slow = Teams::healthy();
        *slow.delay.lock().unwrap() = Some(Duration::from_secs(5));
        assert!(matches!(guests(&slow).credentials(1).await, Err(GuestError::NoAnswer(_))), "six steps of 5 s pass 20 s");
        // two failures and an answer: the request went through
        let flaky = Teams::healthy();
        flaky.fail("rapi/auth/guest");
        flaky.fail("rapi/auth/guest");
        assert!(guests(&flaky).credentials(1).await.is_ok());
    }

    // ------------------------------------------------------------ the identity

    fn account_script() -> Arc<Script> {
        let script = Arc::new(Script::default());
        script.answer("messages.getCallToken", call_token_ok());
        script.answer("auth.anonymLogin", login_ok("creator"));
        script.answer("system.getInfo", json!({"serverTime": 1}));
        script.answer("vchat.startConversation", json!({"join_link": "https://vk.com/call/join/ownhash"}));
        script
    }

    fn own_call(identity: Identity, teams: &Arc<Teams>, account: Option<Arc<Account>>, events: &Events) -> OwnCall {
        let guests = (identity != Identity::Account).then(|| guests(teams));
        OwnCall::new(identity, guests, account, true, events.clone())
    }

    /// The app's answer to `VK_TOKEN_NEEDED`, given once the core has asked (an earlier one is dropped at the ask).
    fn answer_when_asked(account: &Arc<Account>, asked: &Arc<AtomicUsize>, token: &'static str) -> tokio::task::JoinHandle<()> {
        let (account, asked) = (account.clone(), asked.clone());
        tokio::spawn(async move {
            while asked.load(Ordering::SeqCst) == 0 {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
            account.submit_answer(&crate::vk_account::tests::answer_line(token));
        })
    }

    fn identities(events: &Events) -> Vec<String> {
        events.captured().into_iter().filter(|(kind, _)| kind == "VK_IDENTITY").map(|(_, json)| json).collect()
    }

    fn errors(events: &Events) -> Vec<String> {
        events.captured().into_iter().filter(|(kind, _)| kind == "ERROR").map(|(_, json)| json).collect()
    }

    #[test]
    fn an_unknown_identity_refuses_to_start() {
        assert_eq!(Identity::parse("auto").unwrap(), Identity::Auto);
        assert_eq!(Identity::parse(" Guest ").unwrap(), Identity::Guest);
        assert_eq!(Identity::parse("account").unwrap(), Identity::Account);
        for bad in ["", "vkcalls", "anon", "accounts"] {
            assert!(Identity::parse(bad).is_err(), "{bad}");
        }
    }

    #[tokio::test(start_paused = true)]
    async fn auto_starts_as_a_guest_and_says_so() {
        let teams = Teams::healthy();
        let events = Events::new(true);
        let call = own_call(Identity::Auto, &teams, None, &events);
        let (hash, active) = call.start().await.unwrap();
        assert_eq!(hash, GUEST_HASH);
        assert!(active.is_none());
        assert_eq!(identities(&events), vec![r#"{"identity":"guest","reason":""}"#]);
        // the first set takes the start's guest: no second mint
        call.credentials(1).await.unwrap();
        assert_eq!(teams.steps().iter().filter(|step| *step == "rapi/auth/guest").count(), 1);
    }

    #[tokio::test(start_paused = true)]
    async fn auto_meets_a_refusal_at_the_start_asks_the_first_token_and_runs_on_the_account() {
        let teams = Teams::healthy();
        teams.answer("rapi/auth/guest", 200, json!({"status": {"code": 40300, "reason": "guests are disabled"}}));
        let script = account_script();
        let (account, asked) = crate::vk_account::tests::deferred_account_with(&script);
        let events = Events::new(true);
        let call = own_call(Identity::Auto, &teams, Some(account.clone()), &events);
        let answer = answer_when_asked(&account, &asked, "fresh");
        let (hash, active) = call.start().await.unwrap();
        answer.await.unwrap();
        assert_eq!(asked.load(Ordering::SeqCst), 1, "VK_TOKEN_NEEDED once, for the first token");
        assert_eq!(hash, "ownhash");
        assert!(active.is_some());
        assert_eq!(script.field(0, "access_token").as_deref(), Some("fresh"));
        assert_eq!(identities(&events), vec![r#"{"identity":"account","reason":"closed"}"#]);
    }

    #[tokio::test(start_paused = true)]
    async fn auto_with_no_account_given_ends_with_the_guest_paths_reason() {
        for (no_answer, code) in [(false, EVENT_GUEST_CLOSED), (true, EVENT_GUEST_UNREACHABLE)] {
            let teams = Teams::healthy();
            if no_answer {
                for _ in 0..3 {
                    teams.fail("rapi/auth/guest");
                }
            } else {
                teams.answer("rapi/auth/guest", 200, json!({"status": {"code": 40300}}));
            }
            let script = Arc::new(Script::default());
            let (account, asked) = crate::vk_account::tests::deferred_account_with(&script);
            let events = Events::new(true);
            let call = own_call(Identity::Auto, &teams, Some(account.clone()), &events);
            let answer = answer_when_asked(&account, &asked, "");
            assert!(call.start().await.is_err());
            answer.await.unwrap();
            let said = errors(&events);
            assert_eq!(said.len(), 1, "{said:?}");
            assert!(said[0].contains(code) && said[0].contains(r#""fatal":true"#), "{said:?}");
            assert!(script.methods().is_empty(), "no VK request without a token");
        }
    }

    #[tokio::test(start_paused = true)]
    async fn without_entry_a_refusal_stops_and_no_answer_at_the_start_too() {
        let teams = Teams::healthy();
        teams.answer("rapi/auth/guest", 200, json!({"status": {"code": 40300}}));
        let events = Events::new(true);
        let call = own_call(Identity::Guest, &teams, None, &events);
        assert!(call.start().await.is_err());
        assert!(errors(&events)[0].contains(EVENT_GUEST_CLOSED));
        // in the middle of a run: a refusal ends it (said once), no answer is asked again later
        let teams = Teams::healthy();
        let events = Events::new(true);
        let call = own_call(Identity::Guest, &teams, None, &events);
        call.start().await.unwrap();
        call.credentials(1).await.unwrap();
        for _ in 0..3 {
            teams.fail("rapi/auth/guest");
        }
        assert!(call.credentials(2).await.is_ok(), "set 2 is the first pair's: no mint");
        assert!(call.credentials(3).await.is_err());
        assert!(errors(&events).is_empty(), "no answer in the middle of a run is not a stop");
        teams.answer("rapi/auth/guest", 200, json!({"status": {"code": 40300}}));
        assert!(call.credentials(3).await.is_err());
        teams.answer("rapi/auth/guest", 200, json!({"status": {"code": 40300}}));
        assert!(call.credentials(5).await.is_err());
        let said = errors(&events);
        assert_eq!(said.len(), 1);
        assert!(said[0].contains(EVENT_GUEST_CLOSED));
    }

    #[tokio::test(start_paused = true)]
    async fn auto_switches_in_the_middle_of_a_run_on_no_answer_and_stays_on_the_account() {
        let teams = Teams::healthy();
        let script = account_script();
        script.answer("messages.getCallToken", call_token_ok());
        script.answer("auth.anonymLogin", login_ok("set3"));
        script.answer("vchat.getConversationParams", crate::vk_account::tests::turn_ok("acc3"));
        script.answer("messages.getCallToken", call_token_ok());
        script.answer("auth.anonymLogin", login_ok("set5"));
        script.answer("vchat.getConversationParams", crate::vk_account::tests::turn_ok("acc5"));
        let (account, asked) = crate::vk_account::tests::deferred_account_with(&script);
        let events = Events::new(true);
        let call = own_call(Identity::Auto, &teams, Some(account.clone()), &events);
        call.start().await.unwrap();
        for _ in 0..3 {
            teams.fail("rapi/auth/guest");
        }
        let answer = answer_when_asked(&account, &asked, "fresh");
        let switched = call.credentials(3).await.unwrap();
        answer.await.unwrap();
        assert_eq!(&*switched.username, "acc3");
        assert_eq!(identities(&events).last().unwrap(), r#"{"identity":"account","reason":"no_answer"}"#);
        let guests_before = teams.steps().len();
        assert_eq!(&*call.credentials(5).await.unwrap().username, "acc5");
        assert_eq!(teams.steps().len(), guests_before, "no flapping: the guest is not asked again this run");
        assert!(call.take_switched().0.is_some(), "the run's end finishes the call the switch made");
    }

    #[tokio::test(start_paused = true)]
    async fn auto_with_no_account_goes_on_as_a_guest_after_a_moment_with_no_answer() {
        // the review's F2: a handover's failed requests in the middle of a run never stop it for want of an account
        let teams = Teams::healthy();
        let script = Arc::new(Script::default());
        let (account, asked) = crate::vk_account::tests::deferred_account_with(&script);
        let events = Events::new(true);
        let call = own_call(Identity::Auto, &teams, Some(account.clone()), &events);
        call.start().await.unwrap();
        for _ in 0..3 {
            teams.fail("rapi/auth/guest");
        }
        let answer = answer_when_asked(&account, &asked, "");
        assert!(call.credentials(3).await.is_err(), "this set is asked again later");
        answer.await.unwrap();
        assert!(errors(&events).is_empty(), "no stop: {:?}", errors(&events));
        // from here a guest only: no second ask, and the next set is a guest's
        for _ in 0..3 {
            teams.fail("rapi/auth/guest");
        }
        assert!(call.credentials(5).await.is_err());
        assert_eq!(asked.load(Ordering::SeqCst), 1);
        call.credentials(5).await.unwrap();
        assert!(script.methods().is_empty());
        // VK refusing the guest then ends the run, once, as «Без входа» does
        teams.answer("rapi/auth/guest", 200, json!({"status": {"code": 40300}}));
        assert!(call.credentials(7).await.is_err());
        let said = errors(&events);
        assert_eq!(said.len(), 1);
        assert!(said[0].contains(EVENT_GUEST_CLOSED));
    }

    #[tokio::test(start_paused = true)]
    async fn sets_that_meet_no_answer_together_ask_the_app_once() {
        // the verify's V2: two sets of a handover, the Teams API silent, the phone with no account
        let teams = Teams::healthy();
        let script = Arc::new(Script::default());
        let (account, asked) = crate::vk_account::tests::deferred_account_with(&script);
        let events = Events::new(true);
        let call = Arc::new(own_call(Identity::Auto, &teams, Some(account.clone()), &events));
        call.start().await.unwrap();
        for _ in 0..6 {
            teams.fail("rapi/auth/guest");
        }
        let answer = answer_when_asked(&account, &asked, "");
        let (first, second) = (call.clone(), call.clone());
        let (a, b) = tokio::join!(
            tokio::spawn(async move { first.credentials(3).await.is_err() }),
            tokio::spawn(async move { second.credentials(5).await.is_err() }),
        );
        answer.await.unwrap();
        assert!(a.unwrap() && b.unwrap());
        assert_eq!(asked.load(Ordering::SeqCst), 1, "one ask for both");
        assert!(errors(&events).is_empty());
    }

    #[tokio::test]
    async fn only_the_account_served_sets_readies_reach_the_creators_leave() {
        // the review's F3: the guests' readies are not the account's call
        let ids = Arc::new(StdMutex::new(std::collections::HashSet::new()));
        let (ready_tx, ready_rx) = tokio::sync::mpsc::unbounded_channel();
        let (to, mut filtered) = tokio::sync::mpsc::unbounded_channel();
        let forward = tokio::spawn(forward_account_readies(ready_rx, ids.clone(), to));
        ready_tx.send(1).unwrap();
        ready_tx.send(2).unwrap();
        ids.lock().unwrap().insert(3);
        ready_tx.send(3).unwrap();
        ready_tx.send(1).unwrap();
        drop(ready_tx);
        forward.await.unwrap();
        assert_eq!(filtered.recv().await, Some(3));
        assert_eq!(filtered.recv().await, None, "nothing of the guests' sets");
    }

    #[tokio::test(start_paused = true)]
    async fn a_5xx_is_no_answer_whatever_its_body() {
        // the review's N2: a gateway's JSON error page is the server's trouble, not VK closing guest entry
        let teams = Teams::healthy();
        for _ in 0..3 {
            teams.answer("rapi/auth/guest", 502, json!({"error": "bad gateway"}));
        }
        assert!(matches!(refused(guests(&teams).credentials(1).await), GuestError::NoAnswer(_)));
        let flaky = Teams::healthy();
        flaky.answer("rapi/auth/guest", 503, json!({}));
        assert!(guests(&flaky).credentials(1).await.is_ok(), "a 5xx then an answer: the request went through");
    }

    #[tokio::test(start_paused = true)]
    async fn a_limit_or_a_captcha_never_switches() {
        for captcha in [false, true] {
            let teams = Teams::healthy();
            let script = Arc::new(Script::default());
            let (account, asked) = crate::vk_account::tests::deferred_account_with(&script);
            let events = Events::new(true);
            let call = own_call(Identity::Auto, &teams, Some(account), &events);
            call.start().await.unwrap();
            if captcha {
                teams.answer("auth.anonymLogin", 200, json!({"error_code": 14, "error_msg": "captcha needed"}));
            } else {
                teams.answer("rapi/auth/guest", 200, json!({"status": {"code": 42900, "reason": "rate limit"}}));
            }
            let error = failed(call.credentials(3).await);
            let limit = error.downcast_ref::<VkRateLimitError>().unwrap_or_else(|| panic!("{error:#}"));
            assert_eq!(limit.code, if captcha { 14 } else { 0 });
            assert_eq!(asked.load(Ordering::SeqCst), 0, "no token asked: no switch");
            assert_eq!(identities(&events).len(), 1);
        }
    }

    #[tokio::test(start_paused = true)]
    async fn the_account_identity_never_tries_a_guest() {
        let teams = Teams::healthy();
        let script = account_script();
        let (account, _) = crate::vk_account::tests::account_with(&script, "install-id", None);
        let events = Events::new(true);
        let call = own_call(Identity::Account, &teams, Some(account), &events);
        let (hash, active) = call.start().await.unwrap();
        assert_eq!(hash, "ownhash");
        assert!(active.is_some());
        assert!(teams.steps().is_empty());
        assert_eq!(identities(&events), vec![r#"{"identity":"account","reason":""}"#]);
    }
    // ------------------------------------------------------------ card p3-dion-account: beside the phone's own room

    fn refused_own<T>(result: Result<T>) -> Option<String> {
        match result {
            Ok(_) => panic!("expected the start to refuse"),
            Err(error) => error.downcast::<OwnRefused>().ok().map(|refused| refused.0),
        }
    }

    #[tokio::test(start_paused = true)]
    async fn beside_the_own_room_a_refused_guest_with_no_account_is_vk_refusing_unsaid() {
        // «Авто»: the guest refused, the app gives no first token — rule 2's refusal, no stop said
        let teams = Teams::healthy();
        teams.answer("rapi/auth/guest", 200, json!({"status": {"code": 40300}}));
        let script = Arc::new(Script::default());
        let (account, asked) = crate::vk_account::tests::deferred_account_with(&script);
        let events = Events::new(true);
        let call = own_call(Identity::Auto, &teams, Some(account.clone()), &events).with_reserve(true);
        let answer = answer_when_asked(&account, &asked, "");
        let why = refused_own(call.start().await).expect("OwnRefused");
        answer.await.unwrap();
        assert!(why.contains(GUEST_CLOSED_TEXT), "{why}");
        assert!(errors(&events).is_empty(), "rule 2 says the switch or the stop: {:?}", errors(&events));
        // the guest with NO ANSWER and no account: the network's — the guest path's own stop, never the reserve's turn
        let teams = Teams::healthy();
        for _ in 0..3 {
            teams.fail("rapi/auth/guest");
        }
        let (account, asked) = crate::vk_account::tests::deferred_account_with(&Arc::new(Script::default()));
        let events = Events::new(true);
        let call = own_call(Identity::Auto, &teams, Some(account.clone()), &events).with_reserve(true);
        let answer = answer_when_asked(&account, &asked, "");
        assert!(refused_own(call.start().await).is_none());
        answer.await.unwrap();
        let said = errors(&events);
        assert!(said.len() == 1 && said[0].contains(EVENT_GUEST_UNREACHABLE) && said[0].contains(r#""fatal":true"#), "{said:?}");
    }

    #[tokio::test(start_paused = true)]
    async fn beside_the_own_room_the_account_refused_or_missing_at_the_start_is_vk_refusing_unsaid() {
        // «Свой аккаунт» with the account refused by VK (API 18): unsaid — and as built without the room
        for reserve in [true, false] {
            let script = Arc::new(Script::default());
            script.answer("messages.getCallToken", json!({"error": {"error_code": 18, "error_msg": "deleted"}}));
            let (account, _) = crate::vk_account::tests::account_with(&script, "install-id", None);
            let events = Events::new(true);
            let call = own_call(Identity::Account, &Teams::healthy(), Some(account), &events).with_reserve(reserve);
            let refused = refused_own(call.start().await);
            let said = errors(&events);
            if reserve {
                assert!(refused.is_some_and(|why| why.contains("Аккаунт VK недоступен")) && said.is_empty(), "{said:?}");
            } else {
                assert!(refused.is_none() && said.len() == 1 && said[0].contains("VK_ACCOUNT_18"), "{said:?}");
            }
        }
        // «Свой аккаунт» with no account on the phone (no token at the start, none given when asked): unsaid
        let (account, asked) = crate::vk_account::tests::deferred_account_with(&Arc::new(Script::default()));
        let events = Events::new(true);
        let call = own_call(Identity::Account, &Teams::healthy(), Some(account.clone()), &events).with_reserve(true);
        let answer = answer_when_asked(&account, &asked, "");
        assert!(refused_own(call.start().await).is_some());
        answer.await.unwrap();
        assert!(errors(&events).is_empty(), "{:?}", errors(&events));
        // a guest that gets in, or an account that works, runs VK as built
        let teams = Teams::healthy();
        let events = Events::new(true);
        let (hash, _) = own_call(Identity::Auto, &teams, None, &events).with_reserve(true).start().await.unwrap();
        assert_eq!(hash, GUEST_HASH);
    }

    #[tokio::test(start_paused = true)]
    async fn the_own_rooms_death_in_the_middle_is_said_by_its_call_unavailable_alone() {
        let dion = Arc::new(DionFake::default());
        let (events, cancel) = (Events::new(true), CancellationToken::new());
        let run = dion_run(&dion, true, &events, &cancel).own_room();
        run.start().await.unwrap();
        dion.answer("/conference/v1/events/slug/room-one", 404, Value::Null);
        let error = run.credentials(3).await.err().expect("the dead room gives nothing");
        assert!(error.to_string().contains(DION_OWN_ROOM_DEAD_TEXT), "{error:#}");
        // asked again: nothing more sent, nothing more said
        let sent = dion.sent.lock().unwrap().len();
        assert!(run.credentials(5).await.is_err());
        assert_eq!(dion.sent.lock().unwrap().len(), sent);
        assert!(errors(&events).is_empty(), "no stop, no restart word: the app replaces the run ({:?})", errors(&events));
        assert!(!cancel.is_cancelled(), "the process stays up for the app's replacement (K3)");
        assert_eq!(unavailable(&events).len(), 1, "the room's CALL_UNAVAILABLE, once");
        // a refusal of the room's guests stays card C's rule 2: a restart toward VK
        let dion = Arc::new(DionFake::default());
        let (events, cancel) = (Events::new(true), CancellationToken::new());
        let run = dion_run(&dion, true, &events, &cancel).own_room();
        run.start().await.unwrap();
        dion.answer("/platform/v1/users/register/guest", 403, json!({}));
        assert!(run.credentials(3).await.is_err());
        assert!(cancel.is_cancelled() && errors(&events)[0].contains(EVENT_LINK_RUN_RESTARTS));
    }

    // ------------------------------------------------------------ «По ссылкам» as a guest (card p3-teams-links)

    const CODE1: &str = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA1";
    const CODE2: &str = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB2";
    const CODE3: &str = "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC3";

    const JOIN: [&str; 6] = [
        "rapi/auth/guest",
        "wim/aim/startSession",
        "rapi/okcalls/getAuthToken",
        "auth.anonymLogin",
        "vchat.joinConversationByLink",
        "vchat.hangupConversation",
    ];

    /// Three links, each on a relay pair of its own.
    fn three_links() -> Arc<Teams> {
        let teams = Teams::healthy();
        let mut hosts = teams.link_hosts.lock().unwrap();
        hosts.insert(CODE1.to_owned(), vec!["203.0.113.11", "203.0.113.12"]);
        hosts.insert(CODE2.to_owned(), vec!["203.0.113.21", "203.0.113.22"]);
        hosts.insert(CODE3.to_owned(), vec!["203.0.113.31", "203.0.113.32"]);
        drop(hosts);
        teams
    }

    fn joining(teams: &Arc<Teams>, codes: &[&str], events: &Events) -> Guests {
        turned(teams, codes, 0, events)
    }

    fn turned(teams: &Arc<Teams>, codes: &[&str], turn: usize, events: &Events) -> Guests {
        let links = codes.iter().map(|code| vk_teams::link_of(code)).collect();
        Guests::joining(Box::new(Fake(teams.clone())), Links::new(links, turn, events.clone()))
    }

    fn joins_of(teams: &Teams) -> Vec<String> {
        let sent = teams.sent.lock().unwrap();
        sent.iter()
            .filter(|(step, _)| step == "vchat.joinConversationByLink")
            .filter_map(|(_, post)| post.body.split('&').find_map(|pair| pair.strip_prefix("joinLink=")).map(str::to_owned))
            .collect()
    }

    fn unavailable(events: &Events) -> Vec<String> {
        events.captured().into_iter().filter(|(kind, _)| kind == "CALL_UNAVAILABLE").map(|(_, json)| json).collect()
    }

    #[tokio::test(start_paused = true)]
    async fn a_press_makes_one_link_and_the_creator_hangs_up() {
        let teams = Teams::healthy();
        teams.fail("vchat.startConversation");
        teams.answer("vchat.startConversation", 200, json!({"id": "made", "join_link": CODE1}));
        let link = Guests::new(Box::new(Fake(teams.clone()))).make_link().await.unwrap();
        assert_eq!(link, vk_teams::link_of(CODE1));
        let steps = teams.steps();
        assert_eq!(steps.iter().filter(|step| *step == "rapi/auth/guest").count(), 1, "one guest");
        let ids: Vec<_> = (0..steps.len()).filter(|index| steps[*index] == "vchat.startConversation").map(|index| teams.field(index, "conversationId")).collect();
        assert_eq!(ids.len(), 2, "the lost answer is asked for again");
        assert!(ids[0].is_some() && ids[0] == ids[1], "with the same conversation id: one call");
        assert_eq!(steps.last().map(String::as_str), Some("vchat.hangupConversation"));
        assert_eq!(teams.field(steps.len() - 1, "conversationId").as_deref(), Some("made"));
    }

    #[tokio::test(start_paused = true)]
    async fn a_made_link_is_not_lost_to_a_hang_up_with_no_answer() {
        let teams = Teams::healthy();
        teams.answer("vchat.startConversation", 200, json!({"id": "made", "join_link": CODE1}));
        *teams.silent.lock().unwrap() = Some("vchat.hangupConversation");
        let began = tokio::time::Instant::now();
        let link = Guests::new(Box::new(Fake(teams.clone()))).make_link().await.unwrap();
        assert_eq!(link, vk_teams::link_of(CODE1));
        assert!(began.elapsed() <= LINK_LEAVE_WITHIN + Duration::from_secs(1), "{:?}", began.elapsed());
    }

    #[tokio::test(start_paused = true)]
    async fn a_link_that_is_not_made_says_why() {
        let made = |teams: Arc<Teams>| async move { Guests::new(Box::new(Fake(teams))).make_link().await.unwrap_err().link_reason() };
        let teams = Teams::healthy();
        (0..vk_teams::TRANSPORT_TRIES).for_each(|_| teams.fail("rapi/auth/guest"));
        assert_eq!(made(teams).await, "no_answer");
        let teams = Teams::healthy();
        teams.answer("rapi/auth/guest", 429, Value::Null);
        assert_eq!(made(teams).await, "wait");
        let teams = Teams::healthy();
        teams.answer("rapi/auth/guest", 200, json!({"status": {"code": 40300, "reason": "guests are disabled"}}));
        assert_eq!(made(teams).await, "closed");
        // an answer with no usable link is no link: nothing is handed over that a phone could not join
        for answer in [json!({"id": "c"}), json!({"id": "c", "join_link": "short"})] {
            let teams = Teams::healthy();
            teams.answer("vchat.startConversation", 200, answer);
            assert_eq!(made(teams).await, "closed");
        }
    }

    #[tokio::test(start_paused = true)]
    async fn a_link_is_joined_by_a_fresh_guest_of_its_scope_who_hangs_up_the_joined_call() {
        let teams = three_links();
        let events = Events::new(true);
        let credentials = joining(&teams, &[CODE1], &events).credentials(1).await.unwrap();
        assert_eq!(teams.steps(), JOIN);
        let scope: Value = serde_json::from_str(&teams.sent.lock().unwrap()[0].1.body).unwrap();
        assert_eq!(scope["params"]["scopes"], json!([format!("calls/{CODE1}")]), "the joiner's scope is the link's code");
        assert_eq!(teams.field(4, "joinLink").as_deref(), Some(CODE1));
        assert_eq!(teams.field(4, "capabilities").as_deref(), Some("253F"));
        assert_eq!(teams.field(5, "conversationId").as_deref(), Some("joined"), "the hang-up names the joined call");
        assert_eq!(hosts_of(&credentials), vec!["turn:203.0.113.11:19302"]);
    }

    #[tokio::test(start_paused = true)]
    async fn a_guest_carries_twenty_streams_and_one_link_carries_the_run() {
        // 40 streams = 4 sets = 2 guests, both on the first link's pair; the other links wait (a backup, D19 / M-T12)
        let teams = three_links();
        let events = Events::new(true);
        let guests = joining(&teams, &[CODE1, CODE2, CODE3], &events);
        let hosts: Vec<Vec<String>> = futures_join(&guests, 4).await;
        assert_eq!(joins_of(&teams), vec![CODE1, CODE1]);
        assert_eq!(hosts.concat(), ["turn:203.0.113.11:19302", "turn:203.0.113.12:19302", "turn:203.0.113.11:19302", "turn:203.0.113.12:19302"]);
    }

    #[tokio::test(start_paused = true)]
    async fn a_phone_starts_at_the_link_its_turn_names_and_goes_round_the_list() {
        let teams = three_links();
        teams.answer("vchat.joinConversationByLink", 200, json!({"error_code": 951, "error_msg": "Call not found"}));
        teams.answer("vchat.joinConversationByLink", 200, json!({"error_code": 951, "error_msg": "Call not found"}));
        let events = Events::new(true);
        // turn 5 of three links starts at link 3; links 3 and 1 dead → link 2
        let guests = turned(&teams, &[CODE1, CODE2, CODE3], 5, &events);
        guests.credentials(1).await.unwrap();
        assert_eq!(joins_of(&teams), vec![CODE3, CODE1, CODE2]);
    }

    /// Credential sets 1..=n, in order: each one's hosts.
    async fn futures_join(guests: &Guests, sets: usize) -> Vec<Vec<String>> {
        let mut out = Vec::new();
        for id in 1..=sets {
            out.push(hosts_of(&guests.credentials(id).await.unwrap()));
        }
        out
    }

    #[tokio::test(start_paused = true)]
    async fn a_dead_link_is_said_once_and_its_pair_joins_the_next_link_at_once() {
        for refusal in [
            json!({"error_code": 1107, "error_msg": "EXTERNAL_API_ERROR : 9000:Call not found"}),
            json!({"error_code": 1114, "error_msg": "VCHAT_DETAILED_ERROR : <...> Can't join conversation of type VK from client of type VK_TEAMS"}),
        ] {
            let teams = three_links();
            teams.answer("vchat.joinConversationByLink", 200, refusal);
            let events = Events::new(true);
            let guests = joining(&teams, &[CODE1, CODE2], &events);
            let credentials = guests.credentials(1).await.unwrap();
            assert_eq!(hosts_of(&credentials), vec!["turn:203.0.113.21:19302"], "the run moved to link 2");
            assert_eq!(joins_of(&teams), vec![CODE1, CODE2]);
            let said = unavailable(&events);
            assert_eq!(said.len(), 1);
            assert!(said[0].contains(&vk_teams::link_of(CODE1)), "said with its whole link: {said:?}");
            // the next pair never asks the dead link again
            guests.credentials(3).await.unwrap();
            assert_eq!(joins_of(&teams), vec![CODE1, CODE2, CODE2]);
        }
    }

    #[tokio::test(start_paused = true)]
    async fn every_link_dead_asks_vk_nothing_more() {
        let teams = three_links();
        for _ in 0..2 {
            teams.answer("vchat.joinConversationByLink", 200, json!({"error_code": 951, "error_msg": "Call not found"}));
        }
        let events = Events::new(true);
        let guests = joining(&teams, &[CODE1, CODE2], &events);
        assert!(matches!(refused(guests.credentials(1).await), GuestError::LinksDead));
        let sent = teams.steps().len();
        assert!(matches!(refused(guests.credentials(3).await), GuestError::LinksDead));
        assert_eq!(teams.steps().len(), sent, "no request once every link is dead");
        assert_eq!(unavailable(&events).len(), 2);
    }

    #[tokio::test(start_paused = true)]
    async fn guests_closed_on_a_join_is_not_a_dead_link() {
        let teams = three_links();
        teams.answer("auth.anonymLogin", 200, json!({"error_code": 960, "error_msg": "anonymous calls are disabled"}));
        let events = Events::new(true);
        let guests = joining(&teams, &[CODE1, CODE2], &events);
        assert!(matches!(refused(guests.credentials(1).await), GuestError::Refused(Refusal::Closed(_))));
        assert!(unavailable(&events).is_empty());
        assert!(joins_of(&teams).is_empty(), "the next link is not tried for guests closed");
    }

    fn link_run(teams: &Arc<Teams>, codes: &[&str], auto: bool, events: &Events, cancel: &CancellationToken) -> LinkRun {
        LinkRun::new(joining(teams, codes, events), auto, events.clone(), cancel.clone())
    }

    #[tokio::test(start_paused = true)]
    async fn without_entry_a_link_run_stops_with_the_guest_paths_words() {
        // at the start: VK refuses guests
        let teams = three_links();
        teams.answer("rapi/auth/guest", 200, json!({"status": {"code": 40300}}));
        let (events, cancel) = (Events::new(true), CancellationToken::new());
        assert!(link_run(&teams, &[CODE1], false, &events, &cancel).start().await.is_err());
        assert!(errors(&events)[0].contains(EVENT_GUEST_CLOSED));
        // in the middle: every link dead → the links' stop, said once; the run is not cancelled (the stop ends it)
        let teams = three_links();
        let (events, cancel) = (Events::new(true), CancellationToken::new());
        let run = link_run(&teams, &[CODE1], false, &events, &cancel);
        run.start().await.unwrap();
        assert_eq!(identities(&events), vec![r#"{"identity":"guest","reason":""}"#]);
        teams.answer("vchat.joinConversationByLink", 200, json!({"error_code": 951, "error_msg": "Call not found"}));
        assert!(run.credentials(3).await.is_err());
        assert!(run.credentials(5).await.is_err());
        let said = errors(&events);
        assert_eq!(said.len(), 1, "{said:?}");
        assert!(said[0].contains(EVENT_LINKS_DEAD) && said[0].contains(r#""fatal":true"#));
        assert!(!cancel.is_cancelled());
    }

    #[tokio::test(start_paused = true)]
    async fn auto_ends_a_link_run_without_a_stop_when_guests_close_in_its_middle() {
        let teams = three_links();
        let (events, cancel) = (Events::new(true), CancellationToken::new());
        let run = link_run(&teams, &[CODE1], true, &events, &cancel);
        run.start().await.unwrap();
        // no answer: asked again later, nothing ends
        for _ in 0..3 {
            teams.fail("rapi/auth/guest");
        }
        assert!(run.credentials(3).await.is_err());
        assert!(!cancel.is_cancelled());
        // VK refuses the guest: the run ends with no fatal word, so the app starts it again and the start moves on
        teams.answer("rapi/auth/guest", 200, json!({"status": {"code": 40300}}));
        assert!(run.credentials(3).await.is_err());
        assert!(cancel.is_cancelled());
        let said = errors(&events);
        assert_eq!(said.len(), 1, "{said:?}");
        assert!(said[0].contains(EVENT_LINK_RUN_RESTARTS) && said[0].contains(r#""fatal":false"#), "said, never fatal: {said:?}");
        assert!(said[0].contains("VK закрыл вход гостям — переподключение через аккаунт VK"), "{said:?}");
    }

    #[tokio::test(start_paused = true)]
    async fn auto_comes_back_from_a_refused_start_for_the_account_and_says_nothing_itself() {
        for dead in [false, true] {
            let teams = three_links();
            if dead {
                teams.answer("vchat.joinConversationByLink", 200, json!({"error_code": 951, "error_msg": "Call not found"}));
            } else {
                teams.answer("rapi/auth/guest", 200, json!({"status": {"code": 40300}}));
            }
            let (events, cancel) = (Events::new(true), CancellationToken::new());
            let error = link_run(&teams, &[CODE1], true, &events, &cancel).start().await.unwrap_err();
            assert!(error.switches());
            assert_eq!(error.reason(), if dead { "" } else { "closed" });
            assert!(errors(&events).is_empty(), "main goes on with the account");
        }
    }

    // ---------------------------------------------------------------- card p3-dion: «По ссылкам» on Dion

    /// Dion as a local fake: each request answered by its path, healthy unless a queued answer says otherwise; each
    /// websocket answers a `you_joined` naming one relay host by name unless a queued frame says otherwise.
    /// A queued answer of the Dion fake: the path it answers, and the answer or a transport failure.
    type DionQueued = (String, Result<(u16, Value), String>);

    #[derive(Default)]
    pub(crate) struct DionFake {
        answers: StdMutex<VecDeque<DionQueued>>,
        frames: StdMutex<VecDeque<Value>>,
        pub(crate) sent: StdMutex<Vec<String>>,
        pub(crate) joins: AtomicUsize,
    }

    impl DionFake {
        pub(crate) fn answer(&self, path: &str, http: u16, value: Value) {
            self.answers.lock().unwrap().push_back((path.to_owned(), Ok((http, value))));
        }

        pub(crate) fn fail(&self, path: &str) {
            self.answers.lock().unwrap().push_back((path.to_owned(), Err("connection refused".to_owned())));
        }
    }

    pub(crate) struct DionTransport(pub(crate) Arc<DionFake>);

    impl GuestTransport for DionTransport {
        fn send<'a>(&'a self, _post: &'a Post) -> BoxFuture<'a, Result<(u16, Value)>> {
            Box::pin(async { panic!("no VK Teams request on a Dion run") })
        }

        fn dion<'a>(&'a self, call: &'a crate::dion::Call) -> BoxFuture<'a, Result<(u16, Value)>> {
            Box::pin(async move {
                let path = call.url.strip_prefix(crate::dion::API).unwrap_or(&call.url).to_owned();
                self.0.sent.lock().unwrap().push(path.clone());
                let queued = {
                    let mut answers = self.0.answers.lock().unwrap();
                    answers.iter().position(|(expected, _)| *expected == path).map(|at| answers.remove(at).unwrap().1)
                };
                match queued {
                    Some(Ok(answer)) => Ok(answer),
                    Some(Err(error)) => Err(anyhow::anyhow!(error)),
                    None if path.starts_with("/conference/v1/events/slug/") => Ok((200, json!({"id": "event-1", "status": "active"}))),
                    None if path == "/platform/v1/users/register/guest" => Ok((200, json!({"access_token": "g"}))),
                    None if path == "/conference/v1/connect/wss" => Ok((200, json!({"url": "wss://sockets-pool.dion.vc/ws?t=1"}))),
                    None => panic!("no answer for {path}"),
                }
            })
        }

        fn dion_join<'a>(&'a self, url: &'a str, subscribe: String) -> BoxFuture<'a, Result<Value>> {
            Box::pin(async move {
                assert!(crate::dion::ws_host(url).is_some() && subscribe.contains("subscribe:conference"));
                let n = self.0.joins.fetch_add(1, Ordering::SeqCst);
                Ok(self.0.frames.lock().unwrap().pop_front().unwrap_or_else(|| json!({"method": "server:you_joined", "params": {
                    "ice_servers": [{"urls": ["turn:p1-turn-1003.dion.vc:3478", "turn:p1-turn-1003.dion.vc:443?transport=tcp"],
                    "username": format!("1765043200:dion{n}"), "credential": "c"}]}})))
            })
        }

        fn resolve<'a>(&'a self, host: &'a str) -> BoxFuture<'a, Result<std::net::Ipv4Addr>> {
            Box::pin(async move {
                assert!(host.ends_with(".dion.vc"));
                Ok("185.228.50.66".parse().unwrap())
            })
        }
    }

    const ROOM1: &str = "https://dion.vc/event/room-one";
    const ROOM2: &str = "https://dion.vc/event/room-two";

    fn dion_guests(dion: &Arc<DionFake>, rooms: &[&str], events: &Events) -> Guests {
        Guests::joining_dion(
            Box::new(DionTransport(dion.clone())),
            Links::rooms(rooms.iter().map(|room| room.to_string()).collect(), 0, events.clone()),
        )
    }

    #[tokio::test(start_paused = true)]
    async fn a_dion_guest_of_the_room_serves_both_sets_of_its_pair_on_its_hosts_address() {
        let dion = Arc::new(DionFake::default());
        let events = Events::new(true);
        let guests = dion_guests(&dion, &[ROOM1], &events);
        let first = guests.credentials(1).await.unwrap();
        let second = guests.credentials(2).await.unwrap();
        assert_eq!(first.username, second.username, "one guest a pair");
        assert_eq!(hosts_of(&first), vec!["turn:185.228.50.66:3478", "turn:185.228.50.66:443?transport=tcp"]);
        // card p3-ice-in-channel: a Dion guest's streams check as a browser to Dion's SFU, each host's set too
        assert_eq!((first.look, second.look), (crate::ice::Look::Dion, crate::ice::Look::Dion));
        assert_eq!(dion.joins.load(Ordering::SeqCst), 1);
        assert_eq!(
            *dion.sent.lock().unwrap(),
            vec!["/conference/v1/events/slug/room-one", "/platform/v1/users/register/guest", "/conference/v1/connect/wss"]
        );
        // a later fetch of a set takes a new guest
        assert_ne!(guests.credentials(1).await.unwrap().username, first.username);
        assert_eq!(dion.joins.load(Ordering::SeqCst), 2);
    }

    #[tokio::test(start_paused = true)]
    async fn a_gone_room_is_said_once_its_pair_takes_the_next_and_none_left_is_rooms_dead() {
        let dion = Arc::new(DionFake::default());
        let events = Events::new(true);
        let guests = dion_guests(&dion, &[ROOM1, ROOM2], &events);
        dion.answer("/conference/v1/events/slug/room-one", 404, Value::Null);
        guests.credentials(1).await.unwrap();
        let said: Vec<String> = events.captured().into_iter().filter(|(kind, _)| kind == "CALL_UNAVAILABLE").map(|(_, json)| json).collect();
        assert_eq!(said.len(), 1);
        assert!(said[0].contains(ROOM1), "{said:?}");
        dion.answer("/conference/v1/events/slug/room-two", 200, json!({"id": "e", "status": "finished"}));
        assert!(matches!(refused(guests.credentials(3).await), GuestError::LinksDead));
        let sent = dion.sent.lock().unwrap().len();
        assert!(matches!(refused(guests.credentials(5).await), GuestError::LinksDead));
        assert_eq!(dion.sent.lock().unwrap().len(), sent, "none left: nothing more asked");
    }

    #[tokio::test(start_paused = true)]
    async fn dions_answers_read_as_its_table_says() {
        let dion = Arc::new(DionFake::default());
        let events = Events::new(true);
        let guests = dion_guests(&dion, &[ROOM1], &events);
        dion.answer("/platform/v1/users/register/guest", 403, json!({"message": "Запрещено"}));
        let error = refused(guests.credentials(1).await);
        assert!(matches!(error, GuestError::DionRefused(_)) && error.refuses() && error.switches());
        dion.frames.lock().unwrap().push_back(json!({"method": "server:you_kicked"}));
        assert!(matches!(refused(guests.credentials(1).await), GuestError::DionRefused(_)));
        dion.answer("/platform/v1/users/register/guest", 429, Value::Null);
        assert!(matches!(refused(guests.credentials(1).await), GuestError::Refused(Refusal::RateLimited(_))));
        for _ in 0..crate::dion::TRANSPORT_TRIES {
            dion.fail("/conference/v1/events/slug/room-one");
        }
        let error = refused(guests.credentials(1).await);
        assert!(matches!(error, GuestError::NoAnswer(_)) && !error.refuses(), "no answer is never the reserve's turn");
        assert_eq!(error.dion_event().0, EVENT_DION_UNREACHABLE);
    }

    fn dion_run(dion: &Arc<DionFake>, reserve: bool, events: &Events, cancel: &CancellationToken) -> LinkRun {
        LinkRun::new(dion_guests(dion, &[ROOM1], events), false, events.clone(), cancel.clone()).with_reserve(reserve)
    }

    #[tokio::test(start_paused = true)]
    async fn a_dion_run_starts_without_a_word_of_its_own_and_its_middle_goes_to_vk_or_stops() {
        // the start's refusal is main's to move to VK or to stop
        let dion = Arc::new(DionFake::default());
        dion.answer("/platform/v1/users/register/guest", 403, json!({}));
        let (events, cancel) = (Events::new(true), CancellationToken::new());
        assert!(dion_run(&dion, true, &events, &cancel).start().await.unwrap_err().refuses());
        assert!(errors(&events).is_empty());
        // in the middle, with VK as the reserve: the run ends with no fatal word, the next start goes to VK
        let dion = Arc::new(DionFake::default());
        let (events, cancel) = (Events::new(true), CancellationToken::new());
        let run = dion_run(&dion, true, &events, &cancel);
        run.start().await.unwrap();
        dion.answer("/platform/v1/users/register/guest", 403, json!({}));
        assert!(run.credentials(3).await.is_err());
        assert!(cancel.is_cancelled());
        let said = errors(&events);
        assert!(said.len() == 1 && said[0].contains(EVENT_LINK_RUN_RESTARTS) && said[0].contains(r#""fatal":false"#), "{said:?}");
        assert!(said[0].contains("[DION] Dion не пустил гостя — переподключение через VK"), "{said:?}");
        // with no reserve: the stop, its reason the app reads
        for (gone, reason) in [(false, "closed"), (true, "rooms")] {
            let dion = Arc::new(DionFake::default());
            let (events, cancel) = (Events::new(true), CancellationToken::new());
            let run = dion_run(&dion, false, &events, &cancel);
            run.start().await.unwrap();
            if gone {
                dion.answer("/conference/v1/events/slug/room-one", 404, Value::Null);
            } else {
                dion.answer("/platform/v1/users/register/guest", 403, json!({}));
            }
            assert!(run.credentials(3).await.is_err());
            let said = errors(&events);
            assert!(said.len() == 1 && said[0].contains(EVENT_PROVIDERS_REFUSED) && said[0].contains(&format!(r#""message":"{reason}""#)), "{said:?}");
            assert!(said[0].contains(r#""fatal":true"#) && !cancel.is_cancelled());
        }
    }

    #[tokio::test(start_paused = true)]
    async fn a_teams_run_with_a_reserve_leaves_a_refusal_unsaid_and_says_its_no_answer() {
        // the start: VK refuses its guest, «Без входа» — no stop said, the refusal returned for rule_two (its matrix tests
        // in main.rs hold the move to Dion)
        let teams = three_links();
        teams.answer("rapi/auth/guest", 200, json!({"status": {"code": 40300}}));
        let (events, cancel) = (Events::new(true), CancellationToken::new());
        let run = link_run(&teams, &[CODE1], false, &events, &cancel).with_reserve(true);
        assert!(run.start().await.unwrap_err().refuses());
        assert!(errors(&events).is_empty());
        // no answer at the start: never the reserve's turn — the network's stop
        let teams = three_links();
        for _ in 0..3 {
            teams.fail("rapi/auth/guest");
        }
        let (events, cancel) = (Events::new(true), CancellationToken::new());
        let run = link_run(&teams, &[CODE1], false, &events, &cancel).with_reserve(true);
        assert!(run.start().await.is_err());
        assert!(errors(&events)[0].contains(EVENT_GUEST_UNREACHABLE));
        // in the middle: a restart toward Dion
        let teams = three_links();
        let (events, cancel) = (Events::new(true), CancellationToken::new());
        let run = link_run(&teams, &[CODE1], false, &events, &cancel).with_reserve(true);
        run.start().await.unwrap();
        teams.answer("rapi/auth/guest", 200, json!({"status": {"code": 40300}}));
        assert!(run.credentials(3).await.is_err());
        assert!(cancel.is_cancelled());
        assert!(errors(&events)[0].contains("VK закрыл вход гостям — переподключение через Dion"));
    }

    // ------------------------------------------------------------ card p3-silent-start: other logins for a silent start

    /// «Свой звонок» as a guest: another guest's own call, its whole login. A refusal, a limit or no answer is an error and
    /// nothing else: no word to the app, no move to the account.
    #[tokio::test(start_paused = true)]
    async fn a_silent_own_call_takes_another_guest_and_a_refusal_moves_nothing() {
        let teams = Teams::healthy();
        let script = Arc::new(Script::default());
        let (account, asked) = crate::vk_account::tests::deferred_account_with(&script);
        let events = Events::new(true);
        let call = own_call(Identity::Auto, &teams, Some(account), &events);
        let first = call.credentials(1).await.unwrap();
        let other = call.other(1).await.unwrap();
        assert_ne!(other.username, first.username);
        assert_eq!(other.server_addresses.len(), 2, "both relays of the new login");
        assert_eq!(teams.steps().iter().filter(|step| *step == "vchat.startConversation").count(), 2, "one more call");
        for http in [403, 429] {
            teams.answer("rapi/auth/guest", http, json!({"status": {"code": http * 100}}));
            assert!(call.other(1).await.is_err());
        }
        for _ in 0..3 {
            teams.fail("rapi/auth/guest");
        }
        assert!(call.other(1).await.is_err());
        assert!(!call.switched.load(Ordering::SeqCst), "a silent start moved the run to the account");
        assert_eq!(asked.load(Ordering::SeqCst), 0, "a token was asked for");
        assert!(errors(&events).is_empty(), "{:?}", errors(&events));
    }

    /// «Свой звонок» by the account: a fresh session in the same call, no new call.
    #[tokio::test(start_paused = true)]
    async fn a_silent_own_call_of_the_account_takes_a_fresh_session_in_it() {
        let teams = Teams::healthy();
        let script = account_script();
        for (session, user) in [("s1", "u1"), ("s2", "u2")] {
            script.answer("messages.getCallToken", call_token_ok());
            script.answer("auth.anonymLogin", login_ok(session));
            script.answer("vchat.getConversationParams", crate::vk_account::tests::turn_ok(user));
        }
        let (account, _) = crate::vk_account::tests::account_with(&script, "d", None);
        let call = own_call(Identity::Account, &teams, Some(account), &Events::new(true));
        call.start().await.unwrap();
        assert_eq!(&*call.credentials(1).await.unwrap().username, "u1");
        assert_eq!(&*call.other(1).await.unwrap().username, "u2");
        let calls = script.sent.lock().unwrap().iter().filter(|(method, _)| method == "vchat.startConversation").count();
        assert_eq!(calls, 1);
    }

    /// VK Teams links: every guest of one link gets that link's relays, so a silent start goes to the next working link and
    /// the run stays on it; a dead one on the way is skipped.
    #[tokio::test(start_paused = true)]
    async fn a_silent_link_run_goes_to_the_next_working_link() {
        let teams = three_links();
        let events = Events::new(true);
        let cancel = CancellationToken::new();
        let run = link_run(&teams, &[CODE1, CODE2, CODE3], false, &events, &cancel);
        run.credentials(1).await.unwrap();
        assert!(run.has_others());
        teams.answer("vchat.joinConversationByLink", 200, json!({"error_code": 951, "error_msg": "Call not found"}));
        assert!(run.other(true).await.unwrap().is_some());
        assert_eq!(joins_of(&teams), vec![CODE1, CODE2, CODE3]);
        run.credentials(3).await.unwrap();
        assert_eq!(joins_of(&teams).last().unwrap(), CODE3, "the run left the link the silent start took");
        // the server answered through link 3: another group's new guest joins it too, and the run stays on it
        assert!(run.other(false).await.unwrap().is_some());
        assert_eq!(joins_of(&teams).last().unwrap(), CODE3);
        // round the list, past the dead one
        run.other(true).await.unwrap();
        assert_eq!(joins_of(&teams).last().unwrap(), CODE1);
        let one = link_run(&teams, &[CODE1], false, &events, &cancel);
        // the run works: a silent group's new guest joins the only link
        assert!(one.other(false).await.unwrap().is_some());
        assert!(!cancel.is_cancelled());
        assert!(errors(&events).is_empty(), "{:?}", errors(&events));
    }

    /// The only VK Teams link: its first group has one relay of the link's two; a silent start's new guest of the same link brings
    /// both. A captcha for that guest is a refusal: no question to the user, no end of the run, and the next change asks again.
    #[tokio::test(start_paused = true)]
    async fn a_silent_run_of_one_link_gets_the_links_other_relay() {
        let teams = three_links();
        let events = Events::new(true);
        let cancel = CancellationToken::new();
        let run = link_run(&teams, &[CODE1], false, &events, &cancel);
        let first = run.credentials(1).await.unwrap();
        let hosts = |credentials: &TurnCredentials| split_by_host(credentials).len();
        assert_eq!(hosts(&first), 1);
        assert!(run.has_others());
        let said = events.captured().len();
        teams.answer("auth.anonymLogin", 200, json!({"error_code": 14, "error_msg": "captcha needed"}));
        assert!(run.other(true).await.is_err());
        let other = run.other(true).await.unwrap().unwrap();
        assert_eq!(hosts(&other), 2);
        assert!(first.server_addresses.iter().all(|address| other.server_addresses.contains(address)));
        assert_eq!(joins_of(&teams).last().unwrap(), CODE1);
        assert_eq!(events.captured().len(), said, "the app was told: {:?}", events.captured());
        assert!(!cancel.is_cancelled());
    }

    /// A Dion room: another guest of it. Dion refusing one neither ends the run nor moves it to VK.
    #[tokio::test(start_paused = true)]
    async fn a_silent_dion_run_takes_another_guest_and_a_refusal_ends_nothing() {
        let dion = Arc::new(DionFake::default());
        let events = Events::new(true);
        let cancel = CancellationToken::new();
        let run = LinkRun::new(dion_guests(&dion, &[ROOM1], &events), false, events.clone(), cancel.clone()).with_reserve(true);
        let first = run.credentials(1).await.unwrap();
        assert!(run.has_others());
        assert_ne!(run.other(true).await.unwrap().unwrap().username, first.username);
        dion.answer("/platform/v1/users/register/guest", 403, Value::Null);
        assert!(run.other(true).await.is_err());
        assert!(!cancel.is_cancelled(), "a silent start ended the run");
        assert!(errors(&events).is_empty(), "{:?}", errors(&events));
        // card p3-one-group: the run works, and the room is gone: the app is not told, it would start the run again
        let said = events.captured().len();
        dion.answer("/conference/v1/events/slug/room-one", 404, Value::Null);
        assert!(run.other(false).await.is_err());
        assert_eq!(events.captured().len(), said, "{:?}", events.captured());
    }
}
