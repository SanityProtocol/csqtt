//! The VK account both ways of the app enter VK's calls with (plan VK-ACCOUNT-ENTRY §2): «Свой звонок» (`auto_js`,
//! the account's own call, `vk_js_calls.rs`) and «По хешам» (`account`: the account joins the server's calls). VK
//! closed guest entry on 2026-12-02 (960 / 9005), so nothing here enters as a guest.
//!
//! The core holds one token at a time and never sees cookies: the first comes in the stdin bootstrap with the
//! install's device id; when VK calls it stale (5, 1116) the core writes one line `VK_TOKEN_NEEDED` and waits up to
//! 20 s for the app's `VK_TOKEN:` answer (a fresh web token minted from the account's cookies, or empty: nothing
//! fresher). One gate paces the account's credential fetches (≥ 400 ms apart) and holds them through VK's rate
//! limits (30 s, doubling to 5 min, back to 30 s after a success).

use crate::auth::{
    CallUnavailable, GuestEntryClosed, TurnCredentials, VkHashCheck, VkRateLimitError, VkRateLimitType,
    is_fatal_call_error, is_guest_entry_closed, parse_turn_credentials,
};
use crate::captcha::{CaptchaSolver, VkCaptchaError};
use crate::profiles::Profile;
use anyhow::{Context, Result, bail};
use primp::{
    Client,
    header::{self, HeaderMap, HeaderValue},
};
use serde::Deserialize;
use serde_json::Value;
use std::{
    pin::Pin,
    sync::{Arc, Mutex as StdMutex},
    time::Duration,
};
use tokio::sync::{Mutex, mpsc};
use tokio::time::Instant;
use url::{Url, form_urlencoded};
use uuid::Uuid;

pub const VK_API_VERSION: &str = "5.285";
pub const VK_APP_ID: u64 = 6287487;
pub const OK_APPLICATION_KEY: &str = "CGMMEJLGDIHBABABA";
const DEFAULT_OK_API: &str = "https://calls.okcdn.ru/fb.do";
const PREVIEW_API_VERSION: &str = "5.199";
const MAX_RESPONSE_BYTES: usize = 512 * 1024;
/// The line the core asks the app for a fresh token with (stdout), and the prefix of the answer (stdin).
pub const TOKEN_NEEDED_LINE: &str = "VK_TOKEN_NEEDED";
pub const TOKEN_ANSWER_PREFIX: &str = "VK_TOKEN:";
const TOKEN_ANSWER_TIMEOUT: Duration = Duration::from_secs(20);
/// free-turn's rule, read in its `throttle`: between two credential fetches of the run, not between every request.
const FETCH_SPACING: Duration = Duration::from_millis(400);
const LIMIT_PAUSE_FIRST: Duration = Duration::from_secs(30);
const LIMIT_PAUSE_CAP: Duration = Duration::from_secs(300);
const CAPTCHA_ATTEMPTS: usize = 3;

/// What the app hands the core on stdin at a start (`VK_JS_BOOTSTRAP:` + base64 of this JSON) and in a `VK_TOKEN:`
/// answer (only `token`). `device_id` is the install's (§3.3); a caller without one (an older app, csq-socks) gets a
/// random id for the run.
#[derive(Deserialize)]
pub struct Bootstrap {
    pub token: String,
    #[serde(default)]
    pub device_id: String,
}

/// The VK account cannot be used until its owner acts: VK API 4, 5, 27, 28 (the token is dead, or is no user's), 17
/// (validation required) or 18 (the page is deleted or banned). Retrying cannot help, so the run stops asking VK and
/// says so once (M-47). The same six codes the app takes as a refusal (VkRefusal.kt, whose test reads the list below).
/// 5 comes here only when the app had no fresher token to give (§2.1).
#[derive(Debug, Clone)]
pub struct VkAccountUnusable {
    pub code: i64,
    pub message: String,
}

pub const UNUSABLE_CODES: [i64; 6] = [4, 5, 17, 18, 27, 28];

impl VkAccountUnusable {
    /// The ERROR event's code, e.g. `VK_ACCOUNT_18`.
    pub fn event_code(&self) -> String {
        format!("VK_ACCOUNT_{}", self.code)
    }

    /// What the user reads and what they can do about it.
    pub fn user_message(&self) -> String {
        let action = match self.code {
            17 => "VK требует подтвердить аккаунт — откройте VK и подтвердите вход",
            18 => "аккаунт VK удалён или заблокирован — войдите в другой аккаунт",
            _ => "вход в аккаунт VK больше не действует — войдите в VK заново",
        };
        format!("Аккаунт VK недоступен: {action} (API {}: {})", self.code, self.message)
    }
}

impl std::fmt::Display for VkAccountUnusable {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(formatter, "API {}: {}", self.code, self.message)
    }
}

impl std::error::Error for VkAccountUnusable {}

/// VK asked for a captcha the solver could not take: a shape it does not know, or none solved in time (a manual one
/// left unsolved too). The stream fails and says so once, in «Логи» (the ERROR event `VK_CAPTCHA`, non-fatal); it is
/// never a silent failure. «Главная» does not say it: a stream's failure is no stop of the run.
#[derive(Debug)]
pub struct VkCaptchaRefused {
    pub detail: String,
}

impl VkCaptchaRefused {
    pub const EVENT_CODE: &'static str = "VK_CAPTCHA";

    pub fn user_message(&self) -> String {
        format!("VK просит капчу: {}", self.detail)
    }
}

impl std::fmt::Display for VkCaptchaRefused {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(formatter, "{}", self.user_message())
    }
}

impl std::error::Error for VkCaptchaRefused {}

/// The app did not answer `VK_TOKEN_NEEDED` in time (its process busy or gone): transient, the stream tries later.
/// Never read as the account refused (§2.1).
#[derive(Debug)]
pub struct TokenAnswerMissing;

impl std::fmt::Display for TokenAnswerMissing {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(formatter, "приложение не дало свежий токен VK за {} с", TOKEN_ANSWER_TIMEOUT.as_secs())
    }
}

impl std::error::Error for TokenAnswerMissing {}

/// An HTTP status other than 2xx; 429 is VK's rate limit.
#[derive(Debug)]
pub struct HttpStatus(pub u16);

impl std::fmt::Display for HttpStatus {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(formatter, "HTTP {}", self.0)
    }
}

impl std::error::Error for HttpStatus {}

/// Which API answered: VK's (`api.vk.ru`, its `error` object and its codes) or OK's calls backend (`calls.okcdn.ru`,
/// a top-level `error_code`, codes of its own — OK's 4 is not VK's 4).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Site {
    Vk,
    Ok,
}

type BoxFuture<'a, T> = Pin<Box<dyn Future<Output = T> + Send + 'a>>;

/// One HTTP POST of a form; the engine's only way out, so a test can stand in for VK.
pub trait Transport: Send + Sync {
    fn post<'a>(&'a self, endpoint: &'a str, fields: &'a [(String, String)], site: Site) -> BoxFuture<'a, Result<Value>>;
}

pub struct HttpTransport {
    client: Client,
}

impl HttpTransport {
    pub fn new(profile: &Profile) -> Result<Self> {
        let client = Client::builder()
            .impersonate(profile.impersonate)
            .impersonate_os(profile.os)
            .timeout(Duration::from_secs(15))
            .connect_timeout(Duration::from_secs(8))
            .redirect(primp::redirect::Policy::limited(5))
            .dns_resolver(crate::dns::global())
            .build()
            .context("инициализация браузерного HTTP-клиента")?;
        Ok(Self { client })
    }
}

impl Transport for HttpTransport {
    fn post<'a>(&'a self, endpoint: &'a str, fields: &'a [(String, String)], site: Site) -> BoxFuture<'a, Result<Value>> {
        Box::pin(async move {
            let response = self
                .client
                .post(endpoint)
                .headers(headers(site)?)
                .body(form(fields))
                .send()
                .await
                .context("HTTP-запрос")?;
            let status = response.status();
            if let Some(length) = response.content_length()
                && length > MAX_RESPONSE_BYTES as u64
            {
                bail!("слишком большой HTTP-ответ");
            }
            let bytes = response.bytes().await.context("чтение HTTP-ответа")?;
            if bytes.len() > MAX_RESPONSE_BYTES {
                bail!("слишком большой HTTP-ответ");
            }
            if !status.is_success() {
                return Err(HttpStatus(status.as_u16()).into());
            }
            serde_json::from_slice(&bytes).context("некорректный JSON-ответ")
        })
    }
}

/// The account's pace (§2.3): ≥ 400 ms between two credential fetches of the run, and VK's rate limit holds every
/// fetch — 30 s, doubling to 5 min while it repeats, back to 30 s after a success. No stream goes around it.
pub struct Gate {
    turn: Mutex<()>,
    state: StdMutex<GateState>,
}

struct GateState {
    next_at: Option<Instant>,
    pause: Duration,
}

impl Default for Gate {
    fn default() -> Self {
        Self {
            turn: Mutex::new(()),
            state: StdMutex::new(GateState {
                next_at: None,
                pause: LIMIT_PAUSE_FIRST,
            }),
        }
    }
}

impl Gate {
    /// Waits for the account's turn, then holds the next fetch at least 400 ms off.
    pub async fn pass(&self) {
        let _turn = self.turn.lock().await;
        loop {
            let wait = self.lock().next_at.map(|at| at.saturating_duration_since(Instant::now()));
            match wait {
                Some(wait) if !wait.is_zero() => tokio::time::sleep(wait).await,
                _ => break,
            }
        }
        self.lock().next_at = Some(Instant::now() + FETCH_SPACING);
    }

    /// VK limited the account: every fetch waits out the pause, and the next limit doubles it.
    pub fn limited(&self, code: i64, message: String) -> anyhow::Error {
        let mut state = self.lock();
        let pause = state.pause;
        let until = Instant::now() + pause;
        state.next_at = Some(state.next_at.map_or(until, |at| at.max(until)));
        state.pause = (pause * 2).min(LIMIT_PAUSE_CAP);
        drop(state);
        crate::log_error!("[VK] Лимит запросов VK: пауза {} с", pause.as_secs());
        VkRateLimitError {
            limit_type: VkRateLimitType::RateLimit,
            code,
            message,
            cooldown: pause,
        }
        .into()
    }

    pub fn succeeded(&self) {
        self.lock().pause = LIMIT_PAUSE_FIRST;
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, GateState> {
        self.state.lock().unwrap_or_else(|error| error.into_inner())
    }
}

/// How the run answers VK's captcha (§2.8, the operator's Q5): «Капча» of «Дополнительно» rules it.
pub struct CaptchaHook {
    pub solver: Arc<CaptchaSolver>,
    pub client: Client,
    pub profile: Profile,
}

#[derive(Clone)]
pub struct ApiSession {
    pub api_url: String,
    pub session_key: String,
}

/// What one VK or OK answer means (§2.4, one table for both ways).
#[derive(Debug, PartialEq, Eq)]
pub enum Answer {
    Ok,
    /// 960, 9005, «anonymous calls are disabled»: VK lets no guest in. Never a dead call.
    GuestClosed(i64, String),
    /// 5, 1116 (VK): the token is stale; ask the app for a fresh one.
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
            Site::Ok if matches!(code, 102 | 103) || lower.contains("session") => {
                Self::StaleSession(code, message)
            }
            Site::Ok => Self::Other(code, message),
        }
    }
}

/// The account's token and the requests both ways make with it.
pub struct Account {
    transport: Box<dyn Transport>,
    device_id: String,
    token: StdMutex<Arc<str>>,
    refresh_turn: Mutex<()>,
    answers_tx: mpsc::Sender<String>,
    answers_rx: Mutex<mpsc::Receiver<String>>,
    ask: Box<dyn Fn() + Send + Sync>,
    dead: StdMutex<Option<VkAccountUnusable>>,
    gate: Gate,
    captcha: Option<CaptchaHook>,
    /// «По хешам»: ONE calls session for the run, every join on it (§2.2, free-turn's shape)
    joins: Mutex<Option<ApiSession>>,
}

impl Account {
    pub fn new(
        bootstrap: Bootstrap,
        transport: Box<dyn Transport>,
        captcha: Option<CaptchaHook>,
        ask: Box<dyn Fn() + Send + Sync>,
    ) -> Result<Arc<Self>> {
        let token = bootstrap.token.trim();
        if token.is_empty() {
            bail!("токен аккаунта VK отсутствует");
        }
        let device_id = match bootstrap.device_id.trim() {
            "" => Uuid::new_v4().to_string(),
            id => id.to_owned(),
        };
        let (answers_tx, answers_rx) = mpsc::channel(1);
        Ok(Arc::new(Self {
            transport,
            device_id,
            token: StdMutex::new(Arc::from(token)),
            refresh_turn: Mutex::new(()),
            answers_tx,
            answers_rx: Mutex::new(answers_rx),
            ask,
            dead: StdMutex::new(None),
            gate: Gate::default(),
            captcha,
            joins: Mutex::new(None),
        }))
    }

    /// The real account: HTTP through the run's browser profile, `VK_TOKEN_NEEDED` on stdout.
    pub fn connect(bootstrap: Bootstrap, profile: &Profile, captcha: Option<CaptchaHook>) -> Result<Arc<Self>> {
        Self::new(
            bootstrap,
            Box::new(HttpTransport::new(profile)?),
            captcha,
            Box::new(|| crate::log_output!("{TOKEN_NEEDED_LINE}")),
        )
    }

    pub fn gate(&self) -> &Gate {
        &self.gate
    }

    #[cfg(test)]
    pub fn device_id(&self) -> &str {
        &self.device_id
    }

    pub fn current_token(&self) -> Arc<str> {
        self.token.lock().unwrap_or_else(|error| error.into_inner()).clone()
    }

    /// The app's answer to `VK_TOKEN_NEEDED` (the payload of a `VK_TOKEN:` line, base64 of `{"token": …}`). False when
    /// it cannot be read; an answer nobody waits for is dropped at the next ask.
    pub fn submit_answer(&self, encoded: &str) -> bool {
        let Ok(decoded) = base64::Engine::decode(&base64::engine::general_purpose::STANDARD, encoded.trim()) else {
            return false;
        };
        let Ok(answer) = serde_json::from_slice::<Bootstrap>(&decoded) else {
            return false;
        };
        self.answers_tx.try_send(answer.token).is_ok()
    }

    fn dead(&self) -> Option<VkAccountUnusable> {
        self.dead.lock().unwrap_or_else(|error| error.into_inner()).clone()
    }

    fn refuse(&self, code: i64, message: String) -> anyhow::Error {
        let unusable = VkAccountUnusable { code, message };
        *self.dead.lock().unwrap_or_else(|error| error.into_inner()) = Some(unusable.clone());
        unusable.into()
    }

    fn check_alive(&self) -> Result<()> {
        match self.dead() {
            Some(unusable) => Err(unusable.into()),
            None => Ok(()),
        }
    }

    /// A token fresher than `stale`: another stream's if it has asked meanwhile, else the app's answer to ONE
    /// `VK_TOKEN_NEEDED` (streams meeting the same stale token wait for the first one's answer). An empty answer:
    /// nothing fresher (a pasted token, a session that ended) → the account is unusable, 5. No answer in 20 s →
    /// transient.
    async fn fresh_token(&self, stale: &str) -> Result<Arc<str>> {
        let _turn = self.refresh_turn.lock().await;
        let current = self.current_token();
        if current.as_ref() != stale {
            return Ok(current);
        }
        self.check_alive()?;
        let mut answers = self.answers_rx.lock().await;
        while answers.try_recv().is_ok() {}
        (self.ask)();
        crate::log_error!("[VK] Токен устарел: запрошен свежий у приложения");
        let answer = match tokio::time::timeout(TOKEN_ANSWER_TIMEOUT, answers.recv()).await {
            Ok(Some(answer)) => answer,
            Ok(None) | Err(_) => return Err(TokenAnswerMissing.into()),
        };
        let answer = answer.trim();
        if answer.is_empty() {
            return Err(self.refuse(5, "токен устарел, свежего нет".to_owned()));
        }
        let fresh: Arc<str> = Arc::from(answer);
        *self.token.lock().unwrap_or_else(|error| error.into_inner()) = fresh.clone();
        crate::log_error!("[VK] Свежий токен получен");
        Ok(fresh)
    }

    /// One request, its transport failures retried, VK's captcha answered through the solver and the request sent
    /// again with its answer (§2.8). A 14 the solver cannot take fails with [`VkCaptchaRefused`].
    pub async fn request(
        &self,
        endpoint: &str,
        fields: Vec<(String, String)>,
        site: Site,
        stream_id: usize,
    ) -> Result<Value> {
        let mut sent = fields.clone();
        let mut solved = 0usize;
        loop {
            let value = retry(3, || self.transport.post(endpoint, &sent, site)).await?;
            if Answer::of(&value, site) != Answer::Captcha {
                return Ok(value);
            }
            let error = value.get("error").cloned().unwrap_or(Value::Null);
            let captcha = VkCaptchaError::from_json(&error).ok().filter(|captcha| {
                !captcha.redirect_uri.is_empty() && !captcha.session_token.is_empty()
            });
            let Some(captcha) = captcha else {
                return Err(VkCaptchaRefused {
                    detail: "капча неизвестного вида".to_owned(),
                }
                .into());
            };
            let Some(hook) = self.captcha.as_ref() else {
                return Err(VkCaptchaRefused {
                    detail: "решатель капчи недоступен".to_owned(),
                }
                .into());
            };
            if solved >= CAPTCHA_ATTEMPTS {
                return Err(VkCaptchaRefused {
                    detail: format!("не решена за {CAPTCHA_ATTEMPTS} попытки"),
                }
                .into());
            }
            solved += 1;
            let saved = crate::profiles::load_saved_profile().await;
            let success = hook
                .solver
                .solve(&hook.client, &hook.profile, saved.as_ref(), stream_id, &captcha)
                .await
                .map_err(|error| VkCaptchaRefused {
                    detail: format!("не решена: {error:#}"),
                })?;
            sent = with_captcha_answer(&fields, &captcha, &success);
        }
    }

    /// `messages.getCallToken` with the account's token (M5: the web token works, v5.285, client_id 6287487): the call
    /// token and the calls backend it is for. A stale token is renewed once through the app.
    async fn call_token(&self, stream_id: usize) -> Result<(String, String)> {
        self.check_alive()?;
        let mut token = self.current_token();
        let mut renewed = false;
        loop {
            let value = self
                .request(
                    &format!(
                        "https://api.vk.ru/method/messages.getCallToken?v={VK_API_VERSION}&client_id={VK_APP_ID}"
                    ),
                    owned(&[("env", "production"), ("access_token", &*token)]),
                    Site::Vk,
                    stream_id,
                )
                .await
                .context("messages.getCallToken")?;
            match Answer::of(&value, Site::Vk) {
                Answer::Ok => {}
                Answer::StaleToken(code, message) if renewed => return Err(self.refuse(code, message)),
                Answer::StaleToken(..) => {
                    token = self.fresh_token(&token).await?;
                    renewed = true;
                    continue;
                }
                answer => return Err(self.fail(answer)).context("messages.getCallToken"),
            }
            let response = value
                .get("response")
                .context("messages.getCallToken: нет response")?;
            let call_token = required_string(response, "token")?.to_owned();
            let api_url = validated_api_url(
                response
                    .get("api_base_url")
                    .and_then(Value::as_str)
                    .unwrap_or(DEFAULT_OK_API),
            )?;
            return Ok((call_token, api_url));
        }
    }

    /// A calls session of the account on the install's device id (M7: one id keeps the relay spread; M8: sessions do
    /// not end each other).
    pub async fn open_session(&self, stream_id: usize) -> Result<ApiSession> {
        let (call_token, api_url) = self.call_token(stream_id).await?;
        let session_data = serde_json::json!({
            "auth_token": call_token,
            "version": 3,
            "device_id": self.device_id,
            "client_version": "1.0.1"
        })
        .to_string();
        let login = self
            .request(
                &api_url,
                owned(&[
                    ("session_data", session_data.as_str()),
                    ("device_id", self.device_id.as_str()),
                    ("verification_supported", "true"),
                    ("verification_supported_v", "1"),
                    ("client", "test"),
                    ("gen_token", "true"),
                    ("method", "auth.anonymLogin"),
                    ("format", "JSON"),
                    ("application_key", OK_APPLICATION_KEY),
                ]),
                Site::Ok,
                stream_id,
            )
            .await
            .context("auth.anonymLogin")?;
        match Answer::of(&login, Site::Ok) {
            Answer::Ok => {}
            answer => return Err(self.fail(answer)).context("auth.anonymLogin"),
        }
        Ok(ApiSession {
            api_url,
            session_key: required_string(&login, "session_key")?.to_owned(),
        })
    }

    /// A method of OK's calls backend on `session`, its answer read by the table (§2.4).
    pub async fn ok_call(
        &self,
        session: &ApiSession,
        method: &str,
        fields: &[(&str, &str)],
        stream_id: usize,
    ) -> Result<Value> {
        let mut all = owned(fields);
        all.extend(owned(&[
            ("method", method),
            ("format", "JSON"),
            ("application_key", OK_APPLICATION_KEY),
            ("session_key", session.session_key.as_str()),
        ]));
        let value = self
            .request(&session.api_url, all, Site::Ok, stream_id)
            .await
            .with_context(|| method.to_owned())?;
        match Answer::of(&value, Site::Ok) {
            Answer::Ok => Ok(value),
            answer => Err(self.fail(answer)).with_context(|| method.to_owned()),
        }
    }

    /// «По хешам»: the account joins the server's call `hash` on the run's one session — ONE credential set per hash
    /// (§2.6, M10). A session VK calls stale is opened again, once.
    pub async fn join(&self, hash: &str, stream_id: usize) -> Result<TurnCredentials> {
        self.check_alive()?;
        self.gate.pass().await;
        let mut reopened = false;
        loop {
            let session = self.joining_session(stream_id).await?;
            let joined = self
                .ok_call(
                    &session,
                    "vchat.joinConversationByLink",
                    &[
                        ("joinLink", hash),
                        ("isVideo", "false"),
                        ("protocolVersion", "5"),
                        ("capabilities", "2F7F"),
                    ],
                    stream_id,
                )
                .await;
            match joined {
                Ok(value) => {
                    self.gate.succeeded();
                    return parse_turn_credentials(&value);
                }
                Err(error) if !reopened && error.downcast_ref::<StaleSession>().is_some() => {
                    reopened = true;
                    let mut joins = self.joins.lock().await;
                    if joins.as_ref().is_some_and(|held| held.session_key == session.session_key) {
                        *joins = None;
                    }
                }
                Err(error) => return Err(error),
            }
        }
    }

    async fn joining_session(&self, stream_id: usize) -> Result<ApiSession> {
        let mut joins = self.joins.lock().await;
        if let Some(session) = joins.as_ref() {
            return Ok(session.clone());
        }
        let session = self.open_session(stream_id).await?;
        *joins = Some(session.clone());
        Ok(session)
    }

    /// The «Хеши» sheet's «Проверить» (§3.8): `messages.getCallPreview` with the account's token (M9), which joins
    /// nothing. A captcha means VK answered about the link, so the hash is kept (as the guest check did).
    pub async fn preview(&self, hash: &str) -> VkHashCheck {
        let mut last = String::new();
        for attempt in 0..2 {
            if attempt > 0 {
                tokio::time::sleep(Duration::from_millis(250)).await;
            }
            let link = format!("https://vk.com/call/join/{hash}");
            let token = self.current_token();
            let fields = owned(&[("access_token", &*token), ("link", link.as_str())]);
            let endpoint = format!(
                "https://api.vk.ru/method/messages.getCallPreview?v={PREVIEW_API_VERSION}&client_id={VK_APP_ID}"
            );
            let answer = retry(2, || self.transport.post(&endpoint, &fields, Site::Vk)).await;
            match answer {
                Ok(value) => match Answer::of(&value, Site::Vk) {
                    Answer::Ok | Answer::Captcha => return VkHashCheck::Valid,
                    Answer::DeadCall(code, message) => return VkHashCheck::Invalid { code, message },
                    Answer::StaleToken(code, message) | Answer::Unusable(code, message) => {
                        return VkHashCheck::Unavailable {
                            message: format!("аккаунт VK: API {code}: {message}"),
                        };
                    }
                    Answer::GuestClosed(code, message)
                    | Answer::RateLimited(code, message)
                    | Answer::StaleSession(code, message)
                    | Answer::Other(code, message) => last = format!("API {code}: {message}"),
                },
                Err(error) => last = format!("{error:#}"),
            }
        }
        VkHashCheck::Unavailable { message: last }
    }

    /// The error a non-Ok answer becomes; a refused account is remembered, a rate limit holds the gate.
    fn fail(&self, answer: Answer) -> anyhow::Error {
        match answer {
            Answer::Ok | Answer::Captcha => anyhow::anyhow!("неожиданный ответ VK"),
            Answer::GuestClosed(code, message) => GuestEntryClosed { code, message }.into(),
            Answer::StaleToken(code, message) | Answer::Unusable(code, message) => self.refuse(code, message),
            Answer::DeadCall(code, message) => CallUnavailable { code, message }.into(),
            Answer::RateLimited(code, message) => self.gate.limited(code, message),
            Answer::StaleSession(code, message) => StaleSession { code, message }.into(),
            Answer::Other(code, message) => anyhow::anyhow!("API {code}: {message}"),
        }
    }
}

/// OK's calls session has ended (102, 103, «session»).
#[derive(Debug)]
pub struct StaleSession {
    pub code: i64,
    pub message: String,
}

impl std::fmt::Display for StaleSession {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(formatter, "API {}: {} (сессия звонков устарела)", self.code, self.message)
    }
}

impl std::error::Error for StaleSession {}

/// Whether an error means the account itself is refused, and what to tell the app (the ERROR event).
pub fn unusable_of(error: &anyhow::Error) -> Option<&VkAccountUnusable> {
    error.chain().find_map(|cause| cause.downcast_ref::<VkAccountUnusable>())
}

pub fn captcha_refused_of(error: &anyhow::Error) -> Option<&VkCaptchaRefused> {
    error.chain().find_map(|cause| cause.downcast_ref::<VkCaptchaRefused>())
}

/// The code, message and whether it is VK's shape (an `error` object), of an API error in `value`; None: no error.
fn api_error(value: &Value) -> Option<(i64, String, bool)> {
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
    let message = value
        .get("error_msg")
        .and_then(Value::as_str)
        .unwrap_or("API error")
        .to_owned();
    Some((code.parse::<i64>().unwrap_or(-1), message, false))
}

fn with_captcha_answer(
    fields: &[(String, String)],
    captcha: &VkCaptchaError,
    success: &str,
) -> Vec<(String, String)> {
    let attempt = if captcha.captcha_attempt.is_empty() || captcha.captcha_attempt == "0" {
        "1"
    } else {
        &captcha.captcha_attempt
    };
    let mut sent = fields.to_vec();
    sent.extend(owned(&[
        ("captcha_key", ""),
        ("captcha_sid", captcha.captcha_sid.as_str()),
        ("is_sound_captcha", "0"),
        ("success_token", success),
        ("captcha_ts", captcha.captcha_timestamp.as_str()),
        ("captcha_attempt", attempt),
    ]));
    sent
}

pub fn owned(fields: &[(&str, &str)]) -> Vec<(String, String)> {
    fields
        .iter()
        .map(|(key, value)| ((*key).to_owned(), (*value).to_owned()))
        .collect()
}

/// Transport failures are tried again (not a 429: VK asked to wait, and the gate waits).
pub async fn retry<'a, F>(attempts: usize, mut request: F) -> Result<Value>
where
    F: FnMut() -> BoxFuture<'a, Result<Value>>,
{
    let mut last_error = None;
    for attempt in 0..attempts {
        match request().await {
            Ok(value) => return Ok(value),
            Err(error) if error.downcast_ref::<HttpStatus>().is_some_and(|status| status.0 == 429) => {
                return Ok(serde_json::json!({"error": {"error_code": 429, "error_msg": "HTTP 429: too many requests"}}));
            }
            Err(error) => last_error = Some(error),
        }
        if attempt + 1 < attempts {
            tokio::time::sleep(Duration::from_millis(250 * (attempt as u64 + 1))).await;
        }
    }
    Err(last_error.unwrap_or_else(|| anyhow::anyhow!("запрос не выполнен")))
}

fn headers(site: Site) -> Result<HeaderMap> {
    let mut headers = HeaderMap::with_capacity(10);
    headers.insert(header::ACCEPT, HeaderValue::from_static("*/*"));
    headers.insert(
        header::ACCEPT_ENCODING,
        HeaderValue::from_static("gzip, deflate, br, zstd"),
    );
    headers.insert(
        header::ACCEPT_LANGUAGE,
        HeaderValue::from_static("ru,en;q=0.9,en-GB;q=0.8,en-US;q=0.7"),
    );
    headers.insert(
        header::CONTENT_TYPE,
        HeaderValue::from_static("application/x-www-form-urlencoded"),
    );
    headers.insert(header::ORIGIN, HeaderValue::from_static("https://vk.ru"));
    headers.insert(header::REFERER, HeaderValue::from_static("https://vk.ru/"));
    headers.insert("sec-fetch-mode", HeaderValue::from_static("cors"));
    headers.insert("sec-fetch-dest", HeaderValue::from_static("empty"));
    headers.insert("priority", HeaderValue::from_static("u=1, i"));
    headers.insert(
        "sec-fetch-site",
        HeaderValue::from_static(match site {
            Site::Vk => "same-site",
            Site::Ok => "cross-site",
        }),
    );
    Ok(headers)
}

pub fn form(fields: &[(String, String)]) -> String {
    let mut serializer = form_urlencoded::Serializer::new(String::new());
    serializer.extend_pairs(fields.iter().map(|(key, value)| (key.as_str(), value.as_str())));
    serializer.finish()
}

pub fn required_string<'a>(value: &'a Value, key: &str) -> Result<&'a str> {
    value
        .get(key)
        .and_then(Value::as_str)
        .filter(|value| !value.is_empty())
        .with_context(|| format!("нет поля {key}"))
}

fn json_scalar_string(value: &Value) -> Option<String> {
    value
        .as_str()
        .map(str::to_owned)
        .or_else(|| value.as_i64().map(|value| value.to_string()))
        .or_else(|| value.as_u64().map(|value| value.to_string()))
}

pub fn validated_api_url(value: &str) -> Result<String> {
    let mut parsed = Url::parse(value).context("некорректный api_base_url")?;
    let host = parsed.host_str().unwrap_or_default();
    let allowed_host = host == "api.ok.ru" || host == "okcdn.ru" || host.ends_with(".okcdn.ru");
    let allowed_path = matches!(parsed.path(), "" | "/" | "/fb.do");
    if parsed.scheme() != "https"
        || !allowed_host
        || !allowed_path
        || parsed.username() != ""
        || parsed.password().is_some()
        || parsed.port_or_known_default() != Some(443)
        || parsed.fragment().is_some()
        || parsed.query().is_some()
    {
        bail!(
            "небезопасный api_base_url: host={}, path={}",
            host,
            parsed.path()
        );
    }
    parsed.set_path("/fb.do");
    Ok(parsed.to_string())
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use std::collections::VecDeque;
    use std::sync::atomic::{AtomicUsize, Ordering};

    /// VK as a script: each request takes the next answer whose method matches; every request is recorded.
    #[derive(Default)]
    pub(crate) struct Script {
        answers: StdMutex<VecDeque<(String, Result<Value, u16>)>>,
        pub(crate) sent: StdMutex<Vec<(String, Vec<(String, String)>)>>,
    }

    impl Script {
        pub(crate) fn answer(&self, method: &str, value: Value) {
            self.answers.lock().unwrap().push_back((method.to_owned(), Ok(value)));
        }

        pub(crate) fn status(&self, method: &str, status: u16) {
            self.answers.lock().unwrap().push_back((method.to_owned(), Err(status)));
        }

        pub(crate) fn methods(&self) -> Vec<String> {
            self.sent.lock().unwrap().iter().map(|(method, _)| method.clone()).collect()
        }

        pub(crate) fn field(&self, index: usize, key: &str) -> Option<String> {
            self.sent.lock().unwrap()[index]
                .1
                .iter()
                .find(|(name, _)| name == key)
                .map(|(_, value)| value.clone())
        }
    }

    pub(crate) struct Scripted(pub(crate) Arc<Script>);

    fn method_of(endpoint: &str, fields: &[(String, String)]) -> String {
        fields
            .iter()
            .find(|(key, _)| key == "method")
            .map(|(_, method)| method.clone())
            .unwrap_or_else(|| {
                endpoint
                    .split("/method/")
                    .nth(1)
                    .and_then(|rest| rest.split('?').next())
                    .unwrap_or(endpoint)
                    .to_owned()
            })
    }

    impl Transport for Scripted {
        fn post<'a>(&'a self, endpoint: &'a str, fields: &'a [(String, String)], _site: Site) -> BoxFuture<'a, Result<Value>> {
            Box::pin(async move {
                let method = method_of(endpoint, fields);
                self.0.sent.lock().unwrap().push((method.clone(), fields.to_vec()));
                let mut answers = self.0.answers.lock().unwrap();
                let position = answers
                    .iter()
                    .position(|(expected, _)| *expected == method)
                    .unwrap_or_else(|| panic!("no scripted answer for {method}"));
                match answers.remove(position).unwrap().1 {
                    Ok(value) => Ok(value),
                    Err(status) => Err(HttpStatus(status).into()),
                }
            })
        }
    }

    /// The error of a result whose value has no Debug (it carries secrets: a session key, TURN credentials).
    pub(crate) fn failed<T>(result: Result<T>) -> anyhow::Error {
        match result {
            Ok(_) => panic!("expected an error"),
            Err(error) => error,
        }
    }

    pub(crate) fn call_token_ok() -> Value {
        serde_json::json!({"response": {"token": "ct", "api_base_url": "https://calls.okcdn.ru/fb.do"}})
    }

    pub(crate) fn login_ok(key: &str) -> Value {
        serde_json::json!({"session_key": key})
    }

    pub(crate) fn turn_ok(user: &str) -> Value {
        serde_json::json!({"turn_server": {"username": user, "credential": "p", "urls": ["turn:192.0.2.1:3478?transport=udp"]}})
    }

    pub(crate) fn account_with(
        script: &Arc<Script>,
        device_id: &str,
        captcha: Option<CaptchaHook>,
    ) -> (Arc<Account>, Arc<AtomicUsize>) {
        let asked = Arc::new(AtomicUsize::new(0));
        let counter = asked.clone();
        let account = Account::new(
            Bootstrap {
                token: "t0".to_owned(),
                device_id: device_id.to_owned(),
            },
            Box::new(Scripted(script.clone())),
            captcha,
            Box::new(move || {
                counter.fetch_add(1, Ordering::SeqCst);
            }),
        )
        .unwrap();
        (account, asked)
    }

    fn answer_line(token: &str) -> String {
        base64::Engine::encode(
            &base64::engine::general_purpose::STANDARD,
            serde_json::json!({"token": token}).to_string(),
        )
    }

    fn vk_error(code: i64, message: &str) -> Value {
        serde_json::json!({"error": {"error_code": code, "error_msg": message}})
    }

    fn ok_error(code: i64, message: &str) -> Value {
        serde_json::json!({"error_code": code, "error_msg": message})
    }

    #[test]
    fn the_error_table_reads_both_shapes() {
        for (value, site, want) in [
            (vk_error(960, "Call requires auth: anonymous calls are disabled"), Site::Vk, "guest"),
            (vk_error(9005, "Call requires auth: anonymous calls are disabled"), Site::Vk, "guest"),
            (vk_error(100, "anonymous calls are disabled"), Site::Vk, "guest"),
            (ok_error(9005, "x"), Site::Ok, "guest"),
            (vk_error(5, "User authorization failed: invalid access_token"), Site::Vk, "stale"),
            (vk_error(1116, "Invalid token"), Site::Vk, "stale"),
            (vk_error(4, "x"), Site::Vk, "unusable"),
            (vk_error(17, "Validation required"), Site::Vk, "unusable"),
            (vk_error(18, "deleted"), Site::Vk, "unusable"),
            (vk_error(27, "x"), Site::Vk, "unusable"),
            (vk_error(28, "x"), Site::Vk, "unusable"),
            (vk_error(951, "Call not found"), Site::Vk, "dead"),
            (vk_error(954, "x"), Site::Vk, "dead"),
            (vk_error(9000, "x"), Site::Vk, "dead"),
            (vk_error(9004, "x"), Site::Vk, "dead"),
            (vk_error(9006, "x"), Site::Vk, "dead"),
            (vk_error(9999, "x"), Site::Vk, "dead"),
            (ok_error(1107, "EXTERNAL_API_ERROR : 9000:Call not found"), Site::Ok, "dead"),
            (ok_error(1114, "VCHAT_DETAILED_ERROR : join_link.decode_error"), Site::Ok, "dead"),
            (vk_error(6, "Too many requests per second"), Site::Vk, "limit"),
            (vk_error(9, "Flood control"), Site::Vk, "limit"),
            (vk_error(29, "Rate limit reached"), Site::Vk, "limit"),
            (vk_error(429, "HTTP 429: too many requests"), Site::Ok, "limit"),
            (ok_error(102, "PARAM_SESSION_EXPIRED"), Site::Ok, "session"),
            (ok_error(103, "PARAM_SESSION_KEY"), Site::Ok, "session"),
            (vk_error(14, "Captcha needed"), Site::Vk, "captcha"),
            (vk_error(14, "Captcha needed"), Site::Ok, "captcha"),
            // OK's own codes are not VK's: its 4 is a request error, not a refused account
            (ok_error(4, "REQUEST"), Site::Ok, "other"),
            (ok_error(5, "x"), Site::Ok, "other"),
            (ok_error(14, "x"), Site::Ok, "other"),
            (serde_json::json!({"response": {"token": "t"}}), Site::Vk, "ok"),
            (serde_json::json!({"error_code": 0}), Site::Ok, "ok"),
            (serde_json::json!({"error": false}), Site::Vk, "ok"),
        ] {
            let got = match Answer::of(&value, site) {
                Answer::Ok => "ok",
                Answer::GuestClosed(..) => "guest",
                Answer::StaleToken(..) => "stale",
                Answer::Unusable(..) => "unusable",
                Answer::DeadCall(..) => "dead",
                Answer::RateLimited(..) => "limit",
                Answer::StaleSession(..) => "session",
                Answer::Captcha => "captcha",
                Answer::Other(..) => "other",
            };
            assert_eq!(got, want, "{value} on {site:?}");
        }
    }

    #[test]
    fn vk_account_errors_say_what_to_do() {
        let said = |code| {
            VkAccountUnusable {
                code,
                message: "m".to_owned(),
            }
            .user_message()
        };
        for code in [4, 5, 27, 28] {
            assert!(said(code).contains("войдите в VK заново"), "{code}");
        }
        assert!(said(17).contains("подтвердите вход"));
        assert!(said(18).contains("войдите в другой аккаунт"));
        assert_eq!(
            VkAccountUnusable { code: 18, message: "m".to_owned() }.event_code(),
            "VK_ACCOUNT_18"
        );
    }

    #[test]
    fn exactly_six_codes_refuse_the_account() {
        // a wrong one here is a wrong word to the app (VkRefusal.kt holds the same six)
        for code in 0..=3700i64 {
            let refused = matches!(Answer::of(&vk_error(code, "m"), Site::Vk), Answer::Unusable(..))
                || (code == 5);
            assert_eq!(refused, UNUSABLE_CODES.contains(&code), "code {code}");
        }
    }

    #[tokio::test(start_paused = true)]
    async fn the_gate_spaces_fetches_by_400_ms() {
        let gate = Gate::default();
        let started = Instant::now();
        gate.pass().await;
        gate.pass().await;
        gate.pass().await;
        assert_eq!(started.elapsed(), Duration::from_millis(800));
    }

    #[tokio::test(start_paused = true)]
    async fn a_rate_limit_holds_every_fetch_doubling_and_a_success_resets_it() {
        let gate = Gate::default();
        gate.pass().await;
        let first = gate.limited(29, "Rate limit reached".to_owned());
        assert_eq!(
            first.downcast_ref::<VkRateLimitError>().unwrap().cooldown,
            Duration::from_secs(30)
        );
        let started = Instant::now();
        gate.pass().await;
        assert_eq!(started.elapsed(), Duration::from_secs(30));
        let second = gate.limited(29, "x".to_owned());
        assert_eq!(second.downcast_ref::<VkRateLimitError>().unwrap().cooldown, Duration::from_secs(60));
        for want in [120, 240, 300, 300] {
            let next = gate.limited(29, "x".to_owned());
            assert_eq!(next.downcast_ref::<VkRateLimitError>().unwrap().cooldown, Duration::from_secs(want));
        }
        gate.succeeded();
        let reset = gate.limited(29, "x".to_owned());
        assert_eq!(reset.downcast_ref::<VkRateLimitError>().unwrap().cooldown, Duration::from_secs(30));
    }

    #[tokio::test(start_paused = true)]
    async fn no_stream_goes_around_a_limit() {
        let gate = Arc::new(Gate::default());
        gate.pass().await;
        let _ = gate.limited(6, "x".to_owned());
        let started = Instant::now();
        let mut waiting = tokio::task::JoinSet::new();
        for _ in 0..3 {
            let gate = gate.clone();
            waiting.spawn(async move {
                gate.pass().await;
                Instant::now()
            });
        }
        let mut passed = Vec::new();
        while let Some(at) = waiting.join_next().await {
            passed.push(at.unwrap() - started);
        }
        passed.sort();
        assert_eq!(
            passed,
            vec![
                Duration::from_secs(30),
                Duration::from_secs(30) + FETCH_SPACING,
                Duration::from_secs(30) + FETCH_SPACING * 2
            ]
        );
    }

    #[tokio::test(start_paused = true)]
    async fn a_stale_token_asks_the_app_once_and_goes_on_with_its_answer() {
        let script = Arc::new(Script::default());
        script.answer("messages.getCallToken", vk_error(5, "User authorization failed"));
        script.answer("messages.getCallToken", call_token_ok());
        script.answer("auth.anonymLogin", login_ok("s1"));
        let (account, asked) = account_with(&script, "dev-1", None);
        let answering = account.clone();
        tokio::spawn(async move {
            tokio::time::sleep(Duration::from_secs(1)).await;
            assert!(answering.submit_answer(&answer_line("t1")));
        });
        let session = account.open_session(1).await.unwrap();
        assert_eq!(session.session_key, "s1");
        assert_eq!(asked.load(Ordering::SeqCst), 1);
        assert_eq!(account.current_token().as_ref(), "t1");
        assert_eq!(script.field(0, "access_token").as_deref(), Some("t0"));
        assert_eq!(script.field(1, "access_token").as_deref(), Some("t1"));
        // the install's device id, in the session data and the form
        assert_eq!(script.field(2, "device_id").as_deref(), Some("dev-1"));
        assert!(script.field(2, "session_data").unwrap().contains("\"device_id\":\"dev-1\""));
    }

    #[tokio::test(start_paused = true)]
    async fn two_streams_meeting_a_stale_token_ask_once() {
        let script = Arc::new(Script::default());
        script.answer("messages.getCallToken", vk_error(5, "x"));
        script.answer("messages.getCallToken", vk_error(1116, "x"));
        script.answer("messages.getCallToken", call_token_ok());
        script.answer("messages.getCallToken", call_token_ok());
        script.answer("auth.anonymLogin", login_ok("a"));
        script.answer("auth.anonymLogin", login_ok("b"));
        let (account, asked) = account_with(&script, "d", None);
        let answering = account.clone();
        tokio::spawn(async move {
            tokio::time::sleep(Duration::from_secs(2)).await;
            assert!(answering.submit_answer(&answer_line("t1")));
        });
        let (first, second) = tokio::join!(account.open_session(1), account.open_session(2));
        first.unwrap();
        second.unwrap();
        assert_eq!(asked.load(Ordering::SeqCst), 1);
    }

    #[tokio::test(start_paused = true)]
    async fn an_empty_answer_refuses_the_account_and_no_answer_is_transient() {
        let script = Arc::new(Script::default());
        script.answer("messages.getCallToken", vk_error(5, "x"));
        let (account, asked) = account_with(&script, "d", None);
        // no answer in 20 s: transient, never the account refused
        let error = failed(account.open_session(1).await);
        assert!(error.chain().any(|cause| cause.downcast_ref::<TokenAnswerMissing>().is_some()), "{error:#}");
        assert!(unusable_of(&error).is_none());
        assert_eq!(asked.load(Ordering::SeqCst), 1);
        // asked again, the app has nothing fresher: unusable 5, remembered, VK not asked again
        script.answer("messages.getCallToken", vk_error(5, "x"));
        let answering = account.clone();
        tokio::spawn(async move {
            tokio::time::sleep(Duration::from_millis(10)).await;
            assert!(answering.submit_answer(&answer_line("")));
        });
        let error = failed(account.open_session(1).await);
        assert_eq!(unusable_of(&error).unwrap().code, 5);
        assert_eq!(asked.load(Ordering::SeqCst), 2);
        let sent = script.methods().len();
        let again = failed(account.join("h", 3).await);
        assert_eq!(unusable_of(&again).unwrap().code, 5);
        assert_eq!(script.methods().len(), sent);
    }

    #[tokio::test(start_paused = true)]
    async fn a_refused_account_is_said_by_its_code() {
        let script = Arc::new(Script::default());
        script.answer("messages.getCallToken", vk_error(18, "User was deleted or banned"));
        let (account, _) = account_with(&script, "d", None);
        let error = failed(account.open_session(1).await);
        assert_eq!(unusable_of(&error).unwrap().event_code(), "VK_ACCOUNT_18");
    }

    #[tokio::test(start_paused = true)]
    async fn joins_share_one_session_and_a_stale_one_is_opened_again() {
        let script = Arc::new(Script::default());
        script.answer("messages.getCallToken", call_token_ok());
        script.answer("auth.anonymLogin", login_ok("s1"));
        script.answer("vchat.joinConversationByLink", turn_ok("u1"));
        script.answer("vchat.joinConversationByLink", turn_ok("u2"));
        let (account, _) = account_with(&script, "d", None);
        assert_eq!(account.join("hash-a", 1).await.unwrap().username.as_ref(), "u1");
        assert_eq!(account.join("hash-b", 2).await.unwrap().username.as_ref(), "u2");
        assert_eq!(
            script.methods(),
            ["messages.getCallToken", "auth.anonymLogin", "vchat.joinConversationByLink", "vchat.joinConversationByLink"]
        );
        // the join as M10 sent it, on the one session
        assert_eq!(script.field(2, "joinLink").as_deref(), Some("hash-a"));
        assert_eq!(script.field(2, "isVideo").as_deref(), Some("false"));
        assert_eq!(script.field(2, "protocolVersion").as_deref(), Some("5"));
        assert_eq!(script.field(2, "capabilities").as_deref(), Some("2F7F"));
        assert_eq!(script.field(3, "session_key").as_deref(), Some("s1"));
        script.answer("vchat.joinConversationByLink", ok_error(102, "PARAM_SESSION_EXPIRED"));
        script.answer("messages.getCallToken", call_token_ok());
        script.answer("auth.anonymLogin", login_ok("s2"));
        script.answer("vchat.joinConversationByLink", turn_ok("u3"));
        assert_eq!(account.join("hash-a", 3).await.unwrap().username.as_ref(), "u3");
        assert_eq!(script.field(7, "session_key").as_deref(), Some("s2"));
    }

    #[tokio::test(start_paused = true)]
    async fn a_join_reads_a_dead_call_and_a_closed_guest_entry_apart() {
        let script = Arc::new(Script::default());
        script.answer("messages.getCallToken", call_token_ok());
        script.answer("auth.anonymLogin", login_ok("s1"));
        script.answer("vchat.joinConversationByLink", ok_error(1107, "EXTERNAL_API_ERROR : 9000:Call not found"));
        script.answer("vchat.joinConversationByLink", ok_error(9005, "Call requires auth: anonymous calls are disabled"));
        let (account, _) = account_with(&script, "d", None);
        let dead = failed(account.join("h", 1).await);
        assert!(dead.chain().any(|cause| cause.downcast_ref::<CallUnavailable>().is_some()), "{dead:#}");
        let closed = failed(account.join("h", 1).await);
        assert!(closed.chain().any(|cause| cause.downcast_ref::<GuestEntryClosed>().is_some()), "{closed:#}");
        assert!(!closed.chain().any(|cause| cause.downcast_ref::<CallUnavailable>().is_some()));
    }

    #[tokio::test(start_paused = true)]
    async fn a_429_holds_the_account_and_the_next_join_waits() {
        let script = Arc::new(Script::default());
        script.answer("messages.getCallToken", call_token_ok());
        script.answer("auth.anonymLogin", login_ok("s1"));
        script.status("vchat.joinConversationByLink", 429);
        script.answer("vchat.joinConversationByLink", turn_ok("u"));
        let (account, _) = account_with(&script, "d", None);
        let error = failed(account.join("h", 1).await);
        assert!(error.chain().any(|cause| cause.downcast_ref::<VkRateLimitError>().is_some()));
        let started = Instant::now();
        account.join("h", 1).await.unwrap();
        assert!(started.elapsed() >= Duration::from_secs(30), "{:?}", started.elapsed());
    }

    #[tokio::test(start_paused = true)]
    async fn a_captcha_goes_to_the_solver_and_the_request_is_sent_again_with_its_answer() {
        let script = Arc::new(Script::default());
        script.answer(
            "messages.getCallToken",
            serde_json::json!({"error": {
                "error_code": 14, "error_msg": "Captcha needed", "captcha_sid": "sid-1", "captcha_ts": "1700",
                "redirect_uri": "https://id.vk.ru/not_robot_captcha?session_token=st-1&domain=vk.ru"
            }}),
        );
        script.answer("messages.getCallToken", call_token_ok());
        script.answer("auth.anonymLogin", login_ok("s"));
        let cancel = tokio_util::sync::CancellationToken::new();
        let solver = CaptchaSolver::new("wv", cancel);
        let profile = crate::profiles::random_profile("chrome");
        let hook = CaptchaHook {
            solver: solver.clone(),
            client: Client::builder().build().unwrap(),
            profile,
        };
        let (account, _) = account_with(&script, "d", Some(hook));
        let answering = solver.clone();
        // the solver drops an answer that came before its ask: keep offering one until the request is through
        let offering = tokio::spawn(async move {
            loop {
                tokio::time::sleep(Duration::from_millis(50)).await;
                answering.submit_result("solved-token".to_owned());
            }
        });
        account.open_session(1).await.unwrap();
        offering.abort();
        assert_eq!(script.field(1, "success_token").as_deref(), Some("solved-token"));
        assert_eq!(script.field(1, "captcha_sid").as_deref(), Some("sid-1"));
        assert_eq!(script.field(1, "access_token").as_deref(), Some("t0"));
    }

    #[tokio::test(start_paused = true)]
    async fn a_captcha_of_an_unknown_shape_stops_the_stream_saying_so() {
        let script = Arc::new(Script::default());
        script.answer("messages.getCallToken", vk_error(14, "Captcha needed"));
        let (account, _) = account_with(&script, "d", None);
        let error = failed(account.open_session(1).await);
        let refused = captcha_refused_of(&error).unwrap();
        assert!(refused.user_message().starts_with("VK просит капчу"), "{}", refused.user_message());
    }

    #[tokio::test(start_paused = true)]
    async fn the_hash_check_reads_the_link_with_the_accounts_token() {
        let script = Arc::new(Script::default());
        script.answer("messages.getCallPreview", serde_json::json!({"response": {"id": "x"}}));
        script.answer("messages.getCallPreview", vk_error(951, "Call not found"));
        script.answer("messages.getCallPreview", vk_error(14, "Captcha needed"));
        script.answer("messages.getCallPreview", vk_error(5, "x"));
        script.answer("messages.getCallPreview", vk_error(10, "Internal"));
        script.answer("messages.getCallPreview", vk_error(10, "Internal"));
        let (account, asked) = account_with(&script, "d", None);
        assert_eq!(account.preview("alive").await, VkHashCheck::Valid);
        assert!(matches!(account.preview("ended").await, VkHashCheck::Invalid { code: 951, .. }));
        assert_eq!(account.preview("captcha").await, VkHashCheck::Valid);
        assert!(matches!(account.preview("stale").await, VkHashCheck::Unavailable { .. }));
        assert!(matches!(account.preview("flaky").await, VkHashCheck::Unavailable { .. }));
        assert_eq!(script.field(0, "link").as_deref(), Some("https://vk.com/call/join/alive"));
        assert_eq!(script.field(0, "access_token").as_deref(), Some("t0"));
        assert_eq!(asked.load(Ordering::SeqCst), 0);
    }

    #[test]
    fn an_answer_line_is_base64_json_and_a_bad_one_is_refused() {
        let script = Arc::new(Script::default());
        let (account, _) = account_with(&script, "d", None);
        assert!(!account.submit_answer("not base64 !"));
        assert!(!account.submit_answer(&base64::Engine::encode(&base64::engine::general_purpose::STANDARD, "{}")));
        assert!(account.submit_answer(&answer_line("x")));
    }

    #[test]
    fn a_bootstrap_without_a_device_id_gets_a_random_one() {
        let script = Arc::new(Script::default());
        let (with_id, _) = account_with(&script, "install-id", None);
        assert_eq!(with_id.device_id(), "install-id");
        let (without, _) = account_with(&script, "", None);
        assert_eq!(without.device_id().len(), 36);
        assert!(
            Account::new(
                Bootstrap { token: " ".to_owned(), device_id: String::new() },
                Box::new(Scripted(script)),
                None,
                Box::new(|| {})
            )
            .is_err()
        );
    }

    #[test]
    fn api_url_accepts_only_calls_backend() {
        for value in [
            "https://calls.okcdn.ru",
            "https://calls.okcdn.ru/",
            "https://calls.okcdn.ru/fb.do",
            "https://api.okcdn.ru",
            "https://api.okcdn.ru/fb.do",
            "https://api.ok.ru",
            "https://api.ok.ru/fb.do",
        ] {
            assert_eq!(
                validated_api_url(value).unwrap(),
                format!(
                    "https://{}/fb.do",
                    Url::parse(value).unwrap().host_str().unwrap()
                )
            );
        }
        assert!(validated_api_url("http://calls.okcdn.ru/fb.do").is_err());
        assert!(validated_api_url("https://calls.okcdn.ru/other").is_err());
        assert!(validated_api_url("https://okcdn.ru.example/fb.do").is_err());
        assert!(validated_api_url("https://calls.ok.ru/fb.do").is_err());
        assert!(validated_api_url("https://api.ok.ru:8443/fb.do").is_err());
        assert!(validated_api_url("https://user@api.ok.ru/fb.do").is_err());
        assert!(validated_api_url("https://api.ok.ru/?next=https://evil.example").is_err());
        assert!(validated_api_url("https://api.ok.ru/#fragment").is_err());
    }
}
