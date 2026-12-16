//! DION (plan CALL-PROVIDERS §15.3, card p3-dion): the second call provider. A guest of a Dion room — no account —
//! registers with the room, takes a websocket ticket, subscribes to the conference and reads `server:you_joined`, whose
//! `ice_servers` carry a TURN login of 12 h on one relay host that holds ≥ 120 allocations (D-M2, D-M4); the login
//! outlives the guest's websocket and works from another address (D-M3), so a guest closes it at once. Only an ACCOUNT
//! makes a room (M-T6, D-M1): its session is an access JWT (60 h) and a refresh JWT (30 days) that ROTATES on every
//! refresh. Shared by the server (its account, its room, «С сервера»'s logins) and the core («По ссылкам» on Dion),
//! under `vk_calls.rs`'s rule: one copy of the request shapes, never two that drift apart; how a request is sent, paced
//! and retried stays with its caller.
//!
//! The web client's constants are built in only, as VK Teams' are: when Dion changes one, a step answers with something
//! this table reads as a refusal (§15.6), and the reserve provider takes over.
#![allow(dead_code)]

use serde_json::{Value, json};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

/// Dion's API, the only host a request with a token goes to.
pub const API: &str = "https://api.dion.vc";
/// The site a room link names (`https://dion.vc/event/<slug>`), and the domain a websocket ticket must be on.
pub const SITE_HOST: &str = "dion.vc";
/// The web client's version and the conference subscription's, as the measured shapes sent them (2026-12-08..11).
const PRODUCT_VERSION: &str = "6.14.0";
const SUBSCRIPTION_VERSION: &str = "2.0";
const SOCKET_VERSION: &str = "2.0";
/// A guest's whole join, or a request's three transport tries: past this it is «no answer» (VK Teams' 20 s).
pub const NO_ANSWER_WITHIN: std::time::Duration = std::time::Duration::from_secs(20);
pub const TRANSPORT_TRIES: usize = 3;
/// The most frames read after the subscription before `you_joined` (the measured join sends it first).
pub const FRAMES_BEFORE_JOIN: usize = 64;
/// A websocket message longer than this is refused (a `you_joined` is a few kB).
const MAX_MESSAGE: usize = 1 << 20;

/// Why Dion gave no login, read from an answer (a transport failure is the caller's: «no answer»).
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Refusal {
    /// Dion lets this guest in no room: a 401/403 to a guest's step, a websocket `error` frame, `server:you_kicked`, a
    /// `you_joined` with no TURN login, an answer missing what a step gives. The reserve provider's turn.
    Refused(String),
    /// The room itself is gone: its page answers 404, or its `status` is not `active`. The server makes a new one; a
    /// phone tries the next room link.
    RoomGone(String),
    /// HTTP 429: the gate's to wait out, never a reason to switch.
    Limited(String),
    /// The account's session is over (a refresh answered 401/403, `whoami` is not an account): the owner gives it again.
    SessionLost(String),
}

impl std::fmt::Display for Refusal {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Refused(detail) => write!(formatter, "Dion не пустил гостя ({detail})"),
            Self::RoomGone(detail) => write!(formatter, "комнаты Dion нет ({detail})"),
            Self::Limited(detail) => write!(formatter, "лимит Dion ({detail})"),
            Self::SessionLost(detail) => write!(formatter, "вход Dion закончился ({detail})"),
        }
    }
}

// ---------------------------------------------------------------- the requests

/// One request of dion.vc's page: its method, its address, a JSON body, and the token or cookies it carries.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Call {
    pub get: bool,
    pub url: String,
    pub body: Option<String>,
    pub bearer: Option<String>,
    pub cookie: Option<String>,
}

impl Call {
    fn get(path: String, bearer: Option<&str>) -> Self {
        Self { get: true, url: format!("{API}{path}"), body: None, bearer: bearer.map(str::to_owned), cookie: None }
    }

    fn post(path: &str, body: Option<Value>, bearer: Option<&str>) -> Self {
        Self {
            get: false,
            url: format!("{API}{path}"),
            body: body.map(|value| value.to_string()),
            bearer: bearer.map(str::to_owned),
            cookie: None,
        }
    }

    /// The request as dion.vc's page sends it (`vk_web`): a script's fetch from `https://dion.vc`, its own headers — a
    /// request id, the `d-*` lines of the browser it runs in (`browser`), the token — and the cookies of a refresh.
    pub fn request(&self, browser: &Browser, request_id: &str) -> crate::vk_web::Request {
        let body = match &self.body {
            Some(body) => crate::vk_web::Body::Json(body.clone()),
            None => crate::vk_web::Body::None,
        };
        let mut request = crate::vk_web::Request::post(self.url.clone(), crate::vk_web::DION, body);
        if self.get {
            request.method = primp::Method::GET;
        }
        request.headers.push(("x-request-id", request_id.to_owned()));
        for (name, value) in browser.headers() {
            request.headers.push((name, value));
        }
        if let Some(token) = &self.bearer {
            request.headers.push(("authorization", format!("Bearer {token}")));
        }
        request.cookie = self.cookie.clone();
        request
    }
}

/// The browser a Dion request comes from, as dion.vc's page names it in its `d-*` headers. The measured shapes (our
/// probes, VBridge 3.29) sent a desktop Chrome on macOS; its version is the client's own (`user_agent`).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Browser {
    pub version: String,
}

impl Browser {
    /// From a Chrome User-Agent: its `Chrome/<version>`, or the measured 131.0.0.0 when it names none.
    pub fn of(user_agent: &str) -> Self {
        let version = user_agent
            .split_once("Chrome/")
            .map(|(_, rest)| rest.split(|c: char| c != '.' && !c.is_ascii_digit()).next().unwrap_or_default())
            .filter(|version| !version.is_empty())
            .unwrap_or("131.0.0.0");
        Self { version: version.to_owned() }
    }

    fn headers(&self) -> [(&'static str, String); 6] {
        [
            ("d-platform", "web".to_owned()),
            ("d-browser-type", "Chrome".to_owned()),
            ("d-browser-version", self.version.clone()),
            ("d-device-type", "desktop".to_owned()),
            ("d-os", "Mac OS".to_owned()),
            ("d-os-version", "10.15.7".to_owned()),
        ]
    }
}

/// A room by its slug: its id and its `status` (no token).
pub fn room_get(slug: &str) -> Call {
    Call::get(format!("/conference/v1/events/slug/{slug}"), None)
}

/// A guest of the room `event_id`, by `name`.
pub fn guest_register(event_id: &str, name: &str) -> Call {
    Call::post("/platform/v1/users/register/guest", Some(json!({"event_id": event_id, "name": name})), None)
}

/// The guest's websocket ticket for its session.
pub fn ticket(session_id: &str, guest_token: &str) -> Call {
    Call::post("/conference/v1/connect/wss", Some(json!({"session_id": session_id})), Some(guest_token))
}

/// The account's refresh: both tokens as the page's cookies, no body. The answer's `access_token` and the ROTATED
/// `vc-refresh-token` of its `Set-Cookie` ([refreshed]). The access token goes under both of its names: Dion's page set
/// `vc-access-token` until 2026-12-08 (D-M1's refresh answered 200 with it) and `vc-authentication-token` by 2026-12-12
/// (card p3-dion-account's D-M7: the same JWT, the same claims, 60 h).
pub fn refresh(access: &str, refresh: &str) -> Call {
    let mut call = Call::post("/platform/v1/auth/refresh/web", None, None);
    call.cookie = Some(format!("vc-access-token={access}; vc-authentication-token={access}; vc-refresh-token={refresh}"));
    call
}

/// Who the access token is: an account, not a guest ([is_account]).
pub fn whoami(access: &str) -> Call {
    Call::get("/platform/v1/whoami".to_owned(), Some(access))
}

/// A new room's slug ([slug_of]).
pub fn slug_generate(access: &str) -> Call {
    Call::get("/conference/v1/events/slug/generate".to_owned(), Some(access))
}

/// A REGULAR room on `slug`, guests let in (D-M1's shape: no `type`, the params as an array) — Dion's permanent room,
/// which ends only when deleted (plan §15.4 S2).
pub fn room_create(slug: &str, access: &str) -> Call {
    Call::post(
        "/conference/v1/events",
        Some(json!({"slug": slug, "event_params": ["guest_access"], "is_impersonal_slug": true, "is_on_cloud": true})),
        Some(access),
    )
}

// ---------------------------------------------------------------- the answers

fn text<'a>(value: &'a Value, key: &str) -> Option<&'a str> {
    value.get(key).and_then(Value::as_str).map(str::trim).filter(|text| !text.is_empty())
}

/// What an answer's status says before its body is read: a limit, a refusal of the guest, or nothing yet.
fn status(http: u16, step: &str) -> Result<(), Refusal> {
    match http {
        429 => Err(Refusal::Limited(format!("{step}: HTTP 429"))),
        401 | 403 => Err(Refusal::Refused(format!("{step}: HTTP {http}"))),
        200..=299 => Ok(()),
        _ => Err(Refusal::Refused(format!("{step}: HTTP {http}"))),
    }
}

/// A room's page: its event id while it is `active`; 404 or another status is the room gone.
pub fn room_of(value: &Value, http: u16) -> Result<String, Refusal> {
    if http == 404 {
        return Err(Refusal::RoomGone("HTTP 404".to_owned()));
    }
    status(http, "events/slug")?;
    match text(value, "status") {
        Some("active") => {}
        Some(other) => return Err(Refusal::RoomGone(format!("status {other}"))),
        None => return Err(Refusal::Refused("events/slug: нет status".to_owned())),
    }
    text(value, "id").map(str::to_owned).ok_or_else(|| Refusal::Refused("events/slug: нет id".to_owned()))
}

/// A guest's access token.
pub fn guest_token_of(value: &Value, http: u16) -> Result<String, Refusal> {
    status(http, "register/guest")?;
    text(value, "access_token").map(str::to_owned).ok_or_else(|| Refusal::Refused("register/guest: нет токена".to_owned()))
}

/// The websocket ticket's address, with the socket version the page asks for — only `wss://` on Dion's own domain
/// (the token travels to it: plan §15.4 S4, VBridge's guard too): any other address is a refusal.
pub fn ticket_of(value: &Value, http: u16) -> Result<String, Refusal> {
    status(http, "connect/wss")?;
    let url = text(value, "url").ok_or_else(|| Refusal::Refused("connect/wss: нет адреса".to_owned()))?;
    let (host, rest) = ws_host(url).ok_or_else(|| Refusal::Refused("connect/wss: адрес не Dion".to_owned()))?;
    let (path, query) = rest.split_once('?').unwrap_or((rest, ""));
    let mut query: Vec<&str> = query.split('&').filter(|part| !part.is_empty() && !part.starts_with("socket_version=")).collect();
    let version = format!("socket_version={SOCKET_VERSION}");
    query.push(&version);
    Ok(format!("wss://{host}{}?{}", if path.is_empty() { "/" } else { path }, query.join("&")))
}

/// `wss://<host>/<path…>` on `dion.vc` or a host under it: (the host, the path with its query). No user, no port.
pub fn ws_host(url: &str) -> Option<(&str, &str)> {
    let rest = url.strip_prefix("wss://")?;
    let split = rest.find(['/', '?']).unwrap_or(rest.len());
    let (host, path) = rest.split_at(split);
    let lower = host.to_ascii_lowercase();
    let ours = lower == SITE_HOST || lower.ends_with(&format!(".{SITE_HOST}"));
    let plain = !host.is_empty() && host.bytes().all(|byte| byte.is_ascii_alphanumeric() || byte == b'-' || byte == b'.');
    (ours && plain).then_some((host, path))
}

/// A refresh's answer: the new access token, and the rotated refresh token when the answer names one (its
/// `Set-Cookie`, or the body's `refresh_token`). 401/403 is the session lost.
pub fn refreshed(value: &Value, http: u16, set_cookies: &[String]) -> Result<(String, Option<String>), Refusal> {
    if matches!(http, 401 | 403) {
        return Err(Refusal::SessionLost(format!("refresh: HTTP {http}")));
    }
    status(http, "refresh")?;
    let access = text(value, "access_token").ok_or_else(|| Refusal::Refused("refresh: нет access_token".to_owned()))?;
    let rotated = set_cookies
        .iter()
        .filter_map(|line| line.split(';').next())
        .filter_map(|pair| pair.split_once('='))
        .find(|(name, value)| name.trim() == "vc-refresh-token" && !value.trim().is_empty())
        .map(|(_, value)| value.trim().trim_matches('"').to_owned())
        .or_else(|| text(value, "refresh_token").map(str::to_owned));
    Ok((access.to_owned(), rotated))
}

/// `whoami` of an account (not a guest).
pub fn is_account(value: &Value, http: u16) -> Result<(), Refusal> {
    if matches!(http, 401 | 403) {
        return Err(Refusal::SessionLost(format!("whoami: HTTP {http}")));
    }
    status(http, "whoami")?;
    let authorized = value.get("is_authorized").and_then(Value::as_bool) == Some(true);
    let guest = value.get("is_guest").and_then(Value::as_bool) != Some(false);
    if authorized && !guest { Ok(()) } else { Err(Refusal::SessionLost("whoami: не аккаунт".to_owned())) }
}

/// A generated slug.
pub fn slug_of(value: &Value, http: u16) -> Result<String, Refusal> {
    status(http, "slug/generate")?;
    text(value, "slug").filter(|slug| slug_ok(slug)).map(str::to_owned).ok_or_else(|| Refusal::Refused("slug/generate: нет slug".to_owned()))
}

/// A room made on `slug`.
pub fn created(value: &Value, http: u16, slug: &str) -> Result<(), Refusal> {
    status(http, "events")?;
    if text(value, "slug") == Some(slug) { Ok(()) } else { Err(Refusal::Refused("events: комната не названа".to_owned())) }
}

/// The subscription a guest sends on its websocket (the page's JSON-RPC).
pub fn subscribe_frame(event_id: &str, session_id: &str) -> String {
    json!({"jsonrpc": "2.0", "method": "client:main:request:subscribe:conference", "params": {
        "event_id": event_id, "conf_user_session_id": session_id, "main_user_session_id": null,
        "product_version": PRODUCT_VERSION, "subscription_version": SUBSCRIPTION_VERSION}})
    .to_string()
}

/// One frame after the subscription: `you_joined`'s params, a refusal, or None — read on.
pub fn joined(frame: &Value) -> Option<Result<&Value, Refusal>> {
    if let Some(error) = frame.get("error").filter(|error| !error.is_null()) {
        let detail: String = error.to_string().chars().take(120).collect();
        return Some(Err(Refusal::Refused(format!("ошибка подписки: {detail}"))));
    }
    match frame.get("method").and_then(Value::as_str) {
        Some("server:you_kicked") => Some(Err(Refusal::Refused("гостя удалили из комнаты".to_owned()))),
        Some("server:you_joined") => Some(Ok(frame.get("params").unwrap_or(&Value::Null))),
        _ => None,
    }
}

/// The TURN login of a `you_joined`: (username, credential, the `turn:` URLs), the first server that has one. Dion's are
/// a UDP URL and a `:443?transport=tcp` one on one host (D-M2).
pub fn login_of(params: &Value) -> Result<(String, String, Vec<String>), Refusal> {
    for server in params.get("ice_servers").and_then(Value::as_array).into_iter().flatten() {
        let (Some(username), Some(credential)) = (text(server, "username"), text(server, "credential")) else {
            continue;
        };
        let urls: Vec<String> = match server.get("urls") {
            Some(Value::String(url)) => vec![url.clone()],
            Some(Value::Array(list)) => list.iter().filter_map(Value::as_str).map(str::to_owned).collect(),
            _ => Vec::new(),
        };
        let urls: Vec<String> = urls.into_iter().map(|url| url.trim().to_owned()).filter(|url| url.starts_with("turn:")).collect();
        if !urls.is_empty() {
            return Ok((username.to_owned(), credential.to_owned(), urls));
        }
    }
    Err(Refusal::Refused("you_joined: нет логина TURN".to_owned()))
}

/// `url` with its host written as `ip` (`turn:p1-turn-1003.dion.vc:3478` → `turn:185.228.50.66:3478`): the form of every
/// VK login, so a phone's TURN connect takes the path it takes daily (plan §15.4 S4) and never asks DNS for Dion's hosts.
pub fn with_ip(url: &str, ip: std::net::Ipv4Addr) -> Option<String> {
    let rest = url.strip_prefix("turn:")?;
    let (authority, query) = match rest.split_once('?') {
        Some((authority, query)) => (authority, Some(query)),
        None => (rest, None),
    };
    let port = match authority.rsplit_once(':') {
        Some((_, port)) if !port.is_empty() && port.bytes().all(|byte| byte.is_ascii_digit()) => port,
        _ => "3478",
    };
    Some(match query {
        Some(query) => format!("turn:{ip}:{port}?{query}"),
        None => format!("turn:{ip}:{port}"),
    })
}

/// When a JWT ends (its `exp`, unix s), never its other claims.
pub fn expiry(token: &str) -> Option<u64> {
    let payload = token.split('.').nth(1)?;
    let bytes = base64url_decode(payload)?;
    serde_json::from_slice::<Value>(&bytes).ok()?.get("exp")?.as_f64().filter(|exp| *exp > 0.0).map(|exp| exp as u64)
}

/// Whether a JWT is a refresh token (its claims name `refresh_id`): how two bare pasted values are told apart.
fn is_refresh_token(token: &str) -> bool {
    token
        .split('.')
        .nth(1)
        .and_then(base64url_decode)
        .and_then(|bytes| serde_json::from_slice::<Value>(&bytes).ok())
        .is_some_and(|claims| claims.get("refresh_id").is_some())
}

/// The account an owner pastes: a `Cookie:` header or `name=value` pairs naming `vc-access-token` and `vc-refresh-token`,
/// or the two bare values (told apart by their claims, as the probe did). (access, refresh), or None.
pub fn cookies_of(given: &str) -> Option<(String, String)> {
    let given = given.trim();
    let given = given.strip_prefix("Cookie:").or_else(|| given.strip_prefix("cookie:")).unwrap_or(given).trim();
    let jwt = |value: &str| value.split('.').count() == 3 && value.bytes().all(|byte| byte.is_ascii_alphanumeric() || b"-_.".contains(&byte));
    let (mut access, mut refresh) = (None, None);
    if given.contains('=') {
        for pair in given.split([';', '\n']) {
            let Some((name, value)) = pair.trim().split_once('=') else { continue };
            let value = value.trim().trim_matches('"');
            match name.trim() {
                // the access JWT under either of its names (D-M7, 2026-12-12: Dion's page renamed it)
                "vc-access-token" | "vc-authentication-token" if jwt(value) => access = Some(value.to_owned()),
                "vc-refresh-token" if jwt(value) => refresh = Some(value.to_owned()),
                _ => {}
            }
        }
    } else {
        let values: Vec<&str> = given.split_whitespace().collect();
        if values.len() == 2 && values.iter().all(|value| jwt(value)) {
            for value in values {
                if is_refresh_token(value) {
                    refresh = Some(value.to_owned());
                } else {
                    access = Some(value.to_owned());
                }
            }
        }
    }
    Some((access?, refresh?))
}

// ---------------------------------------------------------------- room links

/// The slug of a Dion room link, or None for anything else: `https://dion.vc/event/<slug>` — https, the host as written
/// (any case), no user, port, query or fragment, a slug of 4–64 characters of `A–Z a–z 0–9 - _`. The one Rust copy (the
/// core and the server ask it; the app's Kotlin copy is held to the same examples). A link is carried WHOLE.
pub fn link_slug(link: &str) -> Option<&str> {
    let link = link.trim();
    let scheme = link.get(..8)?;
    if !scheme.eq_ignore_ascii_case("https://") {
        return None;
    }
    let rest = &link[8..];
    let (host, path) = rest.split_at(rest.find('/')?);
    if !host.eq_ignore_ascii_case(SITE_HOST) {
        return None;
    }
    let slug = path.strip_prefix("/event/")?;
    slug_ok(slug).then_some(slug)
}

fn slug_ok(slug: &str) -> bool {
    (4..=64).contains(&slug.len()) && slug.bytes().all(|byte| byte.is_ascii_alphanumeric() || byte == b'-' || byte == b'_')
}

/// The link of a slug.
pub fn link_of(slug: &str) -> String {
    format!("https://{SITE_HOST}/event/{slug}")
}

// ---------------------------------------------------------------- the websocket (RFC 6455, a client)

/// Opens the websocket on `stream` (the caller's TLS to `host`): the upgrade, as a page's `new WebSocket()` from
/// https://dion.vc sends it, with no extension offered (so no frame comes compressed). `random` fills the key and the
/// masks. Ok: the bytes read past the answer's head (the first frames, when they came with it).
pub async fn ws_open<S: AsyncRead + AsyncWrite + Unpin>(
    stream: &mut S,
    host: &str,
    path: &str,
    user_agent: &str,
    random: &mut (dyn FnMut(&mut [u8]) + Send),
) -> anyhow::Result<Vec<u8>> {
    let mut key = [0u8; 16];
    random(&mut key);
    let head = format!(
        "GET {path} HTTP/1.1\r\nHost: {host}\r\nConnection: Upgrade\r\nPragma: no-cache\r\nCache-Control: no-cache\r\n\
         User-Agent: {user_agent}\r\nUpgrade: websocket\r\nOrigin: https://{SITE_HOST}\r\nSec-WebSocket-Version: 13\r\n\
         Sec-WebSocket-Key: {}\r\n\r\n",
        base64_encode(&key)
    );
    if head.contains(['\0']) || user_agent.contains(['\r', '\n']) || path.contains(['\r', '\n', ' ']) {
        anyhow::bail!("websocket: неверный запрос");
    }
    stream.write_all(head.as_bytes()).await?;
    stream.flush().await?;
    let mut read = Vec::with_capacity(1024);
    let end = loop {
        if let Some(at) = read.windows(4).position(|window| window == b"\r\n\r\n") {
            break at + 4;
        }
        if read.len() > 16 * 1024 {
            anyhow::bail!("websocket: слишком длинный ответ");
        }
        let mut chunk = [0u8; 2048];
        let count = stream.read(&mut chunk).await?;
        if count == 0 {
            anyhow::bail!("websocket: соединение закрыто при открытии");
        }
        read.extend_from_slice(&chunk[..count]);
    };
    let answer = String::from_utf8_lossy(&read[..end]).to_ascii_lowercase();
    let first = answer.lines().next().unwrap_or_default().to_owned();
    if !first.starts_with("http/1.1 101") || !answer.contains("upgrade: websocket") {
        anyhow::bail!("websocket: ответ {}", first.trim());
    }
    Ok(read[end..].to_vec())
}

/// One text message, masked (a client's frames always are).
pub async fn ws_send<S: AsyncWrite + Unpin>(stream: &mut S, text: &str, random: &mut (dyn FnMut(&mut [u8]) + Send)) -> anyhow::Result<()> {
    stream.write_all(&frame(0x1, text.as_bytes(), random)).await?;
    stream.flush().await?;
    Ok(())
}

/// The close a client sends (1000).
pub async fn ws_close<S: AsyncWrite + Unpin>(stream: &mut S, random: &mut (dyn FnMut(&mut [u8]) + Send)) {
    let _ = stream.write_all(&frame(0x8, &1000u16.to_be_bytes(), random)).await;
    let _ = stream.flush().await;
    let _ = stream.shutdown().await;
}

fn frame(opcode: u8, payload: &[u8], random: &mut (dyn FnMut(&mut [u8]) + Send)) -> Vec<u8> {
    let mut out = Vec::with_capacity(payload.len() + 14);
    out.push(0x80 | opcode);
    match payload.len() {
        length @ 0..=125 => out.push(0x80 | length as u8),
        length @ 126..=65535 => {
            out.push(0x80 | 126);
            out.extend_from_slice(&(length as u16).to_be_bytes());
        }
        length => {
            out.push(0x80 | 127);
            out.extend_from_slice(&(length as u64).to_be_bytes());
        }
    }
    let mut mask = [0u8; 4];
    random(&mut mask);
    out.extend_from_slice(&mask);
    out.extend(payload.iter().enumerate().map(|(index, byte)| byte ^ mask[index % 4]));
    out
}

/// The next text message: pings answered, pongs and binary messages skipped; None at the server's close. `pending`
/// holds bytes read past a message (begin it with `ws_open`'s leftover).
pub async fn ws_read<S: AsyncRead + AsyncWrite + Unpin>(
    stream: &mut S,
    pending: &mut Vec<u8>,
    random: &mut (dyn FnMut(&mut [u8]) + Send),
) -> anyhow::Result<Option<String>> {
    let mut message: Vec<u8> = Vec::new();
    let mut text = false;
    loop {
        let (fin, opcode, payload) = read_frame(stream, pending).await?;
        match opcode {
            0x8 => return Ok(None),
            0x9 => {
                stream.write_all(&frame(0xA, &payload, random)).await?;
                stream.flush().await?;
            }
            0xA => {}
            0x0..=0x2 => {
                if opcode != 0x0 {
                    message.clear();
                    text = opcode == 0x1;
                }
                if message.len() + payload.len() > MAX_MESSAGE {
                    anyhow::bail!("websocket: слишком длинное сообщение");
                }
                message.extend_from_slice(&payload);
                if fin && text {
                    return Ok(Some(String::from_utf8_lossy(&message).into_owned()));
                }
                if fin {
                    message.clear();
                }
            }
            other => anyhow::bail!("websocket: неизвестный кадр {other}"),
        }
    }
}

async fn read_frame<S: AsyncRead + Unpin>(stream: &mut S, pending: &mut Vec<u8>) -> anyhow::Result<(bool, u8, Vec<u8>)> {
    let head = take(stream, pending, 2).await?;
    let (fin, opcode, masked) = (head[0] & 0x80 != 0, head[0] & 0x0F, head[1] & 0x80 != 0);
    let length = match head[1] & 0x7F {
        126 => u16::from_be_bytes(take(stream, pending, 2).await?.try_into().expect("2 bytes")) as usize,
        127 => {
            let length = u64::from_be_bytes(take(stream, pending, 8).await?.try_into().expect("8 bytes"));
            usize::try_from(length).ok().filter(|length| *length <= MAX_MESSAGE).ok_or_else(|| anyhow::anyhow!("websocket: кадр слишком длинный"))?
        }
        length => length as usize,
    };
    if length > MAX_MESSAGE {
        anyhow::bail!("websocket: кадр слишком длинный");
    }
    let mask = if masked { Some(take(stream, pending, 4).await?) } else { None };
    let mut payload = take(stream, pending, length).await?;
    if let Some(mask) = mask {
        payload.iter_mut().enumerate().for_each(|(index, byte)| *byte ^= mask[index % 4]);
    }
    Ok((fin, opcode, payload))
}

async fn take<S: AsyncRead + Unpin>(stream: &mut S, pending: &mut Vec<u8>, count: usize) -> anyhow::Result<Vec<u8>> {
    while pending.len() < count {
        let mut chunk = [0u8; 4096];
        let read = stream.read(&mut chunk).await?;
        if read == 0 {
            anyhow::bail!("websocket: соединение закрыто");
        }
        pending.extend_from_slice(&chunk[..read]);
    }
    Ok(pending.drain(..count).collect())
}

// ---------------------------------------------------------------- base64 (the key, a JWT's claims)

const ALPHABET: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

fn base64_encode(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len().div_ceil(3) * 4);
    for chunk in bytes.chunks(3) {
        let n = (chunk[0] as u32) << 16 | (*chunk.get(1).unwrap_or(&0) as u32) << 8 | *chunk.get(2).unwrap_or(&0) as u32;
        for index in 0..4 {
            if index <= chunk.len() {
                out.push(ALPHABET[(n >> (18 - 6 * index) & 63) as usize] as char);
            } else {
                out.push('=');
            }
        }
    }
    out
}

fn base64url_decode(text: &str) -> Option<Vec<u8>> {
    let mut bits = 0u32;
    let mut count = 0;
    let mut out = Vec::with_capacity(text.len() * 3 / 4);
    for byte in text.trim_end_matches('=').bytes() {
        let value = match byte {
            b'A'..=b'Z' => byte - b'A',
            b'a'..=b'z' => byte - b'a' + 26,
            b'0'..=b'9' => byte - b'0' + 52,
            b'-' | b'+' => 62,
            b'_' | b'/' => 63,
            _ => return None,
        };
        bits = bits << 6 | value as u32;
        count += 6;
        if count >= 8 {
            count -= 8;
            out.push((bits >> count) as u8);
        }
    }
    Some(out)
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;

    pub(crate) fn jwt(claims: Value) -> String {
        let encode = |bytes: &[u8]| base64_encode(bytes).replace('+', "-").replace('/', "_").trim_end_matches('=').to_owned();
        format!("{}.{}.sig", encode(br#"{"alg":"HS256"}"#), encode(claims.to_string().as_bytes()))
    }

    fn counter() -> impl FnMut(&mut [u8]) {
        let mut next = 0u8;
        move |bytes: &mut [u8]| {
            for byte in bytes {
                next = next.wrapping_add(37);
                *byte = next;
            }
        }
    }

    #[test]
    fn the_phones_account_calls_are_these_literal_requests() {
        // card p3-dion-account (plan CALL-PROVIDERS §20.3 A3): the app sends the phone's own account's four calls from
        // Kotlin (DionAccount.kt) — its test DionAccountTest holds these same literals, so neither copy drifts alone
        let shape = |call: Call| (call.get, call.url, call.body, call.bearer, call.cookie);
        assert_eq!(
            shape(refresh("A1", "R1")),
            (
                false,
                "https://api.dion.vc/platform/v1/auth/refresh/web".to_owned(),
                None,
                None,
                Some("vc-access-token=A1; vc-authentication-token=A1; vc-refresh-token=R1".to_owned())
            )
        );
        assert_eq!(shape(whoami("A1")), (true, "https://api.dion.vc/platform/v1/whoami".to_owned(), None, Some("A1".to_owned()), None));
        assert_eq!(
            shape(slug_generate("A1")),
            (true, "https://api.dion.vc/conference/v1/events/slug/generate".to_owned(), None, Some("A1".to_owned()), None)
        );
        assert_eq!(
            shape(room_create("abc-def-ghi", "A1")),
            (
                false,
                "https://api.dion.vc/conference/v1/events".to_owned(),
                Some(r#"{"event_params":["guest_access"],"is_impersonal_slug":true,"is_on_cloud":true,"slug":"abc-def-ghi"}"#.to_owned()),
                Some("A1".to_owned()),
                None
            )
        );
        let browser = Browser::of("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36");
        assert_eq!(
            browser.headers().map(|(name, value)| format!("{name}: {value}")),
            ["d-platform: web", "d-browser-type: Chrome", "d-browser-version: 131.0.0.0", "d-device-type: desktop", "d-os: Mac OS", "d-os-version: 10.15.7"]
                .map(str::to_owned)
        );
    }

    #[test]
    fn a_room_link_is_dions_own_shape_only() {
        assert_eq!(link_slug("https://dion.vc/event/kqz-mtr-wpa"), Some("kqz-mtr-wpa"));
        assert_eq!(link_slug(" HTTPS://DION.VC/event/Ab_9x "), Some("Ab_9x"));
        assert_eq!(link_of("kqz-mtr-wpa"), "https://dion.vc/event/kqz-mtr-wpa");
        for not_one in [
            "http://dion.vc/event/kqz-mtr-wpa",
            "https://dion.vc/kqz-mtr-wpa",
            "https://www.dion.vc/event/kqz-mtr-wpa",
            "https://dion.vc.evil/event/kqz-mtr-wpa",
            "https://dion.vc:443/event/kqz-mtr-wpa",
            "https://dion.vc/event/kqz-mtr-wpa?x=1",
            "https://dion.vc/event/kqz/mtr",
            "https://dion.vc/event/abc",
            "https://calls.myteam.mail.ru/join/42mQNvXk7pLr2abcdef",
            "kqz-mtr-wpa",
        ] {
            assert_eq!(link_slug(not_one), None, "{not_one}");
        }
    }

    #[test]
    fn the_answers_read_as_the_table_says() {
        assert_eq!(room_of(&json!({"id": "e1", "status": "active"}), 200), Ok("e1".to_owned()));
        assert!(matches!(room_of(&json!({}), 404), Err(Refusal::RoomGone(_))));
        assert!(matches!(room_of(&json!({"id": "e1", "status": "finished"}), 200), Err(Refusal::RoomGone(_))));
        assert!(matches!(room_of(&json!({}), 429), Err(Refusal::Limited(_))));
        assert!(matches!(room_of(&json!({}), 500), Err(Refusal::Refused(_))));
        assert_eq!(guest_token_of(&json!({"access_token": "g"}), 200), Ok("g".to_owned()));
        assert!(matches!(guest_token_of(&json!({"message": "Запрещено"}), 403), Err(Refusal::Refused(_))));
        assert!(matches!(guest_token_of(&json!({}), 200), Err(Refusal::Refused(_))));
        assert!(matches!(refreshed(&json!({}), 401, &[]), Err(Refusal::SessionLost(_))));
        assert!(matches!(is_account(&json!({"is_authorized": true, "is_guest": true}), 200), Err(Refusal::SessionLost(_))));
        assert_eq!(is_account(&json!({"is_authorized": true, "is_guest": false}), 200), Ok(()));
        assert_eq!(created(&json!({"slug": "s1"}), 201, "s1"), Ok(()));
        assert!(created(&json!({"slug": "s2"}), 201, "s1").is_err());
    }

    #[test]
    fn a_refresh_takes_the_rotated_token_from_its_cookie_first() {
        let cookies = vec!["vc-refresh-token=R2; Path=/; HttpOnly; Secure".to_owned(), "other=1".to_owned()];
        assert_eq!(refreshed(&json!({"access_token": "A2"}), 200, &cookies), Ok(("A2".to_owned(), Some("R2".to_owned()))));
        assert_eq!(
            refreshed(&json!({"access_token": "A2", "refresh_token": "R3"}), 200, &[]),
            Ok(("A2".to_owned(), Some("R3".to_owned())))
        );
        assert_eq!(refreshed(&json!({"access_token": "A2"}), 200, &[]), Ok(("A2".to_owned(), None)));
    }

    #[test]
    fn a_ticket_is_dions_websocket_or_refused() {
        let url = ticket_of(&json!({"url": "wss://sockets-pool.dion.vc/ws?ticket=t1&socket_version=1"}), 200).unwrap();
        assert_eq!(url, "wss://sockets-pool.dion.vc/ws?ticket=t1&socket_version=2.0");
        assert_eq!(ws_host(&url), Some(("sockets-pool.dion.vc", "/ws?ticket=t1&socket_version=2.0")));
        for foreign in ["wss://dion.vc.evil.com/ws", "ws://sockets-pool.dion.vc/ws", "wss://user@x.dion.vc/ws", "wss://x.dion.vc:8443/ws", "https://x.dion.vc/"] {
            assert!(matches!(ticket_of(&json!({"url": foreign}), 200), Err(Refusal::Refused(_))), "{foreign}");
        }
    }

    #[test]
    fn a_join_reads_its_frames_and_its_login() {
        assert!(joined(&json!({"method": "server:notify:main:connected"})).is_none());
        assert!(matches!(joined(&json!({"error": {"code": 1}})), Some(Err(Refusal::Refused(_)))));
        assert!(matches!(joined(&json!({"method": "server:you_kicked"})), Some(Err(Refusal::Refused(_)))));
        let frame = json!({"method": "server:you_joined", "params": {"ice_servers": [
            {"urls": ["stun:x.dion.vc:3478"]},
            {"urls": ["turn:p1-turn-1003.dion.vc:3478", "turn:p1-turn-1003.dion.vc:443?transport=tcp", "turns:x:5349"],
             "username": "1765000000:g1", "credential": "c1"}]}});
        let params = joined(&frame).unwrap().unwrap();
        let (username, credential, urls) = login_of(params).unwrap();
        assert_eq!((username.as_str(), credential.as_str()), ("1765000000:g1", "c1"));
        assert_eq!(urls, vec!["turn:p1-turn-1003.dion.vc:3478", "turn:p1-turn-1003.dion.vc:443?transport=tcp"]);
        assert!(login_of(&json!({"ice_servers": [{"urls": ["stun:x:3478"], "username": "u", "credential": "c"}]})).is_err());
        let ip: std::net::Ipv4Addr = "185.228.50.66".parse().unwrap();
        assert_eq!(with_ip(&urls[0], ip).unwrap(), "turn:185.228.50.66:3478");
        assert_eq!(with_ip(&urls[1], ip).unwrap(), "turn:185.228.50.66:443?transport=tcp");
        assert_eq!(with_ip("turn:host.dion.vc", ip).unwrap(), "turn:185.228.50.66:3478");
    }

    #[test]
    fn an_account_is_pasted_as_a_header_pairs_or_two_bare_values() {
        let access = jwt(json!({"exp": 2_000_000_000u64, "user_id": "u", "sid": "s"}));
        let refresh = jwt(json!({"exp": 2_100_000_000u64, "refresh_id": "r", "sid": "s"}));
        assert_eq!(expiry(&access), Some(2_000_000_000));
        let both = Some((access.clone(), refresh.clone()));
        assert_eq!(cookies_of(&format!("Cookie: a=1; vc-access-token={access}; vc-refresh-token={refresh}; b=2")), both);
        assert_eq!(cookies_of(&format!("vc-refresh-token={refresh}\nvc-access-token=\"{access}\"")), both);
        assert_eq!(cookies_of(&format!("{refresh} {access}")), both);
        assert_eq!(cookies_of(&format!("vc-access-token={access}")), None);
        // card p3-dion-account (D-M7, 2026-12-12): Dion's page names the access JWT vc-authentication-token now
        assert_eq!(cookies_of(&format!("vc-authentication-token={access}; vc-refresh-token={refresh}")), both);
        assert_eq!(cookies_of("remixsid=1; p=2"), None);
    }

    #[test]
    fn a_browser_names_its_chrome_version() {
        let mac = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.6998.135 Safari/537.36";
        assert_eq!(Browser::of(mac).version, "134.0.6998.135");
        assert_eq!(Browser::of("curl/8").version, "131.0.0.0");
        let request = guest_register("e1", "Guest 1a2b3").request(&Browser::of(mac), "req-1");
        assert_eq!(request.page, crate::vk_web::DION);
        let names: Vec<&str> = request.headers.iter().map(|(name, _)| *name).collect();
        assert_eq!(names, ["x-request-id", "d-platform", "d-browser-type", "d-browser-version", "d-device-type", "d-os", "d-os-version"]);
        let with_token = ticket("s1", "g").request(&Browser::of(mac), "req-2");
        assert!(with_token.headers.iter().any(|(name, value)| *name == "authorization" && value == "Bearer g"));
        let get = room_get("kqz-mtr-wpa").request(&Browser::of(mac), "req-3");
        assert_eq!((get.method.as_str(), get.url.as_str()), ("GET", "https://api.dion.vc/conference/v1/events/slug/kqz-mtr-wpa"));
        let refresh = refresh("A", "R");
        assert_eq!(refresh.cookie.as_deref(), Some("vc-access-token=A; vc-authentication-token=A; vc-refresh-token=R"));
    }

    #[tokio::test]
    async fn the_websocket_opens_reads_answers_pings_and_closes() {
        let (mut client, mut server) = tokio::io::duplex(64 * 1024);
        let server_side = tokio::spawn(async move {
            let mut head = Vec::new();
            while !head.ends_with(b"\r\n\r\n") {
                let mut byte = [0u8; 1];
                server.read_exact(&mut byte).await.unwrap();
                head.push(byte[0]);
            }
            let head = String::from_utf8(head).unwrap();
            assert!(head.starts_with("GET /ws?t=1 HTTP/1.1\r\nHost: sockets-pool.dion.vc\r\n"), "{head}");
            assert!(head.contains("Origin: https://dion.vc\r\n") && head.contains("Sec-WebSocket-Key: "));
            assert!(!head.to_ascii_lowercase().contains("extensions"));
            // the answer, its first frame in the same write; then a ping, a text in two fragments, a close
            let mut out = b"HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n".to_vec();
            let first = br#"{"method":"server:notify:main:connected"}"#;
            out.extend_from_slice(&[0x81, first.len() as u8]);
            out.extend_from_slice(first);
            out.extend_from_slice(&[0x89, 2, b'h', b'i']);
            let long = format!(r#"{{"method":"server:you_joined","params":{{"pad":"{}"}}}}"#, "x".repeat(300));
            let (a, b) = long.as_bytes().split_at(100);
            out.extend_from_slice(&[0x01, 100]);
            out.extend_from_slice(a);
            out.push(0x80);
            out.push(126);
            out.extend_from_slice(&(b.len() as u16).to_be_bytes());
            out.extend_from_slice(b);
            server.write_all(&out).await.unwrap();
            // the client's subscription, masked, then its pong
            let mut seen = Vec::new();
            let mut byte = [0u8; 2];
            server.read_exact(&mut byte).await.unwrap();
            seen.push(byte);
            server.write_all(&[0x88, 2, 0x03, 0xE8]).await.unwrap();
            let mut rest = Vec::new();
            let _ = server.read_to_end(&mut rest).await;
            (seen, rest)
        });
        let mut random = counter();
        let mut pending = ws_open(&mut client, "sockets-pool.dion.vc", "/ws?t=1", "UA", &mut random).await.unwrap();
        let first = ws_read(&mut client, &mut pending, &mut random).await.unwrap().unwrap();
        assert!(first.contains("connected"));
        ws_send(&mut client, &subscribe_frame("e1", "s1"), &mut random).await.unwrap();
        let joined_text = ws_read(&mut client, &mut pending, &mut random).await.unwrap().unwrap();
        assert!(joined_text.starts_with(r#"{"method":"server:you_joined""#) && joined_text.len() > 300);
        assert_eq!(ws_read(&mut client, &mut pending, &mut random).await.unwrap(), None, "the server's close");
        ws_close(&mut client, &mut random).await;
        drop(client);
        let (seen, rest) = server_side.await.unwrap();
        assert_eq!(seen[0][0], 0x81, "a text frame, final");
        assert_ne!(seen[0][1] & 0x80, 0, "masked");
        assert!(rest.windows(2).any(|w| w[0] == 0x8A), "the ping answered with a pong");
    }

    #[test]
    fn base64_round_trips() {
        assert_eq!(base64_encode(b"f"), "Zg==");
        assert_eq!(base64_encode(b"fo"), "Zm8=");
        assert_eq!(base64_encode(b"foo"), "Zm9v");
        assert_eq!(base64url_decode("Zm9vYg").unwrap(), b"foob");
        assert_eq!(base64url_decode("-_8").unwrap(), vec![0xfb, 0xff]);
        assert!(base64url_decode("a*b").is_none());
    }
}
