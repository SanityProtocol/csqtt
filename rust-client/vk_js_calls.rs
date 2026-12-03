//! «Свой звонок» (`auto_js`): the account's own call — one per account (memory around-api-only-what-vk-site-does),
//! a fresh session per credential set (that spreads its sets over relay hosts, M2), every request on the account of
//! `vk_account.rs` (its token, the install's device id, its gate).

use crate::auth::{TurnCredentials, parse_turn_credentials};
use crate::vk_account::{Account, Site, VK_API_VERSION, VK_APP_ID, owned};
use anyhow::{Context, Result, bail};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::{collections::HashSet, sync::Arc, time::Duration};
use tokio::sync::Mutex;
use uuid::Uuid;

pub const MAX_ACCOUNT_CREDENTIALS: usize = 15;
/// The id a run's own requests (the creator's) are logged under.
const CREATOR_STREAM: usize = 0;

#[derive(Clone)]
pub struct ActiveCalls {
    account: Arc<Account>,
    session: crate::vk_account::ApiSession,
    conversation_ids: Vec<String>,
}

pub struct CredentialBroker {
    account: Arc<Account>,
    conversation_id: String,
    issued_credentials: Arc<Mutex<HashSet<[u8; 32]>>>,
}

pub struct StartedCalls {
    pub hashes: Vec<String>,
    pub active: ActiveCalls,
    pub credential_broker: Arc<CredentialBroker>,
}

pub async fn start(account: Arc<Account>, multiple_devices: bool) -> Result<StartedCalls> {
    account.gate().pass().await;
    let session = account.open_session(CREATOR_STREAM).await?;
    let info = account
        .ok_call(&session, "system.getInfo", &[], CREATOR_STREAM)
        .await?;
    if info.get("serverTime").is_none() {
        bail!("system.getInfo: нет serverTime");
    }
    crate::log_error!("[VK JS] Сессия Calls подтверждена");

    let conversation_id = Uuid::new_v4().to_string();
    let payload = serde_json::json!({
        "is_video": true,
        "with_join_link": true,
        "join_by_link": true,
        "community_user_id": 0,
        "caller_app_id": VK_APP_ID
    })
    .to_string();
    let protocol_version = if multiple_devices { "6" } else { "5" };
    let call = account
        .ok_call(
            &session,
            "vchat.startConversation",
            &[
                ("conversationId", conversation_id.as_str()),
                ("isVideo", "true"),
                ("protocolVersion", protocol_version),
                ("createJoinLink", "true"),
                ("payload", payload.as_str()),
                ("onlyAdminCanShareMovie", "false"),
                ("externalIds", ""),
            ],
            CREATOR_STREAM,
        )
        .await;
    let hash = call.and_then(|call| {
        call.get("join_link")
            .and_then(Value::as_str)
            .and_then(join_hash)
            .map(str::to_owned)
            .context("нет join_link")
    });
    let active = ActiveCalls {
        account: account.clone(),
        session,
        conversation_ids: vec![conversation_id.clone()],
    };
    let credential_broker = Arc::new(CredentialBroker {
        account,
        conversation_id,
        issued_credentials: Arc::new(Mutex::new(HashSet::new())),
    });
    match hash {
        Ok(hash) => {
            active.account.gate().succeeded();
            crate::log_error!("[VK JS] Звонок создан");
            Ok(StartedCalls {
                hashes: vec![hash],
                active,
                credential_broker,
            })
        }
        Err(error) => {
            crate::log_error!("[VK JS] Звонок не создан: {error:#}");
            let _ = tokio::time::timeout(Duration::from_secs(8), active.leave_creator()).await;
            Err(error).context("vchat.startConversation")
        }
    }
}

impl CredentialBroker {
    /// One credential set of the own call: a fresh session of the account (the install's device id, M7) and its
    /// `vchat.getConversationParams`, after the account's gate.
    pub async fn get_credentials(&self, credential_id: usize) -> Result<TurnCredentials> {
        if !(1..=MAX_ACCOUNT_CREDENTIALS).contains(&credential_id) {
            bail!("id набора своего звонка вне диапазона: {credential_id}");
        }
        let stream_id = credential_id * 100;
        self.account.gate().pass().await;
        let session = self
            .account
            .open_session(stream_id)
            .await
            .with_context(|| format!("сессия своего звонка #{credential_id}"))?;
        let params = self
            .account
            .ok_call(
                &session,
                "vchat.getConversationParams",
                &[("conversationId", self.conversation_id.as_str())],
                stream_id,
            )
            .await
            .with_context(|| format!("vchat.getConversationParams #{credential_id}"))?;
        self.account.gate().succeeded();
        let credentials = parse_turn_credentials(&params)?;
        let fingerprint = credential_fingerprint(&credentials);
        {
            let mut issued = self.issued_credentials.lock().await;
            if !issued.insert(fingerprint) {
                bail!("свой звонок вернул повторный TURN-набор для сессии #{credential_id}");
            }
        }
        crate::log_error!(
            "[VK JS] Креды аккаунта {credential_id}/{MAX_ACCOUNT_CREDENTIALS} готовы · независимая сессия"
        );
        Ok(credentials)
    }
}

fn credential_fingerprint(credentials: &TurnCredentials) -> [u8; 32] {
    let mut digest = Sha256::new();
    digest.update(credentials.username.as_bytes());
    digest.update([0]);
    digest.update(credentials.password.as_bytes());
    for address in credentials.server_addresses.iter() {
        digest.update([0]);
        digest.update(address.as_bytes());
    }
    digest.finalize().into()
}

impl ActiveCalls {
    pub async fn leave_creator(self) {
        let total = self.conversation_ids.len();
        let mut finished = 0usize;
        for conversation_id in &self.conversation_ids {
            let left = self
                .account
                .ok_call(
                    &self.session,
                    "vchat.hangupConversation",
                    &[("conversationId", conversation_id.as_str()), ("reason", "HUNGUP")],
                    CREATOR_STREAM,
                )
                .await;
            if left.is_ok() {
                finished += 1;
            }
        }
        crate::log_error!("[VK JS] Создатель вышел из звонков {finished}/{total}");
    }

    pub async fn finish(self) {
        let total = self.conversation_ids.len();
        let account = self.account;
        let conversation_ids = self.conversation_ids;
        let finished = tokio::time::timeout(Duration::from_secs(2), async move {
            let mut finished = 0usize;
            for conversation_id in conversation_ids {
                let token = account.current_token();
                let value = account
                    .request(
                        &format!(
                            "https://api.vk.ru/method/calls.forceFinish?v={VK_API_VERSION}&client_id={VK_APP_ID}"
                        ),
                        owned(&[("call_id", conversation_id.as_str()), ("access_token", &*token)]),
                        Site::Vk,
                        CREATOR_STREAM,
                    )
                    .await;
                if value.is_ok_and(|value| crate::vk_account::Answer::of(&value, Site::Vk) == crate::vk_account::Answer::Ok) {
                    finished += 1;
                }
            }
            finished
        })
        .await
        .unwrap_or(0);
        crate::log_error!("[VK JS] Звонки завершены {finished}/{total}");
    }
}

fn join_hash(value: &str) -> Option<&str> {
    let trimmed = value.trim().trim_end_matches('/');
    if trimmed.is_empty() {
        return None;
    }
    Some(trimmed.rsplit('/').next().unwrap_or(trimmed))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::vk_account::tests::{Script, account_with, call_token_ok, failed, login_ok, turn_ok};

    #[test]
    fn join_hash_supports_raw_and_full_links() {
        assert_eq!(join_hash("hash"), Some("hash"));
        assert_eq!(join_hash("https://vk.ru/call/join/hash/"), Some("hash"));
        assert_eq!(join_hash(""), None);
    }

    #[test]
    fn account_credentials_are_bounded_to_fifteen_sessions() {
        assert_eq!(MAX_ACCOUNT_CREDENTIALS, 15);
    }

    #[tokio::test(start_paused = true)]
    async fn the_own_call_runs_on_the_installs_device_id_with_a_fresh_session_per_set() {
        let script = Arc::new(Script::default());
        script.answer("messages.getCallToken", call_token_ok());
        script.answer("auth.anonymLogin", login_ok("creator"));
        script.answer("system.getInfo", serde_json::json!({"serverTime": 1}));
        script.answer(
            "vchat.startConversation",
            serde_json::json!({"join_link": "https://vk.ru/call/join/own-hash"}),
        );
        for (session, user) in [("s1", "u1"), ("s2", "u2")] {
            script.answer("messages.getCallToken", call_token_ok());
            script.answer("auth.anonymLogin", login_ok(session));
            script.answer("vchat.getConversationParams", turn_ok(user));
        }
        let (account, _) = account_with(&script, "install-dev", None);
        let started = start(account, false).await.unwrap();
        assert_eq!(started.hashes, ["own-hash"]);
        let broker = started.credential_broker;
        assert_eq!(broker.get_credentials(1).await.unwrap().username.as_ref(), "u1");
        assert_eq!(broker.get_credentials(2).await.unwrap().username.as_ref(), "u2");
        let sent = script.sent.lock().unwrap().clone();
        // every session on the one id the app gave: M7 measured the relay spread holds with it
        let ids: Vec<_> = sent
            .iter()
            .filter(|(method, _)| method == "auth.anonymLogin")
            .map(|(_, fields)| fields.iter().find(|(key, _)| key == "device_id").unwrap().1.clone())
            .collect();
        assert_eq!(ids, ["install-dev", "install-dev", "install-dev"]);
        // a set's params ask the own call, on that set's own session
        let params: Vec<_> = sent
            .iter()
            .filter(|(method, _)| method == "vchat.getConversationParams")
            .map(|(_, fields)| fields.iter().find(|(key, _)| key == "session_key").unwrap().1.clone())
            .collect();
        assert_eq!(params, ["s1", "s2"]);
        assert!(broker.get_credentials(16).await.is_err());
    }

    #[tokio::test(start_paused = true)]
    async fn an_ended_own_call_is_a_dead_call() {
        let script = Arc::new(Script::default());
        script.answer("messages.getCallToken", call_token_ok());
        script.answer("auth.anonymLogin", login_ok("creator"));
        script.answer("system.getInfo", serde_json::json!({"serverTime": 1}));
        script.answer(
            "vchat.startConversation",
            serde_json::json!({"join_link": "https://vk.ru/call/join/own"}),
        );
        script.answer("messages.getCallToken", call_token_ok());
        script.answer("auth.anonymLogin", login_ok("s1"));
        script.answer(
            "vchat.getConversationParams",
            serde_json::json!({"error_code": 951, "error_msg": "Call not found"}),
        );
        let (account, _) = account_with(&script, "d", None);
        let started = start(account, false).await.unwrap();
        let error = failed(started.credential_broker.get_credentials(1).await);
        assert!(
            error.chain().any(|cause| cause.downcast_ref::<crate::auth::CallUnavailable>().is_some()),
            "{error:#}"
        );
        assert_eq!(
            format!("{error:#}"),
            "vchat.getConversationParams #1: vchat.getConversationParams: VK returns error: Call not found (error_code=951)"
        );
    }

    #[test]
    fn credential_fingerprint_covers_identity_secret_and_endpoints() {
        let credentials = TurnCredentials {
            username: Arc::from("user-a"),
            password: Arc::from("secret-a"),
            server_addresses: vec![Arc::from("192.0.2.1:19302")].into(),
        };
        let mut changed = credentials.clone();
        changed.username = Arc::from("user-b");
        assert_ne!(
            credential_fingerprint(&credentials),
            credential_fingerprint(&changed)
        );
        changed = credentials.clone();
        changed.password = Arc::from("secret-b");
        assert_ne!(
            credential_fingerprint(&credentials),
            credential_fingerprint(&changed)
        );
        changed = credentials.clone();
        changed.server_addresses = vec![Arc::from("192.0.2.2:19302")].into();
        assert_ne!(
            credential_fingerprint(&credentials),
            credential_fingerprint(&changed)
        );
    }
}
