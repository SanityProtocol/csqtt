//! VK Teams guests (plan CALL-PROVIDERS §3.1, card p3-teams-guests): a VK Teams (VK WorkSpace) guest — no VK account —
//! gets VK's TURN logins from OK Calls, the backend VK's calls run on (measured 2026-12-08, M-T1–M-T8). Shared by the
//! core («Свой звонок» as a guest) and the server («С сервера» as guests), under `vk_calls.rs`'s rule: one copy of the
//! request shapes, never two that drift apart; how a request is sent, paced and retried stays with its caller.
//!
//! The steps, in order (M-T1): `rapi/auth/guest` → `wim/aim/startSession` → `rapi/okcalls/getAuthToken` (its
//! `apiServer` must be OK's calls backend) → OK's `auth.anonymLogin` (the Teams web client's application key, session
//! data v3 of `SDK_JS` 1.1) → `vchat.startConversation` (protocol 6, a join link), whose answer carries the TURN login
//! itself: 8 h, two relay hosts, ten allocations on each. The creator hangs up at once: the login lives on (M-T2, M-T3).
//!
//! The web client's constants are built in only (plan §3.1, review Round 1): when VK changes one, a step answers with a
//! status that is not 20000, which reads as guests closed — «Авто» goes on with the account, «Без входа» stops.
#![allow(dead_code)]

use crate::vk_calls::{self, Answer, Site};
use serde_json::{Value, json};

/// The Teams web client's API (its v150, four assertCaps — the shapes measured on 2026-12-08).
pub const API: &str = "https://u.myteam.vmailru.net/api/v150/";
/// The only calls backend a guest's call token may name (anton48's guard): any other `apiServer` is refused.
pub const CALLS_SERVER: &str = "https://calls.okcdn.ru";
pub const CALLS_API: &str = "https://calls.okcdn.ru/fb.do";
/// OK's application key of the Teams web client (VK's own is `vk_calls::OK_APPLICATION_KEY`).
pub const APPLICATION_KEY: &str = "CIAPPDKGDIHBABABA";
const K: &str = "ic1zmlWFTdkiTnkL";
const CLIENT_NAME: &str = "webVKTeams";
const LANGUAGE: &str = "en-US";
const SESSION_TIMEOUT: &str = "2592000";
const ASSERT_CAPS: &str = "094613584C7F11D18222444553540000,0946135C4C7F11D18222444553540000,\
0946135b4c7f11d18222444553540000,0946135E4C7F11D18222444553540000";
const EVENTS: &str = "myInfo,presence,buddylist,typing,hist,webrtcMsg";
/// A Teams `status.code` that is not a refusal.
pub const OK_STATUS: i64 = 20000;

/// «No answer» from the guest path (plan §2.2.1, my proposal, said in the card): a request whose three transport tries
/// all failed, or a guest's whole mint past this. Under «Авто» either moves the run to the account.
pub const NO_ANSWER_WITHIN: std::time::Duration = std::time::Duration::from_secs(20);
pub const TRANSPORT_TRIES: usize = 3;

/// One request of the guest path: its URL, its body and how the body is written. Both callers send it the same way, as
/// VK Teams' web page sends it ([`Post::request`], card p3-request-shape-like-web).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Post {
    pub url: String,
    pub body: String,
    pub json: bool,
    pub aimsid: Option<String>,
    /// The page's leaving request (the hang-up): a no-cors POST, as VK Teams' web page sends it (`vk_web::Kind::Leave`).
    pub leaving: bool,
}

impl Post {
    fn json(url: String, value: &Value, aimsid: Option<&str>) -> Self {
        Self { url, body: value.to_string(), json: true, aimsid: aimsid.map(str::to_owned), leaving: false }
    }

    fn form(url: String, fields: &[(&str, &str)]) -> Self {
        Self { url, body: vk_calls::form(&vk_calls::owned(fields)), json: false, aimsid: None, leaving: false }
    }

    /// The request as VK Teams' web page sends it: a script's POST from `vk_web::TEAMS`, JSON or a form, and on
    /// `getAuthToken` the page's own `X-Teams-Aimsid` (with JSON, the reason the browser sends a preflight first).
    pub fn request(&self) -> crate::vk_web::Request {
        let body = if self.json {
            crate::vk_web::Body::Json(self.body.clone())
        } else {
            crate::vk_web::Body::Form(self.body.clone())
        };
        let mut request = crate::vk_web::Request::post(self.url.clone(), crate::vk_web::TEAMS, body);
        if let Some(aimsid) = &self.aimsid {
            request.headers.push(("x-teams-aimsid", aimsid.clone()));
        }
        if self.leaving {
            request.kind = crate::vk_web::Kind::Leave;
        }
        request
    }
}

/// Why the guest path gave no login, read from an answer (a transport failure is the caller's: «no answer»).
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Refusal {
    /// VK lets no guest in — OK's 960 / 9005 / «anonymous calls are disabled», or a Teams status that is not 20000
    /// and does not say it is a limit (plan §3.4, P5: no real refusal has been seen; the live gate reads the first).
    /// An answer missing what a step gives, or an `apiServer` not OK's, reads the same: the path does not work.
    Closed(String),
    /// A rate limit: HTTP 429, or a status / error that says so. The gate's to wait out, never a reason to switch.
    RateLimited(String),
    /// OK's 14 (a captcha) on the guest path: no solver takes this shape (anton48 does not solve it either); the gate
    /// pauses and the stream says «VK просит капчу».
    Captcha,
    /// A join's answer only ([joined], card p3-teams-links): the link itself cannot be joined — its call is gone (VK's
    /// dead-call codes, «call not found», `join_link.decode_error`) or it is not a Teams call (OK's 1114, «Can't join
    /// conversation of type VK from client of type VK_TEAMS», M-T4). The next link is tried; guests are not closed.
    DeadLink(i64, String),
}

impl Refusal {
    fn closed(step: &str, detail: impl std::fmt::Display) -> Self {
        Self::Closed(format!("{step}: {detail}"))
    }
}

fn says_limit(text: &str) -> bool {
    let lower = text.to_ascii_lowercase();
    lower.contains("rate limit") || lower.contains("ratelimit") || lower.contains("flood") || lower.contains("too many")
}

/// A Teams answer's own status (`status.code` of `rapi`, `response.statusCode` of `wim`): Ok, or the refusal it is.
/// `http` is the answer's HTTP status: 429 is a limit whatever the body says.
pub fn teams_status(value: &Value, http: u16, step: &str) -> Result<(), Refusal> {
    if http == 429 {
        return Err(Refusal::RateLimited(format!("{step}: HTTP 429")));
    }
    let (code, reason) = if let Some(status) = value.get("status").filter(|status| status.is_object()) {
        (status.get("code").and_then(Value::as_i64), status.get("reason").and_then(Value::as_str).unwrap_or_default())
    } else if let Some(response) = value.get("response").filter(|response| response.is_object()) {
        // `wim`'s 200 is its OK
        let code = response.get("statusCode").and_then(Value::as_i64).map(|code| if code == 200 { OK_STATUS } else { code });
        (code, response.get("statusText").and_then(Value::as_str).unwrap_or_default())
    } else {
        (None, "")
    };
    match code {
        Some(OK_STATUS) => Ok(()),
        _ if says_limit(reason) => Err(Refusal::RateLimited(format!("{step}: {reason}"))),
        Some(code) => Err(Refusal::closed(step, format!("статус {code} {reason}").trim_end())),
        None => Err(Refusal::closed(step, format!("HTTP {http}, нет статуса"))),
    }
}

/// An answer of OK's calls backend to a guest: Ok, or the refusal it is (OK's own codes, `vk_calls`' table).
pub fn ok_status(value: &Value, http: u16, step: &str) -> Result<(), Refusal> {
    if http == 429 {
        return Err(Refusal::RateLimited(format!("{step}: HTTP 429")));
    }
    match Answer::of(value, Site::Ok) {
        Answer::Ok => Ok(()),
        Answer::RateLimited(code, message) => Err(Refusal::RateLimited(format!("{step}: {code} {message}"))),
        Answer::Other(14, _) | Answer::Captcha => Err(Refusal::Captcha),
        Answer::GuestClosed(code, message)
        | Answer::DeadCall(code, message)
        | Answer::StaleSession(code, message)
        | Answer::StaleToken(code, message)
        | Answer::Unusable(code, message)
        | Answer::Other(code, message) => Err(Refusal::closed(step, format!("{code} {message}"))),
    }
}

fn field<'a>(value: &'a Value, path: &[&str], step: &str) -> Result<&'a str, Refusal> {
    path.iter()
        .try_fold(value, |value, key| value.get(*key))
        .and_then(Value::as_str)
        .filter(|text| !text.is_empty())
        .ok_or_else(|| Refusal::closed(step, format!("нет поля {}", path.join("."))))
}

// ---------------------------------------------------------------- the steps

/// The scope a guest who makes its own call registers with: `calls/` and 12 random hex digits (M-T1).
pub fn own_call_scope(random_hex12: &str) -> String {
    format!("calls/{random_hex12}")
}

/// A guest's shown name: `Guest ` and 5 random hex digits (the measured shape).
pub fn guest_name(random_hex5: &str) -> String {
    format!("Guest {random_hex5}")
}

/// Step 1, `rapi/auth/guest`.
pub fn guest_post(request_id: &str, name: &str, scope: &str) -> Post {
    Post::json(format!("{API}rapi/auth/guest"), &json!({"reqId": request_id, "params": {"name": name, "scopes": [scope]}}), None)
}

/// What step 1 gives: the guest's token, its id (`sn`) and its time (`ts`).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Guest {
    pub token: String,
    pub sn: String,
    pub ts: String,
}

pub fn guest_of(value: &Value, http: u16, now_secs: u64) -> Result<Guest, Refusal> {
    const STEP: &str = "auth/guest";
    teams_status(value, http, STEP)?;
    let results = value.get("results").unwrap_or(&Value::Null);
    let ts = match results.get("ts") {
        Some(Value::Number(number)) => number.to_string(),
        Some(Value::String(text)) if !text.is_empty() => text.clone(),
        _ => now_secs.to_string(),
    };
    Ok(Guest { token: field(results, &["token"], STEP)?.to_owned(), sn: field(results, &["sn"], STEP)?.to_owned(), ts })
}

/// Step 2, `wim/aim/startSession`, on the guest's `device_id` (a fresh one a guest: each guest is its own identity).
pub fn session_post(guest: &Guest, device_id: &str) -> Post {
    Post::form(
        format!("{API}wim/aim/startSession"),
        &[
            ("k", K),
            ("view", "online"),
            ("clientName", CLIENT_NAME),
            ("language", LANGUAGE),
            ("sessionTimeout", SESSION_TIMEOUT),
            ("assertCaps", ASSERT_CAPS),
            ("events", EVENTS),
            ("a", &guest.token),
            ("ts", &guest.ts),
            ("userSn", &guest.sn),
            ("deviceId", device_id),
        ],
    )
}

/// What step 2 gives: the session's `aimsid`.
pub fn aimsid_of(value: &Value, http: u16) -> Result<String, Refusal> {
    const STEP: &str = "startSession";
    teams_status(value, http, STEP)?;
    Ok(field(value, &["response", "data", "aimsid"], STEP)?.to_owned())
}

/// Step 3, `rapi/okcalls/getAuthToken`.
pub fn call_token_post(request_id: &str, aimsid: &str) -> Post {
    Post::json(format!("{API}rapi/okcalls/getAuthToken"), &json!({"reqId": request_id, "aimsid": aimsid}), Some(aimsid))
}

/// What step 3 gives: the call token, for OK's calls backend — whose address the answer names and must be
/// [`CALLS_SERVER`] (with or without a final `/`); any other is refused before anything is sent to it.
pub fn call_token_of(value: &Value, http: u16) -> Result<String, Refusal> {
    const STEP: &str = "getAuthToken";
    teams_status(value, http, STEP)?;
    let results = value.get("results").unwrap_or(&Value::Null);
    let api = results.get("apiServer").and_then(Value::as_str).unwrap_or_default();
    if api.trim_end_matches('/') != CALLS_SERVER {
        return Err(Refusal::closed(STEP, format!("apiServer не OK: {}", api.chars().take(60).collect::<String>())));
    }
    Ok(field(results, &["token"], STEP)?.to_owned())
}

/// Step 4, OK's `auth.anonymLogin` with the guest's call token (session data v3 of the Teams web client's SDK).
pub fn anonym_login_post(call_token: &str, device_id: &str) -> Post {
    let session_data =
        json!({"auth_token": call_token, "device_id": device_id, "version": 3, "client_version": 1.1, "client_type": "SDK_JS"})
            .to_string();
    Post::form(
        CALLS_API.to_owned(),
        &[("method", "auth.anonymLogin"), ("format", "JSON"), ("application_key", APPLICATION_KEY), ("session_data", &session_data)],
    )
}

/// What step 4 gives: the calls session's key.
pub fn session_key_of(value: &Value, http: u16) -> Result<String, Refusal> {
    const STEP: &str = "auth.anonymLogin";
    ok_status(value, http, STEP)?;
    Ok(field(value, &["session_key"], STEP)?.to_owned())
}

/// Step 5, `vchat.startConversation`: the guest's own call, with a join link, protocol 6 (M-T1). `conversation_id` is
/// the caller's (a fresh UUID): a lost answer still knows what to hang up.
pub fn start_post(session_key: &str, call_token: &str, conversation_id: &str) -> Post {
    Post::form(
        CALLS_API.to_owned(),
        &[
            ("method", "vchat.startConversation"),
            ("format", "JSON"),
            ("application_key", APPLICATION_KEY),
            ("session_key", session_key),
            ("anonymToken", call_token),
            ("conversationId", conversation_id),
            ("isVideo", "false"),
            ("protocolVersion", "6"),
            ("createJoinLink", "true"),
        ],
    )
}

/// What step 5 gives: its answer, Ok (the TURN login is `vk_calls::turn_server_of` of it).
pub fn started(value: &Value, http: u16) -> Result<(), Refusal> {
    ok_status(value, http, "vchat.startConversation")
}

/// The conversation to hang up after step 5: the one the answer names, else the one the client sent.
pub fn conversation_of<'a>(value: &'a Value, sent: &'a str) -> &'a str {
    value.get("id").and_then(Value::as_str).filter(|id| !id.is_empty()).unwrap_or(sent)
}

/// `vchat.hangupConversation`: a creator leaves its call at once (the login lives on, M-T2, M-T3).
pub fn hangup_post(session_key: &str, conversation_id: &str) -> Post {
    let mut post = Post::form(
        CALLS_API.to_owned(),
        &[
            ("method", "vchat.hangupConversation"),
            ("format", "JSON"),
            ("application_key", APPLICATION_KEY),
            ("conversationId", conversation_id),
            ("session_key", session_key),
            ("reason", "HUNGUP"),
        ],
    );
    // the web page leaves its call with a no-cors POST (real Chrome A134's hang-up)
    post.leaving = true;
    post
}

/// `vchat.joinConversationByLink` of a Teams link's code (anton48's capabilities 253F; the guest registered with
/// [join_scope]). Its answer carries the login (`turn_server`) and the conversation's `id`, hung up at once. A Teams guest
/// cannot join a VK call (M-T4, `1114`): [joined].
pub fn join_post(session_key: &str, call_token: &str, code: &str) -> Post {
    Post::form(
        CALLS_API.to_owned(),
        &[
            ("method", "vchat.joinConversationByLink"),
            ("format", "JSON"),
            ("application_key", APPLICATION_KEY),
            ("joinLink", code),
            ("session_key", session_key),
            ("anonymToken", call_token),
            ("isVideo", "false"),
            ("protocolVersion", "6"),
            ("capabilities", "253F"),
        ],
    )
}

// ---------------------------------------------------------------- Teams links (card p3-teams-links)

/// The host of a VK Teams (VK WorkSpace) call link: what makes a link that kind, here and in the app (anton48's rule).
pub const LINK_HOST: &str = "calls.myteam.mail.ru";

/// The code of a VK Teams call link, or None for anything else: `https://calls.myteam.mail.ru/join/<code>` — https, the
/// host as written (any case, no `www.`), no user, port, query or fragment, a code of 16–128 characters of
/// `A–Z a–z 0–9 - _` (anton48 `CallListLink.callLink`, the same rule). The one Rust copy: the core and the server ask
/// it; a link is always carried WHOLE, never as its code, which would read as a VK hash.
pub fn link_code(link: &str) -> Option<&str> {
    let link = link.trim();
    let scheme = link.get(..8)?;
    if !scheme.eq_ignore_ascii_case("https://") {
        return None;
    }
    let rest = &link[8..];
    let (host, path) = rest.split_at(rest.find('/')?);
    if !host.eq_ignore_ascii_case(LINK_HOST) {
        return None;
    }
    let code = path.strip_prefix("/join/")?;
    let token = |byte: u8| byte.is_ascii_alphanumeric() || byte == b'-' || byte == b'_';
    ((16..=128).contains(&code.len()) && code.bytes().all(token)).then_some(code)
}

/// The link of a code a Teams call's creation answered (its `join_link`, M-T1: a code, not a URL).
pub fn link_of(code: &str) -> String {
    format!("https://{LINK_HOST}/join/{code}")
}

/// The scope a guest who joins a link registers with: `calls/` and the link's code (the measured shape; anton48's).
pub fn join_scope(code: &str) -> String {
    format!("calls/{code}")
}

/// What a join (`vchat.joinConversationByLink`) answered: Ok, or the refusal it is. The link's own trouble — a dead call
/// or OK's 1114 — is [`Refusal::DeadLink`]: on this step it is the link's, never guests closed (which would move «Авто»
/// to the account, or stop «Без входа», while the next link works). Everything else as [ok_status].
pub fn joined(value: &Value, http: u16) -> Result<(), Refusal> {
    const STEP: &str = "vchat.joinConversationByLink";
    if http == 429 {
        return Err(Refusal::RateLimited(format!("{STEP}: HTTP 429")));
    }
    match Answer::of(value, Site::Ok) {
        Answer::DeadCall(code, message) => Err(Refusal::DeadLink(code, message)),
        Answer::Other(1114, message) => Err(Refusal::DeadLink(1114, message)),
        _ => ok_status(value, http, STEP),
    }
}

/// A login's relay hosts, each once, in the order the login names them (a Teams login names two, M-T1).
pub fn hosts_in_order<'a>(urls: impl IntoIterator<Item = &'a str>) -> Vec<&'a str> {
    let mut hosts: Vec<&str> = Vec::new();
    for host in urls.into_iter().filter_map(vk_calls::turn_url_host) {
        if !hosts.contains(&host) {
            hosts.push(host);
        }
    }
    hosts
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;

    fn decoded(post: &Post) -> std::collections::HashMap<String, String> {
        post.body
            .split('&')
            .filter_map(|pair| pair.split_once('='))
            .map(|(key, value)| {
                let unescape = |text: &str| {
                    let bytes = text.replace('+', " ").into_bytes();
                    let mut out = Vec::new();
                    let mut index = 0;
                    while index < bytes.len() {
                        if bytes[index] == b'%' && index + 2 < bytes.len() {
                            out.push(u8::from_str_radix(std::str::from_utf8(&bytes[index + 1..index + 3]).unwrap(), 16).unwrap());
                            index += 3;
                        } else {
                            out.push(bytes[index]);
                            index += 1;
                        }
                    }
                    String::from_utf8(out).unwrap()
                };
                (unescape(key), unescape(value))
            })
            .collect()
    }

    #[test]
    fn the_steps_are_the_measured_shapes() {
        let guest = guest_post("r1", "Guest 1a2b3", "calls/0123456789ab");
        assert_eq!(guest.url, "https://u.myteam.vmailru.net/api/v150/rapi/auth/guest");
        assert!(guest.json && guest.aimsid.is_none());
        let body: Value = serde_json::from_str(&guest.body).unwrap();
        assert_eq!(body, json!({"reqId": "r1", "params": {"name": "Guest 1a2b3", "scopes": ["calls/0123456789ab"]}}));

        let session = session_post(&Guest { token: "gt".into(), sn: "sn1".into(), ts: "1765000000".into() }, "dev1");
        assert_eq!(session.url, "https://u.myteam.vmailru.net/api/v150/wim/aim/startSession");
        let fields = decoded(&session);
        assert_eq!(fields["k"], "ic1zmlWFTdkiTnkL");
        assert_eq!(fields["clientName"], "webVKTeams");
        assert_eq!(fields["assertCaps"].split(',').count(), 4);
        assert_eq!((fields["a"].as_str(), fields["userSn"].as_str(), fields["ts"].as_str()), ("gt", "sn1", "1765000000"));
        assert_eq!(fields["deviceId"], "dev1");

        let token = call_token_post("r2", "aim1");
        assert_eq!(token.url, "https://u.myteam.vmailru.net/api/v150/rapi/okcalls/getAuthToken");
        let request = token.request();
        assert_eq!(request.headers, vec![("x-teams-aimsid", "aim1".to_owned())]);
        assert_eq!((request.page, request.body), (crate::vk_web::TEAMS, crate::vk_web::Body::Json(token.body.clone())));

        let login = decoded(&anonym_login_post("ct", "dev1"));
        assert_eq!(login["application_key"], "CIAPPDKGDIHBABABA");
        let data: Value = serde_json::from_str(&login["session_data"]).unwrap();
        assert_eq!(data, json!({"auth_token": "ct", "device_id": "dev1", "version": 3, "client_version": 1.1, "client_type": "SDK_JS"}));

        let start = decoded(&start_post("sk", "ct", "c-1"));
        assert_eq!(
            (start["method"].as_str(), start["protocolVersion"].as_str(), start["createJoinLink"].as_str(), start["anonymToken"].as_str()),
            ("vchat.startConversation", "6", "true", "ct")
        );
        assert_eq!(start["conversationId"], "c-1");
        assert_eq!(hangup_post("sk", "c-1").request().kind, crate::vk_web::Kind::Leave);
        assert_eq!(start_post("sk", "ct", "c-1").request().kind, crate::vk_web::Kind::Fetch);
        let hangup = decoded(&hangup_post("sk", "c-1"));
        assert_eq!((hangup["method"].as_str(), hangup["conversationId"].as_str(), hangup["reason"].as_str()), ("vchat.hangupConversation", "c-1", "HUNGUP"));
        let join = decoded(&join_post("sk", "ct", "code56"));
        assert_eq!((join["joinLink"].as_str(), join["capabilities"].as_str()), ("code56", "253F"));
        assert!(matches!(start_post("sk", "ct", "c").request().body, crate::vk_web::Body::Form(_)));
    }

    #[test]
    fn a_call_token_for_another_backend_is_refused() {
        let ok = json!({"status": {"code": 20000}, "results": {"token": "ct", "apiServer": "https://calls.okcdn.ru"}});
        assert_eq!(call_token_of(&ok, 200).unwrap(), "ct");
        let slash = json!({"status": {"code": 20000}, "results": {"token": "ct", "apiServer": "https://calls.okcdn.ru/"}});
        assert_eq!(call_token_of(&slash, 200).unwrap(), "ct");
        for api in ["https://evil.example", "http://calls.okcdn.ru", "https://calls.okcdn.ru.evil.example", "https://calls.okcdn.ru/x", ""] {
            let other = json!({"status": {"code": 20000}, "results": {"token": "ct", "apiServer": api}});
            assert!(matches!(call_token_of(&other, 200), Err(Refusal::Closed(_))), "{api}");
        }
    }

    #[test]
    fn the_teams_answer_table() {
        assert_eq!(teams_status(&json!({"status": {"code": 20000}}), 200, "s"), Ok(()));
        assert_eq!(teams_status(&json!({"response": {"statusCode": 200}}), 200, "s"), Ok(()));
        assert!(matches!(teams_status(&json!({"status": {"code": 40000, "reason": "forbidden"}}), 200, "s"), Err(Refusal::Closed(_))));
        assert!(matches!(teams_status(&json!({"response": {"statusCode": 401, "statusText": "x"}}), 200, "s"), Err(Refusal::Closed(_))));
        assert!(matches!(teams_status(&json!({"status": {"code": 40100, "reason": "Rate limit exceeded"}}), 200, "s"), Err(Refusal::RateLimited(_))));
        assert!(matches!(teams_status(&json!({"status": {"code": 20000}}), 429, "s"), Err(Refusal::RateLimited(_))));
        assert!(matches!(teams_status(&json!({}), 200, "s"), Err(Refusal::Closed(_))));
        // OK's backend: VK's closed-guest codes, its limit, its 14
        assert!(matches!(ok_status(&json!({"error_code": 960, "error_msg": "x"}), 200, "s"), Err(Refusal::Closed(_))));
        assert!(matches!(ok_status(&json!({"error_code": 1, "error_msg": "anonymous calls are disabled"}), 200, "s"), Err(Refusal::Closed(_))));
        assert!(matches!(ok_status(&json!({"error_code": 9, "error_msg": "flood control"}), 200, "s"), Err(Refusal::RateLimited(_))));
        assert_eq!(ok_status(&json!({"error_code": 14, "error_msg": "captcha needed"}), 200, "s"), Err(Refusal::Captcha));
        assert_eq!(ok_status(&json!({"session_key": "k"}), 200, "s"), Ok(()));
        // a step's answer missing what it gives
        assert!(matches!(guest_of(&json!({"status": {"code": 20000}, "results": {"sn": "x"}}), 200, 1), Err(Refusal::Closed(_))));
        assert_eq!(
            guest_of(&json!({"status": {"code": 20000}, "results": {"token": "t", "sn": "s", "ts": 1765}}), 200, 1).unwrap(),
            Guest { token: "t".into(), sn: "s".into(), ts: "1765".into() }
        );
        assert_eq!(guest_of(&json!({"status": {"code": 20000}, "results": {"token": "t", "sn": "s"}}), 200, 99).unwrap().ts, "99");
        assert!(matches!(aimsid_of(&json!({"response": {"statusCode": 200, "data": {}}}), 200), Err(Refusal::Closed(_))));
    }

    #[test]
    fn a_teams_link_is_told_by_its_host_and_kept_whole() {
        let code = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789-_AbCdEfGhIjKlMnOpQr";
        let link = link_of(code);
        assert_eq!(link, format!("https://calls.myteam.mail.ru/join/{code}"));
        assert_eq!(link_code(&link), Some(code));
        assert_eq!(link_code(&format!("  HTTPS://Calls.MyTeam.Mail.Ru/join/{code} ")), Some(code));
        for other in [
            format!("http://calls.myteam.mail.ru/join/{code}"),
            format!("https://www.calls.myteam.mail.ru/join/{code}"),
            format!("https://calls.myteam.mail.ru:443/join/{code}"),
            format!("https://user@calls.myteam.mail.ru/join/{code}"),
            format!("https://calls.myteam.mail.ru/join/{code}?x=1"),
            format!("https://calls.myteam.mail.ru/join/{code}#x"),
            format!("https://calls.myteam.mail.ru/join/{code}/"),
            format!("https://calls.myteam.mail.ru/call/join/{code}"),
            "https://calls.myteam.mail.ru/join/short".to_owned(),
            format!("https://calls.myteam.mail.ru/join/{}", "a".repeat(129)),
            "https://calls.myteam.mail.ru/join/abcdefghijklmnop%20".to_owned(),
            format!("https://vk.com/call/join/{code}"),
            code.to_owned(),
            String::new(),
        ] {
            assert_eq!(link_code(&other), None, "{other}");
        }
        assert_eq!(link_code(&format!("https://calls.myteam.mail.ru/join/{}", "a".repeat(128))).map(str::len), Some(128));
        assert_eq!(join_scope("c0de"), "calls/c0de");
    }

    #[test]
    fn a_joins_answer_tells_a_dead_link_from_guests_closed() {
        let dead = |value: Value| matches!(joined(&value, 200), Err(Refusal::DeadLink(..)));
        // M-T4's two measured refusals (teams/run3.log)
        assert!(dead(json!({"error_code": 1114, "error_msg": "VCHAT_DETAILED_ERROR : <...> Can't join conversation of type VK from client of type VK_TEAMS"})));
        assert!(dead(json!({"error_code": 1114, "error_msg": "VCHAT_DETAILED_ERROR : join_link.decode_error"})));
        assert!(dead(json!({"error_code": 1107, "error_msg": "EXTERNAL_API_ERROR : 9000:Call not found"})));
        assert!(dead(json!({"error_code": 951, "error_msg": "x"})));
        // guests closed, a limit and a captcha stay what they are
        assert!(matches!(joined(&json!({"error_code": 9005, "error_msg": "x"}), 200), Err(Refusal::Closed(_))));
        assert!(matches!(joined(&json!({"error_code": 9, "error_msg": "flood control"}), 200), Err(Refusal::RateLimited(_))));
        assert!(matches!(joined(&json!({}), 429), Err(Refusal::RateLimited(_))));
        assert_eq!(joined(&json!({"error_code": 14, "error_msg": "captcha"}), 200), Err(Refusal::Captcha));
        assert!(matches!(joined(&json!({"error_code": 2, "error_msg": "x"}), 200), Err(Refusal::Closed(_))));
        assert_eq!(joined(&json!({"id": "c", "turn_server": {}}), 200), Ok(()));
        // the other steps still read a dead call as their own trouble (card A's table, unchanged)
        assert!(matches!(ok_status(&json!({"error_code": 951, "error_msg": "x"}), 200, "s"), Err(Refusal::Closed(_))));
    }

    #[test]
    fn a_lost_answer_hangs_up_the_sent_id_and_hosts_keep_their_order() {
        assert_eq!(conversation_of(&json!({"id": "answered"}), "sent"), "answered");
        assert_eq!(conversation_of(&json!({}), "sent"), "sent");
        assert_eq!(conversation_of(&json!({"id": ""}), "sent"), "sent");
        assert_eq!(
            hosts_in_order(["turn:95.163.34.156:19302", "turn:95.163.34.150:19302", "turn:95.163.34.156:443?transport=tcp"]),
            vec!["95.163.34.156", "95.163.34.150"]
        );
    }
}
