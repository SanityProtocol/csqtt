use crate::{
    captcha::{CaptchaSolver, VkCaptchaError},
    dns,
    events::Events,
    namegen::generate_name,
    profiles::{Profile, load_saved_profile},
    vk_account::{Account, VkCaptchaRefused, captcha_refused_of, unusable_of},
    vk_guest::OwnCall,
};
use anyhow::{Context, Result, bail};
use primp::{Client, Impersonate, ImpersonateOS, cookie::Jar, header};
use serde_json::Value;
use std::{
    sync::{
        Arc,
        atomic::{AtomicBool, AtomicI64, Ordering},
    },
    time::Duration,
};
use uuid::Uuid;

const VK_CONNECT_CLIENT_ID: &str = "8093730";
const VK_CALLS_API_HOST: &str = "api.vk.me";
const VK_CALLS_API_VERSION: &str = "5.276";

#[derive(Clone)]
struct VkCredentials {
    client_id: Arc<str>,
    client_secret: Arc<str>,
}

#[derive(Clone)]
pub struct TurnCredentials {
    pub username: Arc<str>,
    pub password: Arc<str>,
    pub server_addresses: Arc<[Arc<str>]>,
    /// Card p3-ice-in-channel: whose call the login is of — the stream's checks look like that service's client
    pub look: crate::ice::Look,
}

#[derive(Debug)]
pub struct CallUnavailable {
    pub code: i64,
    pub message: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum VkHashCheck {
    Valid,
    Invalid { code: i64, message: String },
    Unavailable { message: String },
}

impl std::fmt::Display for CallUnavailable {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        if self.message.is_empty() {
            write!(
                formatter,
                "VK call is unavailable (error_code={})",
                self.code
            )
        } else {
            write!(
                formatter,
                "VK returns error: {} (error_code={})",
                self.message, self.code
            )
        }
    }
}

impl std::error::Error for CallUnavailable {}

/// VK lets no guest into a call (960 on the VK Calls path, 9005 on the legacy one, «Call requires auth: anonymous
/// calls are disabled»; closed 2026-12-02, plan VK-ACCOUNT-ENTRY M1). Never a dead call: the call is alive, the guest
/// is refused. Nothing in the app's two ways enters as a guest any more; if anything does, the stream fails with this
/// and nothing makes a call or drops a hash.
#[derive(Debug)]
pub struct GuestEntryClosed {
    pub code: i64,
    pub message: String,
}

impl std::fmt::Display for GuestEntryClosed {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(
            formatter,
            "VK пускает в звонки только вошедших в аккаунт: {} (error_code={})",
            self.message, self.code
        )
    }
}

impl std::error::Error for GuestEntryClosed {}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum VkRateLimitType {
    FloodControl,
    RateLimit,
    CaptchaLimit,
}

#[derive(Debug, Clone)]
pub struct VkRateLimitError {
    pub limit_type: VkRateLimitType,
    pub code: i64,
    pub message: String,
    pub cooldown: Duration,
}

impl std::fmt::Display for VkRateLimitError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self.limit_type {
            VkRateLimitType::FloodControl => write!(
                formatter,
                "Ваш IP-адрес получил ограничение Flood от VK (error_code={}): гостевой вход временно заблокирован. Пауза {} с до следующей попытки. ({})",
                self.code,
                self.cooldown.as_secs(),
                self.message
            ),
            VkRateLimitType::RateLimit => write!(
                formatter,
                "Превышен лимит запросов VK (Rate limit: error_code={}). Пауза {} секунд до следующей попытки. ({})",
                self.code,
                self.cooldown.as_secs(),
                self.message
            ),
            VkRateLimitType::CaptchaLimit => write!(
                formatter,
                "Превышен лимит сессии капчи VK (Captcha error_limit). Пауза {} секунд до следующей попытки. ({})",
                self.cooldown.as_secs(),
                self.message
            ),
        }
    }
}

impl std::error::Error for VkRateLimitError {}

pub struct VkAuth {
    mode: Arc<str>,
    /// «Свой звонок» under the connection's «Авторизация»: a guest's, or the account's, own call (`vk_guest.rs`)
    auto_js: Option<Arc<OwnCall>>,
    /// «По хешам» (`account`): the account that joins the server's calls
    account: Option<Arc<Account>>,
    /// «По ссылкам» as a guest (`links`, card p3-teams-links): the run's VK Teams links, joined by guests
    links: Option<Arc<crate::vk_guest::LinkRun>>,
    profile: Profile,
    credentials: Arc<[VkCredentials]>,
    captcha: Arc<CaptchaSolver>,
    captcha_lockout_until: AtomicI64,
    rate_limit_lockout_until: AtomicI64,
    /// The account's refusal (VkAccountUnusable) is said to the app once; the account itself remembers it, so later
    /// streams fail at once without asking VK.
    account_refusal_said: AtomicBool,
    /// A captcha the solver could not take (VkCaptchaRefused) is said once.
    captcha_refusal_said: AtomicBool,
    events: Events,
}

struct LegacyAttempt<'a> {
    client: &'a Client,
    captcha_client: &'a crate::vk_web::Web,
    profile: Profile,
    saved_profile: Option<&'a crate::profiles::SavedProfile>,
}

impl VkAuth {
    pub fn new(
        mode: &str,
        profile: Profile,
        client_ids: &[String],
        captcha: Arc<CaptchaSolver>,
        auto_js: Option<Arc<OwnCall>>,
        account: Option<Arc<Account>>,
        links: Option<Arc<crate::vk_guest::LinkRun>>,
        events: Events,
    ) -> Self {
        let mode = if mode.eq_ignore_ascii_case("auto_js") {
            "auto_js"
        } else if mode.eq_ignore_ascii_case("account") {
            "account"
        } else if mode.eq_ignore_ascii_case("legacy") {
            "legacy"
        } else if mode.eq_ignore_ascii_case("server") {
            "server"
        } else if mode.eq_ignore_ascii_case("links") {
            "links"
        } else {
            "vkcalls"
        };
        Self {
            mode: Arc::from(mode),
            auto_js,
            account,
            links,
            profile,
            credentials: load_credentials(client_ids).into(),
            captcha,
            captcha_lockout_until: AtomicI64::new(0),
            rate_limit_lockout_until: AtomicI64::new(0),
            account_refusal_said: AtomicBool::new(false),
            captcha_refusal_said: AtomicBool::new(false),
            events,
        }
    }

    pub fn client_ids(&self) -> String {
        self.credentials
            .iter()
            .map(|value| value.client_id.as_ref())
            .collect::<Vec<_>>()
            .join(", ")
    }

    /// Card p3-silent-start: whether another call, link, guest or login can be had for a start the server does not answer.
    /// «По хешам»'s account gets one set a call (M3, M13), and VK's guests get none at all.
    pub fn has_others(&self) -> bool {
        match self.mode.as_ref() {
            "auto_js" => self.auto_js.is_some(),
            "links" => self.links.as_ref().is_some_and(|links| links.has_others()),
            "server" => crate::server_logins::ACTIVE_LOGINS.get().is_some_and(|logins| logins.has_others()),
            _ => false,
        }
    }

    /// Other logins for group `credential_id`, or none to be had. An error is the caller's to say: nothing here ends the
    /// run, moves it to the account or the reserve, or asks anybody to solve a captcha. `onward`: the link that carries the
    /// run is the one the server does not answer through; else it is the one it did.
    pub async fn other_credentials(&self, credential_id: usize, onward: bool) -> Result<Option<TurnCredentials>> {
        match self.mode.as_ref() {
            "auto_js" => match self.auto_js.as_ref() {
                Some(own_call) => own_call.other(credential_id).await.map(Some),
                None => Ok(None),
            },
            "links" => match self.links.as_ref() {
                Some(links) => links.other(onward).await,
                None => Ok(None),
            },
            "server" => match crate::server_logins::ACTIVE_LOGINS.get() {
                Some(logins) => logins.other(credential_id),
                None => Ok(None),
            },
            _ => Ok(None),
        }
    }

    /// What a stream's account failure says to the app, once per kind. A refused account is FATAL now in both ways:
    /// with guest entry closed no stream can come back without it, so the app goes on with another account or stops
    /// with the cause (RunKeeps.atExit). A captcha the solver could not take stops that stream, said in «Логи».
    fn note_account_failure(&self, error: &anyhow::Error) {
        if let Some(unusable) = unusable_of(error) {
            if !self.account_refusal_said.swap(true, Ordering::AcqRel) {
                self.events
                    .error(&unusable.event_code(), &unusable.user_message(), true);
            }
        } else if let Some(captcha) = captcha_refused_of(error)
            && !self.captcha_refusal_said.swap(true, Ordering::AcqRel)
        {
            self.events
                .error(VkCaptchaRefused::EVENT_CODE, &captcha.user_message(), false);
        }
    }

    pub async fn get_credentials(&self, link: &str, stream_id: usize) -> Result<TurnCredentials> {
        match self.mode.as_ref() {
            // «По хешам»: the account joins the server's call; no guest entry after it (§2.8)
            "account" => {
                let result = match self.account.as_ref() {
                    Some(account) => account.join(link, stream_id).await,
                    None => Err(anyhow::anyhow!("аккаунт VK не передан")),
                };
                if let Err(error) = &result {
                    self.note_account_failure(error);
                }
                return result;
            }
            // «Свой звонок»: a VK Teams guest's own call, or a fresh session of the account in its own call — as the
            // connection's «Авторизация» says (card p3-teams-guests); never a VK guest's entry
            "auto_js" => {
                let credential_id = stream_id / 100;
                let result = match self.auto_js.as_ref() {
                    Some(own_call) => own_call.credentials(credential_id).await,
                    None => Err(anyhow::anyhow!("свой звонок не создан")),
                };
                if let Err(error) = &result {
                    self.note_account_failure(error);
                }
                return result;
            }
            // «По ссылкам» as a guest (card p3-teams-links): a fresh guest joins one of the run's VK Teams links
            "links" => {
                return match self.links.as_ref() {
                    Some(links) => links.credentials(stream_id / 100).await,
                    None => Err(anyhow::anyhow!("ссылок VK Teams нет")),
                };
            }
            // «С сервера»: the logins the server made under its own account; no VK request of the core's own
            "server" => {
                return match crate::server_logins::ACTIVE_LOGINS.get() {
                    Some(logins) => logins.get(stream_id / 100).await,
                    None => Err(anyhow::anyhow!("логинов с сервера нет")),
                };
            }
            _ => {}
        }
        let now = unix_seconds();
        let rate_lockout = self.rate_limit_lockout_until.load(Ordering::Acquire);
        if now < rate_lockout {
            let remaining = (rate_lockout - now) as u64;
            return Err(VkRateLimitError {
                limit_type: VkRateLimitType::RateLimit,
                code: 0,
                message: "активна глобальная пауза лимита запросов".to_string(),
                cooldown: Duration::from_secs(remaining.max(1)),
            }
            .into());
        }
        let captcha_lockout = self.captcha_lockout_until.load(Ordering::Acquire);
        if now < captcha_lockout {
            let remaining = (captcha_lockout - now) as u64;
            return Err(VkRateLimitError {
                limit_type: VkRateLimitType::CaptchaLimit,
                code: 14,
                message: "активна глобальная пауза капчи".to_string(),
                cooldown: Duration::from_secs(remaining.max(1)),
            }
            .into());
        }
        if self.mode.as_ref() == "vkcalls" {
            match self.vk_calls_with_retries(link, stream_id).await {
                Ok(credentials) => return Ok(credentials),
                Err(error) if !captcha_entry_follows(&error) => {
                    return Err(error);
                }
                Err(error) => {
                    crate::log_error!(
                        "[STREAM {stream_id}] [VK Auth] VK Calls path failed after {VK_CALLS_ATTEMPTS} attempts ({error}), falling back to auto captcha"
                    );
                }
            }
        } else if self.mode.as_ref() == "legacy" {
            crate::log_error!(
                "[STREAM {stream_id}] [VK Auth] Legacy mode selected, skipping VK Calls path"
            );
        }
        let cookie_jar = Arc::new(Jar::default());
        let mut last_error = None;
        let credential_count = self.credentials.len().max(1);
        for attempt in 0..4 {
            let Some(credential) = self.credentials.get(attempt % credential_count) else {
                break;
            };
            crate::log_error!(
                "[STREAM {stream_id}] [VK Auth] Trying credentials: client_id={} (attempt {}/4)",
                credential.client_id,
                attempt + 1
            );
            let profile = self.profile.clone();
            let client = browser_client_for_profile(cookie_jar.clone(), &profile)?;
            let captcha_client = captcha_client_for_profile(cookie_jar.clone(), &profile)?;
            let saved_profile = load_saved_profile().await;
            match self
                .legacy_path(
                    link,
                    stream_id,
                    credential,
                    LegacyAttempt {
                        client: &client,
                        captcha_client: &captcha_client,
                        profile,
                        saved_profile: saved_profile.as_ref(),
                    },
                )
                .await
            {
                Ok(value) => {
                    crate::log_error!(
                        "[STREAM {stream_id}] [VK Auth] Success with client_id={}",
                        credential.client_id
                    );
                    return Ok(value);
                }
                Err(error)
                    if error.downcast_ref::<CallUnavailable>().is_some()
                        || error.downcast_ref::<GuestEntryClosed>().is_some() =>
                {
                    return Err(error);
                }
                Err(error) => {
                    crate::log_error!(
                        "[STREAM {stream_id}] [VK Auth] Failed with client_id={}: {error}",
                        credential.client_id
                    );
                    if let Some(limit) = error.downcast_ref::<VkRateLimitError>() {
                        self.rate_limit_lockout_until.store(
                            unix_seconds() + limit.cooldown.as_secs() as i64,
                            Ordering::Release,
                        );
                        return Err(error);
                    }
                    if error.to_string().contains("CAPTCHA_WAIT_REQUIRED") {
                        self.captcha_lockout_until
                            .store(unix_seconds() + 60, Ordering::Release);
                        return Err(VkRateLimitError {
                            limit_type: VkRateLimitType::CaptchaLimit,
                            code: 14,
                            message: "captcha wait required".to_string(),
                            cooldown: Duration::from_secs(60),
                        }
                        .into());
                    }
                    last_error = Some(error);
                }
            }
            if attempt % credential_count == credential_count - 1 && attempt < 3 {
                let wait = rand::random::<u64>() % 900 + 900;
                crate::log_error!(
                    "[STREAM {stream_id}] [VK Auth] Both VK credentials failed, retrying stable pair after {wait}ms..."
                );
                tokio::time::sleep(Duration::from_millis(wait)).await;
            }
        }
        Err(last_error.unwrap_or_else(|| anyhow::anyhow!("all VK credentials failed")))
    }

    async fn vk_calls_with_retries(&self, link: &str, stream_id: usize) -> Result<TurnCredentials> {
        let mut last_error = None;
        for attempt in 1..=VK_CALLS_ATTEMPTS {
            match self.vk_calls_path(link, stream_id).await {
                Ok(credentials) => {
                    crate::log_error!(
                        "[STREAM {stream_id}] [VK Auth] Success via VK Calls path (attempt {attempt}/{VK_CALLS_ATTEMPTS})"
                    );
                    return Ok(credentials);
                }
                Err(error)
                    if error.downcast_ref::<CallUnavailable>().is_some()
                        || error.downcast_ref::<GuestEntryClosed>().is_some() =>
                {
                    return Err(error);
                }
                Err(error) if error.downcast_ref::<VkRateLimitError>().is_some() => {
                    if let Some(limit) = error.downcast_ref::<VkRateLimitError>() {
                        self.rate_limit_lockout_until.store(
                            unix_seconds() + limit.cooldown.as_secs() as i64,
                            Ordering::Release,
                        );
                    }
                    return Err(error);
                }
                Err(error) => {
                    // A network/DNS error is retried too, after a longer pause; when the attempts run
                    // out it still returns (the caller never falls through to captcha on it).
                    let delay = vk_calls_retry_delay(attempt, is_network_or_dns_error(&error));
                    last_error = Some(error);
                    if let Some((minimum_ms, maximum_ms)) = delay {
                        random_delay(minimum_ms, maximum_ms).await;
                    }
                }
            }
        }
        Err(last_error.unwrap_or_else(|| anyhow::anyhow!("VK Calls path failed")))
    }

    async fn vk_calls_path(&self, link: &str, stream_id: usize) -> Result<TurnCredentials> {
        if crate::settings::var("VK_SKIP_VKCALLS").as_deref() == Some("1") {
            bail!("step=preflight kind=skipped: disabled by VK_SKIP_VKCALLS=1");
        }
        let profile = self.profile.clone();
        let client = browser_client_for_profile(Arc::new(Jar::default()), &profile)?;
        let device_id = Uuid::new_v4().to_string();
        let name = generate_name();
        let link_url = query_escape(&format!("https://vk.ru/call/join/{link}"));
        let name_encoded = query_escape(&name);
        crate::log_error!(
            "[STREAM {stream_id}] [VKCalls] Identity - Name: {name} | device_id={device_id} | Fingerprint: {:?}/{:?}",
            profile.impersonate,
            profile.os
        );
        let step1 = format!(
            "https://{VK_CALLS_API_HOST}/method/auth.getAnonymToken?v={VK_CALLS_API_VERSION}&client_id={VK_CONNECT_CLIENT_ID}&link={link_url}&device_id={device_id}&anonymName={name_encoded}&lang=en"
        );
        let response1 = post_empty(&client, &step1, &profile).await?;
        check_vk_error(&response1)?;
        let anonymous_token = json_string(&response1, &["response", "token"])?;
        let anonymous_token_encoded = query_escape(anonymous_token);
        crate::log_error!(
            "[STREAM {stream_id}] [VKCalls] step1 OK, anonymous_token ({} chars)",
            anonymous_token.len()
        );
        let step2 = format!(
            "https://{VK_CALLS_API_HOST}/method/messages.getCallPreview?v={VK_CALLS_API_VERSION}&anonymous_token={anonymous_token_encoded}&device_id={device_id}&extended=1&fields=first_name,last_name,photo_200&lang=en&link={link_url}"
        );
        let response2 = post_empty(&client, &step2, &profile).await?;
        check_vk_error(&response2)?;
        let user_id = json_number(&response2, &["response", "user_id"])? as i64;
        let secret = json_string(&response2, &["response", "secret"])?;
        crate::log_error!(
            "[STREAM {stream_id}] [VKCalls] step2 OK, user_id={user_id}, secret ({} chars)",
            secret.len()
        );
        let step3 = format!(
            "https://{VK_CALLS_API_HOST}/method/messages.getAnonymCallToken?v={VK_CALLS_API_VERSION}&anonymous_token={anonymous_token_encoded}&device_id={device_id}&link={link_url}&name={name_encoded}&user_id={user_id}&secret={}&lang=en",
            query_escape(secret)
        );
        let response3 = post_empty(&client, &step3, &profile).await?;
        check_vk_error(&response3)?;
        let ok_anonymous_token = json_string(&response3, &["response", "token"])?;
        crate::log_error!(
            "[STREAM {stream_id}] [VKCalls] step3 OK, OK anonymToken ({} chars)",
            ok_anonymous_token.len()
        );
        let ok_device_id = Uuid::new_v4();
        let session_data = query_escape(&format!(
            r#"{{"version":2,"device_id":"{ok_device_id}","client_version":"1.0.1"}}"#
        ));
        let step4 = format!(
            "https://calls.okcdn.ru/fb.do?session_data={session_data}&method=auth.anonymLogin&format=JSON&application_key=CGMMEJLGDIHBABABA"
        );
        let response4 = post_empty(&client, &step4, &profile).await?;
        let session_key = json_string(&response4, &["session_key"])?;
        crate::log_error!(
            "[STREAM {stream_id}] [VKCalls] step4 OK, OK session_key ({} chars)",
            session_key.len()
        );
        let step5 = format!(
            "https://calls.okcdn.ru/fb.do?joinLink={}&isVideo=false&protocolVersion=5&anonymToken={}&method=vchat.joinConversationByLink&format=JSON&application_key=CGMMEJLGDIHBABABA&session_key={}",
            query_escape(link),
            query_escape(ok_anonymous_token),
            query_escape(session_key)
        );
        let response5 = post_empty(&client, &step5, &profile).await?;
        check_ok_error(&response5)?;
        let credentials = parse_turn_credentials(&response5)?;
        crate::log_error!(
            "[STREAM {stream_id}] [VKCalls] SUCCESS, TURN urls={}",
            credentials.server_addresses.len()
        );
        Ok(credentials)
    }

    async fn legacy_path(
        &self,
        link: &str,
        stream_id: usize,
        credential: &VkCredentials,
        attempt: LegacyAttempt<'_>,
    ) -> Result<TurnCredentials> {
        let LegacyAttempt {
            client,
            captcha_client,
            profile,
            saved_profile,
        } = attempt;
        let name = generate_name();
        let escaped_name = query_escape(&name);
        let join_url = query_escape(&format!("https://vk.ru/call/join/{link}"));
        let join_link = query_escape(link);
        crate::log_error!(
            "[STREAM {stream_id}] [VK Auth] Identity - Name: {name} | Fingerprint: {:?}/{:?}",
            profile.impersonate,
            profile.os
        );
        let data = format!(
            "client_id={}&token_type=messages&client_secret={}&version=1&app_id={}",
            credential.client_id, credential.client_secret, credential.client_id
        );
        let response = post_form(
            client,
            "https://login.vk.ru/?act=get_anonym_token",
            &data,
            &profile,
        )
        .await?;
        let token1 = json_string(&response, &["data", "access_token"])?;
        random_delay(100, 150).await;
        let preview = format!(
            "vk_join_link={join_url}&fields=photo_200&access_token={}",
            query_escape(token1)
        );
        let preview_url = format!(
            "https://api.vk.ru/method/calls.getCallPreview?v=5.275&client_id={}",
            query_escape(&credential.client_id)
        );
        match post_form(client, &preview_url, &preview, &profile).await {
            Ok(value) => check_fatal_call(&value)?,
            Err(error) => {
                crate::log_error!(
                    "[STREAM {stream_id}] [VK Auth] Warning: getCallPreview failed: {error}"
                )
            }
        }
        random_delay(200, 400).await;
        let token1_encoded = query_escape(token1);
        let mut anonymous_data =
            format!("vk_join_link={join_url}&name={escaped_name}&access_token={token1_encoded}");
        let anonymous_url = format!(
            "https://api.vk.ru/method/calls.getAnonymousToken?v=5.275&client_id={}",
            query_escape(&credential.client_id)
        );
        let mut captcha_attempts = 0usize;
        let token2 = loop {
            let response = post_form(client, &anonymous_url, &anonymous_data, &profile).await?;
            if let Some(error) = response.get("error") {
                check_fatal_call(&response)?;
                let captcha = VkCaptchaError::from_json(error)?;
                if captcha.redirect_uri.is_empty() || captcha.session_token.is_empty() {
                    bail!("VK API error: {error}");
                }
                if captcha_attempts >= 3 {
                    bail!("CAPTCHA_WAIT_REQUIRED");
                }
                captcha_attempts += 1;
                let success = self
                    .captcha
                    .solve(captcha_client, saved_profile, stream_id, &captcha)
                    .await
                    .map_err(|error| anyhow::anyhow!("CAPTCHA_WAIT_REQUIRED: {error}"))?;
                let attempt =
                    if captcha.captcha_attempt.is_empty() || captcha.captcha_attempt == "0" {
                        "1"
                    } else {
                        &captcha.captcha_attempt
                    };
                anonymous_data = format!(
                    "vk_join_link={join_url}&name={escaped_name}&captcha_key=&captcha_sid={}&is_sound_captcha=0&success_token={}&captcha_ts={}&captcha_attempt={}&access_token={token1_encoded}",
                    query_escape(&captcha.captcha_sid),
                    query_escape(&success),
                    query_escape(&captcha.captcha_timestamp),
                    query_escape(attempt)
                );
                continue;
            }
            break json_string(&response, &["response", "token"])?.to_owned();
        };
        random_delay(100, 150).await;
        let session_data = format!(
            r#"{{"version":2,"device_id":"{}","client_version":1.1,"client_type":"SDK_JS"}}"#,
            Uuid::new_v4()
        );
        let login_data = format!(
            "session_data={}&method=auth.anonymLogin&format=JSON&application_key=CGMMEJLGDIHBABABA",
            query_escape(&session_data)
        );
        let login = post_form(
            client,
            "https://calls.okcdn.ru/fb.do",
            &login_data,
            &profile,
        )
        .await?;
        let session_key = json_string(&login, &["session_key"])?;
        random_delay(100, 150).await;
        let join = format!(
            "joinLink={join_link}&isVideo=false&protocolVersion=5&capabilities=2F7F&anonymToken={}&method=vchat.joinConversationByLink&format=JSON&application_key=CGMMEJLGDIHBABABA&session_key={}",
            query_escape(&token2),
            query_escape(session_key)
        );
        let response = post_form(client, "https://calls.okcdn.ru/fb.do", &join, &profile).await?;
        parse_turn_credentials(&response)
    }
}

fn browser_client_for_profile(cookie_jar: Arc<Jar>, profile: &Profile) -> Result<Client> {
    let (browser, os) = browser_identity(profile);
    build_browser_client(cookie_jar, browser, os)
}

/// The captcha's browser: its page and its API requests as VK ID's page sends them (card p3-request-shape-like-web).
pub(crate) fn captcha_client_for_profile(cookie_jar: Arc<Jar>, profile: &Profile) -> Result<crate::vk_web::Web> {
    let (browser, os) = browser_identity(profile);
    let builder = Client::builder()
        .impersonate(browser)
        .impersonate_os(os)
        .timeout(Duration::from_secs(20))
        .cookie_provider(cookie_jar)
        .redirect(primp::redirect::Policy::limited(10))
        .dns_resolver(dns::global());
    crate::vk_web::Web::new(builder, &crate::profiles::accept_language())
}

fn browser_identity(profile: &Profile) -> (Impersonate, ImpersonateOS) {
    (profile.impersonate, profile.os)
}

fn build_browser_client(cookie_jar: Arc<Jar>, browser: Impersonate, os: ImpersonateOS) -> Result<Client> {
    let builder = Client::builder()
        .impersonate(browser)
        .impersonate_os(os)
        .timeout(Duration::from_secs(20))
        .cookie_provider(cookie_jar)
        .redirect(primp::redirect::Policy::limited(10))
        .dns_resolver(dns::global());
    let mut client = builder
        .build()
        .context("failed to initialize HTTP client")?;
    client.headers_mut().clear();
    Ok(client)
}

fn browser_headers(profile: &Profile) -> Result<header::HeaderMap> {
    let mut headers = header::HeaderMap::with_capacity(14);
    if !profile.user_agent.is_empty() {
        headers.insert(
            header::USER_AGENT,
            header::HeaderValue::from_str(&profile.user_agent)?,
        );
    }
    if !profile.sec_ch_ua.is_empty() {
        headers.insert(
            "sec-ch-ua",
            header::HeaderValue::from_str(&profile.sec_ch_ua)?,
        );
    }
    if !profile.sec_ch_ua_mobile.is_empty() {
        headers.insert(
            "sec-ch-ua-mobile",
            header::HeaderValue::from_str(&profile.sec_ch_ua_mobile)?,
        );
    }
    if !profile.sec_ch_ua_platform.is_empty() {
        headers.insert(
            "sec-ch-ua-platform",
            header::HeaderValue::from_str(&profile.sec_ch_ua_platform)?,
        );
    }
    headers.insert(header::ACCEPT, header::HeaderValue::from_static("*/*"));
    headers.insert(
        header::ACCEPT_LANGUAGE,
        header::HeaderValue::from_static("ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7"),
    );
    headers.insert("dnt", header::HeaderValue::from_static("1"));
    Ok(headers)
}

async fn post_empty(client: &Client, endpoint: &str, profile: &Profile) -> Result<Value> {
    let mut headers = header::HeaderMap::with_capacity(4);
    if !profile.user_agent.is_empty() {
        headers.insert(
            header::USER_AGENT,
            header::HeaderValue::from_str(&profile.user_agent)?,
        );
    }
    headers.insert(header::ACCEPT, header::HeaderValue::from_static("*/*"));
    headers.insert(
        header::ACCEPT_ENCODING,
        header::HeaderValue::from_static("gzip, deflate, br, zstd"),
    );
    headers.insert(
        header::ACCEPT_LANGUAGE,
        header::HeaderValue::from_static("en-GB,en;q=0.9"),
    );
    let response = client.post(endpoint).headers(headers).send().await?;
    let body = response.bytes().await?;
    serde_json::from_slice(&body).with_context(|| {
        format!(
            "unmarshal JSON: {}",
            String::from_utf8_lossy(body.get(..body.len().min(200)).unwrap_or_default())
        )
    })
}

async fn post_form(
    client: &Client,
    endpoint: &str,
    data: &str,
    profile: &Profile,
) -> Result<Value> {
    let mut headers = browser_headers(profile)?;
    headers.insert(
        header::CONTENT_TYPE,
        header::HeaderValue::from_static("application/x-www-form-urlencoded"),
    );
    headers.insert(
        header::ORIGIN,
        header::HeaderValue::from_static("https://vk.ru"),
    );
    headers.insert(
        header::REFERER,
        header::HeaderValue::from_static("https://vk.ru/"),
    );
    headers.insert(
        "sec-fetch-site",
        header::HeaderValue::from_static("same-site"),
    );
    headers.insert("sec-fetch-mode", header::HeaderValue::from_static("cors"));
    headers.insert("sec-fetch-dest", header::HeaderValue::from_static("empty"));
    headers.insert("priority", header::HeaderValue::from_static("u=1, i"));
    let response = client
        .post(endpoint)
        .headers(headers)
        .body(data.to_owned())
        .send()
        .await?;
    let body = response.bytes().await?;
    serde_json::from_slice(&body).with_context(|| {
        format!(
            "decode response: {}",
            String::from_utf8_lossy(body.get(..body.len().min(200)).unwrap_or_default())
        )
    })
}

fn is_vk_flood_control(code: i64, message: &str) -> bool {
    code == 9 || code == 7 || message.to_ascii_lowercase().contains("flood control")
}

fn is_vk_rate_limit(code: i64, message: &str) -> bool {
    code == 6
        || code == 29
        || message.to_ascii_lowercase().contains("too many requests")
        || message.to_ascii_lowercase().contains("rate limit")
}

/// Whether a stream whose guest entry (the VK Calls path) failed with `error` goes on to the old
/// entry, where VK's captcha is solved. Not after a dead call, a closed guest entry, a rate limit or a
/// network failure: the old entry would meet the same. Only the guest modes (`vkcalls`, `legacy`) reach it;
/// neither of the app's ways enters as a guest since VK closed it (2026-12-02).
fn captcha_entry_follows(error: &anyhow::Error) -> bool {
    error.downcast_ref::<CallUnavailable>().is_none()
        && error.downcast_ref::<GuestEntryClosed>().is_none()
        && error.downcast_ref::<VkRateLimitError>().is_none()
        && !is_network_or_dns_error(error)
}

fn is_network_or_dns_error(error: &anyhow::Error) -> bool {
    let lower = format!("{error:#}").to_ascii_lowercase();
    [
        "dns",
        "connect",
        "connection",
        "timed out",
        "timeout",
        "network",
        "unreachable",
        "reset",
        "broken pipe",
        "io error",
        "os error",
    ]
    .iter()
    .any(|marker| lower.contains(marker))
}

fn check_vk_error(response: &Value) -> Result<()> {
    let Some(error) = response.get("error") else {
        return Ok(());
    };
    check_fatal_call(response)?;
    let code = error_code(error.get("error_code"));
    if code == 14 {
        return Err(VkCaptchaError::from_json(error)?.into());
    }
    let message = vk_error_message(error).to_owned();
    if is_vk_flood_control(code, &message) {
        return Err(VkRateLimitError {
            limit_type: VkRateLimitType::FloodControl,
            code,
            message,
            cooldown: Duration::from_secs(60),
        }
        .into());
    }
    if is_vk_rate_limit(code, &message) {
        return Err(VkRateLimitError {
            limit_type: VkRateLimitType::RateLimit,
            code,
            message,
            cooldown: Duration::from_secs(60),
        }
        .into());
    }
    bail!("VK API error: error_code={code} {message}")
}

fn check_fatal_call(response: &Value) -> Result<()> {
    let Some(error) = response.get("error") else {
        return Ok(());
    };
    let code = error_code(error.get("error_code"));
    let message = vk_error_message(error);
    if is_guest_entry_closed(code, message) {
        return Err(GuestEntryClosed {
            code,
            message: message.to_owned(),
        }
        .into());
    }
    if is_fatal_call_error(code, message) {
        return Err(CallUnavailable {
            code,
            message: message.to_owned(),
        }
        .into());
    }
    Ok(())
}

// The call's end and VK's closed guest entry are read as the server reads them («С сервера»): one copy
pub(crate) use crate::vk_calls::{is_fatal_call_error, is_guest_entry_closed};
#[cfg(test)]
use crate::vk_calls::is_fatal_call_code;

fn vk_error_message(error: &Value) -> &str {
    error
        .get("error_msg")
        .or_else(|| error.get("message"))
        .and_then(Value::as_str)
        .unwrap_or_default()
}

fn check_ok_error(response: &Value) -> Result<()> {
    let code = error_code(response.get("error_code"));
    if code != 0 {
        let message = vk_error_message(response).to_owned();
        if is_guest_entry_closed(code, &message) {
            return Err(GuestEntryClosed { code, message }.into());
        }
        if is_fatal_call_error(code, &message) {
            return Err(CallUnavailable { code, message }.into());
        }
        if is_vk_flood_control(code, &message) {
            return Err(VkRateLimitError {
                limit_type: VkRateLimitType::FloodControl,
                code,
                message,
                cooldown: Duration::from_secs(60),
            }
            .into());
        }
        if is_vk_rate_limit(code, &message) {
            return Err(VkRateLimitError {
                limit_type: VkRateLimitType::RateLimit,
                code,
                message,
                cooldown: Duration::from_secs(60),
            }
            .into());
        }
        bail!("OK CDN API error: error_code={code} {message}");
    }
    Ok(())
}

fn error_code(value: Option<&Value>) -> i64 {
    match value {
        Some(Value::Number(number)) => number
            .as_i64()
            .or_else(|| number.as_u64().and_then(|value| i64::try_from(value).ok()))
            .or_else(|| number.as_f64().map(|value| value as i64))
            .unwrap_or_default(),
        Some(Value::String(value)) => value.parse().unwrap_or_default(),
        _ => 0,
    }
}

pub(crate) fn parse_turn_credentials(response: &Value) -> Result<TurnCredentials> {
    let (username, password, urls) = crate::vk_calls::turn_server_of(response, crate::turn_endpoint::is_supported_turn_uri)?;
    let addresses: Vec<Arc<str>> =
        urls.into_iter().filter(|url| crate::turn_endpoint::is_supported_turn_uri(url)).map(Arc::from).collect();
    if addresses.is_empty() {
        bail!("no valid TURN addresses found");
    }
    Ok(TurnCredentials {
        look: crate::ice::Look::Vk,
        username: Arc::from(username),
        password: Arc::from(password),
        server_addresses: addresses.into(),
    })
}

fn json_string<'a>(value: &'a Value, path: &[&str]) -> Result<&'a str> {
    let mut current = value;
    for key in path {
        current = current
            .get(*key)
            .with_context(|| format!("missing key {key}"))?;
    }
    current.as_str().context("expected string")
}

fn json_number(value: &Value, path: &[&str]) -> Result<f64> {
    let mut current = value;
    for key in path {
        current = current
            .get(*key)
            .with_context(|| format!("missing key {key}"))?;
    }
    current.as_f64().context("expected number")
}

fn query_escape(value: &str) -> String {
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    let mut output = String::with_capacity(value.len());
    for byte in value.bytes() {
        match byte {
            b' ' => output.push('+'),
            b'a'..=b'z' | b'A'..=b'Z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                output.push(byte as char)
            }
            _ => {
                output.push('%');
                output.push(HEX.get((byte >> 4) as usize).copied().unwrap_or(b'0') as char);
                output.push(HEX.get((byte & 0x0f) as usize).copied().unwrap_or(b'0') as char);
            }
        }
    }
    output
}

const VK_CALLS_ATTEMPTS: u32 = 3;

/// The pause after a failed VK Calls attempt, as a (min, max) range in ms; None after the last one.
/// A network/DNS error waits 1 s, then 2 s; any other error 300–500 ms.
fn vk_calls_retry_delay(attempt: u32, network: bool) -> Option<(u64, u64)> {
    if attempt >= VK_CALLS_ATTEMPTS {
        return None;
    }
    Some(if network {
        let ms = 1000 * u64::from(attempt);
        (ms, ms)
    } else {
        (300, 500)
    })
}

async fn random_delay(minimum_ms: u64, maximum_ms: u64) {
    let delay = minimum_ms + rand::random::<u64>() % (maximum_ms - minimum_ms + 1);
    tokio::time::sleep(Duration::from_millis(delay)).await;
}

fn unix_seconds() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs() as i64
}

const BUILTIN_VK_CREDENTIALS: [(&str, &str); 2] = [
    ("8202606", "lMRsTiMCyPnp5vfoldmn"),
    ("6287487", "MuAxFaKDYDOICzGnEOhp"),
];

fn load_credentials(client_ids: &[String]) -> Vec<VkCredentials> {
    let from_ids: Vec<_> = client_ids
        .iter()
        .map(|id| id.trim())
        .filter_map(|id| {
            BUILTIN_VK_CREDENTIALS
                .iter()
                .find(|(known, _)| *known == id)
                .map(|(_, secret)| VkCredentials {
                    client_id: Arc::from(id),
                    client_secret: Arc::from(*secret),
                })
        })
        .collect();
    if !from_ids.is_empty() {
        return from_ids;
    }
    if let Some(value) = crate::settings::var("CSQTT_VK_CREDENTIALS") {
        let parsed: Vec<_> = value
            .split(',')
            .filter_map(|pair| pair.trim().split_once(':'))
            .filter(|(id, secret)| !id.trim().is_empty() && !secret.trim().is_empty())
            .map(|(id, secret)| VkCredentials {
                client_id: Arc::from(id.trim()),
                client_secret: Arc::from(secret.trim()),
            })
            .collect();
        if !parsed.is_empty() {
            return parsed;
        }
    }
    BUILTIN_VK_CREDENTIALS
        .iter()
        .map(|(id, secret)| VkCredentials {
            client_id: Arc::from(*id),
            client_secret: Arc::from(*secret),
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::profiles::profile;

    fn auth_of(mode: &str, events: &Events) -> VkAuth {
        VkAuth::new(
            mode,
            profile("chrome", ""),
            &[],
            CaptchaSolver::new("auto", tokio_util::sync::CancellationToken::new()),
            None,
            None,
            None,
            events.clone(),
        )
    }

    #[test]
    fn the_account_mode_is_learned_never_read_as_a_guest_mode() {
        let events = Events::new(false);
        for (given, held) in [
            ("account", "account"),
            ("ACCOUNT", "account"),
            ("auto_js", "auto_js"),
            ("legacy", "legacy"),
            ("links", "links"),
            ("vkcalls", "vkcalls"),
            ("something", "vkcalls"),
        ] {
            assert_eq!(auth_of(given, &events).mode.as_ref(), held, "{given}");
        }
    }

    #[tokio::test]
    async fn the_account_modes_never_fall_back_to_a_guest() {
        // no account, no broker: the stream fails, and no guest request is made (it would need the network)
        let events = Events::new(true);
        for mode in ["account", "auto_js"] {
            let error = crate::vk_account::tests::failed(auth_of(mode, &events).get_credentials("hash", 100).await);
            assert!(!format!("{error:#}").contains("VK Calls"), "{mode}: {error:#}");
        }
    }

    #[test]
    fn a_refused_account_is_said_once_and_fatal() {
        let events = Events::new(true);
        let auth = auth_of("account", &events);
        // an ordinary error says nothing
        auth.note_account_failure(&anyhow::anyhow!("API 6: Too many requests per second"));
        // a dead account, seen by two streams (with context around it): one event, fatal
        for stream in 1..=2 {
            let error = anyhow::Error::from(crate::vk_account::VkAccountUnusable {
                code: 18,
                message: "User was deleted or banned".to_owned(),
            })
            .context(format!("сессия своего звонка #{stream}"));
            auth.note_account_failure(&error);
        }
        // a captcha the solver could not take: said once, not fatal
        for _ in 0..2 {
            auth.note_account_failure(
                &VkCaptchaRefused {
                    detail: "капча неизвестного вида".to_owned(),
                }
                .into(),
            );
        }
        let errors: Vec<Value> = events
            .captured()
            .into_iter()
            .filter(|(kind, _)| kind == "ERROR")
            .map(|(_, payload)| serde_json::from_str(&payload).unwrap())
            .collect();
        assert_eq!(errors.len(), 2);
        assert_eq!(errors[0]["code"], "VK_ACCOUNT_18");
        assert_eq!(errors[0]["fatal"], true);
        assert!(errors[0]["message"].as_str().unwrap().contains("API 18"));
        assert_eq!(errors[1]["code"], "VK_CAPTCHA");
        assert_eq!(errors[1]["fatal"], false);
        assert!(errors[1]["message"].as_str().unwrap().starts_with("VK просит капчу"));
    }

    #[test]
    fn a_closed_guest_entry_is_never_a_dead_call() {
        for (code, message) in [
            (960, "Call requires auth: anonymous calls are disabled"),
            (9005, "Call requires auth: anonymous calls are disabled"),
            (100, "anonymous calls are disabled"),
            // the codes alone, whatever the words: each is read by its number too
            (960, "Call requires auth"),
            (9005, "Access denied"),
        ] {
            let vk = serde_json::json!({"error": {"error_code": code, "error_msg": message}});
            let error = check_vk_error(&vk).unwrap_err();
            assert!(error.downcast_ref::<GuestEntryClosed>().is_some(), "{code}");
            assert!(error.downcast_ref::<CallUnavailable>().is_none(), "{code}");
            let ok = serde_json::json!({"error_code": code, "error_msg": message});
            assert!(check_ok_error(&ok).unwrap_err().downcast_ref::<GuestEntryClosed>().is_some());
            assert!(!captcha_entry_follows(&check_vk_error(&vk).unwrap_err()));
        }
        assert!(!is_fatal_call_code(9005));
        for code in [951, 954, 9000, 9004, 9006, 9999] {
            assert!(is_fatal_call_code(code), "{code}");
        }
    }

    #[test]
    fn captcha_entry_follows_only_a_failure_that_may_pass() {
        assert!(captcha_entry_follows(&anyhow::anyhow!("VK error 14: Captcha needed")));
        assert!(!captcha_entry_follows(&CallUnavailable { code: 9000, message: String::new() }.into()));
        assert!(!captcha_entry_follows(&GuestEntryClosed { code: 960, message: String::new() }.into()));
        assert!(!captcha_entry_follows(&anyhow::anyhow!("connection reset by peer")));
    }

    #[test]
    fn vk_calls_retry_backoff() {
        assert_eq!(vk_calls_retry_delay(1, true), Some((1000, 1000)));
        assert_eq!(vk_calls_retry_delay(2, true), Some((2000, 2000)));
        assert_eq!(vk_calls_retry_delay(3, true), None);
        assert_eq!(vk_calls_retry_delay(1, false), Some((300, 500)));
        assert_eq!(vk_calls_retry_delay(2, false), Some((300, 500)));
        assert_eq!(vk_calls_retry_delay(3, false), None);
        assert!(vk_calls_retry_delay(VK_CALLS_ATTEMPTS + 1, false).is_none());
    }

    #[test]
    fn query_escape_matches_go() {
        assert_eq!(query_escape("x y*~тест"), "x+y%2A~%D1%82%D0%B5%D1%81%D1%82");
    }

    #[test]
    fn error_code_matches_go_number_and_string_values() {
        assert_eq!(error_code(Some(&serde_json::json!(951))), 951);
        assert_eq!(error_code(Some(&serde_json::json!("954"))), 954);
        assert_eq!(error_code(Some(&serde_json::json!(14.0))), 14);
    }

    #[test]
    fn vk_errors_flood_control_and_rate_limits_are_classified_as_vk_rate_limit_errors() {
        for (code, msg, expected_type) in [
            (
                6,
                "Too many requests per second",
                VkRateLimitType::RateLimit,
            ),
            (
                7,
                "Permission to perform this action is denied: flood control",
                VkRateLimitType::FloodControl,
            ),
            (9, "Flood control", VkRateLimitType::FloodControl),
            (29, "Rate limit reached", VkRateLimitType::RateLimit),
        ] {
            let response = serde_json::json!({
                "error": {
                    "error_code": code,
                    "error_msg": msg
                }
            });
            let err = check_vk_error(&response).unwrap_err();
            let limit = err
                .downcast_ref::<VkRateLimitError>()
                .expect("must be VkRateLimitError");
            assert_eq!(limit.limit_type, expected_type);
            assert_eq!(limit.code, code);
            assert_eq!(limit.cooldown, Duration::from_secs(60));
            assert!(err.to_string().contains(&code.to_string()));
            assert!(!err.to_string().contains("CAPTCHA_WAIT_REQUIRED"));
        }
    }

    #[test]
    fn ok_join_call_not_found_is_non_retryable() {
        let response = serde_json::json!({
            "error_code": 951,
            "error_msg": "Call not found"
        });
        let error = check_ok_error(&response).unwrap_err();
        assert!(error.downcast_ref::<CallUnavailable>().is_some());
    }

    #[test]
    fn browser_headers_omit_user_agent_when_profile_has_no_override() {
        let profile = profile("chrome", "");
        let headers = browser_headers(&profile).unwrap();
        assert!(
            headers.get(header::USER_AGENT).is_none(),
            "UA should not be set in browser_headers when profile.user_agent is empty"
        );
        assert!(headers.get(header::ACCEPT_LANGUAGE).is_some());
        assert!(headers.get("dnt").is_some());
    }

    #[test]
    fn selected_profiles_keep_tls_and_http_identity_aligned() {
        let firefox = profile("firefox", "");
        let safari = profile("safari", "");
        let chrome = profile("chrome", "");
        let edge = profile("edge", "");
        let opera = profile("opera", "");
        let (fb, _fo) = browser_identity(&firefox);
        let (sb, _so) = browser_identity(&safari);
        let (cb, _co) = browser_identity(&chrome);
        let (eb, _eo) = browser_identity(&edge);
        let (ob, _oo) = browser_identity(&opera);
        assert!(
            matches!(
                fb,
                Impersonate::FirefoxV140
                    | Impersonate::FirefoxV146
                    | Impersonate::FirefoxV147
                    | Impersonate::FirefoxV148
            ),
            "Firefox profile should have Firefox impersonate, got {:?}",
            fb
        );
        assert!(
            matches!(
                sb,
                Impersonate::SafariV18_5 | Impersonate::SafariV26 | Impersonate::SafariV26_3
            ),
            "Safari profile should have Safari impersonate, got {:?}",
            sb
        );
        assert!(
            matches!(
                cb,
                Impersonate::ChromeV144
                    | Impersonate::ChromeV145
                    | Impersonate::ChromeV146
                    | Impersonate::ChromeV147
                    | Impersonate::ChromeV148
            ),
            "Chrome profile should have Chrome impersonate, got {:?}",
            cb
        );
        assert!(
            matches!(
                eb,
                Impersonate::EdgeV144
                    | Impersonate::EdgeV145
                    | Impersonate::EdgeV146
                    | Impersonate::EdgeV147
                    | Impersonate::EdgeV148
            ),
            "Edge profile should have Edge impersonate, got {:?}",
            eb
        );
        assert!(
            matches!(
                ob,
                Impersonate::OperaV126
                    | Impersonate::OperaV127
                    | Impersonate::OperaV128
                    | Impersonate::OperaV129
                    | Impersonate::OperaV130
                    | Impersonate::OperaV131
            ),
            "Opera profile should have Opera impersonate, got {:?}",
            ob
        );
        assert!(
            browser_headers(&firefox)
                .unwrap()
                .get("sec-ch-ua")
                .is_none()
        );
        assert!(
            browser_headers(&safari)
                .unwrap()
                .get("sec-ch-ua-platform")
                .is_none()
        );
        assert!(
            matches!(_so, ImpersonateOS::MacOS | ImpersonateOS::IOS),
            "Safari profile should use an Apple platform, got {:?}",
            _so
        );
    }

    #[test]
    fn invalid_saved_profile_header_returns_error() {
        let profile = Profile {
            user_agent: "valid\r\ninjected: value".into(),
            ..Profile::default()
        };
        assert!(browser_headers(&profile).is_err());
    }

    #[test]
    fn turn_credentials_keep_all_standard_turn_endpoints_from_mixed_vk_list() {
        let credentials = parse_turn_credentials(&serde_json::json!({
            "turn_server": {
                "username": "user",
                "credential": "pass",
                "urls": [
                    "turn:udp-one.example:3478?transport=udp",
                    "turn:tcp.example:3478?transport=tcp",
                    "turns:tls.example:5349?transport=tcp",
                    "udp-two.example:3478",
                    "TURN:udp-three.example:3478?TRANSPORT=UDP"
                ]
            }
        }))
        .unwrap();
        assert_eq!(
            credentials
                .server_addresses
                .iter()
                .map(AsRef::as_ref)
                .collect::<Vec<&str>>(),
            vec![
                "turn:udp-one.example:3478?transport=udp",
                "turn:tcp.example:3478?transport=tcp",
                "turns:tls.example:5349?transport=tcp",
                "udp-two.example:3478",
                "TURN:udp-three.example:3478?TRANSPORT=UDP"
            ]
        );
    }

    #[test]
    fn turn_credentials_accept_tcp_tls_only_turn_lists() {
        let result = parse_turn_credentials(&serde_json::json!({
            "turn_server": {
                "username": "user",
                "credential": "pass",
                "urls": [
                    "turn:tcp.example:3478?transport=tcp",
                    "turns:tls.example:5349"
                ]
            }
        }));
        assert!(result.is_ok());
    }

    #[test]
    fn turn_credentials_accept_single_url_and_ice_servers_format() {
        let res1 = parse_turn_credentials(&serde_json::json!({
            "turn_server": {
                "username": "user",
                "password": "pass",
                "url": "turn:127.0.0.1:3478?transport=udp"
            }
        }))
        .unwrap();
        assert_eq!(
            res1.server_addresses[0].as_ref(),
            "turn:127.0.0.1:3478?transport=udp"
        );

        let res2 = parse_turn_credentials(&serde_json::json!({
            "iceServers": [{
                "username": "user2",
                "credential": "pass2",
                "urls": "turns:turn.example.com:5349"
            }]
        }))
        .unwrap();
        assert_eq!(
            res2.server_addresses[0].as_ref(),
            "turns:turn.example.com:5349"
        );
    }
}
