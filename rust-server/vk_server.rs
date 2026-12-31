//! «С сервера» (plan VK-ACCOUNT-ENTRY §4c D1–D9, card p3-vk-server-calls): the server hands its clients TURN logins
//! made by VK Teams guests (card p3-teams-guests, plan CALL-PROVIDERS §3.5) — no account at all — or, when VK refuses
//! its guests or does not answer them, under ONE VK account of its own if the owner gave one. So a client needs no VK
//! account at all, and since card p3-teams-guests neither does the server.
//!
//! - **Guests first, per login** (plan CALL-PROVIDERS §2.2.2): the server has no run and no «Авторизация»; each login it
//!   makes tries a guest, then the account. A closed path costs one refused request a login, and the server is back on
//!   guests by itself when VK lets them in again. A limit or a captcha holds the guest gate; it never moves to the
//!   account. A guest login names two relay hosts with ten allocations each, its own (M-T1): rule (a) below and the
//!   host hold are the ACCOUNT's, so guest logins take no host and are held by nothing.
//!
//! - **The account** (D2): its `login.vk.ru` cookies (or a pasted token), sealed with AES-256-GCM under a key file only
//!   the server reads (0600), beside the store but never in it — so the panel's export, which writes the store, can
//!   never carry it. The server mints VK's web token from the cookies itself and keeps the rotated ones (M4).
//! - **The call** (D3): one own call, made at the first need and again when VK says it ended. A login outlives its call
//!   (measured 2026-12-04, M19: an ended call's logins still allocate and refresh 15 min after), so nothing keeps it up.
//! - **Logins** (D4): a client is its password and its B6 device. Each 10 streams get a group of TWO logins on two relay
//!   hosts, and no two unexpired logins of the server ever share a host: a host's 10 relays are the ACCOUNT's, and a
//!   client's dropped relays hold its host ~600 s for every login of it (M18), so a reconnect takes the group's other
//!   login. A login is handed out until VK's own end (8 h) less 30 min, and the same ones go to a reconnect.
//! - **Two providers** (card p3-dion, plan CALL-PROVIDERS §15, D30/D37): VK, or Dion (`dion_server.rs`) — the store's
//!   `prov` names the main one, the other is the reserve. Each login tries the main's path (VK: a guest, then the account;
//!   Dion: a guest of the server's room), then the reserve's when the main gave none for any reason but its own gate (a
//!   limit, a captcha): the server's network failing toward the main says nothing of a phone's path to either's relays.
//! - **Delivery** (D5): through the tunnel (`TURNLOGINS` at GETCONF and from a sweep when a group has under 1 h left),
//!   kept by the app for its next start, and — for a first start, before any tunnel — one request straight to the
//!   tunnel's UDP port (Q30, `turn_logins`), answered only to a holder of a password.

use crate::dion_server::Dion;
use crate::protocol::DeviceKey;
use crate::turn_logins::{self, Login, Logins, refusal};
use crate::vk_calls::{self, Answer, Gate, NoLink, Site};
use crate::vk_http::{Http, Reply};
use crate::vk_teams::{self, Refusal};
use crate::vk_web::{Page, VK_CALLS, until_sent};
use anyhow::{Context, Result, anyhow, bail};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::sync::{Arc, Mutex as StdMutex};
use std::time::Duration;

pub const STREAMS_PER_GROUP: u32 = 10;
pub const LOGINS_PER_GROUP: usize = 2;
const MAX_GROUPS: u32 = 10;
/// A login is handed out until VK's own end less this.
const END_MARGIN_SECS: u64 = 30 * 60;
/// A relay host stays held this long past VK's end of its login: a client's live allocations go on to VK's end, and the
/// ones a network switch dropped hold the host for their lifetime after (M13, M18: ~600 s)
const HOST_HOLD_AFTER_END_SECS: u64 = 600;
/// The most streams one direct request is answered with now: ONE group (two logins); the rest of a run's groups come through
/// the tunnel at its first connect (the review's F3). Card p3-teams-guests: a VK Teams guest's login took ~2.5 s on
/// alb-onyx (six requests, each its own TLS connection), so two groups — four guests — overran DIRECT_ANSWER_WITHIN on a
/// fresh device's first ask (M-T11 (b): «busy» at 12 s); one group's two answer within it, by guests or by the account.
pub const DIRECT_MAX_STREAMS: u32 = STREAMS_PER_GROUP;
/// The longest the server keeps a direct request waiting before it answers «busy» — well inside the client's 20 s; the
/// logins being made are kept for its next ask (the review's F3)
pub const DIRECT_ANSWER_WITHIN: Duration = Duration::from_secs(12);
/// A group with less than this left is made again (at a reconnect, or by the sweep while the client runs).
const REFRESH_BELOW_SECS: u64 = 60 * 60;
/// A connected client's FIRST group is made again when less than this is left of it (card p3-from-server-start): whoever
/// leaves the tunnel can start again for about 4 h without reaching the server, and one group starts a run. Not every group,
/// and never while the ACCOUNT makes the logins: its login holds two relay hosts to VK's end + 10 min, 38 hosts were seen
/// (M17), and a first group made every 3.5 h instead of 6.5 h would hold 1.9 times as many for it.
const FIRST_REFRESH_BELOW_SECS: u64 = 4 * 60 * 60;
/// After a login that could not be made no early renewal is tried for anybody for this long: the group it is for has hours
/// left, and the sweep would ask VK again every 5 minutes for each client.
const EARLY_RETRY_SECS: u64 = 30 * 60;
pub const SWEEP_EVERY: Duration = Duration::from_secs(5 * 60);
/// A params answer on a host a login already holds is asked again on the same session, then on a new one.
const PARAMS_PER_SESSION: usize = 3;
const SESSIONS_PER_LOGIN: usize = 3;
/// VK's web token lives 900 s (M4); the server mints a new one after this.
const TOKEN_REMINT_SECS: u64 = 12 * 60;
/// The direct request: one answer a password per this, and per source address at most this many a minute.
const DIRECT_PER_KEY_SECS: u64 = 5;
/// A client resends its request every 1.5 s for up to 20 s, and many clients may share one address (a carrier's NAT).
const DIRECT_PER_SOURCE_PER_MIN: u32 = 60;
/// An answered ask is kept for as long as any of its requests opens (made within ±REQUEST_WINDOW_SECS of the server's
/// clock): a replay from another address stays silent and one from its own gets the same logins again, never a new ask
/// to VK (the review's backlog B1: with 120 s, a request replayed 2–10 min after its answer was answered anew, to any
/// address — the one probe left that named the server; the operator, 2026-12-09: «Fix now»).
const ANSWERED_KEEP_SECS: u64 = 2 * turn_logins::REQUEST_WINDOW_SECS;
const KEY_FILE: &str = "vk-account.key";
pub(crate) const SEALED_FILE: &str = "vk-account.sealed";
/// The issued logins, sealed with the account's key: a restart keeps rule (a) and «the same ones to a reconnect» (F5)
const LOGINS_FILE: &str = "vk-logins.sealed";
/// The account mint's words for VK's 429: the mint's caller reads it as a limit ([Refused::Limited]).
const MINT_LIMITED: &str = "VK просит подождать";
/// And its words when VK says the cookies sign no one in, or gives no token for another reason.
const MINT_SIGNED_OUT: &str = "вход в VK закончился";
const MINT_NO_TOKEN: &str = "VK не выдал токен";
/// Between two links of a check: a person looking through them, never a burst.
pub(crate) const CHECK_SPACING: Duration = Duration::from_millis(1500);
/// VK's answer about one link: whoever pressed is waiting.
const CHECK_WAITS: Duration = Duration::from_secs(20);
/// The live test's switch (card p3-teams-guests, M-T11 (c)): `off` — the server tries no guest, as if VK had closed them.
pub const GUESTS_ENV: &str = "CSQTT_VK_GUESTS";
/// A guest that got no answer (20 s at most, three tries a request) is not asked again for this long while the server
/// holds an account to make its logins: every login of an issue, a direct request's among them, would otherwise wait it
/// out (the review's F5). A refusal costs one fast request, and keeps its rule of a guest every login.
const GUEST_RETRY_AFTER_NO_ANSWER_SECS: u64 = 5 * 60;

pub fn now_secs() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|elapsed| elapsed.as_secs())
        .unwrap_or(0)
}

/// The server's VK account as it is kept (sealed).
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct Account {
    /// The `login.vk.ru` cookies of a sign-in or a pasted `Cookie` header; empty for a pasted token.
    #[serde(default)]
    pub cookies: String,
    /// A pasted (permanent) token; empty for cookies, whose web tokens are minted.
    #[serde(default)]
    pub token: String,
    pub user_id: String,
    /// How it came: `sign-in` (the owner's «Войти в VK»), `move` («Перенести» from the phone), `paste` (a token or
    /// cookie pasted in the app or the panel).
    pub via: String,
    /// The server's own device id for its calls sessions (M7: one id keeps the relay spread).
    pub device_id: String,
    pub added: u64,
    /// What VK said when it refused the account (its sign-in ended); empty while it works. Nothing is issued then.
    #[serde(default)]
    pub refused: String,
}

/// The account as the panel and the app read it (`GET /api/vk-account`): never its cookies or token.
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct Status {
    /// `none`, `ok` or `broken`.
    pub state: &'static str,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub user_id: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub via: String,
    /// Logins made under the account, handed out and not yet ended (guests' logins are not the account's).
    pub issued: usize,
    /// `ok` while VK lets the server's guests in (or none was tried yet), `closed` since a guest was refused or not
    /// answered — the account then makes the logins (card p3-teams-guests).
    pub guests: &'static str,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub refused: String,
    /// When VK last asked the account for a captcha (Unix s; card p3-vk-url): the server has no one to solve it and waits,
    /// and the owner reads it on the account's card. Cleared by the account's next success, a give, a removal.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub captcha: Option<u64>,
}

/// The sealed file and its key (D2).
pub struct Store {
    dir: PathBuf,
}

impl Store {
    pub fn new(dir: PathBuf) -> Self {
        Self { dir }
    }

    fn key(&self, create: bool) -> Result<Option<[u8; 32]>> {
        let path = self.dir.join(KEY_FILE);
        match std::fs::read(&path) {
            Ok(bytes) if bytes.len() == 32 => Ok(Some(bytes.try_into().expect("32 bytes"))),
            Ok(_) => bail!("{} повреждён", path.display()),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound && create => {
                let mut key = [0u8; 32];
                rand::RngCore::fill_bytes(&mut rand::thread_rng(), &mut key);
                write_private(&path, &key)?;
                Ok(Some(key))
            }
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(None),
            Err(error) => Err(error).with_context(|| format!("чтение {}", path.display())),
        }
    }

    /// A sealed file of the server's (`file`, sealed with `aad` under the one key): its plain bytes, None when absent.
    pub(crate) fn load_sealed(&self, file: &str, aad: &'static [u8]) -> Result<Option<Vec<u8>>> {
        let path = self.dir.join(file);
        let sealed = match std::fs::read_to_string(&path) {
            Ok(text) => text,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(None),
            Err(error) => return Err(error).with_context(|| format!("чтение {}", path.display())),
        };
        let key = self.key(false)?.context("нет ключа сервера")?;
        Ok(Some(open_with(&key, aad, sealed.trim())?))
    }

    pub(crate) fn save_sealed(&self, file: &str, aad: &'static [u8], plain: &[u8]) -> Result<()> {
        let key = self.key(true)?.expect("created");
        write_private(&self.dir.join(file), seal_with(&key, aad, plain)?.as_bytes())
    }

    pub(crate) fn remove_file(&self, file: &str) -> Result<()> {
        match std::fs::remove_file(self.dir.join(file)) {
            Ok(()) => Ok(()),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(()),
            Err(error) => Err(error.into()),
        }
    }

    pub fn load(&self) -> Result<Option<Account>> {
        let path = self.dir.join(SEALED_FILE);
        let sealed = match std::fs::read_to_string(&path) {
            Ok(text) => text,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(None),
            Err(error) => return Err(error).with_context(|| format!("чтение {}", path.display())),
        };
        let key = self.key(false)?.context("нет ключа аккаунта VK сервера")?;
        let plain = open(&key, sealed.trim())?;
        Ok(Some(serde_json::from_slice(&plain).context("аккаунт VK сервера не читается")?))
    }

    pub fn save(&self, account: &Account) -> Result<()> {
        let key = self.key(true)?.expect("created");
        let sealed = seal(&key, &serde_json::to_vec(account)?)?;
        write_private(&self.dir.join(SEALED_FILE), sealed.as_bytes())
    }

    /// The issued logins as last kept; none when there are none, or they do not open (a new key: they go).
    fn load_table(&self) -> Table {
        let Ok(sealed) = std::fs::read_to_string(self.dir.join(LOGINS_FILE)) else {
            return Table::default();
        };
        let Ok(Some(key)) = self.key(false) else {
            return Table::default();
        };
        open(&key, sealed.trim())
            .ok()
            .and_then(|plain| serde_json::from_slice::<KeptTable>(&plain).ok())
            .map(Table::from)
            .unwrap_or_default()
    }

    /// Sealed with the account's key, made when there is none yet: a server whose guests make every login keeps its table
    /// across a restart too (card p3-teams-guests, the review's N6); «Убрать» takes the account, never the key.
    fn save_table(&self, table: &Table) -> Result<()> {
        let key = self.key(true)?.expect("created");
        let sealed = seal(&key, &serde_json::to_vec(&KeptTable::from(table))?)?;
        write_private(&self.dir.join(LOGINS_FILE), sealed.as_bytes())
    }

    pub fn remove(&self) -> Result<()> {
        match std::fs::remove_file(self.dir.join(SEALED_FILE)) {
            Ok(()) => Ok(()),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(()),
            Err(error) => Err(error.into()),
        }
    }
}

pub(crate) fn write_private(path: &std::path::Path, bytes: &[u8]) -> Result<()> {
    use std::io::Write;
    use std::os::unix::fs::OpenOptionsExt;
    // a temporary name of each file's own: the key and the sealed files never write through one name
    let mut name = path.file_name().map(|name| name.to_os_string()).unwrap_or_default();
    name.push(".tmp");
    let temporary = path.with_file_name(name);
    let mut file = std::fs::OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .mode(0o600)
        .open(&temporary)
        .with_context(|| format!("запись {}", temporary.display()))?;
    file.write_all(bytes)?;
    file.sync_all()?;
    std::fs::rename(&temporary, path).with_context(|| format!("запись {}", path.display()))
}

pub(crate) const VK_AAD: &[u8] = b"csqtt vk account";

fn seal(key: &[u8; 32], plain: &[u8]) -> Result<String> {
    seal_with(key, VK_AAD, plain)
}

fn open(key: &[u8; 32], sealed: &str) -> Result<Vec<u8>> {
    open_with(key, VK_AAD, sealed)
}

/// Sealed with AES-256-GCM, `aad` naming what it is (the VK account and its table, the Dion account).
fn seal_with(key: &[u8; 32], aad: &'static [u8], plain: &[u8]) -> Result<String> {
    use aws_lc_rs::aead::{AES_256_GCM, Aad, LessSafeKey, Nonce, UnboundKey};
    use base64::Engine;
    let mut nonce = [0u8; 12];
    rand::RngCore::fill_bytes(&mut rand::thread_rng(), &mut nonce);
    let sealing = LessSafeKey::new(UnboundKey::new(&AES_256_GCM, key).map_err(|_| anyhow!("ключ"))?);
    let mut buffer = plain.to_vec();
    sealing
        .seal_in_place_append_tag(Nonce::assume_unique_for_key(nonce), Aad::from(aad), &mut buffer)
        .map_err(|_| anyhow!("шифрование аккаунта VK"))?;
    let mut out = nonce.to_vec();
    out.extend_from_slice(&buffer);
    Ok(base64::engine::general_purpose::STANDARD.encode(out))
}

fn open_with(key: &[u8; 32], aad: &'static [u8], sealed: &str) -> Result<Vec<u8>> {
    use aws_lc_rs::aead::{AES_256_GCM, Aad, LessSafeKey, Nonce, UnboundKey};
    use base64::Engine;
    let bytes = base64::engine::general_purpose::STANDARD.decode(sealed).context("аккаунт VK сервера повреждён")?;
    if bytes.len() < 12 + 16 {
        bail!("аккаунт VK сервера повреждён");
    }
    let (nonce, rest) = bytes.split_at(12);
    let opening = LessSafeKey::new(UnboundKey::new(&AES_256_GCM, key).map_err(|_| anyhow!("ключ"))?);
    let mut buffer = rest.to_vec();
    let plain = opening
        .open_in_place(
            Nonce::assume_unique_for_key(nonce.try_into().expect("12 bytes")),
            Aad::from(aad),
            &mut buffer,
        )
        .map_err(|_| anyhow!("аккаунт VK сервера не расшифровывается этим ключом"))?;
    Ok(plain.to_vec())
}

/// A cookie header with the `Set-Cookie` lines of an answer merged in: a named cookie takes the new value, an expired
/// one leaves, the rest stay (the app's `VkWebToken.merge`).
pub fn merge_cookies(cookies: &str, set_lines: &[String]) -> String {
    let mut pairs: Vec<(String, String)> = cookies
        .split(';')
        .filter_map(|part| part.trim().split_once('='))
        .map(|(key, value)| (key.trim().to_owned(), value.to_owned()))
        .filter(|(key, _)| !key.is_empty())
        .collect();
    for line in set_lines {
        let parts: Vec<&str> = line.split(';').map(str::trim).collect();
        let Some((key, value)) = parts.first().and_then(|first| first.split_once('=')) else {
            continue;
        };
        let key = key.trim();
        let gone = value.is_empty()
            || value.eq_ignore_ascii_case("deleted")
            || parts.iter().any(|part| {
                let lower = part.to_ascii_lowercase();
                lower == "max-age=0" || lower.starts_with("max-age=-") || (lower.starts_with("expires=") && lower.contains("1970"))
            });
        pairs.retain(|(name, _)| name != key);
        if !gone {
            pairs.push((key.to_owned(), value.to_owned()));
        }
    }
    pairs.iter().map(|(key, value)| format!("{key}={value}")).collect::<Vec<_>>().join("; ")
}

/// Card p3-vk-url: a text holding `access_token=` or `silent_token`, or one that is a web address (VK's «deny» page, the
/// sign-in link itself), is a VK sign-in's address, never a Cookie header (VK's cookies carry neither name, and a header is
/// no address): its refusal then says what the address must be, not that VK took no cookie (the review's F2).
fn is_sign_in_address(text: &str) -> bool {
    let text: String = text.chars().filter(|c| !c.is_whitespace()).collect();   // a wrap may fall inside a name
    text.contains("access_token=") || text.contains("silent_token") || text.starts_with("https://") || text.starts_with("http://")
}

/// Card p3-vk-url: the token of a pasted VK sign-in — a bare `vk1.a.…` token, or the whole address the sign-in ends on
/// (`https://oauth.vk.ru/blank.html#access_token=…&expires_in=0&user_id=…`), under the rules csq-socks (link.py `token`) and
/// the app (VkTokenParse) read it by: whitespace anywhere dropped (a pasted address may wrap); the address's `access_token`
/// has the bare token's shape; a `silent_token` (VK ID's first answer) is asked for once more; a token with a term is refused
/// — the server keeps a pasted token as it is and never renews it. A refusal never repeats the text: it is a secret.
pub fn pasted_token(text: &str) -> Result<String, &'static str> {
    let text: String = text.chars().filter(|c| !c.is_whitespace()).collect();
    if is_token_shape(&text) {
        return Ok(text);
    }
    let fragment = text.split_once('#').map_or("", |(_, fragment)| fragment);
    let field = |name: &str| {
        fragment.split('&').find_map(|pair| pair.split_once('=').filter(|(key, _)| *key == name).map(|(_, value)| percent_decoded(value)))
    };
    let Some(token) = field("access_token") else {
        return Err(if percent_decoded(&text).contains("silent_token") {
            "VK выдал промежуточный адрес (silent_token), а нужен адрес с access_token. Откройте вход VK ещё раз в том же браузере — \
             во второй раз VK отдаст нужный."
        } else {
            "Это не адрес входа VK. Скопируйте весь адрес из адресной строки: он начинается с https://oauth.vk.ru/blank.html#access_token="
        });
    };
    if !is_token_shape(&token) {
        return Err("В адресе нет токена VK. Скопируйте весь адрес из адресной строки: он начинается с https://oauth.vk.ru/blank.html#access_token=");
    }
    if field("expires_in").and_then(|value| value.parse::<u64>().ok()).is_some_and(|secs| secs > 0) {
        return Err("У этого входа есть срок, а нужен бессрочный: откройте вход VK ещё раз — нужен адрес, в котором стоит expires_in=0.");
    }
    Ok(token)
}

/// `^vk1\.a\.[A-Za-z0-9_.-]{20,}$` — the app's VkTokenParse and csq-socks' TOKEN.
fn is_token_shape(text: &str) -> bool {
    text.strip_prefix("vk1.a.").is_some_and(|rest| {
        rest.len() >= 20 && rest.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'.' | b'-'))
    })
}

/// `%XX` → its byte (a malformed one stays as it is); the rest as it is.
fn percent_decoded(text: &str) -> String {
    let bytes = text.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        let hex = |b: u8| (b as char).to_digit(16);
        if bytes[i] == b'%'
            && let (Some(Some(hi)), Some(Some(lo))) = (bytes.get(i + 1).map(|&b| hex(b)), bytes.get(i + 2).map(|&b| hex(b)))
        {
            out.push((hi * 16 + lo) as u8);
            i += 3;
        } else {
            out.push(bytes[i]);
            i += 1;
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

/// What the owner sends to give the server its account: cookies (a sign-in's, a `Cookie` header) or a token.
#[derive(Debug, Deserialize)]
pub struct Given {
    #[serde(default)]
    pub cookies: String,
    #[serde(default)]
    pub token: String,
    #[serde(default)]
    pub via: String,
}

/// One client's logins: a group per 10 streams.
#[derive(Default)]
struct Client {
    groups: Vec<Vec<Login>>,
    /// The device has connected with its logins at least once (a GETCONF asked for them): from then on its place is B6's
    /// to count, never a direct request's (the operator, 2026-12-04, on the verify's N2: «только ждущие»).
    connected: bool,
}

/// Who asks for a client's logins.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Asker {
    /// A connected session: B6 admitted its device.
    Connected,
    /// A connected session too, whose first group is made again when it ends within [FIRST_REFRESH_BELOW_SECS]; an early
    /// renewal that fails takes nothing away.
    Early,
    /// A direct request before any tunnel: `waiting` is how many of the password's devices may hold logins without having
    /// connected yet (its B6 device limit; None: no limit — the owner's password).
    Direct { waiting: Option<usize> },
}

#[derive(Default)]
struct Table {
    clients: HashMap<(String, DeviceKey), Client>,
    /// Every relay host an unexpired login of the ACCOUNT names, held to VK's end of the last one there and the drop
    /// hold after it (rule (a)); guests' logins take none
    hosts: HashMap<String, u64>,
    /// The usernames of the logins the account made (the status's count), to VK's end of each
    account_made: HashMap<String, u64>,
}

/// [Table] as it is kept on disk (sealed).
#[derive(Serialize, Deserialize)]
struct KeptTable {
    clients: Vec<KeptClient>,
    hosts: Vec<(String, u64)>,
    #[serde(default)]
    account_made: Vec<(String, u64)>,
}

#[derive(Serialize, Deserialize)]
struct KeptClient {
    password: String,
    device: Option<u128>,
    groups: Vec<Vec<Login>>,
    connected: bool,
}

impl From<&Table> for KeptTable {
    fn from(table: &Table) -> Self {
        Self {
            clients: table
                .clients
                .iter()
                .map(|((password, device), client)| {
                    let id = match device {
                        DeviceKey::Id(id) => Some(*id),
                        DeviceKey::Legacy => None,
                    };
                    KeptClient { password: password.clone(), device: id, groups: client.groups.clone(), connected: client.connected }
                })
                .collect(),
            hosts: table.hosts.iter().map(|(host, until)| (host.clone(), *until)).collect(),
            account_made: table.account_made.iter().map(|(name, until)| (name.clone(), *until)).collect(),
        }
    }
}

impl From<KeptTable> for Table {
    fn from(kept: KeptTable) -> Self {
        let mut table = Table::default();
        for client in kept.clients {
            let device = client.device.map_or(DeviceKey::Legacy, DeviceKey::Id);
            table.clients.insert((client.password, device), Client { groups: client.groups, connected: client.connected });
        }
        table.hosts = kept.hosts.into_iter().collect();
        table.account_made = kept.account_made.into_iter().collect();
        table.prune(now_secs());
        table
    }
}

impl Table {
    fn prune(&mut self, now: u64) {
        self.hosts.retain(|_, until| *until > now);
        self.account_made.retain(|_, until| *until > now);
        for client in self.clients.values_mut() {
            for group in &mut client.groups {
                group.retain(|login| login.until > now);
            }
            client.groups.retain(|group| !group.is_empty());
        }
        self.clients.retain(|_, client| !client.groups.is_empty());
    }

    /// The account's logins handed out and not yet ended.
    fn issued(&self, now: u64) -> usize {
        self.clients
            .values()
            .flat_map(|client| &client.groups)
            .flatten()
            .filter(|login| login.until > now && self.account_made.contains_key(&login.username))
            .count()
    }
}

struct Session {
    api_url: String,
    session_key: String,
}

/// Why logins were not made.
#[derive(Debug, PartialEq, Eq)]
pub enum Refused {
    /// No account, or VK refused it.
    NoAccount,
    /// The password's devices already hold logins: no more of them (B6's limit, the review's F2).
    Devices,
    /// VK limited the account, asked for a captcha, or could not be reached: later.
    Busy(String),
    /// A limit or a captcha holds a provider's gate (card p3-dion): later — and never the reserve's turn (D30).
    Limited(String),
}

impl Refused {
    pub fn code(&self) -> &'static str {
        match self {
            Self::NoAccount => refusal::NO_ACCOUNT,
            Self::Devices => refusal::DEVICES,
            Self::Busy(_) | Self::Limited(_) => refusal::BUSY,
        }
    }
}

pub struct VkServer {
    store: Store,
    http: Arc<dyn Http>,
    /// The second provider (card p3-dion): the server's Dion account, its room's guests
    pub dion: Dion,
    /// Who made the last login handed out: the panel's «Сейчас логины даёт» (in memory)
    minting: StdMutex<Option<Maker>>,
    /// The guest gate (plan CALL-PROVIDERS §3.3): ≥ 400 ms between two guests, a limit's pause; the account has its own
    guest_gate: Gate,
    /// When VK last refused or left unanswered a guest of the server (None: guests work, or none was tried)
    guests_closed: StdMutex<Option<u64>>,
    /// [GUESTS_ENV] `off`: no guest is tried (the live test's «guests closed»)
    guests_off: bool,
    /// Until when a guest with no answer is not asked again while the account can make the login ([GUEST_RETRY_AFTER_NO_ANSWER_SECS])
    guests_unanswered_until: StdMutex<u64>,
    account: StdMutex<Option<Account>>,
    /// When VK last asked the account for a captcha ([Status::captcha]; in memory).
    captcha: StdMutex<Option<u64>>,
    /// The last web token minted from the cookies, and when it was minted.
    token: tokio::sync::Mutex<Option<(String, u64)>>,
    call: tokio::sync::Mutex<Option<String>>,
    gate: Gate,
    table: StdMutex<Table>,
    /// No early renewal before this ([EARLY_RETRY_SECS])
    early_after: StdMutex<u64>,
    issuing: tokio::sync::Mutex<()>,
    direct: StdMutex<Direct>,
    /// The live worker-1 session of each client that reads `TURNLOGINS` (pushes, the sweep).
    pushes: StdMutex<HashMap<(String, DeviceKey), u64>>,
    /// Card p3-teams-links: wakes the keeper of the server's VK Teams links at once (the way became «По ссылкам»)
    pub teams_wake: tokio::sync::Notify,
    /// Card p3-keeper-again: a link is lacking and the keeper asks for it again within minutes, not at its hour (the panel says which)
    pub teams_soon: std::sync::atomic::AtomicBool,
    /// When each of the server's VK Teams links was last joined by its check (in memory: a pass runs at start)
    teams_checked: StdMutex<HashMap<String, u64>>,
    /// The owner's press on «Ссылка VK» being answered ([crate::teams_links]): one at a time
    pub(crate) vk_making: tokio::sync::Mutex<()>,
    /// What the last check found of each VK link, by its hash: whether its call was there, and when (in memory)
    vk_checked: StdMutex<HashMap<String, (bool, u64)>>,
}

#[derive(Default)]
struct Direct {
    /// When each password's last fresh request was taken.
    by_password: HashMap<String, u64>,
    by_source: HashMap<std::net::IpAddr, (u64, u32)>,
    /// Asks already answered: when, the address, the password and the logins. A resend of the ask from the same address
    /// gets them again, sealed anew — to that address only (an answer is never reflected to another: the review's F20).
    answered: HashMap<turn_logins::Ask, Answered>,
    in_flight: HashSet<turn_logins::Ask>,
}

/// Where a direct request came from.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Source {
    Address(std::net::IpAddr),
    /// A DNS question (card p3-dns-question): the resolver's address says nothing of who asks, and one ask comes through
    /// several.
    Dns,
}

struct Answered {
    at: u64,
    source: Source,
    password: String,
    logins: Logins,
}

/// What `take_direct` decided for one request.
#[derive(Debug, PartialEq, Eq)]
pub enum DirectStep {
    /// Silent: a resend while its ask is made, another address's replay, one too soon after its password's last.
    Ignore,
    /// The logins its ask was answered with (a resend from its address), to seal anew.
    Again(Logins),
    /// A fresh request of this password.
    Fresh { password: String, request: turn_logins::Request },
}

impl VkServer {
    pub fn new(dir: PathBuf, http: Box<dyn Http>) -> Self {
        let guests_off = std::env::var(GUESTS_ENV).is_ok_and(|value| value.trim().eq_ignore_ascii_case("off"));
        if guests_off {
            eprintln!("[VK SERVER] {GUESTS_ENV}=off: гости VK Teams не используются (тест)");
        }
        Self::build(dir, http, guests_off)
    }

    fn build(dir: PathBuf, http: Box<dyn Http>, guests_off: bool) -> Self {
        let http: Arc<dyn Http> = Arc::from(http);
        let dion = Dion::new(Store::new(dir.clone()), http.clone());
        let store = Store::new(dir);
        let account = match store.load() {
            Ok(account) => account,
            Err(error) => {
                eprintln!("[VK SERVER] Аккаунт VK сервера не прочитан: {error:#}");
                None
            }
        };
        let table = store.load_table();
        Self {
            store,
            http,
            dion,
            minting: StdMutex::new(None),
            guest_gate: Gate::default(),
            guests_closed: StdMutex::new(guests_off.then(now_secs)),
            guests_off,
            guests_unanswered_until: StdMutex::new(0),
            account: StdMutex::new(account),
            captcha: StdMutex::new(None),
            token: tokio::sync::Mutex::new(None),
            call: tokio::sync::Mutex::new(None),
            gate: Gate::default(),
            table: StdMutex::new(table),
            early_after: StdMutex::new(0),
            issuing: tokio::sync::Mutex::new(()),
            direct: StdMutex::new(Direct::default()),
            pushes: StdMutex::new(HashMap::new()),
            teams_wake: tokio::sync::Notify::new(),
            teams_soon: std::sync::atomic::AtomicBool::new(false),
            teams_checked: StdMutex::new(HashMap::new()),
            vk_making: tokio::sync::Mutex::new(()),
            vk_checked: StdMutex::new(HashMap::new()),
        }
    }

    fn account(&self) -> Option<Account> {
        crate::lock_unpoison(&self.account).clone()
    }

    /// Whether «С сервера» can be offered (D8, as card p3-teams-guests reads it: plan CALL-PROVIDERS §3.5): while
    /// guests give logins (or none was tried yet) or the account VK has not refused does — or, since card p3-dion, while
    /// the server's Dion account works (either provider is the other's reserve, D37: «can mint» needs no order).
    pub fn works(&self) -> bool {
        self.guests_work() || self.account_works() || self.dion.works()
    }

    /// Who made the last login handed out: `vk-guest`, `vk-account` or `dion` (None: none yet).
    pub fn minting(&self) -> Option<&'static str> {
        crate::lock_unpoison(&self.minting).map(Maker::name)
    }

    fn account_works(&self) -> bool {
        self.account().is_some_and(|account| account.refused.is_empty())
    }

    fn guests_work(&self) -> bool {
        crate::lock_unpoison(&self.guests_closed).is_none()
    }

    pub fn status(&self) -> Status {
        let now = now_secs();
        let issued = crate::lock_unpoison(&self.table).issued(now);
        let guests = if self.guests_work() { "ok" } else { "closed" };
        let captcha = *crate::lock_unpoison(&self.captcha);
        match self.account() {
            None => Status { state: "none", user_id: String::new(), via: String::new(), issued, guests, refused: String::new(), captcha: None },
            Some(account) => Status {
                state: if account.refused.is_empty() { "ok" } else { "broken" },
                user_id: account.user_id,
                via: account.via,
                issued,
                guests,
                refused: account.refused,
                captcha,
            },
        }
    }

    /// The account the owner gives (D2): checked with VK first (a web token minted from the cookies, or the token's
    /// call token), its user id learned, then kept sealed in place of any other. The old one's call and token go.
    pub async fn give(&self, given: Given) -> Result<Status> {
        // a pasted line may carry the header's name, in either case: DevTools shows an HTTP/2 request's as «cookie»
        let cookies = given.cookies.trim();
        let cookies = cookies.get(..7).filter(|name| name.eq_ignore_ascii_case("cookie:")).map_or(cookies, |_| &cookies[7..]).trim().to_owned();
        // card p3-vk-url: the whole address the VK sign-in ends on is a token, whichever field it came in — the panel's paste
        // sends anything but a bare token as cookies, and VK's cookies carry neither name. Read before the cookie branch, whose
        // line-break refusal a wrapped address would meet.
        let (cookies, token) = if is_sign_in_address(&cookies) {
            (String::new(), pasted_token(&cookies).map_err(|why| anyhow!(why))?)
        } else if given.token.trim().is_empty() || !cookies.is_empty() {
            (cookies, String::new())
        } else {
            (cookies, pasted_token(&given.token).map_err(|why| anyhow!(why))?)
        };
        let via = match given.via.as_str() {
            "sign-in" | "move" => given.via.clone(),
            _ => "paste".to_owned(),
        };
        let mut account = Account {
            cookies: String::new(),
            token: String::new(),
            user_id: String::new(),
            via,
            device_id: uuid_v4(),
            added: now_secs(),
            refused: String::new(),
        };
        let fresh_token = if !cookies.is_empty() {
            if cookies.contains(['\r', '\n']) {
                bail!("cookie с переводом строки");
            }
            let (token, _until, user_id, rotated) = self.mint_from(&cookies, vk_calls::VK_APP_ID, None).await?;
            account.cookies = rotated;
            account.user_id = user_id;
            Some((token, now_secs()))
        } else if !token.is_empty() {
            account.user_id = self.user_of(&token).await?;
            account.token = token;
            None
        } else {
            bail!("Нужен cookie входа в VK или токен vk1.a.…");
        };
        {
            // saved and taken under the one lock a rotation saves under: a mint's save never writes the old one back
            let mut held = crate::lock_unpoison(&self.account);
            self.store.save(&account)?;
            *held = Some(account);
        }
        *self.token.lock().await = fresh_token;
        *self.call.lock().await = None;
        *crate::lock_unpoison(&self.captcha) = None;
        eprintln!("[VK SERVER] Аккаунт VK сервера задан");
        Ok(self.status())
    }

    /// «Убрать» (the owner): the account leaves the server. Logins handed out live on to their own end (VK's logins
    /// cannot be taken back).
    pub async fn remove(&self) -> Result<Status> {
        self.store.remove()?;
        *crate::lock_unpoison(&self.account) = None;
        *self.token.lock().await = None;
        *self.call.lock().await = None;
        *crate::lock_unpoison(&self.captcha) = None;
        eprintln!("[VK SERVER] Аккаунт VK сервера убран");
        Ok(self.status())
    }

    fn refuse_account(&self, why: String) {
        let mut held = crate::lock_unpoison(&self.account);
        if let Some(account) = held.as_mut()
            && account.refused.is_empty()
        {
            account.refused = why;
            if let Err(error) = self.store.save(account) {
                eprintln!("[VK SERVER] Отказ VK не записан: {error:#}");
            }
            eprintln!("[VK SERVER] Аккаунт VK сервера не работает: войдите заново ({})", account.refused);
        }
    }

    async fn post(&self, url: &str, fields: &[(String, String)], cookie: Option<&str>) -> Result<Reply> {
        self.post_from(None, url, fields, cookie).await
    }

    /// The same, from `page` (None: VK's site).
    async fn post_from(&self, page: Option<Page>, url: &str, fields: &[(String, String)], cookie: Option<&str>) -> Result<Reply> {
        let mut last = None;
        for attempt in 0..3u64 {
            match self.http.post(url, vk_calls::form(fields), cookie, page).await {
                // VK asked to wait: said as its rate limit, so the gate holds every fetch (as the core reads a 429)
                Ok(reply) if reply.status == 429 => {
                    return Ok(Reply {
                        status: 429,
                        set_cookies: Vec::new(),
                        body: serde_json::json!({"error": {"error_code": 429, "error_msg": "HTTP 429: too many requests"}}),
                    });
                }
                Ok(reply) if reply.status >= 500 => last = Some(anyhow!("VK ответил HTTP {}", reply.status)),
                Ok(reply) => return Ok(reply),
                Err(error) => last = Some(error),
            }
            tokio::time::sleep(Duration::from_millis(250 * (attempt + 1))).await;
        }
        Err(last.unwrap_or_else(|| anyhow!("запрос к VK не выполнен")))
    }

    /// A web token of VK's web app `app`, asked from its `page`, from `cookies`: (token, its end, the user id, the cookies with
    /// the rotated ones merged).
    async fn mint_from(&self, cookies: &str, app: u64, page: Option<Page>) -> Result<(String, u64, String, String)> {
        let fields = vk_calls::owned(&[("version", "1"), ("app_id", &app.to_string()), ("access_token", "")]);
        let reply = self.post_from(page, vk_calls::WEB_TOKEN_ENDPOINT, &fields, Some(cookies)).await?;
        if reply.status == 429 {
            // VK asked to wait: the next mint waits out the gate's pause, never asks again at once (the verify of F10)
            let pause = self.gate.hold();
            bail!("{MINT_LIMITED}, пауза {} с", pause.as_secs());
        }
        let Some((token, until, user_id)) = vk_calls::web_token_of(&reply.body) else {
            // only VK's «unauthorized» ends the session (the app's VkWebToken reads it so); any other answer may pass
            let info = ["error_info", "error", "type"]
                .iter()
                .find_map(|key| reply.body.get(*key).filter(|value| !value.is_null()))
                .map(Value::to_string)
                .unwrap_or_default();
            if info.to_ascii_lowercase().contains("unauthorized") {
                bail!("VK не принял cookie: {MINT_SIGNED_OUT}");
            }
            bail!("{MINT_NO_TOKEN}: {}", info.chars().take(80).collect::<String>());
        };
        Ok((token, until, user_id, merge_cookies(cookies, &reply.set_cookies)))
    }

    /// The VK user id of a pasted token (`users.get`).
    async fn user_of(&self, token: &str) -> Result<String> {
        let reply = self
            .post(
                &format!("https://api.vk.ru/method/users.get?v={}", vk_calls::VK_API_VERSION),
                &vk_calls::owned(&[("access_token", token)]),
                None,
            )
            .await?;
        match Answer::of(&reply.body, Site::Vk) {
            Answer::Ok => reply
                .body
                .get("response")
                .and_then(|list| list.get(0))
                .and_then(|user| user.get("id"))
                .and_then(Value::as_u64)
                .map(|id| id.to_string())
                .context("VK не назвал аккаунт этого токена"),
            Answer::StaleToken(code, message) | Answer::Unusable(code, message) => {
                bail!("VK не принял токен (API {code}: {message})")
            }
            answer => bail!("VK: {answer:?}"),
        }
    }

    /// The account's token for a request: a pasted one as it is; for cookies, the last minted while it is fresh, else
    /// a new mint (its rotated cookies kept). `stale`: the token VK just called stale — mint past it.
    async fn token(&self, stale: Option<&str>) -> Result<String, Refused> {
        // the account is read once its turn has come: a mint before this one has rotated the cookies
        let mut held = self.token.lock().await;
        let account = self.account().filter(|account| account.refused.is_empty()).ok_or(Refused::NoAccount)?;
        if account.cookies.is_empty() {
            if stale == Some(account.token.as_str()) {
                self.refuse_account("токен устарел".to_owned());
                return Err(Refused::NoAccount);
            }
            return Ok(account.token);
        }
        if let Some((token, minted)) = held.as_ref()
            && now_secs() < minted + TOKEN_REMINT_SECS
            && stale != Some(token.as_str())
        {
            return Ok(token.clone());
        }
        match self.mint_kept(&account, vk_calls::VK_APP_ID, None).await {
            Ok(token) => {
                *held = Some((token.clone(), now_secs()));
                Ok(token)
            }
            Err(error) if error.to_string().contains(MINT_SIGNED_OUT) => {
                self.refuse_account(MINT_SIGNED_OUT.to_owned());
                Err(Refused::NoAccount)
            }
            // card p3-dion (the review's F11): VK's limit holds the gate — never the reserve's turn (D30)
            Err(error) if error.to_string().contains(MINT_LIMITED) => Err(Refused::Limited(format!("{error:#}"))),
            Err(error) => Err(Refused::Busy(format!("{error:#}"))),
        }
    }

    /// A token minted from `account`'s cookies, the rotated ones kept. Its caller holds [Self::token]'s lock: two mints at once
    /// would each rotate the same cookies.
    async fn mint_kept(&self, account: &Account, app: u64, page: Option<Page>) -> Result<String> {
        let (token, _until, _user, rotated) = self.mint_from(&account.cookies, app, page).await?;
        let mut kept = crate::lock_unpoison(&self.account);
        if let Some(kept) = kept.as_mut()
            && kept.cookies == account.cookies
        {
            kept.cookies = rotated;
            if let Err(error) = self.store.save(kept) {
                eprintln!("[VK SERVER] Новые cookie не записаны: {error:#}");
            }
        }
        Ok(token)
    }

    /// «Создать ссылку» (card p3-vk-link): one planned call of the server's account, as VK's Calls site plans it, and its hash. One
    /// press, one `calls.start` VK reads: a connection that never opened is tried again, a lost answer never, as it may be a call
    /// made. Never waits out a pause of VK's.
    pub(crate) async fn vk_link_made(&self) -> Result<String, NoLink> {
        if !self.account_works() {
            return Err(NoLink::new("account", "рабочего аккаунта VK у сервера нет"));
        }
        let wait = self.gate.wait();
        if wait > crate::teams_links::PRESS_WAITS {
            return Err(NoLink::new("wait", format!("пауза VK, ещё {} с", wait.as_secs())));
        }
        self.gate.pass().await;
        let (token, signed_in) = self.calls_token().await?;
        let body = vk_calls::form(&vk_calls::call_start_fields(&token, now_secs()));
        let endpoint = vk_calls::call_start_endpoint();
        let (asked, tries) = until_sent(|| self.http.post(&endpoint, body.clone(), None, Some(VK_CALLS))).await;
        if tries > 1 {
            eprintln!("[VK SERVER] calls.start: попыток соединения: {tries}");
        }
        let reply = match asked {
            Ok(reply) => reply,
            Err(error) => return Err(NoLink::new("no_answer", format!("calls.start: {error:#}"))),
        };
        let made = vk_calls::call_started(reply.status, &reply.body);
        match (&made, Answer::of(&reply.body, Site::Vk)) {
            (Ok(_), _) => self.gate.succeeded(),
            (Err(_), _) if reply.status == 429 => {
                self.gate.hold();
            }
            // held for the account's other requests too, as any of its answers of this kind
            (Err(_), answer @ (Answer::RateLimited(..) | Answer::Captcha)) => {
                self.fail(answer);
            }
            (Err(no), _) if no.why == "account" && signed_in => return Err(self.account_said(no.detail.clone()).await),
            _ => {}
        }
        made
    }

    /// The token `calls.start` takes, and whether a sign-in's cookies gave it: VK's Calls site's, minted anew; a pasted one as it is.
    async fn calls_token(&self) -> Result<(String, bool), NoLink> {
        let error = {
            let _one = self.token.lock().await;
            let gone = || NoLink::new("account", "рабочего аккаунта VK у сервера нет");
            let account = self.account().filter(|account| account.refused.is_empty()).ok_or_else(gone)?;
            if account.cookies.is_empty() {
                return Ok((account.token, false));
            }
            match self.mint_kept(&account, vk_calls::CALLS_APP_ID, Some(VK_CALLS)).await {
                Ok(token) => return Ok((token, true)),
                Err(error) => format!("{error:#}"),
            }
        };
        Err(if error.contains(MINT_SIGNED_OUT) {
            self.account_said(error).await
        } else if error.contains(MINT_LIMITED) {
            NoLink::new("wait", error)
        } else if error.contains(MINT_NO_TOKEN) {
            NoLink::new("refused", error)
        } else {
            NoLink::new("no_answer", error)
        })
    }

    /// VK's Calls site did not take the account. That alone ends nothing: the account is asked for its ordinary token anew, and
    /// that answer decides, as it does for a login.
    async fn account_said(&self, detail: String) -> NoLink {
        let held = self.token.lock().await.as_ref().map(|(token, _)| token.clone());
        match self.token(held.as_deref()).await {
            Err(Refused::NoAccount) => NoLink::new("account", detail),
            _ => NoLink::new("refused", detail),
        }
    }

    /// Card p3-vk-link: what VK says of each of `links` (a hash, or any link that ends in one), a letter a link in their order: `a`
    /// the call is there, `d` VK says it is not, `u` anything else — and why the rest was not asked, if it was not. Asked with the
    /// server's account and joining nothing, one after another, [CHECK_SPACING] apart. An answer that VK does not take the
    /// account strikes nothing: a login's own request finds that out.
    pub(crate) async fn vk_links_checked(&self, links: &[String]) -> (String, Option<NoLink>) {
        let mut says = String::new();
        let mut cut = None;
        for link in links {
            let Some(hash) = vk_calls::link_hash(link) else {
                says.push('u');
                continue;
            };
            if !says.is_empty() {
                tokio::time::sleep(CHECK_SPACING).await;
            }
            match self.vk_link_says(hash).await {
                Ok(said) => says.push(said),
                Err(no) => {
                    cut = Some(no);
                    break;
                }
            }
        }
        says.extend(std::iter::repeat_n('u', links.len() - says.len()));
        (says, cut)
    }

    /// One link's letter; an error stops the check.
    async fn vk_link_says(&self, hash: &str) -> Result<char, NoLink> {
        let wait = self.gate.wait();
        if wait > crate::teams_links::PRESS_WAITS {
            return Err(NoLink::new("wait", format!("пауза VK, ещё {} с", wait.as_secs())));
        }
        self.gate.pass().await;
        let refused = |refused: Refused| match refused {
            Refused::Limited(why) => NoLink::new("wait", why),
            Refused::Busy(why) => NoLink::new("no_answer", why),
            Refused::NoAccount | Refused::Devices => NoLink::new("account", "рабочего аккаунта VK у сервера нет"),
        };
        let mut token = self.token(None).await.map_err(refused)?;
        let mut renewed = self.account().is_none_or(|account| account.cookies.is_empty());
        loop {
            let (endpoint, fields) = (vk_calls::call_preview_endpoint(), vk_calls::call_preview_fields(&token, hash));
            // the request's tries alone are bounded: a mint cut off would lose the cookies it rotated
            let reply = match tokio::time::timeout(CHECK_WAITS, self.post(&endpoint, &fields, None)).await {
                Ok(Ok(reply)) => reply,
                Ok(Err(error)) => return Err(NoLink::new("no_answer", format!("getCallPreview: {error:#}"))),
                Err(_) => return Err(NoLink::new("no_answer", "getCallPreview: ответа нет")),
            };
            return match Answer::of(&reply.body, Site::Vk) {
                Answer::Ok if (200..300).contains(&reply.status) && reply.body.get("response").is_some() => {
                    self.gate.succeeded();
                    Ok('a')
                }
                Answer::DeadCall(..) => Ok('d'),
                Answer::Unusable(17, message) => Err(NoLink::new("confirm", format!("getCallPreview: 17 {message}"))),
                Answer::StaleToken(..) if !renewed => {
                    renewed = true;
                    token = self.token(Some(&token)).await.map_err(refused)?;
                    continue;
                }
                Answer::StaleToken(code, message) | Answer::Unusable(code, message) => {
                    Err(NoLink::new("account", format!("getCallPreview: {code} {message}")))
                }
                answer @ (Answer::RateLimited(..) | Answer::Captcha) => {
                    self.fail(answer);
                    Err(NoLink::new("wait", "getCallPreview: VK просит подождать"))
                }
                Answer::Ok | Answer::GuestClosed(..) | Answer::StaleSession(..) | Answer::Other(..) => Ok('u'),
            };
        }
    }

    /// What a press on «Проверить» found of `link`.
    pub fn vk_link_seen(&self, link: &str, alive: bool) {
        if let Some(hash) = vk_calls::link_hash(link) {
            crate::lock_unpoison(&self.vk_checked).insert(hash.to_owned(), (alive, now_secs()));
        }
    }

    /// When a VK link was last checked since the server started, and whether its call was there; None: not yet, or VK did not say.
    pub fn vk_checked_at(&self, link: &str) -> Option<(bool, u64)> {
        crate::lock_unpoison(&self.vk_checked).get(vk_calls::link_hash(link)?).copied()
    }

    /// What a non-Ok answer means for the server.
    fn fail(&self, answer: Answer) -> Refused {
        match answer {
            Answer::Unusable(code, message) => {
                self.refuse_account(format!("API {code}: {message}"));
                Refused::NoAccount
            }
            Answer::RateLimited(..) => {
                let pause = self.gate.hold();
                Refused::Limited(format!("лимит запросов VK, пауза {} с", pause.as_secs()))
            }
            Answer::Captcha => {
                // the server has no one to solve it: it waits as for a rate limit, never asks again at once
                *crate::lock_unpoison(&self.captcha) = Some(now_secs());
                let pause = self.gate.hold();
                Refused::Limited(format!("VK просит капчу, пауза {} с", pause.as_secs()))
            }
            other => Refused::Busy(format!("{other:?}")),
        }
    }

    /// A fresh calls session of the account (getCallToken + anonymLogin), after the gate.
    async fn open_session(&self, device_id: &str) -> Result<Session, Refused> {
        self.gate.pass().await;
        let mut token = self.token(None).await?;
        let mut renewed = false;
        let (call_token, api_url) = loop {
            let reply = self
                .post(&vk_calls::call_token_endpoint(), &vk_calls::call_token_fields(&token), None)
                .await
                .map_err(|error| Refused::Busy(format!("{error:#}")))?;
            match Answer::of(&reply.body, Site::Vk) {
                Answer::Ok => break vk_calls::call_token_of(&reply.body).map_err(|error| Refused::Busy(format!("{error:#}")))?,
                Answer::StaleToken(code, message) if renewed || self.account().is_some_and(|a| a.cookies.is_empty()) => {
                    self.refuse_account(format!("API {code}: {message}"));
                    return Err(Refused::NoAccount);
                }
                Answer::StaleToken(..) => {
                    token = self.token(Some(&token)).await?;
                    renewed = true;
                }
                answer => return Err(self.fail(answer)),
            }
        };
        let reply = self
            .post(&api_url, &vk_calls::anonym_login_fields(&call_token, device_id), None)
            .await
            .map_err(|error| Refused::Busy(format!("{error:#}")))?;
        match Answer::of(&reply.body, Site::Ok) {
            Answer::Ok => {}
            answer => return Err(self.fail(answer)),
        }
        let session_key = vk_calls::required_string(&reply.body, "session_key")
            .map_err(|error| Refused::Busy(format!("{error:#}")))?
            .to_owned();
        self.gate.succeeded();
        *crate::lock_unpoison(&self.captcha) = None;
        Ok(Session { api_url, session_key })
    }

    async fn ok_call(&self, session: &Session, method: &str, fields: &[(&str, &str)]) -> Result<Value, Answer> {
        let reply = self
            .post(&session.api_url, &vk_calls::ok_method_fields(fields, method, &session.session_key), None)
            .await
            .map_err(|error| Answer::Other(-1, format!("{error:#}")))?;
        match Answer::of(&reply.body, Site::Ok) {
            Answer::Ok => Ok(reply.body),
            answer => Err(answer),
        }
    }

    /// The server's own call: the one it has, or a new one on `session` (D3).
    async fn conversation(&self, session: &Session, remake: bool) -> Result<String, Refused> {
        let mut call = self.call.lock().await;
        if !remake && let Some(id) = call.as_ref() {
            return Ok(id.clone());
        }
        let id = uuid_v4();
        let fields = vk_calls::start_conversation_fields(&id, false);
        let fields: Vec<(&str, &str)> = fields.iter().map(|(key, value)| (*key, value.as_str())).collect();
        self.ok_call(session, "vchat.startConversation", &fields).await.map_err(|answer| self.fail(answer))?;
        *call = Some(id.clone());
        Ok(id)
    }

    /// One login (plan CALL-PROVIDERS §2.2.2, per mint) in the store's provider order (card p3-dion, D30/D37): the main's
    /// path, then the reserve's when the main gave none for any reason but its own gate — a limit or a captcha holds the
    /// gate and is «busy», never the reserve's turn. Dion is a reserve only with a room to join; VK always is (its guests).
    async fn mint(&self, taken: &HashSet<String>, order: &Order) -> Result<(Login, Maker), Refused> {
        let room = !order.room.is_empty();
        let first = if order.dion_first { self.mint_dion(order, true).await } else { self.mint_vk(taken, room).await };
        let refused = match first {
            Ok(made) => return Ok(self.made(made)),
            Err(Next::Gate(refused)) => return Err(refused),
            Err(Next::Path(refused)) => refused,
        };
        let second = if order.dion_first {
            self.mint_vk(taken, false).await
        } else if room {
            self.mint_dion(order, false).await
        } else {
            return Err(refused);
        };
        match second {
            Ok(made) => Ok(self.made(made)),
            Err(Next::Gate(reserve) | Next::Path(reserve)) => {
                eprintln!("[VK SERVER] Логин не дал ни основной провайдер ({refused:?}), ни запасной ({reserve:?})");
                Err(refused)
            }
        }
    }

    /// A login made: who made it is kept for the panel, and a change of provider said once.
    fn made(&self, (login, maker): (Login, Maker)) -> (Login, Maker) {
        let before = crate::lock_unpoison(&self.minting).replace(maker);
        if before.is_some_and(|before| before.dion() != maker.dion()) {
            eprintln!("[VK SERVER] Логины TURN теперь даёт {}", if maker.dion() { "Dion" } else { "VK" });
        }
        (login, maker)
    }

    /// VK's path: a VK Teams guest's login; when VK refuses the guest or does not answer, the account's — if the server
    /// holds one VK has not refused. `reserve`: another provider can make the login, so a guest with no answer rests.
    async fn mint_vk(&self, taken: &HashSet<String>, reserve: bool) -> Result<(Login, Maker), Next> {
        let account_works = self.account_works();
        let resting = (account_works || reserve) && now_secs() < *crate::lock_unpoison(&self.guests_unanswered_until);
        let guest_failed = if self.guests_off {
            "гости выключены (тест)".to_owned()
        } else if resting {
            "гости VK Teams не отвечали, пауза".to_owned()
        } else {
            match self.guest_login().await {
                Ok(login) => {
                    if crate::lock_unpoison(&self.guests_closed).take().is_some() {
                        eprintln!("[VK SERVER] VK снова пускает гостей: логины гостей");
                    }
                    return Ok((login, Maker::VkGuest));
                }
                Err(GuestFail::Refused(Refusal::RateLimited(detail))) => {
                    return Err(Next::Gate(Refused::Limited(format!("лимит VK для гостей: {detail}"))));
                }
                Err(GuestFail::Refused(Refusal::Captcha)) => {
                    return Err(Next::Gate(Refused::Limited("VK просит капчу у гостя".to_owned())));
                }
                Err(fail) => {
                    if matches!(fail, GuestFail::NoAnswer(_)) {
                        *crate::lock_unpoison(&self.guests_unanswered_until) = now_secs() + GUEST_RETRY_AFTER_NO_ANSWER_SECS;
                    }
                    let mut closed = crate::lock_unpoison(&self.guests_closed);
                    if closed.is_none() {
                        eprintln!("[VK SERVER] Гостей VK Teams не пустили: {fail}");
                    }
                    *closed = Some(now_secs());
                    fail.to_string()
                }
            }
        };
        match self.account() {
            // no account to go on with: the server tries its guests again at the next login
            None => Err(Next::Path(Refused::Busy(format!("{guest_failed}; аккаунта VK сервера нет")))),
            Some(account) if !account.refused.is_empty() => Err(Next::Path(Refused::NoAccount)),
            Some(account) => match self.make_login(&account.device_id, taken).await {
                Ok(login) => Ok((login, Maker::VkAccount)),
                Err(refused @ Refused::Limited(_)) => Err(Next::Gate(refused)),
                Err(refused) => Err(Next::Path(refused)),
            },
        }
    }

    /// Dion's path (card p3-dion): a guest of the server's room. No room yet, or the room gone: nothing now — the keeper
    /// (`teams_links::keeper`, the room's one writer) makes one at its next pass (at start, hourly, when an account is
    /// given). A mint never wakes it: a wake runs the whole pass, VK Teams links' joins included, and mints come often.
    /// `reserve`: VK can make the login, so a guest with no answer rests.
    async fn mint_dion(&self, order: &Order, reserve: bool) -> Result<(Login, Maker), Next> {
        if order.room.is_empty() {
            return Err(Next::Path(Refused::Busy("нет комнаты Dion сервера".to_owned())));
        }
        if reserve && self.dion.resting() {
            return Err(Next::Path(Refused::Busy("Dion не отвечал, пауза".to_owned())));
        }
        match self.dion.login(&order.room).await {
            Ok(login) => Ok((login, Maker::Dion)),
            Err(crate::dion_server::Fail::Refused(crate::dion::Refusal::Limited(detail))) => {
                Err(Next::Gate(Refused::Limited(format!("лимит Dion: {detail}"))))
            }
            Err(fail) => Err(Next::Path(Refused::Busy(fail.to_string()))),
        }
    }

    /// A VK Teams guest's own call (`vk_teams.rs`): its login, the creator hung up at once (a lost answer hangs up the id
    /// sent). After the guest gate; no answer in 20 s, or three transport failures of one request, is «no answer».
    async fn guest_login(&self) -> Result<Login, GuestFail> {
        self.guest(async {
            let body = self.guest_call().await?;
            // card p3-ice-in-channel: a VK Teams guest's login — its streams check as Teams' browser guests do
            login_of(&body)
                .map(|login| Login { kind: crate::turn_logins::KIND_TEAMS.to_owned(), ..login })
                .ok_or_else(|| GuestFail::Refused(Refusal::Closed("в ответе VK нет логина TURN".to_owned())))
        })
        .await
    }

    /// One guest's `steps`, after the server's one guest gate: no answer in 20 s is «no answer»; a limit or a captcha
    /// holds the gate.
    async fn guest<T>(&self, steps: impl std::future::Future<Output = Result<T, GuestFail>>) -> Result<T, GuestFail> {
        self.guest_gate.pass().await;
        let result = match tokio::time::timeout(vk_teams::NO_ANSWER_WITHIN, steps).await {
            Ok(result) => result,
            Err(_) => Err(GuestFail::NoAnswer(format!("гость не получен за {} с", vk_teams::NO_ANSWER_WITHIN.as_secs()))),
        };
        match &result {
            Ok(_) => self.guest_gate.succeeded(),
            Err(GuestFail::Refused(Refusal::RateLimited(_) | Refusal::Captcha)) => {
                let pause = self.guest_gate.hold();
                eprintln!("[VK SERVER] Пауза гостей {} с", pause.as_secs());
            }
            Err(_) => {}
        }
        result
    }

    /// A guest registered with `scope`, to OK's calls session: (its session key, its call token).
    async fn guest_session(&self, scope: &str) -> Result<(String, String), GuestFail> {
        let hex = || uuid_v4().replace('-', "");
        let device_id = hex();
        let (status, body) = self.guest_send(&vk_teams::guest_post(&uuid_v4(), &vk_teams::guest_name(&hex()[..5]), scope)).await?;
        let guest = vk_teams::guest_of(&body, status, now_secs()).map_err(GuestFail::Refused)?;
        let (status, body) = self.guest_send(&vk_teams::session_post(&guest, &device_id)).await?;
        let aimsid = vk_teams::aimsid_of(&body, status).map_err(GuestFail::Refused)?;
        let (status, body) = self.guest_send(&vk_teams::call_token_post(&uuid_v4(), &aimsid)).await?;
        let call_token = vk_teams::call_token_of(&body, status).map_err(GuestFail::Refused)?;
        let (status, body) = self.guest_send(&vk_teams::anonym_login_post(&call_token, &device_id)).await?;
        let session_key = vk_teams::session_key_of(&body, status).map_err(GuestFail::Refused)?;
        Ok((session_key, call_token))
    }

    /// A guest's own call with a join link, its creator hung up at once (a lost answer hangs up the id sent): the
    /// creation's answer — its login (`turn_server`) and its link's code (`join_link`).
    async fn guest_call(&self) -> Result<Value, GuestFail> {
        let (session_key, call_token) = self.guest_session(&vk_teams::own_call_scope(&uuid_v4().replace('-', "")[..12])).await?;
        let conversation_id = uuid_v4();
        let started = self.guest_send(&vk_teams::start_post(&session_key, &call_token, &conversation_id)).await;
        let leave = match &started {
            Ok((_, body)) => vk_teams::conversation_of(body, &conversation_id).to_owned(),
            Err(_) => conversation_id.clone(),
        };
        if self.guest_send(&vk_teams::hangup_post(&session_key, &leave)).await.is_err() {
            eprintln!("[VK SERVER] Создатель гостевого звонка не вышел: ответа нет");
        }
        let (status, body) = started?;
        vk_teams::started(&body, status).map_err(GuestFail::Refused)?;
        Ok(body)
    }

    // ------------------------------------------------------------ the server's VK Teams links (card p3-teams-links)

    /// A new VK Teams link (plan CALL-PROVIDERS §13 S1): a guest's own call with a join link, its creator hung up at once
    /// (M-T2: the link outlives it, M-T9: ≥ 72 h). The whole link, never the bare code.
    pub(crate) async fn teams_link_made(&self) -> Result<String, GuestFail> {
        self.teams_guests_on()?;
        let link = self
            .guest(async {
                let body = self.guest_call().await?;
                let code = body.get("join_link").and_then(Value::as_str).unwrap_or_default();
                let link = vk_teams::link_of(code);
                match vk_teams::link_code(&link) {
                    Some(_) => Ok(link),
                    None => Err(GuestFail::Refused(Refusal::Closed("в ответе VK нет ссылки на звонок".to_owned()))),
                }
            })
            .await;
        let link = self.teams_guests_said(link)?;
        self.teams_checked(&link);
        Ok(link)
    }

    /// How long the next guest waits at the gate now.
    pub(crate) fn guests_wait(&self) -> std::time::Duration {
        self.guest_gate.wait()
    }

    /// The check of one of the server's links (D20, hourly): a fresh guest joins it and hangs up the call the answer
    /// names. `DeadLink`: no guest can join it any more — the keeper replaces it; any other failure says nothing of the link.
    pub(crate) async fn teams_link_joins(&self, link: &str) -> Result<(), GuestFail> {
        let Some(code) = vk_teams::link_code(link) else {
            return Err(GuestFail::Refused(Refusal::DeadLink(0, "не ссылка VK Teams".to_owned())));
        };
        self.teams_guests_on()?;
        let joined = self.guest(async {
            let (session_key, call_token) = self.guest_session(&vk_teams::join_scope(code)).await?;
            let joined = self.guest_send(&vk_teams::join_post(&session_key, &call_token, code)).await;
            if let Ok((_, body)) = &joined
                && let Some(id) = body.get("id").and_then(Value::as_str).filter(|id| !id.is_empty())
                && self.guest_send(&vk_teams::hangup_post(&session_key, id)).await.is_err()
            {
                eprintln!("[VK SERVER] Гость проверки ссылки не вышел из звонка: ответа нет");
            }
            let (status, body) = joined?;
            vk_teams::joined(&body, status).map_err(GuestFail::Refused)
        })
        .await;
        self.teams_guests_said(joined)?;
        self.teams_checked(link);
        Ok(())
    }

    /// The live test's «guests closed» (`CSQTT_VK_GUESTS=off`) holds the keeper's guests too (the review's F5).
    fn teams_guests_on(&self) -> Result<(), GuestFail> {
        if self.guests_off {
            return Err(GuestFail::Refused(Refusal::Closed("гости выключены (тест)".to_owned())));
        }
        Ok(())
    }

    /// What the keeper's guest learned of VK's guests, kept as «С сервера»'s mint keeps it (the review's F4): VK refused the
    /// guest or did not answer — guests closed, which the panel says; a guest got in — guests work again. A dead link, a
    /// limit and a captcha say nothing of guests.
    fn teams_guests_said<T>(&self, result: Result<T, GuestFail>) -> Result<T, GuestFail> {
        match &result {
            Ok(_) => {
                crate::lock_unpoison(&self.guests_closed).take();
            }
            Err(GuestFail::Refused(Refusal::Closed(_)) | GuestFail::NoAnswer(_)) => {
                *crate::lock_unpoison(&self.guests_closed) = Some(now_secs());
            }
            Err(_) => {}
        }
        result
    }

    fn teams_checked(&self, link: &str) {
        crate::lock_unpoison(&self.teams_checked).insert(link.to_owned(), now_secs());
    }

    /// When `link` was last joined (made or checked) since the server started; None: not yet.
    pub fn teams_checked_at(&self, link: &str) -> Option<u64> {
        crate::lock_unpoison(&self.teams_checked).get(link).copied()
    }

    /// One guest request, its transport failures (and 5xx) tried three times.
    async fn guest_send(&self, post: &vk_teams::Post) -> Result<(u16, Value), GuestFail> {
        let mut last = String::new();
        for attempt in 0..vk_teams::TRANSPORT_TRIES as u64 {
            match self.http.send(post).await {
                Ok(reply) if reply.status >= 500 => last = format!("HTTP {}", reply.status),
                Ok(reply) => return Ok((reply.status, reply.body)),
                Err(error) => last = format!("{error:#}"),
            }
            tokio::time::sleep(Duration::from_millis(250 * (attempt + 1))).await;
        }
        Err(GuestFail::NoAnswer(last))
    }

    /// One login on a host no unexpired login holds (rule (a)): a fresh session, its params, again on a held host.
    async fn make_login(&self, device_id: &str, taken: &HashSet<String>) -> Result<Login, Refused> {
        for _ in 0..SESSIONS_PER_LOGIN {
            let session = self.open_session(device_id).await?;
            for _ in 0..PARAMS_PER_SESSION {
                let conversation = self.conversation(&session, false).await?;
                let params = match self.ok_call(&session, "vchat.getConversationParams", &[("conversationId", &conversation)]).await {
                    Ok(params) => params,
                    Err(Answer::DeadCall(..)) => {
                        // the call ended (an idle call ends in ~4 min, M16): a new one, and its params
                        let conversation = self.conversation(&session, true).await?;
                        self.ok_call(&session, "vchat.getConversationParams", &[("conversationId", &conversation)])
                            .await
                            .map_err(|answer| self.fail(answer))?
                    }
                    Err(Answer::StaleSession(..)) => break,
                    Err(answer) => return Err(self.fail(answer)),
                };
                let Some(login) = login_of(&params) else {
                    return Err(Refused::Busy("в ответе VK нет логина TURN".to_owned()));
                };
                // a login names more than one relay host (seen live: two URLs on two hosts), and a client may use any of
                // them: no host of it may be one an unexpired login already names (rule (a))
                let hosts = hosts_of(&login);
                if !hosts.is_empty() && hosts.iter().all(|host| !taken.contains(host)) {
                    return Ok(login);
                }
            }
        }
        Err(Refused::Busy("нет свободного узла TURN".to_owned()))
    }

    /// The logins of (password, device) for `streams` streams (D4): the groups it holds that have an hour left, kept in
    /// their places, and new ones in the places of the rest — so a client's credential group N is the same group across a
    /// refresh (the review's F13). A reconnect gets the same ones. A group beyond `streams` is no longer the client's;
    /// its hosts stay held to VK's end. A direct request from a device the table does not hold is refused while as many
    /// of the password's devices as it may have wait — got logins, never connected (the review's F2, the verify's N2).
    #[cfg(test)]
    pub async fn issue(&self, password: &str, device: DeviceKey, streams: u32, asker: Asker) -> Result<Logins, Refused> {
        self.issue_in(password, device, streams, asker, &Order::default()).await
    }

    /// [issue] in the store's provider order (card p3-dion): its caller reads `prov` and the room from its snapshot.
    pub async fn issue_in(&self, password: &str, device: DeviceKey, streams: u32, asker: Asker, order: &Order) -> Result<Logins, Refused> {
        let wanted = streams.div_ceil(STREAMS_PER_GROUP).clamp(1, MAX_GROUPS) as usize;
        let _one = self.issuing.lock().await;
        let key = (password.to_owned(), device);
        let (mut slots, beyond, mut taken, connected) = {
            let mut table = crate::lock_unpoison(&self.table);
            let now = now_secs();
            table.prune(now);
            if let Asker::Direct { waiting: Some(limit) } = asker
                && !table.clients.contains_key(&key)
                && table.clients.iter().filter(|((holder, _), client)| holder == password && !client.connected).count() >= limit
            {
                return Err(Refused::Devices);
            }
            let held = table.clients.get(&key).map(|client| client.groups.clone()).unwrap_or_default();
            let connected = !matches!(asker, Asker::Direct { .. }) || table.clients.get(&key).is_some_and(|client| client.connected);
            let fresh = |group: &&Vec<Login>| group.len() == LOGINS_PER_GROUP && earliest(group) >= now + REFRESH_BELOW_SECS;
            let slots: Vec<Option<Vec<Login>>> = (0..wanted).map(|index| held.get(index).filter(fresh).cloned()).collect();
            // groups past this ask (a direct one asks for the first two) stay the client's for its next full ask while
            // they have an hour left; never handed out now, never made again
            let beyond: Vec<Vec<Login>> = held.iter().skip(wanted).take_while(fresh).cloned().collect();
            (slots, beyond, table.hosts.keys().cloned().collect::<HashSet<String>>(), connected)
        };
        let mut failure = None;
        for slot in slots.iter_mut().filter(|slot| slot.is_none()) {
            let mut group = Vec::with_capacity(LOGINS_PER_GROUP);
            let made = self.fill_group(&mut group, &mut taken, order).await;
            if !group.is_empty() {
                *slot = Some(group);
            }
            if let Err(refused) = made {
                self.hold_early();
                failure = Some(refused);
                break;
            }
        }
        // card p3-from-server-start: the first group again while it still has hours — last, on top of what the client needs now
        // (a group just made is not early); one that cannot be made leaves the client the group it holds
        let early = asker == Asker::Early
            && failure.is_none()
            && slots.first().and_then(Option::as_ref).is_some_and(|first| {
                let table = crate::lock_unpoison(&self.table);
                self.renews_early(&table, first, now_secs())
            });
        if early && let Some(Some(first)) = slots.first_mut() {
            let mut group = Vec::with_capacity(LOGINS_PER_GROUP);
            match self.fill_group(&mut group, &mut taken, order).await {
                Ok(()) => *first = group,
                Err(refused) => {
                    self.hold_early();
                    eprintln!("[VK SERVER] Первая группа заранее не обновлена, остаётся прежняя: {refused:?}");
                }
            }
        }
        // the places filled in order; a place VK gave nothing for ends the list (later groups keep theirs next time)
        let groups: Vec<Vec<Login>> = slots.into_iter().map_while(|slot| slot).collect();
        {
            let mut table = crate::lock_unpoison(&self.table);
            if !groups.is_empty() {
                let kept = if groups.len() == wanted { [groups.clone(), beyond].concat() } else { groups.clone() };
                table.clients.insert(key, Client { groups: kept, connected });
            }
            if let Err(error) = self.store.save_table(&table) {
                eprintln!("[VK SERVER] Выданные логины не записаны: {error:#}");
            }
        }
        if groups.is_empty() {
            return Err(failure.unwrap_or(Refused::Busy("VK не дал логинов".to_owned())));
        }
        if let Some(refused) = &failure {
            eprintln!("[VK SERVER] Выдано групп {} из {wanted}: {refused:?}", groups.len());
        }
        Ok(Logins {
            version: turn_logins::VERSION,
            streams: (groups.len() as u32 * STREAMS_PER_GROUP).min(streams.max(1)),
            groups,
            ..Default::default()
        })
    }

    /// [group] filled to its two logins, each host the account's logins name taken in [taken] and the table. An error leaves
    /// what was made before it in [group].
    async fn fill_group(&self, group: &mut Vec<Login>, taken: &mut HashSet<String>, order: &Order) -> Result<(), Refused> {
        while group.len() < LOGINS_PER_GROUP {
            match self.mint(taken, order).await? {
                // a Dion guest's login names one relay host that holds ≥ 120 allocations (D-M2, D-M4): it fills every
                // place left (card p3-dion, plan §15.4 S4) — left to the VK guest's split, a one-host login would take
                // one place and a second guest the other. A reconnect's dropped relays stay far inside its count.
                (login, Maker::Dion) => {
                    while group.len() < LOGINS_PER_GROUP {
                        group.push(login.clone());
                    }
                }
                // a guest's login names two relay hosts with ten allocations on each, its own (M-T1): it fills the
                // group's two places itself, one host each — the decided shape (plan CALL-PROVIDERS §3.5, the review's
                // F6). A login on one host takes one place, and the next guest the other.
                (login, Maker::VkGuest) => {
                    for place in split_by_host(&login) {
                        if group.len() < LOGINS_PER_GROUP {
                            group.push(place);
                        }
                    }
                }
                (login, Maker::VkAccount) => {
                    {
                        // rule (a) and the drop hold are the account's: its relays a host are its own ten
                        let mut table = crate::lock_unpoison(&self.table);
                        let held_to = login.until + END_MARGIN_SECS + HOST_HOLD_AFTER_END_SECS;
                        for host in hosts_of(&login) {
                            taken.insert(host.clone());
                            let until = table.hosts.entry(host).or_insert(0);
                            *until = (*until).max(held_to);
                        }
                        table.account_made.insert(login.username.clone(), login.until + END_MARGIN_SECS);
                    }
                    group.push(login);
                }
            }
        }
        Ok(())
    }

    /// Whether a client's groups need making again soon (the sweep): one ends within the hour, or its first within
    /// [FIRST_REFRESH_BELOW_SECS]. A client that holds none was asked for at its connect (a run on its own call among them,
    /// that only keeps what the server has): not again while the server lately could not make a login (the review's F1).
    fn needs_refresh(&self, key: &(String, DeviceKey), now: u64) -> bool {
        let table = crate::lock_unpoison(&self.table);
        let Some(client) = table.clients.get(key) else {
            return now >= *crate::lock_unpoison(&self.early_after);
        };
        client.groups.iter().any(|group| earliest(group) < now + REFRESH_BELOW_SECS)
            || client.groups.first().is_some_and(|first| self.renews_early(&table, first, now))
    }

    /// [needs_refresh] now: the sweep's look right before each client's push — one that failed holds the next ones.
    pub fn still_due(&self, password: &str, device: DeviceKey) -> bool {
        self.needs_refresh(&(password.to_owned(), device), now_secs())
    }

    /// Whether a refusal of a sweep's push is the client's to hear: a group it holds ends within the hour. One with hours left
    /// loses nothing, and one that holds none heard it at its connect.
    pub fn hears_a_refusal(&self, password: &str, device: DeviceKey) -> bool {
        let soon = now_secs() + REFRESH_BELOW_SECS;
        crate::lock_unpoison(&self.table)
            .clients
            .get(&(password.to_owned(), device))
            .is_some_and(|client| client.groups.iter().any(|group| earliest(group) < soon))
    }

    /// Whether no logins are being made right now. An early renewal at a connect does not start while some are: every client comes
    /// back at once after an update, and a phone may wait for its first logins (the review's F4). The sweep makes it then.
    pub fn idle(&self) -> bool {
        self.issuing.try_lock().is_ok()
    }

    /// No early renewal for [EARLY_RETRY_SECS].
    fn hold_early(&self) {
        *crate::lock_unpoison(&self.early_after) = now_secs() + EARLY_RETRY_SECS;
    }

    /// Whether a client's [first] group is made again now, with an hour or more left (with less it is any group's renewal):
    /// not while the account makes the logins — after a restart, until one is made, whoever made this group — nor soon after a
    /// login that could not be made.
    fn renews_early(&self, table: &Table, first: &[Login], now: u64) -> bool {
        let by_account = match *crate::lock_unpoison(&self.minting) {
            Some(maker) => maker == Maker::VkAccount,
            None => first.iter().any(|login| table.account_made.contains_key(&login.username)),
        };
        (now + REFRESH_BELOW_SECS..now + FIRST_REFRESH_BELOW_SECS).contains(&earliest(first))
            && now >= *crate::lock_unpoison(&self.early_after)
            && !by_account
    }

    /// Whether a client's first group is one to renew early: the connect's second push.
    pub fn first_ends_early(&self, password: &str, device: DeviceKey) -> bool {
        let table = crate::lock_unpoison(&self.table);
        table
            .clients
            .get(&(password.to_owned(), device))
            .and_then(|client| client.groups.first())
            .is_some_and(|first| self.renews_early(&table, first, now_secs()))
    }

    // ------------------------------------------------------------ the direct request (Q30)

    /// Whether a direct request from [source] is looked at: at most [DIRECT_PER_SOURCE_PER_MIN] a minute, counted before
    /// anything is read or derived.
    pub fn admit(&self, source: std::net::IpAddr, now: u64) -> bool {
        let mut direct = crate::lock_unpoison(&self.direct);
        direct.by_source.retain(|_, (minute, _)| *minute + 60 > now);
        let entry = direct.by_source.entry(source).or_insert((now, 0));
        entry.1 += 1;
        entry.1 <= DIRECT_PER_SOURCE_PER_MIN
    }

    /// The first look at an admitted direct request (no VK yet), one its password's key opened within its window (the
    /// dataplane's trial, F22): a resend of an ask already answered, of one still being made, one too soon after its
    /// password's last.
    pub fn take_direct(&self, password: &str, request: &turn_logins::Request, source: Source, now: u64) -> DirectStep {
        let mut direct = crate::lock_unpoison(&self.direct);
        direct.answered.retain(|_, answered| answered.at + ANSWERED_KEEP_SECS > now);
        if let Some(answered) = direct.answered.get_mut(&request.ask) {
            // through DNS an answered ask is answered to whoever asks it again: a resolver asks twice, another one asks the
            // same, and the answer it brings opens under the password only. One that came through DNS is the first address's
            // that asks it directly, and no other's: the phone's own way may open while the DNS answer does not get back
            if answered.source == Source::Dns && answered.password == password {
                answered.source = source;
            }
            return if (answered.source == source || source == Source::Dns) && answered.password == password {
                DirectStep::Again(answered.logins.clone())
            } else {
                DirectStep::Ignore
            };
        }
        if direct.in_flight.contains(&request.ask) {
            return DirectStep::Ignore;
        }
        if direct.by_password.get(password).is_some_and(|at| *at + DIRECT_PER_KEY_SECS > now) {
            return DirectStep::Ignore;
        }
        direct.by_password.insert(password.to_owned(), now);
        direct.in_flight.insert(request.ask);
        DirectStep::Fresh { password: password.to_owned(), request: request.clone() }
    }

    /// A fresh ask's answer, kept for the ask's resends.
    pub fn answered(&self, password: &str, request: &turn_logins::Request, source: Source, logins: &Logins, now: u64) {
        let mut direct = crate::lock_unpoison(&self.direct);
        direct.in_flight.remove(&request.ask);
        direct.answered.insert(request.ask, Answered { at: now, source, password: password.to_owned(), logins: logins.clone() });
    }

    // ------------------------------------------------------------ the push through the tunnel

    /// A client that reads `TURNLOGINS` connected on worker ≤ 1: the sweep sends to this session from now on.
    pub fn watch(&self, password: &str, device: DeviceKey, session_id: u64) {
        crate::lock_unpoison(&self.pushes).insert((password.to_owned(), device), session_id);
    }

    /// The clients the sweep sends to now: those whose session is still `alive` and a group ends soon ([needs_refresh]).
    pub fn due(&self, alive: impl Fn(u64) -> bool) -> Vec<(String, DeviceKey, u64)> {
        let now = now_secs();
        let mut pushes = crate::lock_unpoison(&self.pushes);
        pushes.retain(|_, session| alive(*session));
        pushes
            .iter()
            .filter(|(key, _)| self.needs_refresh(key, now))
            .map(|((password, device), session)| (password.clone(), *device, *session))
            .collect()
    }
}

/// A login as one place a relay host, each keeping the login's URLs of its host: a client's group then puts its ten on one
/// host of a guest, and moves to the other on a 486 (`server_logins::take` alternates the places).
fn split_by_host(login: &Login) -> Vec<Login> {
    let hosts = vk_teams::hosts_in_order(login.urls.iter().map(String::as_str));
    if hosts.len() < 2 {
        return vec![login.clone()];
    }
    hosts
        .iter()
        .map(|host| Login {
            urls: login.urls.iter().filter(|url| vk_calls::turn_url_host(url) == Some(*host)).cloned().collect(),
            ..login.clone()
        })
        .collect()
}

/// Why a guest of the server gave no login.
#[derive(Debug)]
pub(crate) enum GuestFail {
    Refused(Refusal),
    NoAnswer(String),
}

impl std::fmt::Display for GuestFail {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Refused(Refusal::Closed(detail)) => write!(formatter, "VK закрыл вход гостям ({detail})"),
            Self::Refused(Refusal::RateLimited(detail)) => write!(formatter, "лимит VK для гостей ({detail})"),
            Self::Refused(Refusal::Captcha) => write!(formatter, "VK просит капчу у гостя"),
            Self::Refused(Refusal::DeadLink(code, message)) => write!(formatter, "ссылка VK Teams не работает ({code} {message})"),
            Self::NoAnswer(detail) => write!(formatter, "VK Teams не отвечает ({detail})"),
        }
    }
}

/// Who made a login (card p3-dion).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Maker {
    VkGuest,
    VkAccount,
    Dion,
}

impl Maker {
    fn name(self) -> &'static str {
        match self {
            Self::VkGuest => "vk-guest",
            Self::VkAccount => "vk-account",
            Self::Dion => "dion",
        }
    }

    fn dion(self) -> bool {
        self == Self::Dion
    }
}

/// The provider order a login is made in (card p3-dion, D37): the store's `prov` (Dion first, or VK) and its room's slug
/// (empty: none yet), read by the issue's caller from its snapshot — the server keeps no copy of either.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Order {
    pub dion_first: bool,
    pub room: String,
}

/// Why a provider's path gave no login: its gate holds (a limit, a captcha: wait, never the reserve's turn), or the path
/// gave none (the reserve's turn).
enum Next {
    Gate(Refused),
    Path(Refused),
}

/// Every relay host a login names.
fn hosts_of(login: &Login) -> Vec<String> {
    let mut hosts: Vec<String> = login.urls.iter().filter_map(|url| vk_calls::turn_url_host(url)).map(str::to_owned).collect();
    hosts.sort();
    hosts.dedup();
    hosts
}

fn earliest(group: &[Login]) -> u64 {
    group.iter().map(|login| login.until).min().unwrap_or(0)
}

/// The login a params answer carries, handed out until VK's end less 30 min.
pub fn login_of(params: &Value) -> Option<Login> {
    let (username, credential, urls) = vk_calls::turn_server_of(params, |url| url.starts_with("turn:") || url.starts_with("turns:")).ok()?;
    let urls: Vec<String> = urls
        .into_iter()
        .filter(|url| url.starts_with("turn:") || url.starts_with("turns:"))
        .map(str::to_owned)
        .collect();
    if urls.is_empty() {
        return None;
    }
    let end = vk_calls::turn_login_expiry(username).unwrap_or_else(|| now_secs() + 8 * 3600);
    Some(Login {
        username: username.to_owned(),
        credential: credential.to_owned(),
        urls,
        until: end.saturating_sub(END_MARGIN_SECS),
        kind: String::new(),
    })
}

pub(crate) fn uuid_v4() -> String {
    let mut bytes = [0u8; 16];
    rand::RngCore::fill_bytes(&mut rand::thread_rng(), &mut bytes);
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    let hex = hex::encode(bytes);
    format!("{}-{}-{}-{}-{}", &hex[..8], &hex[8..12], &hex[12..16], &hex[16..20], &hex[20..])
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use crate::vk_http::BoxFuture;
    use std::collections::VecDeque;
    use std::sync::Arc;

    /// VK as a script: each request takes the next answer whose method matches; every request is recorded.
    #[derive(Default)]
    pub(crate) struct Script {
        answers: StdMutex<VecDeque<(String, Value, Vec<String>)>>,
        pub(crate) sent: StdMutex<Vec<(String, String, Option<String>)>>,
        /// The page each of [Self::sent] came from ("": VK's site)
        pub(crate) pages: StdMutex<Vec<&'static str>>,
        /// VK Teams, as a healthy one answers unless a queued answer (None: a transport failure) says otherwise
        guest_answers: StdMutex<VecDeque<(String, Option<(u16, Value)>)>>,
        pub(crate) guest_sent: StdMutex<Vec<(String, String)>>,
        guest_minted: std::sync::atomic::AtomicUsize,
        /// Dion (card p3-dion), as a healthy one answers unless a queued answer (None: a transport failure) says otherwise
        dion_answers: StdMutex<VecDeque<(String, Option<DionAnswer>)>>,
        /// (path, cookie, bearer) of each Dion request
        dion_sent: StdMutex<Vec<DionSent>>,
        dion_frames: StdMutex<VecDeque<Value>>,
        dion_joins: std::sync::atomic::AtomicUsize,
        dion_slugs: std::sync::atomic::AtomicUsize,
        /// Failures with no connection, one a queued `__cut`
        cuts: StdMutex<Vec<anyhow::Error>>,
        /// Called with each Dion request's path as it is sent
        pub(crate) dion_watch: StdMutex<Option<Box<dyn Fn(&str) + Send>>>,
    }

    type DionAnswer = (u16, Value, Vec<String>);
    type DionSent = (String, Option<String>, Option<String>);

    /// A healthy Dion's answer to `path` (the call's body for a room's creation).
    fn healthy_dion(path: &str, body: Option<&str>, n: usize) -> (u16, Value) {
        match path {
            "/conference/v1/events/slug/generate" => (200, serde_json::json!({"slug": format!("made-slug{n}")})),
            p if p.starts_with("/conference/v1/events/slug/") => (200, serde_json::json!({"id": "event-1", "status": "active"})),
            "/conference/v1/events" => {
                let slug = body.and_then(|body| serde_json::from_str::<Value>(body).ok()).and_then(|body| body.get("slug").cloned());
                (201, serde_json::json!({"slug": slug, "is_temporary": false, "status": "active"}))
            }
            "/platform/v1/users/register/guest" => (200, serde_json::json!({"access_token": "guest-token"})),
            "/conference/v1/connect/wss" => (200, serde_json::json!({"url": "wss://sockets-pool.dion.vc/ws?ticket=t1"})),
            "/platform/v1/whoami" => (200, serde_json::json!({"is_authorized": true, "is_guest": false})),
            _ => (500, Value::Null),
        }
    }

    /// A healthy `you_joined`: one relay host by name, a UDP and a TCP URL, a 12 h login.
    fn healthy_joined() -> Value {
        serde_json::json!({"method": "server:you_joined", "params": {"ice_servers": [{"urls": [
            "turn:p1-turn-1003.dion.vc:3478", "turn:p1-turn-1003.dion.vc:443?transport=tcp"],
            "username": format!("{}:dion-guest", now_secs() + 12 * 3600), "credential": "c"}]}})
    }

    /// A healthy VK Teams' answer to a guest's step; the n-th call's login on two hosts of its own.
    fn healthy_guest(step: &str, n: usize) -> (u16, Value) {
        let end = now_secs() + 8 * 3600;
        match step {
            "rapi/auth/guest" => (200, serde_json::json!({"status": {"code": 20000}, "results": {"token": "gt", "sn": "g", "ts": 1}})),
            "wim/aim/startSession" => (200, serde_json::json!({"response": {"statusCode": 200, "data": {"aimsid": "aim"}}})),
            "rapi/okcalls/getAuthToken" => {
                (200, serde_json::json!({"status": {"code": 20000}, "results": {"token": "ct", "apiServer": "https://calls.okcdn.ru"}}))
            }
            "auth.anonymLogin" => (200, serde_json::json!({"session_key": "gsk"})),
            "vchat.startConversation" => (
                200,
                serde_json::json!({"id": "c", "join_link": format!("link{n:052}"), "turn_server": {"username": format!("{end}:guest{n}"), "credential": "c",
                    "urls": [format!("turn:203.0.113.{}:19302", 2 * n + 1), format!("turn:203.0.113.{}:19302", 2 * n + 2)]}}),
            ),
            "vchat.joinConversationByLink" => (
                200,
                serde_json::json!({"id": "j", "turn_server": {"username": format!("{end}:joiner"), "credential": "c",
                    "urls": ["turn:198.51.100.1:19302", "turn:198.51.100.2:19302"]}}),
            ),
            _ => (200, serde_json::json!({})),
        }
    }

    impl Script {
        pub(crate) fn answer(&self, method: &str, value: Value) {
            self.answers.lock().unwrap().push_back((method.to_owned(), value, Vec::new()));
        }

        pub(crate) fn answer_with_cookies(&self, method: &str, value: Value, cookies: &[&str]) {
            self.answers.lock().unwrap().push_back((method.to_owned(), value, cookies.iter().map(|c| c.to_string()).collect()));
        }

        /// An HTTP status with no JSON body (a 429, a 5xx).
        pub(crate) fn answer_status(&self, method: &str, status: u16) {
            self.answers.lock().unwrap().push_back((method.to_owned(), serde_json::json!({"__status": status}), Vec::new()));
        }

        pub(crate) fn methods(&self) -> Vec<String> {
            self.sent.lock().unwrap().iter().map(|(method, _, _)| method.clone()).collect()
        }

        /// The next answer of a guest's `step` (None: a transport failure).
        pub(crate) fn guest_answer(&self, step: &str, answer: Option<(u16, Value)>) {
            self.guest_answers.lock().unwrap().push_back((step.to_owned(), answer));
        }

        pub(crate) fn guest_steps(&self, step: &str) -> usize {
            self.guest_sent.lock().unwrap().iter().filter(|(name, _)| name == step).count()
        }

        /// The next answer of Dion's `path` (None: a transport failure).
        pub(crate) fn dion_answer(&self, path: &str, answer: Option<(u16, Value)>) {
            self.dion_answers.lock().unwrap().push_back((path.to_owned(), answer.map(|(status, body)| (status, body, Vec::new()))));
        }

        pub(crate) fn dion_answer_with_cookies(&self, path: &str, (status, body): (u16, Value), cookies: &[&str]) {
            let cookies = cookies.iter().map(|cookie| cookie.to_string()).collect();
            self.dion_answers.lock().unwrap().push_back((path.to_owned(), Some((status, body, cookies))));
        }

        pub(crate) fn dion_steps(&self, path: &str) -> usize {
            self.dion_sent.lock().unwrap().iter().filter(|(name, _, _)| name == path).count()
        }

        /// The cookie the n-th request of `path` carried.
        pub(crate) fn dion_sent_cookie(&self, path: &str, n: usize) -> Option<String> {
            self.dion_sent.lock().unwrap().iter().filter(|(name, _, _)| name == path).nth(n).and_then(|(_, cookie, _)| cookie.clone())
        }

        /// The decisive frame of the next guest's websocket (a healthy `you_joined` otherwise).
        pub(crate) fn dion_frame(&self, frame: Value) {
            self.dion_frames.lock().unwrap().push_back(frame);
        }

        pub(crate) fn dion_join_frames(&self) -> usize {
            self.dion_joins.load(std::sync::atomic::Ordering::SeqCst)
        }

        /// A form field of the n-th guest request of `step`.
        pub(crate) fn guest_field(&self, step: &str, n: usize, key: &str) -> Option<String> {
            let sent = self.guest_sent.lock().unwrap();
            let (_, body) = sent.iter().filter(|(name, _)| name == step).nth(n)?;
            body.split('&').find_map(|pair| pair.strip_prefix(&format!("{key}="))).map(str::to_owned)
        }
    }

    struct Scripted(Arc<Script>);

    fn method_of(url: &str, body: &str) -> String {
        if url.contains("act=web_token") {
            return "web_token".to_owned();
        }
        body.split('&')
            .find_map(|pair| pair.strip_prefix("method="))
            .map(str::to_owned)
            .unwrap_or_else(|| url.split("/method/").nth(1).and_then(|rest| rest.split('?').next()).unwrap_or(url).to_owned())
    }

    impl Http for Scripted {
        fn send<'a>(&'a self, post: &'a crate::vk_teams::Post) -> BoxFuture<'a, Result<Reply>> {
            Box::pin(async move {
                let step = match post.url.strip_prefix(crate::vk_teams::API) {
                    Some(path) => path.to_owned(),
                    None => method_of(&post.url, &post.body),
                };
                self.0.guest_sent.lock().unwrap().push((step.clone(), post.body.clone()));
                let queued = {
                    let mut answers = self.0.guest_answers.lock().unwrap();
                    answers.iter().position(|(name, _)| *name == step).map(|at| answers.remove(at).unwrap().1)
                };
                let (status, body) = match queued {
                    Some(Some(answer)) => answer,
                    Some(None) => anyhow::bail!("connection refused"),
                    None => healthy_guest(&step, self.0.guest_minted.fetch_add(usize::from(step == "vchat.startConversation"), std::sync::atomic::Ordering::SeqCst)),
                };
                Ok(Reply { status, set_cookies: Vec::new(), body })
            })
        }

        fn dion<'a>(&'a self, call: &'a crate::dion::Call) -> BoxFuture<'a, Result<Reply>> {
            Box::pin(async move {
                let path = call.url.strip_prefix(crate::dion::API).unwrap_or(&call.url).to_owned();
                self.0.dion_sent.lock().unwrap().push((path.clone(), call.cookie.clone(), call.bearer.clone()));
                if let Some(watch) = &*self.0.dion_watch.lock().unwrap() {
                    watch(&path);
                }
                let queued = {
                    let mut answers = self.0.dion_answers.lock().unwrap();
                    answers.iter().position(|(name, _)| *name == path).map(|at| answers.remove(at).unwrap().1)
                };
                match queued {
                    Some(Some((status, body, set_cookies))) => Ok(Reply { status, set_cookies, body }),
                    Some(None) => anyhow::bail!("connection refused"),
                    None => {
                        let n = if path == "/conference/v1/events/slug/generate" {
                            self.0.dion_slugs.fetch_add(1, std::sync::atomic::Ordering::SeqCst) + 1
                        } else {
                            0
                        };
                        let (status, body) = healthy_dion(&path, call.body.as_deref(), n);
                        Ok(Reply { status, set_cookies: Vec::new(), body })
                    }
                }
            })
        }

        fn dion_join<'a>(&'a self, url: &'a str, subscribe: String) -> BoxFuture<'a, Result<Value>> {
            Box::pin(async move {
                assert!(crate::dion::ws_host(url).is_some(), "a ticket's address");
                assert!(subscribe.contains("subscribe:conference"));
                self.0.dion_joins.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
                Ok(self.0.dion_frames.lock().unwrap().pop_front().unwrap_or_else(healthy_joined))
            })
        }

        fn resolve<'a>(&'a self, host: &'a str) -> BoxFuture<'a, Result<std::net::Ipv4Addr>> {
            Box::pin(async move {
                assert!(host.ends_with(".dion.vc"), "{host}");
                Ok("185.228.50.66".parse().unwrap())
            })
        }

        fn post<'a>(&'a self, url: &'a str, body: String, cookie: Option<&'a str>, page: Option<Page>) -> BoxFuture<'a, Result<Reply>> {
            Box::pin(async move {
                let method = method_of(url, &body);
                self.0.pages.lock().unwrap().push(page.map_or("", |page| page.origin));
                self.0.sent.lock().unwrap().push((method.clone(), body, cookie.map(str::to_owned)));
                // as a real answer: whoever waits for a lock gets to it meanwhile
                tokio::task::yield_now().await;
                let (_, body, set_cookies) = {
                    let mut answers = self.0.answers.lock().unwrap();
                    let at = answers.iter().position(|(name, _, _)| *name == method).with_context(|| format!("no answer for {method}"))?;
                    answers.remove(at).unwrap()
                };
                if body.get("__cut").is_some() {
                    return Err(self.0.cuts.lock().unwrap().pop().unwrap());
                }
                if let Some(status) = body.get("__status").and_then(Value::as_u64) {
                    return Ok(Reply { status: status as u16, set_cookies, body: Value::Null });
                }
                Ok(Reply { status: 200, set_cookies, body })
            })
        }
    }

    /// The script as the server's HTTP (card p3-dion's own tests build a `Dion` on it).
    pub(crate) fn scripted(script: &Arc<Script>) -> Arc<dyn Http> {
        Arc::new(Scripted(script.clone()))
    }

    /// A server whose guests VK has closed (`CSQTT_VK_GUESTS=off`): the account makes every login, as before card
    /// p3-teams-guests.
    pub(crate) fn server(dir: &std::path::Path, script: &Arc<Script>) -> VkServer {
        VkServer::build(dir.to_path_buf(), Box::new(Scripted(script.clone())), true)
    }

    /// A server that tries VK Teams guests first.
    pub(crate) fn guest_server(dir: &std::path::Path, script: &Arc<Script>) -> VkServer {
        VkServer::build(dir.to_path_buf(), Box::new(Scripted(script.clone())), false)
    }

    pub(crate) fn dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("csqtt-vk-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    pub(crate) fn minted(user: u64) -> Value {
        serde_json::json!({"type": "okay", "data": {"access_token": "vk1.a.web", "expires": 1, "user_id": user}})
    }

    pub(crate) fn session_answers(script: &Script) {
        script.answer("messages.getCallToken", serde_json::json!({"response": {"token": "ct", "api_base_url": "https://calls.okcdn.ru/fb.do"}}));
        script.answer("auth.anonymLogin", serde_json::json!({"session_key": "sk"}));
    }

    pub(crate) fn params(host: &str) -> Value {
        let end = now_secs() + 8 * 3600;
        serde_json::json!({"turn_server": {"username": format!("{end}:u-{host}"), "credential": "c", "urls": [format!("turn:{host}:3478?transport=udp")]}})
    }

    /// VK's own shape, seen live: two URLs on two relay hosts in one login.
    fn params2(first: &str, second: &str) -> Value {
        let end = now_secs() + 8 * 3600;
        serde_json::json!({"turn_server": {"username": format!("{end}:u-{first}"), "credential": "c",
            "urls": [format!("turn:{first}:19302"), format!("turn:{second}:19302")]}})
    }

    pub(crate) fn given_cookies(script: &Script) -> Given {
        script.answer_with_cookies("web_token", minted(777), &["remixir=new; path=/", "httoken=; Max-Age=0"]);
        Given { cookies: "remixsid=s; remixir=old; httoken=h".into(), token: String::new(), via: "sign-in".into() }
    }

    /// Card p3-swg-server (the review): csqttPanel's (?) sends the owner to DevTools for the Cookie header of a request to
    /// login.vk.ru, and DevTools names an HTTP/2 request's header in lower case: a pasted line may begin «cookie:» as well as
    /// «Cookie:», and VK gets the cookies alone either way.
    #[tokio::test]
    async fn a_pasted_cookie_line_may_begin_with_its_header_name_in_either_case() {
        for (n, line) in ["Cookie: remixsid=s; remixir=old", "cookie: remixsid=s; remixir=old", "COOKIE:remixsid=s; remixir=old", " remixsid=s; remixir=old "].into_iter().enumerate() {
            let dir = dir(&format!("cookie-case-{n}"));
            let script = Arc::new(Script::default());
            let vk = server(&dir, &script);
            script.answer("web_token", minted(777));
            vk.give(Given { cookies: line.into(), token: String::new(), via: String::new() }).await.unwrap();
            let sent = script.sent.lock().unwrap().iter().find(|(method, _, _)| method == "web_token").and_then(|(_, _, cookie)| cookie.clone());
            assert_eq!(sent.as_deref(), Some("remixsid=s; remixir=old"), "{line}");
            let _ = std::fs::remove_dir_all(&dir);
        }
    }

    #[tokio::test]
    async fn a_given_account_is_kept_sealed_with_its_rotated_cookies_and_never_in_clear() {
        let dir = dir("seal");
        let script = Arc::new(Script::default());
        let vk = server(&dir, &script);
        assert_eq!(vk.status().state, "none");
        let status = vk.give(given_cookies(&script)).await.unwrap();
        assert_eq!((status.state, status.user_id.as_str(), status.via.as_str()), ("ok", "777", "sign-in"));
        let sealed = std::fs::read_to_string(dir.join(SEALED_FILE)).unwrap();
        assert!(!sealed.contains("remixsid") && !sealed.contains("777"), "sealed, not in clear");
        use std::os::unix::fs::PermissionsExt;
        assert_eq!(std::fs::metadata(dir.join(KEY_FILE)).unwrap().permissions().mode() & 0o777, 0o600);
        assert_eq!(std::fs::metadata(dir.join(SEALED_FILE)).unwrap().permissions().mode() & 0o777, 0o600);
        let reloaded = Store::new(dir.clone()).load().unwrap().unwrap();
        assert_eq!(reloaded.cookies, "remixsid=s; remixir=new", "the rotated cookie taken, the expired one gone");
        assert_eq!(reloaded.user_id, "777");
        std::fs::write(dir.join(KEY_FILE), [9u8; 32]).unwrap();
        assert!(Store::new(dir.clone()).load().is_err(), "another key opens nothing");
        vk.remove().await.unwrap();
        assert!(!dir.join(SEALED_FILE).exists());
        assert_eq!(vk.status().state, "none");
    }

    #[tokio::test]
    async fn cookies_vk_refuses_are_not_taken() {
        let dir = dir("refuse");
        let script = Arc::new(Script::default());
        let vk = server(&dir, &script);
        script.answer("web_token", serde_json::json!({"type": "error", "error_info": "unauthorized"}));
        let error = vk.give(Given { cookies: "remixsid=x".into(), token: String::new(), via: String::new() }).await.unwrap_err();
        assert!(error.to_string().contains("вход в VK закончился"), "{error:#}");
        assert!(!dir.join(SEALED_FILE).exists());
        assert!(vk.give(Given { cookies: String::new(), token: "short".into(), via: String::new() }).await.is_err());
    }

    #[tokio::test(start_paused = true)]
    async fn a_client_gets_two_logins_a_group_each_on_its_own_host_and_a_reconnect_the_same_ones() {
        let dir = dir("issue");
        let script = Arc::new(Script::default());
        let vk = server(&dir, &script);
        vk.give(given_cookies(&script)).await.unwrap();
        // group 1: hosts a, b; group 2: c lands on a (held) and is asked again → d, then e
        session_answers(&script);
        script.answer("vchat.startConversation", serde_json::json!({"join_link": "https://vk.com/call/join/h"}));
        script.answer("vchat.getConversationParams", params("10.0.0.1"));
        session_answers(&script);
        script.answer("vchat.getConversationParams", params("10.0.0.2"));
        session_answers(&script);
        script.answer("vchat.getConversationParams", params("10.0.0.1"));
        script.answer("vchat.getConversationParams", params("10.0.0.3"));
        session_answers(&script);
        script.answer("vchat.getConversationParams", params("10.0.0.4"));
        let logins = vk.issue("pw", DeviceKey::Id(1), 20, Asker::Connected).await.unwrap();
        assert_eq!(logins.groups.len(), 2);
        assert_eq!(logins.streams, 20);
        let hosts: Vec<&str> = logins.groups.iter().flatten().map(|login| vk_calls::turn_url_host(&login.urls[0]).unwrap()).collect();
        assert_eq!(hosts, vec!["10.0.0.1", "10.0.0.2", "10.0.0.3", "10.0.0.4"], "never two on one host");
        assert!(logins.groups.iter().flatten().all(|login| login.until + END_MARGIN_SECS > now_secs() + 7 * 3600));
        assert_eq!(vk.status().issued, 4);
        let sent = script.methods().len();
        let again = vk.issue("pw", DeviceKey::Id(1), 20, Asker::Connected).await.unwrap();
        assert_eq!(again, logins, "a reconnect gets the same ones");
        assert_eq!(script.methods().len(), sent, "no VK request for them");
        // another device of the password is another client: hosts of the first stay held
        session_answers(&script);
        script.answer("vchat.getConversationParams", params("10.0.0.2"));
        script.answer("vchat.getConversationParams", params("10.0.0.5"));
        session_answers(&script);
        script.answer("vchat.getConversationParams", params("10.0.0.6"));
        let other = vk.issue("pw", DeviceKey::Id(2), 5, Asker::Connected).await.unwrap();
        assert_eq!(other.groups.len(), 1);
        assert_eq!(other.streams, 5, "no more than asked");
        let hosts: Vec<&str> = other.groups[0].iter().map(|login| vk_calls::turn_url_host(&login.urls[0]).unwrap()).collect();
        assert_eq!(hosts, vec!["10.0.0.5", "10.0.0.6"]);
    }

    #[tokio::test(start_paused = true)]
    async fn no_host_any_login_names_is_named_by_another_unexpired_login() {
        let dir = dir("hosts2");
        let script = Arc::new(Script::default());
        let vk = server(&dir, &script);
        vk.give(given_cookies(&script)).await.unwrap();
        session_answers(&script);
        script.answer("vchat.startConversation", serde_json::json!({}));
        script.answer("vchat.getConversationParams", params2("10.0.0.1", "10.0.0.2"));
        // the second login's FIRST host is free, its second is the first login's: asked again
        session_answers(&script);
        script.answer("vchat.getConversationParams", params2("10.0.0.3", "10.0.0.1"));
        script.answer("vchat.getConversationParams", params2("10.0.0.4", "10.0.0.5"));
        let logins = vk.issue("pw", DeviceKey::Id(1), 10, Asker::Connected).await.unwrap();
        let named: Vec<String> = logins.groups[0].iter().flat_map(hosts_of).collect();
        assert_eq!(named, vec!["10.0.0.1", "10.0.0.2", "10.0.0.4", "10.0.0.5"]);
        assert_eq!(script.methods().iter().filter(|m| *m == "vchat.getConversationParams").count(), 3);
    }

    #[tokio::test(start_paused = true)]
    async fn an_ended_call_is_made_again_and_a_refused_account_issues_nothing_more() {
        let dir = dir("dead");
        let script = Arc::new(Script::default());
        let vk = server(&dir, &script);
        vk.give(given_cookies(&script)).await.unwrap();
        session_answers(&script);
        script.answer("vchat.startConversation", serde_json::json!({}));
        script.answer("vchat.getConversationParams", serde_json::json!({"error_code": 9000, "error_msg": "Call not found"}));
        script.answer("vchat.startConversation", serde_json::json!({}));
        script.answer("vchat.getConversationParams", params("10.0.0.1"));
        session_answers(&script);
        script.answer("vchat.getConversationParams", params("10.0.0.2"));
        let logins = vk.issue("pw", DeviceKey::Legacy, 10, Asker::Connected).await.unwrap();
        assert_eq!(logins.groups[0].len(), 2);
        assert_eq!(script.methods().iter().filter(|m| *m == "vchat.startConversation").count(), 2);
        // VK refuses the account: nothing is issued, the status says so, and it stays so after a restart
        script.answer("messages.getCallToken", serde_json::json!({"error": {"error_code": 18, "error_msg": "User was deleted or banned"}}));
        let refused = vk.issue("pw", DeviceKey::Id(9), 10, Asker::Connected).await.unwrap_err();
        assert_eq!(refused, Refused::NoAccount);
        assert_eq!(vk.status().state, "broken");
        assert!(!vk.works());
        assert_eq!(server(&dir, &script).status().state, "broken");
        assert_eq!(vk.issue("pw", DeviceKey::Id(9), 10, Asker::Connected).await.unwrap_err(), Refused::NoAccount);
    }

    #[tokio::test(start_paused = true)]
    async fn a_stale_web_token_is_minted_again_once_then_the_account_is_refused() {
        let dir = dir("stale");
        let script = Arc::new(Script::default());
        let vk = server(&dir, &script);
        vk.give(given_cookies(&script)).await.unwrap();
        script.answer("messages.getCallToken", serde_json::json!({"error": {"error_code": 5, "error_msg": "User authorization failed"}}));
        script.answer("web_token", minted(777));
        script.answer("messages.getCallToken", serde_json::json!({"error": {"error_code": 5, "error_msg": "User authorization failed"}}));
        assert_eq!(vk.issue("pw", DeviceKey::Legacy, 10, Asker::Connected).await.unwrap_err(), Refused::NoAccount);
        assert_eq!(script.methods().iter().filter(|m| *m == "web_token").count(), 2, "one mint past the stale token");
        assert_eq!(vk.status().state, "broken");
    }

    #[test]
    fn a_direct_ask_is_answered_only_to_its_address_and_once_a_password_until_it_is_answered() {
        let dir = dir("direct");
        let vk = server(&dir, &Arc::new(Script::default()));
        let now = 1_000_000;
        let opened = |password: &str, ask: turn_logins::Ask, at: u64| {
            let packet = turn_logins::request(&turn_logins::Keys::of(password), ask, at, 20, Some(7)).unwrap();
            turn_logins::open_request(&packet, &turn_logins::RequestKey::of(password), at).unwrap()
        };
        let first = opened("pw", [1; 8], now);
        // a resend is a request of its own of the same ask (the review's F2)
        let resend = opened("pw", [1; 8], now + 2);
        let source = Source::Address("198.51.100.7".parse().unwrap());
        let DirectStep::Fresh { password, request } = vk.take_direct("pw", &first, source, now) else { panic!() };
        assert_eq!((password.as_str(), &request), ("pw", &first));
        assert_eq!(vk.take_direct("pw", &resend, source, now + 2), DirectStep::Ignore, "a resend while it is made");
        assert_eq!(vk.take_direct("pw", &opened("pw", [2; 8], now + 3), source, now + 3), DirectStep::Ignore, "one a password per 5 s");
        // VK may take up to DIRECT_ANSWER_WITHIN: a resend past the password's 5 s while it is still made is not a new ask
        assert_eq!(vk.take_direct("pw", &resend, source, now + 6), DirectStep::Ignore, "a resend while it is made, 6 s on");
        let logins = Logins { version: turn_logins::VERSION, refused: refusal::BUSY.into(), ..Default::default() };
        vk.answered(&password, &request, source, &logins, now + 7);
        assert_eq!(vk.take_direct("pw", &resend, source, now + 8), DirectStep::Again(logins.clone()), "a resend after");
        let other = Source::Address("203.0.113.99".parse().unwrap());
        assert_eq!(vk.take_direct("pw", &first, other, now + 8), DirectStep::Ignore, "never reflected to another address");
        assert_eq!(vk.take_direct("pw", &resend, Source::Dns, now + 8), DirectStep::Again(logins.clone()), "the same ask through DNS");
        assert_eq!(vk.take_direct("new", &first, Source::Dns, now + 8), DirectStep::Ignore, "through DNS, another password's");
        assert_eq!(vk.take_direct("new", &opened("new", [1; 8], now + 8), source, now + 8), DirectStep::Ignore, "another password's");
        assert!(matches!(vk.take_direct("pw", &opened("pw", [2; 8], now + 9), source, now + 9), DirectStep::Fresh { .. }), "a new ask");
        // another password's request is its own
        assert!(matches!(vk.take_direct("new", &opened("new", [3; 8], now + 9), source, now + 9), DirectStep::Fresh { .. }));
        // an answered ask stays its own as long as a request of it can open (±REQUEST_WINDOW_SECS): a replay from another
        // address is silent, from its own the same logins — never a new ask to VK (the review's backlog B1); then forgotten
        let last = now + 7 + 2 * turn_logins::REQUEST_WINDOW_SECS - 1;
        assert_eq!(vk.take_direct("pw", &first, other, last), DirectStep::Ignore, "a replay from elsewhere, minutes on");
        assert_eq!(vk.take_direct("pw", &first, source, last), DirectStep::Again(logins.clone()), "its own, minutes on");
        assert!(matches!(vk.take_direct("pw", &first, source, last + 2), DirectStep::Fresh { .. }), "forgotten past the window");
        // a source past its share a minute is dropped before anything is looked at; another source is not
        let flood: std::net::IpAddr = "198.51.100.8".parse().unwrap();
        for _ in 0..DIRECT_PER_SOURCE_PER_MIN {
            assert!(vk.admit(flood, now));
        }
        assert!(!vk.admit(flood, now), "a flooding source");
        assert!(vk.admit("198.51.100.9".parse().unwrap(), now));
        assert!(vk.admit(flood, now + 61), "the next minute");
    }

    #[test]
    fn an_ask_through_dns_is_made_once_and_is_then_the_first_addresss_that_asks_it_directly() {
        let dir = dir("dns-ask");
        let vk = server(&dir, &Arc::new(Script::default()));
        let now = 1_000_000;
        let request = turn_logins::Request { ask: [1; 8], at: now, streams: 10, device: Some(7) };
        assert!(matches!(vk.take_direct("pw", &request, Source::Dns, now), DirectStep::Fresh { .. }));
        assert_eq!(vk.take_direct("pw", &request, Source::Dns, now + 1), DirectStep::Ignore, "another resolver, while it is made");
        let logins = Logins { version: turn_logins::VERSION, refused: refusal::BUSY.into(), ..Default::default() };
        vk.answered("pw", &request, Source::Dns, &logins, now + 2);
        assert_eq!(vk.take_direct("pw", &request, Source::Dns, now + 3), DirectStep::Again(logins.clone()));
        let [phone, other] = ["198.51.100.7", "203.0.113.99"].map(|at| Source::Address(at.parse().unwrap()));
        assert_eq!(vk.take_direct("new", &request, phone, now + 3), DirectStep::Ignore, "another password's");
        assert_eq!(vk.take_direct("pw", &request, phone, now + 4), DirectStep::Again(logins.clone()), "the direct way opened");
        assert_eq!(vk.take_direct("pw", &request, phone, now + 5), DirectStep::Again(logins.clone()), "its resend");
        assert_eq!(vk.take_direct("pw", &request, other, now + 5), DirectStep::Ignore, "a replay from another address");
        assert_eq!(vk.take_direct("pw", &request, Source::Dns, now + 6), DirectStep::Again(logins), "and still through DNS");
    }

    #[tokio::test(start_paused = true)]
    async fn the_sweep_takes_live_clients_whose_group_ends_within_the_hour() {
        let dir = dir("sweep");
        let vk = server(&dir, &Arc::new(Script::default()));
        let now = now_secs();
        let login = |until: u64, host: &str| Login { username: "u".into(), credential: "c".into(), urls: vec![format!("turn:{host}:1")], until, kind: String::new() };
        {
            let mut table = vk.table.lock().unwrap();
            table.clients.insert(("a".into(), DeviceKey::Id(1)), Client { groups: vec![vec![login(now + 600, "h1"), login(now + 9000, "h2")]], connected: true });
            table.clients.insert(("b".into(), DeviceKey::Id(1)), Client { groups: vec![vec![login(now + 18_000, "h3"), login(now + 18_000, "h4")]], connected: true });
        }
        vk.watch("a", DeviceKey::Id(1), 11);
        vk.watch("b", DeviceKey::Id(1), 12);
        vk.watch("c", DeviceKey::Id(1), 13);
        let due = vk.due(|session| session != 13);
        assert_eq!(due, vec![("a".to_owned(), DeviceKey::Id(1), 11)], "b has hours left, c's session is gone");
        assert!(vk.due(|_| true).iter().all(|(password, _, _)| password != "c"), "a gone session is forgotten");
    }


    /// The [index]-th group of ("pw", device 1) set to end in `left` seconds.
    fn ends_in(vk: &VkServer, index: usize, left: u64) {
        let mut table = vk.table.lock().unwrap();
        let client = table.clients.get_mut(&("pw".to_owned(), DeviceKey::Id(1))).unwrap();
        for login in &mut client.groups[index] {
            login.until = now_secs() + left;
        }
    }

    // card p3-from-server-start: whoever leaves the tunnel holds one group for about 4 h
    #[tokio::test(start_paused = true)]
    async fn a_connected_clients_first_group_is_made_again_under_four_hours_once_and_the_others_at_one() {
        let dir = dir("early");
        let script = Arc::new(Script::default());
        let vk = guest_server(&dir, &script);
        let made = || script.guest_steps("rapi/auth/guest");
        let first = vk.issue("pw", DeviceKey::Id(1), 20, Asker::Connected).await.unwrap();
        vk.watch("pw", DeviceKey::Id(1), 7);
        ends_in(&vk, 0, 4 * 3600 + 60);
        ends_in(&vk, 1, 3600 + 60);
        assert!(vk.due(|_| true).is_empty() && !vk.first_ends_early("pw", DeviceKey::Id(1)), "both have their time left");
        ends_in(&vk, 0, 4 * 3600 - 60);
        assert_eq!(vk.due(|_| true).len(), 1, "the sweep takes it");
        assert!(vk.first_ends_early("pw", DeviceKey::Id(1)), "and so does a connect");
        // a direct request must be answered in seconds, and a connect's first push must not wait: neither makes it again
        vk.issue("pw", DeviceKey::Id(1), 10, Asker::Direct { waiting: Some(1) }).await.unwrap();
        vk.issue("pw", DeviceKey::Id(1), 20, Asker::Connected).await.unwrap();
        assert_eq!(made(), 2, "nothing made again yet");
        let early = vk.issue("pw", DeviceKey::Id(1), 20, Asker::Early).await.unwrap();
        assert_eq!(made(), 3, "one guest: the first group's");
        assert_ne!(early.groups[0][0].username, first.groups[0][0].username);
        assert!(earliest(&early.groups[0]) > now_secs() + 7 * 3600);
        assert_eq!(early.groups[1][0].username, first.groups[1][0].username, "the second keeps its place and its hour");
        // the sweep and a connect at once: the second finds it made
        assert_eq!(vk.issue("pw", DeviceKey::Id(1), 20, Asker::Early).await.unwrap(), early);
        assert_eq!(made(), 3, "never twice");
        assert!(vk.due(|_| true).is_empty());
    }

    #[tokio::test(start_paused = true)]
    async fn an_early_renewal_that_fails_takes_nothing_and_none_is_tried_for_half_an_hour() {
        let dir = dir("earlyfail");
        let script = Arc::new(Script::default());
        let vk = guest_server(&dir, &script);
        vk.issue("pw", DeviceKey::Id(1), 20, Asker::Connected).await.unwrap();
        vk.watch("pw", DeviceKey::Id(1), 7);
        ends_in(&vk, 0, 2 * 3600);
        let held = vk.issue("pw", DeviceKey::Id(1), 20, Asker::Connected).await.unwrap();
        script.guest_answer("rapi/auth/guest", Some((429, Value::Null)));
        assert_eq!(vk.issue("pw", DeviceKey::Id(1), 20, Asker::Early).await.unwrap(), held, "no refusal: the old group stays");
        assert_eq!(script.guest_steps("rapi/auth/guest"), 3);
        assert!(vk.due(|_| true).is_empty(), "not asked again at every sweep");
        assert_eq!(vk.issue("pw", DeviceKey::Id(1), 20, Asker::Early).await.unwrap(), held);
        assert_eq!(script.guest_steps("rapi/auth/guest"), 3);
        // the half hour over: tried again, and made
        *vk.early_after.lock().unwrap() = now_secs();
        assert_eq!(vk.due(|_| true).len(), 1);
        assert_ne!(vk.issue("pw", DeviceKey::Id(1), 20, Asker::Early).await.unwrap().groups[0], held.groups[0]);
    }

    // the review's F1: a run on its own call tells the server it keeps the logins, and the server has none to give
    #[tokio::test(start_paused = true)]
    async fn a_client_the_server_has_no_logins_for_is_not_asked_for_at_every_sweep_nor_told_so_again() {
        let dir = dir("nologins");
        let script = Arc::new(Script::default());
        let vk = guest_server(&dir, &script);
        for device in [1, 2] {
            vk.watch("pw", DeviceKey::Id(device), device as u64);
        }
        assert_eq!(vk.due(|_| true).len(), 2, "nothing failed yet");
        script.guest_answer("rapi/auth/guest", Some((429, Value::Null)));
        assert!(vk.issue("pw", DeviceKey::Id(1), 20, Asker::Connected).await.is_err());
        assert!(!vk.still_due("pw", DeviceKey::Id(2)), "the sweep's next one waits too");
        assert!(vk.due(|_| true).is_empty(), "half an hour, not every five minutes");
        assert!(!vk.hears_a_refusal("pw", DeviceKey::Id(1)), "it heard that at its connect");
        *vk.early_after.lock().unwrap() = now_secs();
        assert_eq!(vk.due(|_| true).len(), 2, "then tried again");
        // one that holds a group ending within the hour is asked for at every sweep and hears a refusal, as before
        vk.issue("pw", DeviceKey::Id(1), 20, Asker::Connected).await.unwrap();
        ends_in(&vk, 0, 2 * 3600);
        assert!(!vk.hears_a_refusal("pw", DeviceKey::Id(1)), "hours left");
        ends_in(&vk, 1, 1800);
        vk.hold_early();
        assert!(vk.still_due("pw", DeviceKey::Id(1)) && vk.hears_a_refusal("pw", DeviceKey::Id(1)));
        // while logins are made nobody else's early renewal joins the queue (F4)
        assert!(vk.idle());
        let making = vk.issuing.lock().await;
        assert!(!vk.idle());
        drop(making);
    }

    #[tokio::test(start_paused = true)]
    async fn the_account_never_renews_a_first_group_early() {
        let dir = dir("earlyaccount");
        let script = Arc::new(Script::default());
        let vk = server(&dir, &script);
        vk.give(given_cookies(&script)).await.unwrap();
        session_answers(&script);
        script.answer("vchat.startConversation", serde_json::json!({}));
        script.answer("vchat.getConversationParams", params("10.0.0.1"));
        session_answers(&script);
        script.answer("vchat.getConversationParams", params("10.0.0.2"));
        vk.issue("pw", DeviceKey::Id(1), 10, Asker::Connected).await.unwrap();
        vk.watch("pw", DeviceKey::Id(1), 7);
        ends_in(&vk, 0, 2 * 3600);
        let sent = script.methods().len();
        assert!(vk.due(|_| true).is_empty(), "its hosts are the account's few: an hour, as every group");
        vk.issue("pw", DeviceKey::Id(1), 10, Asker::Early).await.unwrap();
        assert_eq!(script.methods().len(), sent, "no request to VK");
        // after a restart nothing has been made yet: the group's own maker says it (the review's F2)
        let again = server(&dir, &script);
        again.watch("pw", DeviceKey::Id(1), 8);
        ends_in(&again, 0, 2 * 3600);
        assert_eq!(again.minting(), None);
        assert!(again.due(|_| true).is_empty() && !again.first_ends_early("pw", DeviceKey::Id(1)), "a restart changes nothing");
        ends_in(&vk, 0, 1800);
        assert_eq!(vk.due(|_| true).len(), 1);
    }

    #[tokio::test(start_paused = true)]
    async fn the_table_outlives_a_restart_a_group_keeps_its_place_and_a_host_is_held_past_vks_end() {
        let dir = dir("keep");
        let script = Arc::new(Script::default());
        let vk = server(&dir, &script);
        vk.give(given_cookies(&script)).await.unwrap();
        session_answers(&script);
        script.answer("vchat.startConversation", serde_json::json!({}));
        for host in ["10.0.0.1", "10.0.0.2"] {
            script.answer("vchat.getConversationParams", params(host));
            session_answers(&script);
        }
        script.answer("vchat.getConversationParams", params("10.0.0.3"));
        session_answers(&script);
        script.answer("vchat.getConversationParams", params("10.0.0.4"));
        let first = vk.issue("pw", DeviceKey::Id(1), 20, Asker::Connected).await.unwrap();
        // the server restarts: the same logins to the reconnect, no VK request, and the hosts still held
        let again = server(&dir, &script);
        let sent = script.methods().len();
        assert_eq!(again.issue("pw", DeviceKey::Id(1), 20, Asker::Connected).await.unwrap(), first);
        assert_eq!(script.methods().len(), sent, "kept across the restart");
        let held = again.table.lock().unwrap().hosts.get("10.0.0.1").copied().unwrap();
        assert!(held >= first.groups[0][0].until + END_MARGIN_SECS + HOST_HOLD_AFTER_END_SECS, "held past VK's end");
        // group 1 nears its end: made again IN ITS PLACE, group 2 untouched (a credential group stays one group)
        {
            let mut table = again.table.lock().unwrap();
            let client = table.clients.get_mut(&("pw".to_owned(), DeviceKey::Id(1))).unwrap();
            for login in &mut client.groups[0] {
                login.until = now_secs() + 60;
            }
        }
        // the restarted server mints anew and makes its call again
        script.answer("web_token", minted(777));
        session_answers(&script);
        script.answer("vchat.startConversation", serde_json::json!({}));
        script.answer("vchat.getConversationParams", params("10.0.0.5"));
        session_answers(&script);
        script.answer("vchat.getConversationParams", params("10.0.0.6"));
        let refreshed = again.issue("pw", DeviceKey::Id(1), 20, Asker::Connected).await.unwrap();
        assert_eq!(refreshed.groups[1], first.groups[1]);
        let hosts: Vec<String> = refreshed.groups[0].iter().flat_map(hosts_of).collect();
        assert_eq!(hosts, vec!["10.0.0.5", "10.0.0.6"]);
        // a smaller ask (a direct one) hands out the first groups only; the rest stay the client's for its full ask
        let sent = script.methods().len();
        let fewer = again.issue("pw", DeviceKey::Id(1), 10, Asker::Connected).await.unwrap();
        assert_eq!(fewer.groups, refreshed.groups[..1]);
        assert_eq!(again.issue("pw", DeviceKey::Id(1), 20, Asker::Connected).await.unwrap().groups, refreshed.groups);
        assert_eq!(script.methods().len(), sent, "nothing made again");
    }

    #[tokio::test(start_paused = true)]
    async fn a_password_past_its_waiting_devices_gets_no_more_logins_and_a_connected_one_waits_no_more() {
        let dir = dir("devices");
        let script = Arc::new(Script::default());
        let vk = server(&dir, &script);
        vk.give(given_cookies(&script)).await.unwrap();
        session_answers(&script);
        script.answer("vchat.startConversation", serde_json::json!({}));
        for (index, host) in ["10.0.1.1", "10.0.1.2", "10.0.1.3", "10.0.1.4", "10.0.1.5", "10.0.1.6"].iter().enumerate() {
            script.answer("vchat.getConversationParams", params(host));
            if index < 5 {
                session_answers(&script);
            }
        }
        let direct = Asker::Direct { waiting: Some(2) };
        vk.issue("pw", DeviceKey::Id(1), 10, direct).await.unwrap();
        vk.issue("pw", DeviceKey::Id(2), 10, direct).await.unwrap();
        // two wait (got logins, never connected): a third invented device gets none
        assert_eq!(vk.issue("pw", DeviceKey::Id(3), 10, direct).await.unwrap_err(), Refused::Devices);
        assert_eq!(Refused::Devices.code(), refusal::DEVICES);
        // a waiting device asking again is no new one; the owner's password has no bound
        assert!(vk.issue("pw", DeviceKey::Id(1), 10, direct).await.is_ok());
        // device 2 connects (its GETCONF push): it waits no more, so a new device takes a place — devices used one after
        // another never fill the count (the verify's N2)
        assert!(vk.issue("pw", DeviceKey::Id(2), 10, Asker::Connected).await.is_ok());
        assert!(vk.issue("pw", DeviceKey::Id(3), 10, direct).await.is_ok());
        assert_eq!(vk.issue("pw", DeviceKey::Id(4), 10, direct).await.unwrap_err(), Refused::Devices);
        // kept across a restart: the connected mark too
        let again = server(&dir, &script);
        assert_eq!(again.issue("pw", DeviceKey::Id(4), 10, direct).await.unwrap_err(), Refused::Devices);
        assert!(again.table.lock().unwrap().clients.get(&("pw".to_owned(), DeviceKey::Id(2))).unwrap().connected);
    }

    /// Card p3-vk-url: a pasted sign-in is read as csq-socks (link.py `token`) and the app (VkTokenParse) read it.
    #[test]
    fn a_pasted_vk_sign_in_is_read_as_csq_socks_reads_it() {
        let token = format!("vk1.a.{}", "AbC-d_e.f0".repeat(3));
        let address = format!("https://oauth.vk.ru/blank.html#access_token={token}&expires_in=0&user_id=1107426886");
        assert_eq!(pasted_token(&token).as_deref(), Ok(token.as_str()), "a bare token");
        assert_eq!(pasted_token(&format!("  {token}\n")).as_deref(), Ok(token.as_str()), "spaces around it");
        assert_eq!(pasted_token(&address).as_deref(), Ok(token.as_str()), "the whole address");
        let wrapped = format!("{}\n  {}", &address[..60], &address[60..]);
        assert_eq!(pasted_token(&wrapped).as_deref(), Ok(token.as_str()), "an address wrapped over two lines");
        let encoded = address.replace("vk1.a.", "vk1%2Ea%2E");
        assert_eq!(pasted_token(&encoded).as_deref(), Ok(token.as_str()), "URL-encoded");
        let no_term = format!("https://oauth.vk.ru/blank.html#access_token={token}&user_id=1");
        assert_eq!(pasted_token(&no_term).as_deref(), Ok(token.as_str()), "no expires_in: permanent, as csq-socks reads it");
        let silent = "https://oauth.vk.ru/blank.html#payload=%7B%22type%22%3A%22silent_token%22%2C%22token%22%3A%22x%22%7D";
        assert!(pasted_token(silent).unwrap_err().contains("silent_token"));
        let expiring = address.replace("expires_in=0", "expires_in=86400");
        assert!(pasted_token(&expiring).unwrap_err().contains("бессрочный"));
        for bad in ["", "vk1.a.short", "https://oauth.vk.ru/blank.html", "https://oauth.vk.ru/blank.html#access_token=abc&expires_in=0",
            "https://oauth.vk.ru/blank.html#error=access_denied", "remixsid=s; p=x"] {
            let why = pasted_token(bad).unwrap_err();
            assert!(why.contains("access_token="), "{bad:?}: {why}");
        }
        // a refusal never repeats the text: it is a secret
        assert!(!pasted_token(&expiring).unwrap_err().contains(&token));
    }

    /// Card p3-vk-url: the whole address is a token whichever field it came in (the panel's paste sends anything but a bare token
    /// as cookies), VK names the account (`users.get`), and only the bare token is kept; a refused one asks VK nothing.
    #[tokio::test]
    async fn a_sign_in_address_is_a_token_in_either_field_and_only_the_token_is_kept() {
        let token = format!("vk1.a.{}", "Zy9_x-W.v8".repeat(3));
        let address = format!("https://oauth.vk.ru/blank.html#access_token={token}&expires_in=0&user_id=42");
        for (n, given) in [
            Given { cookies: String::new(), token: address.clone(), via: "paste".into() },
            Given { cookies: format!("{}\r\n{}", &address[..50], &address[50..]), token: String::new(), via: "paste".into() },
        ]
        .into_iter()
        .enumerate()
        {
            let dir = dir(&format!("address-{n}"));
            let script = Arc::new(Script::default());
            let vk = server(&dir, &script);
            script.answer("users.get", serde_json::json!({"response": [{"id": 1107426886u64}]}));
            let status = vk.give(given).await.unwrap();
            assert_eq!((status.state, status.user_id.as_str()), ("ok", "1107426886"), "#{n}: VK names it, not the address");
            assert_eq!(script.methods(), vec!["users.get".to_owned()], "#{n}: no mint from «cookies»");
            let kept = Store::new(dir.clone()).load().unwrap().unwrap();
            assert_eq!((kept.token.as_str(), kept.cookies.as_str()), (token.as_str(), ""), "#{n}");
            let _ = std::fs::remove_dir_all(&dir);
        }
        let dir = dir("address-refused");
        let script = Arc::new(Script::default());
        let vk = server(&dir, &script);
        for given in [
            Given { cookies: String::new(), token: address.replace("expires_in=0", "expires_in=86400"), via: String::new() },
            Given { cookies: "https://oauth.vk.ru/blank.html#payload=%7B%22type%22%3A%22silent_token%22%7D".into(), token: String::new(), via: String::new() },
        ] {
            let error = vk.give(given).await.unwrap_err().to_string();
            assert!(!error.contains(&token), "{error}");
        }
        for text in ["https://oauth.vk.ru/blank.html#error=access_denied&error_reason=user_denied",
            "https://oauth.vk.ru/authorize?client_id=7793118&scope=1073737727&display=page&response_type=token&revoke=1&v=5.199"] {
            let error = vk.give(Given { cookies: text.into(), token: String::new(), via: String::new() }).await.unwrap_err().to_string();
            assert!(error.contains("https://oauth.vk.ru/blank.html#access_token="), "{text}: {error}");
        }
        assert!(script.methods().is_empty(), "a refused address asks VK nothing");
        assert!(!dir.join(SEALED_FILE).exists());
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// Card p3-vk-url: a captcha VK asks the account for is said on its card — when it asked — until the account's next success.
    #[tokio::test(start_paused = true)]
    async fn a_captcha_is_said_in_the_status_until_the_next_success() {
        let dir = dir("captcha");
        let script = Arc::new(Script::default());
        let vk = server(&dir, &script);
        vk.give(given_cookies(&script)).await.unwrap();
        assert_eq!(vk.status().captcha, None);
        script.answer("messages.getCallToken", serde_json::json!({"error": {"error_code": 14, "error_msg": "Captcha needed"}}));
        assert!(matches!(vk.issue("pw", DeviceKey::Legacy, 10, Asker::Connected).await.unwrap_err(), Refused::Limited(_)));
        let status = vk.status();
        assert!(status.captcha.is_some_and(|at| at + 5 >= now_secs()), "{status:?}");
        assert_eq!(status.state, "ok", "a captcha is no refused account");
        assert!(serde_json::to_value(&status).unwrap()["captcha"].is_u64(), "an int on the wire: swg-noded's row drops bools");
        session_answers(&script);
        script.answer("vchat.startConversation", serde_json::json!({}));
        script.answer("vchat.getConversationParams", params("10.0.0.1"));
        session_answers(&script);
        script.answer("vchat.getConversationParams", params("10.0.0.2"));
        vk.issue("pw", DeviceKey::Legacy, 10, Asker::Connected).await.unwrap();
        assert_eq!(vk.status().captcha, None, "the next success clears it");
        assert!(serde_json::to_value(vk.status()).unwrap().get("captcha").is_none(), "absent when none");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test(start_paused = true)]
    async fn only_unauthorized_ends_the_session_and_a_429_holds_the_gate() {
        let dir = dir("transient");
        let script = Arc::new(Script::default());
        let vk = server(&dir, &script);
        vk.give(given_cookies(&script)).await.unwrap();
        // the 12-min re-mint gets a passing error: busy, the account still works
        *vk.token.lock().await = None;
        script.answer("web_token", serde_json::json!({"type": "error", "error_info": "flood control"}));
        assert!(matches!(vk.issue("pw", DeviceKey::Legacy, 10, Asker::Connected).await.unwrap_err(), Refused::Busy(_)));
        assert!(vk.works(), "a passing error is no dead session");
        // HTTP 429 is VK's rate limit: the gate pauses, nothing asked again at once
        script.answer("web_token", minted(777));
        script.answer_status("messages.getCallToken", 429);
        // a limit holds the gate: «busy» on the wire, and never the reserve provider's turn (card p3-dion, D30)
        let limited = vk.issue("pw", DeviceKey::Legacy, 10, Asker::Connected).await.unwrap_err();
        assert!(matches!(limited, Refused::Limited(_)) && limited.code() == refusal::BUSY, "{limited:?}");
        assert_eq!(script.methods().iter().filter(|m| *m == "messages.getCallToken").count(), 1, "no retry of a 429");
        let waited = tokio::time::Instant::now();
        vk.gate.pass().await;
        assert!(waited.elapsed() >= Duration::from_secs(30), "the gate holds after a 429: {:?}", waited.elapsed());
        // a captcha: no one on the server solves it, so it holds the same pause
        script.answer("messages.getCallToken", serde_json::json!({"error": {"error_code": 14, "error_msg": "Captcha needed"}}));
        assert!(matches!(vk.issue("pw", DeviceKey::Legacy, 10, Asker::Connected).await.unwrap_err(), Refused::Limited(_)));
        let waited = tokio::time::Instant::now();
        vk.gate.pass().await;
        assert!(waited.elapsed() >= Duration::from_secs(30), "the gate holds after a captcha: {:?}", waited.elapsed());
        // HTTP 429 on the mint itself: the gate pauses too (the verify of F10)
        *vk.token.lock().await = None;
        script.answer_status("web_token", 429);
        // card p3-dion (the review's F11): a limit, never the reserve's turn (D30)
        assert!(matches!(vk.issue("pw", DeviceKey::Legacy, 10, Asker::Connected).await.unwrap_err(), Refused::Limited(_)));
        let waited = tokio::time::Instant::now();
        vk.gate.pass().await;
        assert!(waited.elapsed() >= Duration::from_secs(30), "the gate holds after a mint's 429: {:?}", waited.elapsed());
        // unauthorized: the session ended
        *vk.token.lock().await = None;
        script.answer("web_token", serde_json::json!({"type": "error", "error_info": "unauthorized"}));
        assert_eq!(vk.issue("pw", DeviceKey::Legacy, 10, Asker::Connected).await.unwrap_err(), Refused::NoAccount);
        assert!(!vk.works());
    }

    fn guests_closed() -> Option<(u16, Value)> {
        Some((200, serde_json::json!({"status": {"code": 40300, "reason": "guests are disabled"}})))
    }

    fn hosts_named(logins: &Logins) -> Vec<String> {
        logins.groups.iter().flatten().flat_map(|login| login.urls.iter()).filter_map(|url| vk_calls::turn_url_host(url)).map(str::to_owned).collect()
    }

    #[tokio::test(start_paused = true)]
    async fn with_no_account_one_guest_fills_a_group_one_host_a_place_and_rule_a_is_not_theirs() {
        let dir = dir("guests");
        let script = Arc::new(Script::default());
        let vk = guest_server(&dir, &script);
        assert!(vk.works(), "«С сервера» is offered with no VK account (plan CALL-PROVIDERS §3.5)");
        let logins = vk.issue("pw", DeviceKey::Id(1), 20, Asker::Connected).await.unwrap();
        assert_eq!(logins.groups.len(), 2);
        assert!(logins.groups.iter().all(|group| group.len() == LOGINS_PER_GROUP));
        // the decided shape (the review's F6): a guest a group, its two hosts the group's two places
        assert_eq!(script.guest_steps("rapi/auth/guest"), 2, "a guest a group");
        assert_eq!(script.guest_steps("vchat.hangupConversation"), 2, "every creator hangs up");
        for group in &logins.groups {
            assert_eq!(group[0].username, group[1].username, "one guest's login");
            assert!(group.iter().all(|place| place.urls.len() == 1));
            assert_ne!(vk_calls::turn_url_host(&group[0].urls[0]), vk_calls::turn_url_host(&group[1].urls[0]));
        }
        assert!(script.methods().is_empty(), "no VK account request");
        let status = vk.status();
        assert_eq!((status.state, status.guests, status.issued), ("none", "ok", 0), "guests' logins are not the account's");
        assert!(logins.groups.iter().flatten().all(|login| login.until + END_MARGIN_SECS > now_secs() + 7 * 3600));
        // a reconnect gets the same ones, no guest made
        assert_eq!(vk.issue("pw", DeviceKey::Id(1), 20, Asker::Connected).await.unwrap(), logins);
        assert_eq!(script.guest_steps("rapi/auth/guest"), 2);
        // rule (a) is the account's: another client's guest login on the hosts the first holds is handed out
        let first = hosts_named(&logins);
        let end = now_secs() + 8 * 3600;
        script.guest_answer(
            "vchat.startConversation",
            Some((200, serde_json::json!({"id": "c", "turn_server": {"username": format!("{end}:again"), "credential": "c",
                "urls": [format!("turn:{}:19302", first[0]), format!("turn:{}:19302", first[1])]}}))),
        );
        let other = vk.issue("pw", DeviceKey::Id(2), 10, Asker::Connected).await.unwrap();
        assert_eq!(hosts_named(&other), first[..2].to_vec());
        // a guest-only server keeps its table across a restart (the review's N6): a reconnect gets the same ones
        let restarted = guest_server(&dir, &script);
        assert_eq!(restarted.issue("pw", DeviceKey::Id(1), 20, Asker::Connected).await.unwrap(), logins);
        assert_eq!(script.guest_steps("rapi/auth/guest"), 3, "no guest made for them");
    }

    #[tokio::test(start_paused = true)]
    async fn guests_closed_the_account_makes_the_login_and_guests_come_back_by_themselves() {
        let dir = dir("reserve");
        let script = Arc::new(Script::default());
        let vk = guest_server(&dir, &script);
        vk.give(given_cookies(&script)).await.unwrap();
        // VK refuses each login's guest (one refused request), the account makes both logins of the group
        script.guest_answer("rapi/auth/guest", guests_closed());
        script.guest_answer("rapi/auth/guest", guests_closed());
        session_answers(&script);
        script.answer("vchat.startConversation", serde_json::json!({}));
        script.answer("vchat.getConversationParams", params("10.0.0.1"));
        session_answers(&script);
        script.answer("vchat.getConversationParams", params("10.0.0.2"));
        let logins = vk.issue("pw", DeviceKey::Id(1), 10, Asker::Connected).await.unwrap();
        assert_eq!(hosts_named(&logins), vec!["10.0.0.1", "10.0.0.2"]);
        assert_eq!(script.guest_steps("rapi/auth/guest"), 2);
        assert_eq!(script.guest_steps("wim/aim/startSession"), 0, "a refused guest costs one request");
        let status = vk.status();
        assert_eq!((status.state, status.guests, status.issued), ("ok", "closed", 2));
        assert!(vk.works());
        // VK lets guests in again: the next logins are guests', by themselves; the account's logins stay counted
        let other = vk.issue("pw", DeviceKey::Id(2), 10, Asker::Connected).await.unwrap();
        assert_eq!(other.groups[0].len(), 2);
        assert_eq!(script.methods().iter().filter(|method| *method == "vchat.getConversationParams").count(), 2);
        let status = vk.status();
        assert_eq!((status.guests, status.issued), ("ok", 2));
    }

    #[tokio::test(start_paused = true)]
    async fn no_answer_from_vk_teams_goes_to_the_account_and_without_one_is_busy() {
        let dir = dir("noanswer");
        let script = Arc::new(Script::default());
        let vk = guest_server(&dir, &script);
        for _ in 0..vk_teams::TRANSPORT_TRIES {
            script.guest_answer("rapi/auth/guest", None);
        }
        let refused = vk.issue("pw", DeviceKey::Id(1), 10, Asker::Connected).await.unwrap_err();
        assert!(matches!(&refused, Refused::Busy(detail) if detail.contains("аккаунта VK сервера нет")), "{refused:?}");
        assert_eq!(vk.status().guests, "closed");
        assert!(!vk.works(), "no guests and no account: «С сервера» is not offered");
        vk.give(given_cookies(&script)).await.unwrap();
        // with an account to make them, a guest that got no answer is not asked again for a while (the review's F5): the
        // logins come from the account at once
        let asked = script.guest_steps("rapi/auth/guest");
        session_answers(&script);
        script.answer("vchat.startConversation", serde_json::json!({}));
        script.answer("vchat.getConversationParams", params("10.0.0.1"));
        session_answers(&script);
        script.answer("vchat.getConversationParams", params("10.0.0.2"));
        let logins = vk.issue("pw", DeviceKey::Id(1), 10, Asker::Connected).await.unwrap();
        assert_eq!(hosts_named(&logins), vec!["10.0.0.1", "10.0.0.2"]);
        assert_eq!(script.guest_steps("rapi/auth/guest"), asked, "no guest tried while they rest");
    }

    #[tokio::test(start_paused = true)]
    async fn a_guest_limit_is_busy_and_never_the_accounts_turn() {
        let dir = dir("guestlimit");
        let script = Arc::new(Script::default());
        let vk = guest_server(&dir, &script);
        vk.give(given_cookies(&script)).await.unwrap();
        let sent = script.methods().len();
        script.guest_answer("rapi/auth/guest", Some((429, Value::Null)));
        let refused = vk.issue("pw", DeviceKey::Id(1), 10, Asker::Connected).await.unwrap_err();
        assert!(matches!(refused, Refused::Limited(_)), "{refused:?}");
        assert_eq!(refused.code(), refusal::BUSY);
        assert_eq!(script.methods().len(), sent, "no account request for a limit");
        assert_eq!(vk.status().guests, "ok");
        // the gate's pause holds the next guest
        let before = tokio::time::Instant::now();
        vk.issue("pw", DeviceKey::Id(1), 10, Asker::Connected).await.unwrap();
        assert!(before.elapsed() >= vk_calls::LIMIT_PAUSE_FIRST);
    }

    fn room(dion_first: bool, room: &str) -> Order {
        Order { dion_first, room: room.to_owned() }
    }

    fn dion_group(group: &[Login]) -> bool {
        group.len() == LOGINS_PER_GROUP
            && group[0] == group[1]
            && group[0].urls == ["turn:185.228.50.66:3478", "turn:185.228.50.66:443?transport=tcp"]
    }

    #[tokio::test(start_paused = true)]
    async fn vk_refusing_with_no_account_the_dion_room_is_the_reserve_and_one_guest_fills_a_group() {
        let dir = dir("dion-reserve");
        let script = Arc::new(Script::default());
        let vk = guest_server(&dir, &script);
        script.guest_answer("rapi/auth/guest", guests_closed());
        let logins = vk.issue_in("pw", DeviceKey::Id(1), 10, Asker::Connected, &room(false, "room-slug")).await.unwrap();
        assert_eq!(logins.groups.len(), 1);
        assert!(dion_group(&logins.groups[0]), "{:?}", logins.groups[0]);
        assert_eq!(script.dion_join_frames(), 1, "one Dion guest a group");
        assert_eq!(vk.minting(), Some("dion"));
        assert_eq!(vk.status().issued, 0, "Dion's logins are not the VK account's");
        assert!(vk.status().guests == "closed" && vk.dion.status().guests == "ok");
        // VK lets guests in again: the next login is VK's, by itself
        let other = vk.issue_in("pw", DeviceKey::Id(2), 10, Asker::Connected, &room(false, "room-slug")).await.unwrap();
        assert!(!dion_group(&other.groups[0]));
        assert_eq!((vk.minting(), script.dion_join_frames()), (Some("vk-guest"), 1));
        // with no room, VK has no reserve: its own refusal stands
        script.guest_answer("rapi/auth/guest", guests_closed());
        let refused = vk.issue_in("pw", DeviceKey::Id(3), 10, Asker::Connected, &room(false, "")).await.unwrap_err();
        assert!(matches!(&refused, Refused::Busy(detail) if detail.contains("аккаунта VK сервера нет")), "{refused:?}");
    }

    #[tokio::test(start_paused = true)]
    async fn dion_first_makes_the_logins_and_with_no_room_or_a_refusal_vk_does() {
        let dir = dir("dion-first");
        let script = Arc::new(Script::default());
        let vk = guest_server(&dir, &script);
        let logins = vk.issue_in("pw", DeviceKey::Id(1), 20, Asker::Connected, &room(true, "room-slug")).await.unwrap();
        assert!(logins.groups.len() == 2 && logins.groups.iter().all(|group| dion_group(group)));
        assert_eq!((script.dion_join_frames(), script.guest_steps("rapi/auth/guest")), (2, 0), "no VK guest tried");
        // no room yet: VK makes it
        let vk_made = vk.issue_in("pw", DeviceKey::Id(2), 10, Asker::Connected, &room(true, "")).await.unwrap();
        assert!(!dion_group(&vk_made.groups[0]));
        assert_eq!(script.guest_steps("rapi/auth/guest"), 1);
        // Dion refuses its guest: VK makes it, and the panel says Dion's guests are closed
        script.dion_answer("/platform/v1/users/register/guest", Some((403, serde_json::json!({"message": "Запрещено"}))));
        vk.issue_in("pw", DeviceKey::Id(3), 10, Asker::Connected, &room(true, "room-slug")).await.unwrap();
        assert_eq!((vk.minting(), vk.dion.status().guests), (Some("vk-guest"), "closed"));
        // Dion does not answer: VK makes it, and Dion rests — the next ask does not wait on it again
        for _ in 0..crate::dion::TRANSPORT_TRIES {
            script.dion_answer("/conference/v1/events/slug/room-slug", None);
        }
        vk.issue_in("pw", DeviceKey::Id(4), 10, Asker::Connected, &room(true, "room-slug")).await.unwrap();
        let joins = script.dion_join_frames();
        let rooms_read = script.dion_steps("/conference/v1/events/slug/room-slug");
        vk.issue_in("pw", DeviceKey::Id(5), 10, Asker::Connected, &room(true, "room-slug")).await.unwrap();
        assert_eq!((script.dion_join_frames(), script.dion_steps("/conference/v1/events/slug/room-slug")), (joins, rooms_read));
    }

    #[tokio::test(start_paused = true)]
    async fn a_dion_limit_holds_its_gate_and_is_never_vks_turn() {
        let dir = dir("dion-limit");
        let script = Arc::new(Script::default());
        let vk = guest_server(&dir, &script);
        script.dion_answer("/platform/v1/users/register/guest", Some((429, Value::Null)));
        let refused = vk.issue_in("pw", DeviceKey::Id(1), 10, Asker::Connected, &room(true, "room-slug")).await.unwrap_err();
        assert!(matches!(refused, Refused::Limited(_)), "{refused:?}");
        assert_eq!(script.guest_steps("rapi/auth/guest"), 0, "no VK guest for Dion's limit");
        let before = tokio::time::Instant::now();
        vk.issue_in("pw", DeviceKey::Id(1), 10, Asker::Connected, &room(true, "room-slug")).await.unwrap();
        assert!(before.elapsed() >= vk_calls::LIMIT_PAUSE_FIRST, "Dion's gate held the next guest");
    }

    #[tokio::test(start_paused = true)]
    async fn a_vk_account_limit_holds_its_gate_and_is_never_dions_turn() {
        // card p3-dion (D30; red-green S2): VK first with the server's room as its reserve — the account's limit is VK's
        // gate to wait out, and the room is not asked
        let dir = dir("vk-limit-room");
        let script = Arc::new(Script::default());
        let vk = server(&dir, &script);
        vk.give(given_cookies(&script)).await.unwrap();
        *vk.token.lock().await = None;
        script.answer("web_token", minted(777));
        script.answer_status("messages.getCallToken", 429);
        let refused = vk.issue_in("pw", DeviceKey::Id(1), 10, Asker::Connected, &room(false, "room-slug")).await.unwrap_err();
        assert!(matches!(refused, Refused::Limited(_)), "{refused:?}");
        assert_eq!(script.dion_steps("/conference/v1/events/slug/room-slug"), 0, "a limit is never the reserve's turn");
    }

    #[tokio::test(start_paused = true)]
    async fn the_dion_account_alone_offers_from_the_server() {
        let dir = dir("dion-works");
        let script = Arc::new(Script::default());
        let vk = server(&dir, &script);
        assert!(!vk.works(), "guests off, no VK account, no Dion account");
        let (access, refresh) = crate::dion_server::tests::tokens(50 * 3600, 600 * 3600);
        vk.dion.give(&format!("vc-access-token={access}; vc-refresh-token={refresh}")).await.unwrap();
        assert!(vk.works());
    }

    #[tokio::test(start_paused = true)]
    async fn a_lost_creation_answer_hangs_up_the_conversation_the_server_sent() {
        let dir = dir("lost");
        let script = Arc::new(Script::default());
        let vk = guest_server(&dir, &script);
        for _ in 0..vk_teams::TRANSPORT_TRIES {
            script.guest_answer("vchat.startConversation", None);
        }
        assert!(vk.issue("pw", DeviceKey::Id(1), 10, Asker::Connected).await.is_err());
        let sent = script.guest_field("vchat.startConversation", 0, "conversationId").unwrap();
        assert_eq!(script.guest_field("vchat.hangupConversation", 0, "conversationId").unwrap(), sent);
    }

    /// A planned call's answer with its link.
    pub(crate) fn planned(hash: &str) -> Value {
        serde_json::json!({"response": {"call_id": "c", "join_link": format!("https://vk.ru/call/join/{hash}")}})
    }

    fn signed_out() -> Value {
        serde_json::json!({"type": "error", "error_info": "unauthorized"})
    }

    fn vk_error(code: i64) -> Value {
        serde_json::json!({"error": {"error_code": code, "error_msg": "m"}})
    }

    const HASH: &str = "Vv2Ww3Xx4Yy5Zz6Aa7Bb8-_";

    /// Card p3-vk-link: the Calls site's own token, from its page, then one planned call; the cookies the mint rotated are kept, also
    /// for a mint that waited for this one.
    #[tokio::test(start_paused = true)]
    async fn a_vk_link_is_planned_from_the_calls_site_with_the_accounts_cookies() {
        let script = Arc::new(Script::default());
        let vk = server(&dir("link"), &script);
        assert_eq!(vk.vk_link_made().await.unwrap_err().why, "account");
        assert!(script.methods().is_empty(), "no account: nothing is asked");
        vk.give(given_cookies(&script)).await.unwrap();
        script.answer_with_cookies("web_token", minted(777), &["remixir=third; path=/"]);
        script.answer("calls.start", planned(HASH));
        script.answer_with_cookies("web_token", minted(777), &["remixir=fourth; path=/"]);
        let (made, renewed) = tokio::join!(vk.vk_link_made(), vk.token(Some("vk1.a.web")));
        assert_eq!((made.as_deref(), renewed.is_ok()), (Ok(HASH), true));
        let sent = script.sent.lock().unwrap().clone();
        let calls_site = sent.iter().position(|(method, body, _)| method == "web_token" && body.contains("app_id=51542479")).unwrap();
        let start = sent.iter().position(|(method, _, _)| method == "calls.start").unwrap();
        assert_eq!([calls_site, start].map(|at| script.pages.lock().unwrap()[at]), ["https://calls.vk.ru"; 2]);
        assert_eq!(script.pages.lock().unwrap()[0], "", "the ordinary mint is VK's site's");
        assert!(sent[start].1.contains("access_token=vk1.a.web") && sent[start].2.is_none(), "the token and no cookies");
        // whichever mint went first, the other took the cookies it left
        let mints: Vec<_> = sent.iter().filter(|(method, _, _)| method == "web_token").map(|(_, _, cookie)| cookie.clone().unwrap()).collect();
        assert!(mints[1].contains("remixir=new") && mints[2].contains("remixir=third"), "{mints:?}");
        assert!(vk.store.load().unwrap().unwrap().cookies.contains("remixir=fourth"));
    }

    /// One press, one `calls.start`: a lost answer or a 5xx may be a call made.
    #[tokio::test(start_paused = true)]
    async fn a_planned_call_whose_answer_is_lost_is_not_asked_again() {
        for lost in [None, Some(502)] {
            let script = Arc::new(Script::default());
            let vk = server(&dir("link-lost"), &script);
            vk.give(given_cookies(&script)).await.unwrap();
            script.answer("web_token", minted(777));
            if let Some(status) = lost {
                script.answer_status("calls.start", status);
            }
            assert_eq!(vk.vk_link_made().await.unwrap_err().why, "no_answer");
            assert_eq!(script.methods(), ["web_token", "web_token", "calls.start"], "{lost:?}");
            assert_eq!(vk.status().state, "ok");
        }
    }

    /// A connection cut before the request sent nothing: the press goes on, and its call is one.
    #[tokio::test]
    async fn a_planned_call_whose_connection_never_opened_is_tried_again() {
        let script = Arc::new(Script::default());
        for _ in 0..7 {
            let cut = crate::vk_web::tests::no_connection().await.context("VK не ответил");
            script.cuts.lock().unwrap().push(cut);
        }
        // only now: a paused clock runs ahead while a real connection is made
        tokio::time::pause();
        let vk = server(&dir("link-cut"), &script);
        vk.give(given_cookies(&script)).await.unwrap();
        script.answer("web_token", minted(777));
        script.answer("calls.start", serde_json::json!({"__cut": true}));
        script.answer("calls.start", serde_json::json!({"__cut": true}));
        script.answer("calls.start", serde_json::json!({"response": {"join_link": format!("https://vk.com/call/join/{HASH}")}}));
        assert_eq!(vk.vk_link_made().await.as_deref(), Ok(HASH));
        assert_eq!(script.methods(), ["web_token", "web_token", "calls.start", "calls.start", "calls.start"]);
        // cut every time: said after some seconds, and the account is not to blame
        script.answer("web_token", minted(777));
        (0..9).for_each(|_| script.answer("calls.start", serde_json::json!({"__cut": true})));
        assert_eq!((vk.vk_link_made().await.unwrap_err().why, vk.status().state), ("no_answer", "ok"));
        assert_eq!(script.methods().iter().filter(|method| *method == "calls.start").count(), 3 + 5);
    }

    /// Card p3-vk-link, the check: a letter a link; only VK's «not found» is dead; what VK says of the account strikes nothing.
    #[tokio::test(start_paused = true)]
    async fn a_check_asks_link_by_link_and_only_vks_not_found_is_dead() {
        let links = |hashes: &[&str]| hashes.iter().map(|hash| (*hash).to_owned()).collect::<Vec<_>>();
        let script = Arc::new(Script::default());
        let vk = server(&dir("check"), &script);
        let (says, cut) = vk.vk_links_checked(&links(&["alive-0123456789"])).await;
        assert_eq!((says.as_str(), cut.unwrap().why, script.methods().len()), ("u", "account", 0));
        vk.give(given_cookies(&script)).await.unwrap();
        let alive = || serde_json::json!({"response": {"call_id": "c"}});
        [alive(), vk_error(951), vk_error(1), vk_error(960), serde_json::json!({})].into_iter().for_each(|answer| script.answer("messages.getCallPreview", answer));
        let started = tokio::time::Instant::now();
        let asked = links(&["https://vk.com/call/join/alive-0123456789?x=1", "https://vk.ru/call/join/invented-0123456/", "odd-012345678901", "short", "closed-012345678", "empty-0123456789"]);
        let (says, cut) = vk.vk_links_checked(&asked).await;
        assert_eq!((says.as_str(), cut), ("aduuuu", None));
        assert!(started.elapsed() >= CHECK_SPACING * 4, "one after another, apart");
        assert!(script.sent.lock().unwrap()[1].1.contains("join%2Falive-0123456789&") || script.sent.lock().unwrap()[1].1.ends_with("join%2Falive-0123456789"));
        // a stale token is minted again, once, and the same link asked again
        script.answer("messages.getCallPreview", vk_error(5));
        script.answer("web_token", minted(777));
        script.answer("messages.getCallPreview", alive());
        assert_eq!(vk.vk_links_checked(&links(&["alive-0123456789"])).await, ("a".to_owned(), None));
    }

    #[tokio::test(start_paused = true)]
    async fn a_check_vk_cuts_short_keeps_what_it_has_and_asks_no_more() {
        let asked: Vec<String> = (1..=3).map(|n| format!("hash-012345678901{n}")).collect();
        for (answer, why) in [(Some(vk_error(9)), "wait"), (Some(vk_error(14)), "wait"), (Some(vk_error(18)), "account"), (Some(vk_error(17)), "confirm"), (None, "no_answer")] {
            let script = Arc::new(Script::default());
            let vk = server(&dir("check-cut"), &script);
            vk.give(given_cookies(&script)).await.unwrap();
            script.answer("messages.getCallPreview", serde_json::json!({"response": {}}));
            answer.into_iter().for_each(|answer| script.answer("messages.getCallPreview", answer));
            let (says, cut) = vk.vk_links_checked(&asked).await;
            assert_eq!((says.as_str(), cut.unwrap().why, vk.status().state), ("auu", why, "ok"));
            assert!(!script.sent.lock().unwrap().iter().any(|(_, body, _)| body.contains("0123456789013")), "the third is not asked");
        }
    }

    /// The Calls site not taking the account does not end it: the ordinary token's answer does.
    #[tokio::test(start_paused = true)]
    async fn only_the_ordinary_sign_in_ends_the_account_a_link_was_refused() {
        for at_mint in [true, false] {
            let script = Arc::new(Script::default());
            let vk = server(&dir("link-refused"), &script);
            vk.give(given_cookies(&script)).await.unwrap();
            for (ordinary, why, state) in [(minted(777), "refused", "ok"), (signed_out(), "account", "broken")] {
                if at_mint {
                    script.answer("web_token", signed_out());
                } else {
                    script.answer("web_token", minted(777));
                    script.answer("calls.start", vk_error(5));
                }
                script.answer("web_token", ordinary);
                assert_eq!((vk.vk_link_made().await.unwrap_err().why, vk.status().state), (why, state), "at the mint: {at_mint}");
            }
        }
    }

    #[tokio::test(start_paused = true)]
    async fn a_pasted_token_is_used_as_it_is_and_a_link_it_is_refused_ends_nothing() {
        let script = Arc::new(Script::default());
        let vk = server(&dir("link-token"), &script);
        script.answer("users.get", serde_json::json!({"response": [{"id": 5}]}));
        let token = "vk1.a.abcdefghijklmnopqrstuvwxyz";
        vk.give(Given { cookies: String::new(), token: token.into(), via: String::new() }).await.unwrap();
        script.answer("calls.start", planned(HASH));
        assert_eq!(vk.vk_link_made().await.as_deref(), Ok(HASH));
        script.answer("calls.start", vk_error(5));
        assert_eq!((vk.vk_link_made().await.unwrap_err().why, vk.status().state), ("account", "ok"));
        assert_eq!(script.methods(), ["users.get", "calls.start", "calls.start"]);
        assert!(script.sent.lock().unwrap()[1].1.contains(&format!("access_token={token}")));
    }

    /// VK's limit and its captcha hold the account's gate, and a press says so at once instead of waiting it out.
    #[tokio::test(start_paused = true)]
    async fn a_limit_on_a_planned_call_holds_the_account_and_the_next_press_says_so() {
        for (answer, why, captcha) in [(vk_error(9), "wait", false), (serde_json::json!({"__status": 429}), "wait", false), (vk_error(14), "refused", true)] {
            let script = Arc::new(Script::default());
            let vk = server(&dir("link-limit"), &script);
            vk.give(given_cookies(&script)).await.unwrap();
            script.answer("web_token", minted(777));
            script.answer("calls.start", answer);
            assert_eq!(vk.vk_link_made().await.unwrap_err().why, why);
            assert_eq!(vk.status().captcha.is_some(), captcha);
            let sent = script.methods().len();
            assert_eq!(vk.vk_link_made().await.unwrap_err().why, "wait");
            assert_eq!(script.methods().len(), sent, "nothing is asked in the pause");
        }
    }

    #[test]
    fn cookies_merge_as_the_app_merges_them() {
        let merged = merge_cookies(
            "remixsid=s; remixir=old; httoken=h; remixlns=l",
            &["remixir=new; Path=/; Secure".into(), "httoken=DELETED; Max-Age=0".into(), "remixlns=; expires=Thu, 01 Jan 1970 00:00:01 GMT".into(), "p=1".into()],
        );
        assert_eq!(merged, "remixsid=s; remixir=new; p=1");
    }

    #[test]
    fn a_params_answer_becomes_a_login_that_ends_30_min_before_vk_ends_it() {
        let login = login_of(&serde_json::json!({"turn_server": {"username": "2000000000:abc", "credential": "c",
            "urls": ["turn:1.2.3.4:3478?transport=udp", "turn:1.2.3.4:3478?transport=tcp", "stun:1.2.3.4:3478"]}}))
        .unwrap();
        assert_eq!(login.until, 2_000_000_000 - 1800);
        assert_eq!(login.urls.len(), 2, "TURN URLs only");
        assert!(login_of(&serde_json::json!({"turn_server": {"username": "u", "credential": "c", "urls": ["stun:x:1"]}})).is_none());
    }
}
