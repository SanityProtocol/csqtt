//! VK's calls as an account makes them, shared by the core («Свой звонок», «По хешам») and the server («С сервера»,
//! plan VK-ACCOUNT-ENTRY §4c.1: one copy of VK's request shapes, never two that drift apart). Only what both read the
//! same way lives here: the request shapes of each step, VK's and OK's answers read by one table (§2.4), and the TURN
//! login an answer carries. How a request is sent, paced and retried stays with its caller: the core's goes through the
//! run's browser profile and the app (a captcha, a stale token), the server's through its own HTTPS client.
#![allow(dead_code)]

use anyhow::{Context, Result, bail};
use serde_json::Value;

pub const VK_API_VERSION: &str = "5.285";
pub const VK_APP_ID: u64 = 6287487;
pub const OK_APPLICATION_KEY: &str = "CGMMEJLGDIHBABABA";
pub const DEFAULT_OK_API: &str = "https://calls.okcdn.ru/fb.do";
pub const PREVIEW_API_VERSION: &str = "5.199";
/// VK's own web token, minted from the account's `login.vk.ru` cookies (M4: lives 900 s, rotates three cookies).
pub const WEB_TOKEN_ENDPOINT: &str = "https://login.vk.ru/?act=web_token";

/// free-turn's rule, read in its `throttle`: between two credential fetches of an account, not between every request.
pub const FETCH_SPACING: std::time::Duration = std::time::Duration::from_millis(400);
pub const LIMIT_PAUSE_FIRST: std::time::Duration = std::time::Duration::from_secs(30);
pub const LIMIT_PAUSE_CAP: std::time::Duration = std::time::Duration::from_secs(300);

/// VK API codes that refuse the account itself (§2.4): 4, 5 (after a renewal), 17, 18, 27, 28.
pub const UNUSABLE_CODES: [i64; 6] = [4, 5, 17, 18, 27, 28];

/// Which API answered: VK's (`api.vk.ru`, its `error` object and its codes) or OK's calls backend (`calls.okcdn.ru`,
/// a top-level `error_code`, codes of its own — OK's 4 is not VK's 4).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Site {
    Vk,
    Ok,
}

/// What one VK or OK answer means (§2.4, one table for every way).
#[derive(Debug, PartialEq, Eq)]
pub enum Answer {
    Ok,
    /// 960, 9005, «anonymous calls are disabled»: VK lets no guest in. Never a dead call.
    GuestClosed(i64, String),
    /// 5, 1116 (VK): the token is stale; ask for a fresh one.
    StaleToken(i64, String),
    /// 4, 17, 18, 27, 28 (VK): the account itself is refused.
    Unusable(i64, String),
    /// 951, 954, 9000–9004, 9006–9999, «call not found», «invalid call join link», `join_link.decode_error`.
    DeadCall(i64, String),
    /// HTTP 429, VK 6 / 9 / 29, «rate limit», «flood», «too many».
    RateLimited(i64, String),
    /// 102, 103 or «session» (OK): the account's calls session has ended; log in again.
    StaleSession(i64, String),
    /// 14 (VK shape): a captcha.
    Captcha,
    Other(i64, String),
}

impl Answer {
    pub fn of(value: &Value, site: Site) -> Self {
        let Some((code, message, vk_shaped)) = api_error(value) else {
            return Self::Ok;
        };
        let lower = message.to_ascii_lowercase();
        if is_guest_entry_closed(code, &message) {
            return Self::GuestClosed(code, message);
        }
        if vk_shaped && code == 14 {
            return Self::Captcha;
        }
        if is_fatal_call_error(code, &message) || lower.contains("join_link.decode_error") {
            return Self::DeadCall(code, message);
        }
        if lower.contains("rate limit") || lower.contains("flood") || lower.contains("too many") {
            return Self::RateLimited(code, message);
        }
        match site {
            Site::Vk => match code {
                5 | 1116 => Self::StaleToken(code, message),
                code if UNUSABLE_CODES.contains(&code) => Self::Unusable(code, message),
                6 | 9 | 29 => Self::RateLimited(code, message),
                _ => Self::Other(code, message),
            },
            Site::Ok if matches!(code, 102 | 103) || lower.contains("session") => Self::StaleSession(code, message),
            Site::Ok => Self::Other(code, message),
        }
    }
}

/// An account's pace (§2.3): ≥ 400 ms between two credential fetches, and VK's rate limit holds every fetch — 30 s,
/// doubling to 5 min while it repeats, back to 30 s after a success. No fetch goes around it.
pub struct Gate {
    turn: tokio::sync::Mutex<()>,
    state: std::sync::Mutex<GateState>,
}

struct GateState {
    next_at: Option<tokio::time::Instant>,
    pause: std::time::Duration,
}

impl Default for Gate {
    fn default() -> Self {
        Self {
            turn: tokio::sync::Mutex::new(()),
            state: std::sync::Mutex::new(GateState { next_at: None, pause: LIMIT_PAUSE_FIRST }),
        }
    }
}

impl Gate {
    /// Waits for the account's turn, then holds the next fetch at least 400 ms off.
    pub async fn pass(&self) {
        let _turn = self.turn.lock().await;
        loop {
            let wait = self.lock().next_at.map(|at| at.saturating_duration_since(tokio::time::Instant::now()));
            match wait {
                Some(wait) if !wait.is_zero() => tokio::time::sleep(wait).await,
                _ => break,
            }
        }
        self.lock().next_at = Some(tokio::time::Instant::now() + FETCH_SPACING);
    }

    /// VK limited the account: every fetch waits out the pause, and the next limit doubles it. Returns the pause.
    pub fn hold(&self) -> std::time::Duration {
        let mut state = self.lock();
        let pause = state.pause;
        let until = tokio::time::Instant::now() + pause;
        state.next_at = Some(state.next_at.map_or(until, |at| at.max(until)));
        state.pause = (pause * 2).min(LIMIT_PAUSE_CAP);
        pause
    }

    /// How long a fetch that came now would wait (a pause, or the 400 ms), those already waiting aside.
    pub fn wait(&self) -> std::time::Duration {
        self.lock().next_at.map_or(std::time::Duration::ZERO, |at| at.saturating_duration_since(tokio::time::Instant::now()))
    }

    pub fn succeeded(&self) {
        self.lock().pause = LIMIT_PAUSE_FIRST;
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, GateState> {
        self.state.lock().unwrap_or_else(|error| error.into_inner())
    }
}

/// The call itself is gone: 951, 954, 9000–9999 but 9005 (VK's «anonymous calls are disabled», the guest refused,
/// not the call ended — [`is_guest_entry_closed`]).
pub fn is_fatal_call_code(code: i64) -> bool {
    code == 951 || code == 954 || ((9000..=9999).contains(&code) && code != 9005)
}

/// VK closed guest entry: 960, 9005 or its text (plan VK-ACCOUNT-ENTRY M1).
pub fn is_guest_entry_closed(code: i64, message: &str) -> bool {
    code == 960 || code == 9005 || message.to_ascii_lowercase().contains("anonymous calls are disabled")
}

pub fn is_fatal_call_error(code: i64, message: &str) -> bool {
    let normalized = message.trim().to_ascii_lowercase();
    is_fatal_call_code(code) || normalized.contains("call not found") || normalized.contains("invalid call join link")
}

/// The code, message and whether it is VK's shape (an `error` object), of an API error in `value`; None: no error.
pub fn api_error(value: &Value) -> Option<(i64, String, bool)> {
    if let Some(error) = value.get("error")
        && error.is_object()
    {
        let code = error
            .get("error_code")
            .or_else(|| error.get("code"))
            .and_then(json_scalar_string)
            .and_then(|code| code.parse::<i64>().ok())
            .unwrap_or(-1);
        let message = error
            .get("error_msg")
            .or_else(|| error.get("message"))
            .and_then(Value::as_str)
            .unwrap_or("API error")
            .to_owned();
        return Some((code, message, true));
    }
    if let Some(error) = value.get("error")
        && !error.is_null()
        && error != false
    {
        return Some((-1, error.to_string(), false));
    }
    let code = value.get("error_code").and_then(json_scalar_string)?;
    if code == "0" {
        return None;
    }
    let message = value.get("error_msg").and_then(Value::as_str).unwrap_or("API error").to_owned();
    Some((code.parse::<i64>().unwrap_or(-1), message, false))
}

fn json_scalar_string(value: &Value) -> Option<String> {
    value
        .as_str()
        .map(str::to_owned)
        .or_else(|| value.as_i64().map(|value| value.to_string()))
        .or_else(|| value.as_u64().map(|value| value.to_string()))
}

pub fn owned(fields: &[(&str, &str)]) -> Vec<(String, String)> {
    fields.iter().map(|(key, value)| ((*key).to_owned(), (*value).to_owned())).collect()
}

/// `application/x-www-form-urlencoded`, as browsers and the `url` crate's `form_urlencoded` write it: letters, digits
/// and `*-._` as they are, a space as `+`, every other byte as `%XX`.
pub fn form(fields: &[(String, String)]) -> String {
    fn push(out: &mut String, text: &str) {
        for &byte in text.as_bytes() {
            match byte {
                b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'*' | b'-' | b'.' | b'_' => out.push(byte as char),
                b' ' => out.push('+'),
                _ => out.push_str(&format!("%{byte:02X}")),
            }
        }
    }
    let mut out = String::new();
    for (index, (key, value)) in fields.iter().enumerate() {
        if index > 0 {
            out.push('&');
        }
        push(&mut out, key);
        out.push('=');
        push(&mut out, value);
    }
    out
}

pub fn required_string<'a>(value: &'a Value, key: &str) -> Result<&'a str> {
    value
        .get(key)
        .and_then(Value::as_str)
        .filter(|value| !value.is_empty())
        .with_context(|| format!("нет поля {key}"))
}

/// The calls backend an answer of `messages.getCallToken` names, only OK's own (`api.ok.ru`, `*.okcdn.ru`) over https
/// on 443, with `/fb.do` as its path: `https://<host>[:443][/ | /fb.do]` and nothing else (no user, query or fragment).
pub fn validated_api_url(value: &str) -> Result<String> {
    let refuse = |host: &str, path: &str| anyhow::anyhow!("небезопасный api_base_url: host={host}, path={path}");
    let Some(rest) = value.trim().strip_prefix("https://") else {
        bail!(refuse("", ""));
    };
    let (authority, path) = match rest.find(['/', '?', '#']) {
        Some(at) => (&rest[..at], &rest[at..]),
        None => (rest, ""),
    };
    let host = authority.to_ascii_lowercase();
    let host = host.strip_suffix(":443").unwrap_or(&host);
    let allowed_host = host == "api.ok.ru" || host == "okcdn.ru" || host.ends_with(".okcdn.ru");
    let clean_host = !host.is_empty() && host.bytes().all(|byte| byte.is_ascii_alphanumeric() || byte == b'.' || byte == b'-');
    if !allowed_host || !clean_host || !matches!(path, "" | "/" | "/fb.do") {
        bail!(refuse(host, path));
    }
    Ok(format!("https://{host}/fb.do"))
}

// ---------------------------------------------------------------- the steps' request shapes

/// `messages.getCallToken` (M5: the web token works, v5.285, client_id 6287487).
pub fn call_token_endpoint() -> String {
    format!("https://api.vk.ru/method/messages.getCallToken?v={VK_API_VERSION}&client_id={VK_APP_ID}")
}

pub fn call_token_fields(token: &str) -> Vec<(String, String)> {
    owned(&[("env", "production"), ("access_token", token)])
}

/// The call token and its calls backend, of a `messages.getCallToken` answer that is Ok.
pub fn call_token_of(value: &Value) -> Result<(String, String)> {
    let response = value.get("response").context("messages.getCallToken: нет response")?;
    let call_token = required_string(response, "token")?.to_owned();
    let api_url = validated_api_url(response.get("api_base_url").and_then(Value::as_str).unwrap_or(DEFAULT_OK_API))?;
    Ok((call_token, api_url))
}

/// `auth.anonymLogin` of OK's calls backend with an account's call token, on `device_id` (M7: one id per install keeps
/// the relay spread; M8: sessions on one id do not end each other).
pub fn anonym_login_fields(call_token: &str, device_id: &str) -> Vec<(String, String)> {
    let session_data =
        serde_json::json!({"auth_token": call_token, "version": 3, "device_id": device_id, "client_version": "1.0.1"})
            .to_string();
    owned(&[
        ("session_data", session_data.as_str()),
        ("device_id", device_id),
        ("verification_supported", "true"),
        ("verification_supported_v", "1"),
        ("client", "test"),
        ("gen_token", "true"),
        ("method", "auth.anonymLogin"),
        ("format", "JSON"),
        ("application_key", OK_APPLICATION_KEY),
    ])
}

/// A method of OK's calls backend on a session: `fields` and the four every call carries.
pub fn ok_method_fields(fields: &[(&str, &str)], method: &str, session_key: &str) -> Vec<(String, String)> {
    let mut all = owned(fields);
    all.extend(owned(&[
        ("method", method),
        ("format", "JSON"),
        ("application_key", OK_APPLICATION_KEY),
        ("session_key", session_key),
    ]));
    all
}

/// `vchat.startConversation`'s fields for an own call with a join link (the core's «Свой звонок», the server's call).
pub fn start_conversation_fields(conversation_id: &str, multiple_devices: bool) -> Vec<(&'static str, String)> {
    let payload = serde_json::json!({
        "is_video": true,
        "with_join_link": true,
        "join_by_link": true,
        "community_user_id": 0,
        "caller_app_id": VK_APP_ID
    })
    .to_string();
    vec![
        ("conversationId", conversation_id.to_owned()),
        ("isVideo", "true".to_owned()),
        ("protocolVersion", if multiple_devices { "6" } else { "5" }.to_owned()),
        ("createJoinLink", "true".to_owned()),
        ("payload", payload),
        ("onlyAdminCanShareMovie", "false".to_owned()),
        ("externalIds", String::new()),
    ]
}

/// `calls.forceFinish` of a call the account made.
pub fn force_finish_endpoint() -> String {
    format!("https://api.vk.ru/method/calls.forceFinish?v={VK_API_VERSION}&client_id={VK_APP_ID}")
}

/// The hash of a `join_link` (its last path part).
pub fn join_hash(value: &str) -> Option<&str> {
    let trimmed = value.trim().trim_end_matches('/');
    if trimmed.is_empty() {
        return None;
    }
    Some(trimmed.rsplit('/').next().unwrap_or(trimmed))
}

/// A call's hash in the form VK gives one.
fn is_hash(text: &str) -> bool {
    (16..=128).contains(&text.len()) && text.bytes().all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_'))
}

/// The hash a VK link names, or the bare hash; None for anything else.
pub fn link_hash(link: &str) -> Option<&str> {
    join_hash(link.split(['?', '#']).next()?).filter(|hash| is_hash(hash))
}

/// The web token of a `login.vk.ru/?act=web_token` answer: the token, its end (unix s) and the account's user id; None
/// when the cookies sign no one in.
pub fn web_token_of(value: &Value) -> Option<(String, u64, String)> {
    if value.get("type").and_then(Value::as_str) != Some("okay") {
        return None;
    }
    let data = value.get("data")?;
    let token = data.get("access_token").and_then(Value::as_str).filter(|token| !token.is_empty())?.to_owned();
    let expires = data.get("expires").and_then(json_scalar_string).and_then(|value| value.parse().ok()).unwrap_or(0);
    let user_id = data.get("user_id").and_then(json_scalar_string).unwrap_or_default();
    Some((token, expires, user_id))
}

// ---------------------------------------------------------------- «Создать ссылку»: the account's own call with a link

/// `messages.getCallPreview` (M9): whether a link's call is there, asked with an account's token; it joins nothing.
pub fn call_preview_endpoint() -> String {
    format!("https://api.vk.ru/method/messages.getCallPreview?v={PREVIEW_API_VERSION}&client_id={VK_APP_ID}")
}

pub fn call_preview_fields(token: &str, hash: &str) -> Vec<(String, String)> {
    let link = format!("https://vk.com/call/join/{hash}");
    owned(&[("access_token", token), ("link", link.as_str())])
}

/// VK's Calls site (calls.vk.ru) as an app of VK's: the web token `calls.start` takes (the ordinary web app's is refused).
pub const CALLS_APP_ID: u64 = 51542479;

pub fn call_start_endpoint() -> String {
    format!("https://api.vk.ru/method/calls.start?v={PREVIEW_API_VERSION}")
}

/// `calls.start` as the Calls site plans a call: in an hour, an hour long, never again. The link works at once, and
/// past the planned end. SEND IT ONCE: each request VK reads makes a call, so a lost answer is not asked again.
pub fn call_start_fields(token: &str, now: u64) -> Vec<(String, String)> {
    let time = (now + 3600).to_string();
    owned(&[
        ("access_token", token),
        ("name", "Созвон"),
        ("time", &time),
        ("duration", "3600"),
        ("recurrence_rule", "never"),
    ])
}

/// Why a press made no link: `why` is the word the app and the panels read, `detail` the log's (never the link or a token).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct NoLink {
    /// `no_answer`, `wait`, `refused`, `account` (VK did not take the account), `confirm` (its owner is to confirm it)
    pub why: &'static str,
    pub detail: String,
}

impl NoLink {
    pub fn new(why: &'static str, detail: impl Into<String>) -> Self {
        Self { why, detail: detail.into() }
    }
}

/// The hash of the call `calls.start` made, out of its answer (`null`: none, or no JSON).
pub fn call_started(status: u16, value: &Value) -> Result<String, NoLink> {
    match status {
        429 => return Err(NoLink::new("wait", "HTTP 429")),
        500.. => return Err(NoLink::new("no_answer", format!("HTTP {status}"))),
        200..=299 => {}
        _ => return Err(NoLink::new("refused", format!("HTTP {status}"))),
    }
    if value.is_null() {
        return Err(NoLink::new("no_answer", "calls.start: ответ не JSON"));
    }
    let (why, code, message) = match Answer::of(value, Site::Vk) {
        Answer::Ok => {
            let link = value.get("response").and_then(|response| response.get("join_link")).and_then(Value::as_str);
            return link
                .and_then(join_hash)
                .filter(|hash| is_hash(hash))
                .map(str::to_owned)
                .ok_or_else(|| NoLink::new("refused", "calls.start: нет join_link"));
        }
        Answer::Captcha => return Err(NoLink::new("refused", "calls.start: VK просит капчу")),
        Answer::RateLimited(code, message) => ("wait", code, message),
        Answer::Unusable(17, message) => ("confirm", 17, message),
        Answer::StaleToken(code, message) | Answer::Unusable(code, message) => ("account", code, message),
        Answer::GuestClosed(code, message)
        | Answer::DeadCall(code, message)
        | Answer::StaleSession(code, message)
        | Answer::Other(code, message) => ("refused", code, message),
    };
    Err(NoLink::new(why, format!("calls.start: {code} {message}")))
}

// ---------------------------------------------------------------- the TURN login an answer carries

/// The TURN server of a params or join answer: its login, its credential and every URL it names (unfiltered).
pub fn turn_server_of(response: &Value, supported: impl Fn(&str) -> bool) -> Result<(&str, &str, Vec<&str>)> {
    let turn = response
        .get("turn_server")
        .or_else(|| response.get("turn_servers").and_then(Value::as_array).and_then(|servers| servers.first()))
        .or_else(|| response.get("iceServers").and_then(Value::as_array).and_then(|servers| servers.first()))
        .context("missing turn_server in response")?;
    let username = turn.get("username").and_then(Value::as_str).context("missing username in turn_server")?;
    let password = turn
        .get("credential")
        .or_else(|| turn.get("password"))
        .and_then(Value::as_str)
        .context("missing credential in turn_server")?;
    // the URLs the caller can use: a list's, else a single `urls`, else `url` (one `urls` it cannot use falls to `url`)
    let one = |key: &str| turn.get(key).and_then(Value::as_str).map(str::trim).filter(|url| supported(url));
    let urls: Vec<&str> = if let Some(list) = turn.get("urls").and_then(Value::as_array) {
        list.iter().filter_map(Value::as_str).map(str::trim).filter(|url| supported(url)).collect()
    } else {
        one("urls").or_else(|| one("url")).into_iter().collect()
    };
    Ok((username, password, urls))
}

/// When a VK TURN login ends (unix s): its username starts with it (M17: `<expiry>:…`, 28,800 s after issue).
pub fn turn_login_expiry(username: &str) -> Option<u64> {
    username.split(':').next()?.parse().ok()
}

/// The relay host of a `turn:` / `turns:` URL (`turn:95.163.34.179:19302?transport=udp` → `95.163.34.179`).
pub fn turn_url_host(url: &str) -> Option<&str> {
    let rest = url.strip_prefix("turns:").or_else(|| url.strip_prefix("turn:"))?;
    let authority = rest.split('?').next()?;
    let host = match authority.rsplit_once(':') {
        Some((host, port)) if port.bytes().all(|byte| byte.is_ascii_digit()) => host,
        _ => authority,
    };
    let host = host.trim_start_matches('[').trim_end_matches(']');
    (!host.is_empty()).then_some(host)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_form_is_written_as_browsers_write_it() {
        let fields = owned(&[("a b", "x&y=z"), ("t", "vk1.a.Q-_*~/é")]);
        assert_eq!(form(&fields), "a+b=x%26y%3Dz&t=vk1.a.Q-_*%7E%2F%C3%A9");
        assert_eq!(form(&[]), "");
    }

    #[test]
    fn the_calls_backend_is_only_oks_own_over_https() {
        for (value, host) in [
            ("https://calls.okcdn.ru", "calls.okcdn.ru"),
            ("https://calls.okcdn.ru/", "calls.okcdn.ru"),
            ("https://calls.okcdn.ru/fb.do", "calls.okcdn.ru"),
            ("https://API.OK.RU:443/fb.do", "api.ok.ru"),
        ] {
            assert_eq!(validated_api_url(value).unwrap(), format!("https://{host}/fb.do"));
        }
        for value in [
            "http://calls.okcdn.ru/fb.do",
            "https://calls.okcdn.ru/other",
            "https://okcdn.ru.example/fb.do",
            "https://calls.ok.ru/fb.do",
            "https://api.ok.ru:8443/fb.do",
            "https://user@api.ok.ru/fb.do",
            "https://api.ok.ru/?next=https://evil.example",
            "https://api.ok.ru/#fragment",
            "https://calls.okcdn.ru./fb.do",
            "https:\\\\api.ok.ru/fb.do",
        ] {
            assert!(validated_api_url(value).is_err(), "{value}");
        }
    }

    #[test]
    fn a_login_says_when_it_ends_and_its_relay_host() {
        assert_eq!(turn_login_expiry("1764889911:a1b2c3"), Some(1764889911));
        assert_eq!(turn_login_expiry("user"), None);
        assert_eq!(turn_url_host("turn:95.163.34.179:19302?transport=udp"), Some("95.163.34.179"));
        assert_eq!(turn_url_host("turns:[2a00:bdc0::1]:443?transport=tcp"), Some("2a00:bdc0::1"));
        assert_eq!(turn_url_host("turn:relay.example"), Some("relay.example"));
        assert_eq!(turn_url_host("stun:1.2.3.4:3478"), None);
    }

    #[test]
    fn a_web_token_answer_is_read_and_a_refusal_is_none() {
        let okay = serde_json::json!({"type": "okay", "data": {"access_token": "vk1.a.x", "expires": 1764889911, "user_id": 12345}});
        assert_eq!(web_token_of(&okay), Some(("vk1.a.x".to_owned(), 1764889911, "12345".to_owned())));
        assert_eq!(web_token_of(&serde_json::json!({"type": "error", "error_info": "unauthorized"})), None);
        assert_eq!(web_token_of(&serde_json::json!({"type": "okay", "data": {"access_token": ""}})), None);
    }

    #[test]
    fn a_planned_call_is_asked_as_the_calls_site_asks_and_its_hash_is_read() {
        assert_eq!(call_start_endpoint(), "https://api.vk.ru/method/calls.start?v=5.199");
        assert_eq!(
            form(&call_start_fields("t", 1_000)),
            "access_token=t&name=%D0%A1%D0%BE%D0%B7%D0%B2%D0%BE%D0%BD&time=4600&duration=3600&recurrence_rule=never"
        );
        let made = serde_json::json!({"response": {"call_id": "x", "join_link": "https://vk.ru/call/join/Vv2Ww3Xx4Yy5Zz6Aa7Bb8-_"}});
        assert_eq!(call_started(200, &made), Ok("Vv2Ww3Xx4Yy5Zz6Aa7Bb8-_".to_owned()));
        for no_link in [serde_json::json!({"response": {}}), serde_json::json!({"response": {"join_link": "https://vk.ru/call/join/a,b"}})] {
            assert_eq!(call_started(200, &no_link).unwrap_err().why, "refused");
        }
    }

    #[test]
    fn each_refusal_of_a_planned_call_has_its_word() {
        let why = |status: u16, value: &Value| call_started(status, value).unwrap_err().why;
        let error = |code: i64| serde_json::json!({"error": {"error_code": code, "error_msg": "m"}});
        assert_eq!([429, 500, 502, 403].map(|status| why(status, &Value::Null)), ["wait", "no_answer", "no_answer", "refused"]);
        assert_eq!(why(200, &Value::Null), "no_answer");
        assert_eq!([6, 9, 29].map(|code| why(200, &error(code))), ["wait"; 3]);
        assert_eq!([4, 5, 18, 27, 28].map(|code| why(200, &error(code))), ["account"; 5]);
        assert_eq!([17, 14, 10, 15].map(|code| why(200, &error(code))), ["confirm", "refused", "refused", "refused"]);
    }

    #[test]
    fn the_turn_server_of_an_answer_is_read_from_each_shape() {
        let one = serde_json::json!({"turn_server": {"username": "u", "credential": "p", "urls": ["turn:1.2.3.4:3478?transport=udp"]}});
        assert_eq!(turn_server_of(&one, |_| true).unwrap(), ("u", "p", vec!["turn:1.2.3.4:3478?transport=udp"]));
        let list = serde_json::json!({"turn_servers": [{"username": "u", "password": "p", "url": "turn:h:1"}]});
        assert_eq!(turn_server_of(&list, |_| true).unwrap(), ("u", "p", vec!["turn:h:1"]));
        assert!(turn_server_of(&serde_json::json!({}), |_| true).is_err());
        // a single `urls` the caller cannot use falls to `url`, as the core's parse always did
        let both = serde_json::json!({"turn_server": {"username": "u", "credential": "p", "urls": "stun:x:1", "url": "turn:y:2"}});
        assert_eq!(turn_server_of(&both, |url| url.starts_with("turn")).unwrap().2, vec!["turn:y:2"]);
    }
}
