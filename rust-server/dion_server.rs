//! The server's Dion (plan CALL-PROVIDERS §15.4, card p3-dion; the operator's D28–D38): Dion is the second provider of
//! «С сервера» and «По ссылкам». The server's Dion ACCOUNT makes one permanent room; the server's GUESTS of that room take
//! the TURN logins it hands out — 12 h, one relay host, ≥ 120 allocations on it (D-M2, D-M4) — and close their websocket
//! at once (D-M3). Whichever provider is the main one, the other is the reserve (D37), taken per login when the main gives
//! none for any reason but its own gate (D30).
//!
//! - **The account** (S1): its two cookies, `vc-access-token` and `vc-refresh-token`, sealed with AES-256-GCM under the
//!   server's one key file, beside the store and never in it — the panel's export cannot carry it. Kept: the two tokens
//!   and `refused`. The refresh token ROTATES on every refresh: a refresh request is sent once, with no retry inside it (a
//!   lost answer may have rotated it — the next need sends the kept token again, the one way back), one at a time, only when the access token has < 1 h left at a need, or the refresh token < 7 days
//!   (the keep-alive, whenever an account is set); the new pair is kept in memory at once (the old one may be spent) and
//!   written before the new access token is used — a failed write is said and written again at the next pass. A crash
//!   between Dion's answer and the write strands the session: the owner gives it again (the stated limit).
//! - **The room** (S2): a REGULAR room, made by the keeper (`teams_links::keeper`), kept in the store's `meta` row
//!   `dion_room` (its slug). A login reads the room by its slug: 404 or a status not `active` is the room gone.
//! - **A login** (S4): one guest of the room, through Dion's own gate (≥ 400 ms, a 429 pauses), 20 s at most; its relay
//!   named by address (the host resolved here), so a phone takes it as it takes every VK login.

use crate::dion::{self, Refusal};
use crate::turn_logins::{KIND_DION, Login};
use crate::vk_calls::Gate;
use crate::vk_http::{Http, Reply};
use crate::vk_server::{Store, now_secs, uuid_v4};
use anyhow::{Context, Result, bail};
use serde::{Deserialize, Serialize};
use std::sync::{Arc, Mutex as StdMutex};

pub(crate) const SEALED_FILE: &str = "dion-account.sealed";
pub(crate) const AAD: &[u8] = b"csqtt dion account";
/// A login is handed out until Dion's own end less this (VK's margin).
const END_MARGIN_SECS: u64 = 30 * 60;
/// A login whose username names no end lives this long (D-M2: 12.00 h).
const LOGIN_LIFE_SECS: u64 = 12 * 3600;
/// The access token is refreshed at a need when it has less than this left.
const ACCESS_BELOW_SECS: u64 = 3600;
/// The keep-alive: the refresh token is renewed when it has less than this left (it lives 30 days: one refresh in ~23).
const KEEP_ALIVE_BELOW_SECS: u64 = 7 * 24 * 3600;
/// A guest that got no answer is not tried again for this long while the reserve can make the login (card A's F5).
const REST_AFTER_NO_ANSWER_SECS: u64 = 5 * 60;

/// The server's Dion account as it is kept (sealed).
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct Account {
    pub access: String,
    pub refresh: String,
    /// Why the session ended (a refresh refused, not an account); empty while it works.
    #[serde(default)]
    pub refused: String,
}

/// The account as the panel and the owner's app read it (`GET /api/dion-account`): never a token.
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct Status {
    /// `none`, `ok` or `broken`.
    pub state: &'static str,
    /// `ok` while Dion lets the server's guests in (or none was tried yet), `closed` since one was refused.
    pub guests: &'static str,
    /// When a guest last joined the server's room (unix s), since the server started.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub checked: Option<u64>,
    /// The rotated session is kept in memory only: its write failed (it is tried again every hour).
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub unwritten: bool,
}

/// Why Dion gave nothing.
#[derive(Debug)]
pub enum Fail {
    Refused(Refusal),
    NoAnswer(String),
    /// No answer to a room's creation, which is sent once: the room may exist (card p3-keeper-again)
    Lost(String),
}

impl std::fmt::Display for Fail {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Refused(refusal) => write!(formatter, "{refusal}"),
            Self::NoAnswer(detail) | Self::Lost(detail) => write!(formatter, "Dion не отвечает ({detail})"),
        }
    }
}

impl Fail {
    /// The reason as one word, for whoever words it himself (the swg panel's `made_link`, csqttPanel's button).
    pub fn why(&self) -> &'static str {
        match self {
            Self::NoAnswer(_) | Self::Lost(_) => "no_answer",
            Self::Refused(Refusal::Limited(_)) => "wait",
            Self::Refused(Refusal::SessionLost(_)) => "sign_in",
            Self::Refused(_) => "refused",
        }
    }
}

impl From<Refusal> for Fail {
    fn from(refusal: Refusal) -> Self {
        Self::Refused(refusal)
    }
}

pub struct Dion {
    store: Store,
    http: Arc<dyn Http>,
    account: StdMutex<Option<Account>>,
    /// One refresh at a time (the refresh token rotates)
    refreshing: tokio::sync::Mutex<()>,
    /// One hand at a time on the server's room (the store's `dion_room`): the keeper's look, the owner's «Новая комната Dion»
    pub(crate) rooms: tokio::sync::Mutex<()>,
    unwritten: StdMutex<bool>,
    gate: Gate,
    /// When Dion last refused one of the server's guests (None: guests work, or none was tried)
    guests_closed: StdMutex<Option<u64>>,
    unanswered_until: StdMutex<u64>,
    /// The room a guest last joined and when
    checked: StdMutex<Option<(String, u64)>>,
}

impl Dion {
    pub fn new(store: Store, http: Arc<dyn Http>) -> Self {
        let account = match store.load_sealed(SEALED_FILE, AAD) {
            Ok(Some(plain)) => serde_json::from_slice::<Account>(&plain)
                .map_err(|error| eprintln!("[DION SERVER] Аккаунт Dion сервера не читается: {error}"))
                .ok(),
            Ok(None) => None,
            Err(error) => {
                eprintln!("[DION SERVER] Аккаунт Dion сервера не прочитан: {error:#}");
                None
            }
        };
        Self {
            store,
            http,
            account: StdMutex::new(account),
            refreshing: tokio::sync::Mutex::new(()),
            rooms: tokio::sync::Mutex::new(()),
            unwritten: StdMutex::new(false),
            gate: Gate::default(),
            guests_closed: StdMutex::new(None),
            unanswered_until: StdMutex::new(0),
            checked: StdMutex::new(None),
        }
    }

    fn account(&self) -> Option<Account> {
        crate::lock_unpoison(&self.account).clone()
    }

    /// An account is set and its session has not ended: the server can make a room.
    pub fn works(&self) -> bool {
        self.account().is_some_and(|account| account.refused.is_empty())
    }

    pub fn status(&self) -> Status {
        let state = match self.account() {
            None => "none",
            Some(account) if account.refused.is_empty() => "ok",
            Some(_) => "broken",
        };
        Status {
            state,
            guests: if crate::lock_unpoison(&self.guests_closed).is_some() { "closed" } else { "ok" },
            checked: crate::lock_unpoison(&self.checked).as_ref().map(|(_, at)| *at),
            unwritten: *crate::lock_unpoison(&self.unwritten),
        }
    }

    /// When a guest last joined `slug` (since the server started).
    pub fn checked_at(&self, slug: &str) -> Option<u64> {
        crate::lock_unpoison(&self.checked).as_ref().filter(|(room, _)| room == slug).map(|(_, at)| *at)
    }

    /// Whether a guest got no answer within the last [REST_AFTER_NO_ANSWER_SECS]: the server's mint skips Dion meanwhile
    /// while the reserve can make the login.
    pub fn resting(&self) -> bool {
        now_secs() < *crate::lock_unpoison(&self.unanswered_until)
    }

    /// The account the owner pastes (D29: its two cookies): checked with Dion — refreshed first when its access token has
    /// under an hour left, then `whoami` must be an account — and kept sealed in place of any other.
    pub async fn give(&self, given: &str) -> Result<Status> {
        let (access, refresh) = dion::cookies_of(given).context("Нужны cookie vc-authentication-token (или vc-access-token) и vc-refresh-token входа в Dion")?;
        let _one = self.refreshing.lock().await;
        let mut account = Account { access, refresh, refused: String::new() };
        if left(&account.refresh) == 0 {
            bail!("Вход Dion закончился: войдите заново");
        }
        if left(&account.access) < ACCESS_BELOW_SECS {
            account = self.rotate(&account, false).await.map_err(|fail| anyhow::anyhow!("{fail}"))?;
        }
        let reply = self.call_once(&dion::whoami(&account.access)).await.map_err(|fail| anyhow::anyhow!("{fail}"))?;
        dion::is_account(&reply.body, reply.status).map_err(|refusal| anyhow::anyhow!("{refusal}"))?;
        self.store.save_sealed(SEALED_FILE, AAD, &serde_json::to_vec(&account)?)?;
        *crate::lock_unpoison(&self.unwritten) = false;
        *crate::lock_unpoison(&self.account) = Some(account);
        crate::lock_unpoison(&self.guests_closed).take();
        eprintln!("[DION SERVER] Аккаунт Dion сервера задан");
        Ok(self.status())
    }

    /// «Убрать»: the account leaves the server; its room stays (guests need no account) and logins handed out live on.
    pub async fn remove(&self) -> Result<Status> {
        let _one = self.refreshing.lock().await;
        self.store.remove_file(SEALED_FILE)?;
        *crate::lock_unpoison(&self.account) = None;
        *crate::lock_unpoison(&self.unwritten) = false;
        eprintln!("[DION SERVER] Аккаунт Dion сервера убран");
        Ok(self.status())
    }

    /// The refresh (the caller holds `refreshing`): sent once; the rotated pair kept in memory at once, then written —
    /// before its access token is used. A refused refresh ends the session (`refused`), when the account is the one kept
    /// (`kept`); `give`'s check of a pasted one keeps nothing.
    async fn rotate(&self, current: &Account, kept: bool) -> Result<Account, Fail> {
        let reply = self.call_once(&dion::refresh(&current.access, &current.refresh)).await?;
        let (access, rotated) = match dion::refreshed(&reply.body, reply.status, &reply.set_cookies) {
            Ok(tokens) => tokens,
            Err(Refusal::SessionLost(why)) => {
                if kept {
                    self.refuse(why.clone());
                }
                return Err(Fail::Refused(Refusal::SessionLost(why)));
            }
            Err(other) => return Err(Fail::Refused(other)),
        };
        let next = Account { access, refresh: rotated.unwrap_or_else(|| current.refresh.clone()), refused: String::new() };
        if kept {
            *crate::lock_unpoison(&self.account) = Some(next.clone());
            self.write(&next);
            eprintln!("[DION SERVER] Вход Dion обновлён");
        }
        Ok(next)
    }

    fn write(&self, account: &Account) {
        let written = serde_json::to_vec(account).map_err(anyhow::Error::from).and_then(|plain| self.store.save_sealed(SEALED_FILE, AAD, &plain));
        let mut unwritten = crate::lock_unpoison(&self.unwritten);
        match written {
            Ok(()) => *unwritten = false,
            Err(error) => {
                *unwritten = true;
                eprintln!("[DION SERVER] Новый вход Dion не записан на диск ({error:#}): он в памяти, запись снова через час");
            }
        }
    }

    fn refuse(&self, why: String) {
        let mut held = crate::lock_unpoison(&self.account);
        if let Some(account) = held.as_mut()
            && account.refused.is_empty()
        {
            account.refused = why;
            let account = account.clone();
            drop(held);
            self.write(&account);
            eprintln!("[DION SERVER] Вход Dion сервера закончился: войдите заново ({})", account.refused);
        }
    }

    /// The access token for an account's request, refreshed first when it has under an hour left.
    async fn access(&self) -> Result<String, Fail> {
        let _one = self.refreshing.lock().await;
        let account = self
            .account()
            .filter(|account| account.refused.is_empty())
            .ok_or_else(|| Fail::Refused(Refusal::SessionLost("нет аккаунта Dion сервера".to_owned())))?;
        if left(&account.access) >= ACCESS_BELOW_SECS {
            return Ok(account.access);
        }
        Ok(self.rotate(&account, true).await?.access)
    }

    /// The keeper's hourly care of the account: a write that failed is tried again, and the refresh token is renewed
    /// when it has under 7 days left — so an account given ahead of its use never dies of age.
    pub async fn keep_alive(&self) {
        let _one = self.refreshing.lock().await;
        let Some(account) = self.account() else { return };
        if *crate::lock_unpoison(&self.unwritten) {
            self.write(&account);
        }
        if account.refused.is_empty()
            && left(&account.refresh) < KEEP_ALIVE_BELOW_SECS
            && let Err(fail) = self.rotate(&account, true).await
        {
            eprintln!("[DION SERVER] Вход Dion не обновлён: {fail}");
        }
    }

    /// A new regular room (whoever keeps it as the server's holds [Self::rooms]): a generated slug, then the room on it. The creation is
    /// sent once, with no retry inside it (VBridge's rule too); a lost answer leaves that room unknown, and the next pass
    /// makes another — one more empty room in the account's list (the review's F12, rare: the request reached Dion).
    pub async fn room_made(&self) -> Result<String, Fail> {
        let access = self.access().await?;
        let reply = self.call(&dion::slug_generate(&access)).await?;
        let slug = dion::slug_of(&reply.body, reply.status)?;
        let reply = self.call_once(&dion::room_create(&slug, &access)).await.map_err(|fail| match fail {
            Fail::NoAnswer(detail) => Fail::Lost(detail),
            fail => fail,
        })?;
        dion::created(&reply.body, reply.status, &slug)?;
        eprintln!("[DION SERVER] Комната Dion сервера создана");
        Ok(slug)
    }

    /// One login of the room `slug` (S4): a guest, through Dion's gate, 20 s at most. What it learned of Dion's guests is
    /// kept for the panel: a refusal closes them, a login opens them again; no answer rests the path 5 min.
    pub async fn login(&self, slug: &str) -> Result<Login, Fail> {
        self.gate.pass().await;
        let result = match tokio::time::timeout(dion::NO_ANSWER_WITHIN, self.join(slug)).await {
            Ok(result) => result,
            Err(_) => Err(Fail::NoAnswer(format!("гость не получен за {} с", dion::NO_ANSWER_WITHIN.as_secs()))),
        };
        match &result {
            Ok(_) => {
                self.gate.succeeded();
                if crate::lock_unpoison(&self.guests_closed).take().is_some() {
                    eprintln!("[DION SERVER] Dion снова пускает гостей");
                }
                *crate::lock_unpoison(&self.checked) = Some((slug.to_owned(), now_secs()));
            }
            Err(Fail::Refused(Refusal::Limited(_))) => {
                let pause = self.gate.hold();
                eprintln!("[DION SERVER] Пауза гостей Dion {} с", pause.as_secs());
            }
            Err(Fail::Refused(Refusal::Refused(detail))) => {
                if crate::lock_unpoison(&self.guests_closed).replace(now_secs()).is_none() {
                    eprintln!("[DION SERVER] Dion не пустил гостя: {detail}");
                }
            }
            Err(Fail::NoAnswer(_)) => *crate::lock_unpoison(&self.unanswered_until) = now_secs() + REST_AFTER_NO_ANSWER_SECS,
            Err(Fail::Refused(_) | Fail::Lost(_)) => {}
        }
        result
    }

    async fn join(&self, slug: &str) -> Result<Login, Fail> {
        let reply = self.call(&dion::room_get(slug)).await?;
        let event = dion::room_of(&reply.body, reply.status)?;
        let name = crate::vk_teams::guest_name(&uuid_v4().replace('-', "")[..5]);
        let reply = self.call(&dion::guest_register(&event, &name)).await?;
        let token = dion::guest_token_of(&reply.body, reply.status)?;
        let session = uuid_v4();
        let reply = self.call(&dion::ticket(&session, &token)).await?;
        let url = dion::ticket_of(&reply.body, reply.status)?;
        let frame = self
            .http
            .dion_join(&url, dion::subscribe_frame(&event, &session))
            .await
            .map_err(|error| Fail::NoAnswer(format!("websocket: {error:#}")))?;
        let params = match dion::joined(&frame) {
            Some(joined) => joined?,
            None => return Err(Fail::Refused(Refusal::Refused("websocket закрыт до входа".to_owned()))),
        };
        let (username, credential, urls) = dion::login_of(params)?;
        // one host a login (D-M2): its URLs, each named by the host's address
        let host = crate::vk_calls::turn_url_host(&urls[0]).unwrap_or_default().to_owned();
        let ip = self.http.resolve(&host).await.map_err(|error| Fail::NoAnswer(format!("{error:#}")))?;
        let urls: Vec<String> = urls
            .iter()
            .filter(|url| crate::vk_calls::turn_url_host(url) == Some(host.as_str()))
            .filter_map(|url| dion::with_ip(url, ip))
            .collect();
        let end = crate::vk_calls::turn_login_expiry(&username).unwrap_or_else(|| now_secs() + LOGIN_LIFE_SECS);
        // card p3-ice-in-channel: a Dion login — its streams check as Dion's browser guests do
        Ok(Login { username, credential, urls, until: end.saturating_sub(END_MARGIN_SECS), kind: KIND_DION.to_owned() })
    }

    /// One request, its transport failures and 5xx tried three times — for the steps a repeat cannot hurt.
    async fn call(&self, call: &dion::Call) -> Result<Reply, Fail> {
        let mut last = String::new();
        for attempt in 0..dion::TRANSPORT_TRIES as u64 {
            match self.http.dion(call).await {
                Ok(reply) if reply.status >= 500 => last = format!("HTTP {}", reply.status),
                Ok(reply) => return Ok(reply),
                Err(error) => last = format!("{error:#}"),
            }
            tokio::time::sleep(std::time::Duration::from_millis(250 * (attempt + 1))).await;
        }
        Err(Fail::NoAnswer(last))
    }

    /// One request sent once: the refresh (a repeat could send a spent token) and a room's creation.
    async fn call_once(&self, call: &dion::Call) -> Result<Reply, Fail> {
        match self.http.dion(call).await {
            Ok(reply) if reply.status >= 500 => Err(Fail::NoAnswer(format!("HTTP {}", reply.status))),
            Ok(reply) => Ok(reply),
            Err(error) => Err(Fail::NoAnswer(format!("{error:#}"))),
        }
    }
}

/// What a token has left (s): 0 for one ended or unreadable.
fn left(token: &str) -> u64 {
    dion::expiry(token).map_or(0, |end| end.saturating_sub(now_secs()))
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use crate::dion::tests::jwt;
    use crate::vk_server::tests::{Script, dir, scripted};
    use serde_json::json;

    pub(crate) fn tokens(access_left: i64, refresh_left: i64) -> (String, String) {
        let now = now_secs() as i64;
        (
            jwt(json!({"exp": now + access_left, "user_id": "u", "sid": "s"})),
            jwt(json!({"exp": now + refresh_left, "refresh_id": "r", "sid": "s"})),
        )
    }

    fn pasted(access: &str, refresh: &str) -> String {
        format!("vc-access-token={access}; vc-refresh-token={refresh}")
    }

    fn dion_of(dir: &std::path::Path, script: &Arc<Script>) -> Dion {
        Dion::new(Store::new(dir.to_path_buf()), scripted(script))
    }

    #[tokio::test]
    async fn an_account_is_checked_kept_sealed_and_never_in_the_status() {
        let dir = dir("dion-give");
        let script = Arc::new(Script::default());
        let dion = dion_of(&dir, &script);
        assert_eq!(dion.status().state, "none");
        assert!(dion.give("remixsid=1").await.is_err());
        let (access, refresh) = tokens(50 * 3600, 600 * 3600);
        script.dion_answer("/platform/v1/whoami", Some((200, json!({"is_authorized": true, "is_guest": false}))));
        let status = dion.give(&pasted(&access, &refresh)).await.unwrap();
        assert_eq!((status.state, status.guests), ("ok", "ok"));
        assert_eq!(script.dion_steps("/platform/v1/auth/refresh/web"), 0, "a fresh access token is not refreshed");
        let sealed = std::fs::read_to_string(dir.join(SEALED_FILE)).unwrap();
        assert!(!sealed.contains(&access[..20]) && !sealed.contains("vc-"), "sealed");
        assert!(!serde_json::to_string(&status).unwrap().contains(&access[..20]));
        // read back by a new server
        assert!(dion_of(&dir, &script).works());
        // a guest session is refused
        script.dion_answer("/platform/v1/whoami", Some((200, json!({"is_authorized": true, "is_guest": true}))));
        assert!(dion.give(&pasted(&access, &refresh)).await.is_err());
        assert_eq!(dion.remove().await.unwrap().state, "none");
        assert!(!dir.join(SEALED_FILE).exists());
    }

    #[tokio::test]
    async fn the_rotated_token_is_kept_before_use_and_a_refresh_is_sent_once() {
        let dir = dir("dion-rotate");
        let script = Arc::new(Script::default());
        let dion = dion_of(&dir, &script);
        let (old_access, old_refresh) = tokens(10 * 60, 600 * 3600);
        let (new_access, new_refresh) = tokens(60 * 3600, 720 * 3600);
        script.dion_answer_with_cookies(
            "/platform/v1/auth/refresh/web",
            (200, json!({"access_token": new_access})),
            &[&format!("vc-refresh-token={new_refresh}; Path=/; HttpOnly")],
        );
        script.dion_answer("/platform/v1/whoami", Some((200, json!({"is_authorized": true, "is_guest": false}))));
        dion.give(&pasted(&old_access, &old_refresh)).await.unwrap();
        let cookie = script.dion_sent_cookie("/platform/v1/auth/refresh/web", 0).unwrap();
        assert!(cookie.contains(&old_refresh), "the given refresh token is spent once");
        let kept = dion_of(&dir, &script).account().unwrap();
        assert_eq!((kept.access, kept.refresh), (new_access.clone(), new_refresh.clone()), "the rotated pair is what is kept");
        // a refresh at a need: the rotated pair is the one in memory at once — the next need uses it (red-green S4)
        let dion = dion_of(&dir, &script);
        *crate::lock_unpoison(&dion.account) = Some(Account { access: tokens(60, 1).0, refresh: new_refresh.clone(), refused: String::new() });
        let (next_access, next_refresh) = tokens(61 * 3600, 721 * 3600);
        assert_ne!(next_refresh, new_refresh, "a pair of its own");
        script.dion_answer_with_cookies(
            "/platform/v1/auth/refresh/web",
            (200, json!({"access_token": next_access})),
            &[&format!("vc-refresh-token={next_refresh}; Path=/; HttpOnly")],
        );
        dion.access().await.unwrap();
        assert_eq!(crate::lock_unpoison(&dion.account).as_ref().map(|account| account.refresh.clone()), Some(next_refresh.clone()));
        // a refresh that fails in transport is not repeated
        let dion = dion_of(&dir, &script);
        *crate::lock_unpoison(&dion.account) = Some(Account { access: tokens(60, 1).0, refresh: new_refresh.clone(), refused: String::new() });
        script.dion_answer("/platform/v1/auth/refresh/web", None);
        let before = script.dion_steps("/platform/v1/auth/refresh/web");
        assert!(matches!(dion.access().await, Err(Fail::NoAnswer(_))));
        assert_eq!(script.dion_steps("/platform/v1/auth/refresh/web"), before + 1, "sent once");
        assert!(dion.works(), "no answer is not the session lost");
        // a refused refresh ends the session, said in the status, kept across a restart
        script.dion_answer("/platform/v1/auth/refresh/web", Some((401, json!({}))));
        assert!(matches!(dion.access().await, Err(Fail::Refused(Refusal::SessionLost(_)))));
        assert_eq!(dion.status().state, "broken");
        assert_eq!(dion_of(&dir, &script).status().state, "broken");
    }

    #[tokio::test]
    async fn the_keep_alive_renews_a_refresh_token_near_its_end_only() {
        let dir = dir("dion-alive");
        let script = Arc::new(Script::default());
        let dion = dion_of(&dir, &script);
        let (access, refresh) = tokens(50 * 3600, 600 * 3600);
        *crate::lock_unpoison(&dion.account) = Some(Account { access: access.clone(), refresh, refused: String::new() });
        dion.keep_alive().await;
        assert_eq!(script.dion_steps("/platform/v1/auth/refresh/web"), 0);
        let (_, short) = tokens(50 * 3600, 6 * 24 * 3600);
        let (new_access, new_refresh) = tokens(60 * 3600, 720 * 3600);
        *crate::lock_unpoison(&dion.account) = Some(Account { access, refresh: short, refused: String::new() });
        script.dion_answer_with_cookies(
            "/platform/v1/auth/refresh/web",
            (200, json!({"access_token": new_access})),
            &[&format!("vc-refresh-token={new_refresh}")],
        );
        dion.keep_alive().await;
        assert_eq!(script.dion_steps("/platform/v1/auth/refresh/web"), 1);
        assert_eq!(dion_of(&dir, &script).account().unwrap().refresh, new_refresh);
    }

    #[tokio::test(start_paused = true)]
    async fn a_guest_login_names_its_relay_by_address_and_ends_before_dions_end() {
        let dir = dir("dion-login");
        let script = Arc::new(Script::default());
        let dion = dion_of(&dir, &script);
        let login = dion.login("room-slug").await.unwrap();
        assert_eq!(login.urls, vec!["turn:185.228.50.66:3478", "turn:185.228.50.66:443?transport=tcp"]);
        let end = crate::vk_calls::turn_login_expiry(&login.username).unwrap();
        assert_eq!(login.until, end - END_MARGIN_SECS);
        assert!(dion.checked_at("room-slug").is_some());
        assert_eq!(script.dion_join_frames(), 1, "one websocket");
        // the room gone, a refusal, a limit, no answer
        script.dion_answer("/conference/v1/events/slug/room-slug", Some((404, json!({}))));
        assert!(matches!(dion.login("room-slug").await, Err(Fail::Refused(Refusal::RoomGone(_)))));
        assert_eq!(dion.status().guests, "ok", "a room gone says nothing of guests");
        script.dion_answer("/platform/v1/users/register/guest", Some((403, json!({"message": "Запрещено"}))));
        assert!(matches!(dion.login("room-slug").await, Err(Fail::Refused(Refusal::Refused(_)))));
        assert_eq!(dion.status().guests, "closed");
        dion.login("room-slug").await.unwrap();
        assert_eq!(dion.status().guests, "ok", "open again after a login");
        script.dion_frame(json!({"method": "server:you_kicked"}));
        assert!(matches!(dion.login("room-slug").await, Err(Fail::Refused(Refusal::Refused(_)))));
        for _ in 0..dion::TRANSPORT_TRIES {
            script.dion_answer("/conference/v1/events/slug/room-slug", None);
        }
        assert!(!dion.resting());
        assert!(matches!(dion.login("room-slug").await, Err(Fail::NoAnswer(_))));
        assert!(dion.resting(), "no answer rests the path");
    }

    #[tokio::test]
    async fn a_room_is_made_with_the_account_and_its_creation_sent_once() {
        let dir = dir("dion-room");
        let script = Arc::new(Script::default());
        let dion = dion_of(&dir, &script);
        assert!(matches!(dion.room_made().await, Err(Fail::Refused(Refusal::SessionLost(_)))), "no account, no room");
        let (access, refresh) = tokens(50 * 3600, 600 * 3600);
        *crate::lock_unpoison(&dion.account) = Some(Account { access, refresh, refused: String::new() });
        assert_eq!(dion.room_made().await.unwrap(), "made-slug1");
        script.dion_answer("/conference/v1/events", None);
        assert!(matches!(dion.room_made().await, Err(Fail::Lost(_))));
        assert_eq!(script.dion_steps("/conference/v1/events"), 2, "the lost creation is not repeated");
    }
}
