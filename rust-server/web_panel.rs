use crate::model::secret_eq;
use crate::{
    App, lock_unpoison, log_event,
    model::{
        self, ClientGroup, PasswordEntry, RoutingRule, is_expired, now, random_password,
        random_token,
    },
    owner_controls::{ClientSet, device_from_hex, device_hex},
    protocol, read_unpoison,
};
use axum::{
    Json, Router,
    body::Body,
    extract::{ConnectInfo, DefaultBodyLimit, Extension, FromRequest, Path, Query, State},
    http::{HeaderMap, Request, StatusCode, header},
    middleware::{self, Next},
    response::{Html, IntoResponse, Redirect, Response},
    routing::{get, post, put},
};
use base64::Engine as _;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{
    io::Read,
    net::{Ipv4Addr, SocketAddr},
    sync::{
        Arc, LazyLock, Mutex,
        atomic::{AtomicBool, AtomicU64, Ordering},
    },
    time::{Duration, Instant},
};
use tokio::io::{AsyncReadExt, AsyncWriteExt};

#[path = "backup.rs"]
pub(crate) mod backup;

#[derive(Clone)]
struct WebState {
    app: Arc<App>,
}

#[derive(Deserialize)]
struct LoginRequest {
    user: String,
    pass: String,
}

#[derive(Deserialize)]
struct CreateClientRequest {
    name: String,
    /// days from now, 0: no end; absent: the term it has (update only)
    #[serde(default)]
    days: Option<i64>,
    #[serde(default)]
    workers: Option<u32>,
    #[serde(default)]
    password: Option<String>,
    #[serde(default)]
    hash: String,
    #[serde(default)]
    vk_token: bool,
    #[serde(default, alias = "dtls_port")]
    peer_port: Option<u16>,
    #[serde(default)]
    local_port: Option<u16>,
    #[serde(default)]
    group_id: Option<String>,
    /// B6b: devices connected at once, the key's own number: 1–100, or 0 for none of its own (its group's or the server's
    /// then); absent: none (create) or the stored one kept (update)
    #[serde(default)]
    device_limit: Option<u32>,
    /// Card p3-bind-per-key: the key's own «Привязка к устройству»: true, false, or null for none of its own; absent: as above
    #[serde(default, deserialize_with = "given")]
    bind_devices: Option<Option<bool>>,
    /// Card p3-panel-controls-2: the key's own rule: an id, `none` for no rule at all, or empty for its group's or everyone's; absent:
    /// as above
    #[serde(default)]
    routing_rule_id: Option<String>,
}

const NO_SUCH_RULE: &str = "Такого правила уже нет";

/// A field that is there, null included: apart from one that is not (none).
fn given<'de, D: serde::Deserializer<'de>>(deserializer: D) -> Result<Option<Option<bool>>, D::Error> {
    Option::deserialize(deserializer).map(Some)
}

fn validate_workers(workers: Option<u32>) -> Result<Option<u32>, &'static str> {
    match workers {
        None | Some(0) => Ok(None),
        Some(w) if (3..=100).contains(&w) => Ok(Some(w)),
        _ => Err("workers must be 0 (default) or between 3 and 100"),
    }
}

/// A key's or a group's own connections number, as `validate_workers`: 0 is «none of its own».
fn validate_device_limit(limit: Option<u32>) -> Result<Option<u32>, &'static str> {
    match limit {
        None | Some(0) => Ok(None),
        Some(n) if model::DEVICE_LIMIT_RANGE.contains(&n) => Ok(Some(n)),
        _ => Err("device_limit must be 0 (default) or between 1 and 100"),
    }
}

#[derive(Deserialize)]
struct ExtendClientRequest {
    /// added to the term, or counted from now where it is over; 0: no end
    days: i64,
}

#[derive(Deserialize)]
struct SettingsRequest {
    #[serde(default)]
    main_password: Option<String>,
    #[serde(default)]
    dns_provider: Option<String>,
    #[serde(default)]
    dns_primary: Option<String>,
    #[serde(default)]
    dns_secondary: Option<String>,
    #[serde(default)]
    auto_restart_interval_hours: Option<u8>,
    #[serde(default)]
    vk_token: Option<String>,
    #[serde(default)]
    vk_hashes: Option<String>,
    /// «Звонки VK»: `own` | `hashes` (plan VK-ACCOUNT-ENTRY §4a.2)
    #[serde(default)]
    vk_calls: Option<String>,
    /// «Провайдер» (card p3-dion, D37): `vk` | `dion` — the other is the reserve
    #[serde(default)]
    prov: Option<String>,
    /// «Защита от сканеров»: «Только приложения с проверкой» (card p3-ice-in-channel, plan §3b)
    #[serde(default)]
    ice_lock: Option<bool>,
    /// «Без WRAP» (card p3-server-panel-fixes)
    #[serde(default)]
    dtls_only: Option<bool>,
    /// «Запасной путь через DNS» (card p3-dns-question)
    #[serde(default)]
    net_dns: Option<bool>,
    /// «Название подключения» (card p3-link-titles): the template, `{client}` = «Имя клиента»
    #[serde(default)]
    link_title: Option<String>,
    /// «Подключений одновременно» of the server (card p3-limits-server), 1–100: the keys with no number of their own or
    /// their group's
    #[serde(default)]
    device_limit: Option<u32>,
    /// Card p3-controls-server: «only apps that follow the restrictions», «bind to device» (off forgets the bindings), and the
    /// client settings the owner fixed — the whole set, each key only when it is fixed
    #[serde(default)]
    strict_apps: Option<bool>,
    #[serde(default)]
    bind_devices: Option<bool>,
    #[serde(default)]
    client_set: Option<ClientSet>,
    /// Card p3-panel-controls-2: the rule of every key without one of its own or its group's; empty: none
    #[serde(default)]
    routing_rule_id: Option<String>,
}

/// The preview of «Название подключения» (card p3-link-titles): a template not stored
#[derive(Deserialize)]
struct LinkTitlePreviewRequest {
    #[serde(default)]
    link_title: String,
}

#[derive(Clone, Copy)]
struct DnsProvider {
    id: &'static str,
    primary: &'static str,
    secondary: &'static str,
}

const DNS_PROVIDERS: [DnsProvider; 13] = [
    DnsProvider {
        id: "yandex",
        primary: "77.88.8.8",
        secondary: "77.88.8.1",
    },
    DnsProvider {
        id: "cloudflare",
        primary: "1.1.1.1",
        secondary: "1.0.0.1",
    },
    DnsProvider {
        id: "google",
        primary: "8.8.8.8",
        secondary: "8.8.4.4",
    },
    DnsProvider {
        id: "adguard",
        primary: "94.140.14.14",
        secondary: "94.140.15.14",
    },
    DnsProvider {
        id: "xbox",
        primary: "111.88.96.54",
        secondary: "111.88.96.55",
    },
    DnsProvider {
        id: "comms",
        primary: "83.220.169.155",
        secondary: "212.109.195.93",
    },
    DnsProvider {
        id: "geohide",
        primary: "193.233.112.67",
        secondary: "193.233.112.88",
    },
    DnsProvider {
        id: "quad9",
        primary: "9.9.9.9",
        secondary: "149.112.112.112",
    },
    DnsProvider {
        id: "opendns",
        primary: "208.67.222.222",
        secondary: "208.67.220.220",
    },
    DnsProvider {
        id: "rostelecom",
        primary: "95.189.32.74",
        secondary: "195.208.5.1",
    },
    DnsProvider {
        id: "nextdns",
        primary: "45.90.28.181",
        secondary: "45.90.30.181",
    },
    DnsProvider {
        id: "bizone",
        primary: "195.208.6.1",
        secondary: "195.208.7.1",
    },
    DnsProvider {
        id: "nsdi",
        primary: "195.208.4.1",
        secondary: "195.208.5.1",
    },
];

fn dns_provider_by_id(id: &str) -> Option<DnsProvider> {
    DNS_PROVIDERS
        .iter()
        .copied()
        .find(|provider| provider.id == id)
}

pub(crate) fn dns_provider_is_known(id: &str) -> bool {
    dns_provider_by_id(id).is_some()
}

pub(crate) fn dns_provider_id(dns: &str) -> Option<&'static str> {
    DNS_PROVIDERS
        .iter()
        .find(|provider| dns == format!("{},{}", provider.primary, provider.secondary))
        .map(|provider| provider.id)
}

fn provider_dns(provider: DnsProvider) -> String {
    format!("{},{}", provider.primary, provider.secondary)
}

pub(crate) fn provider_dns_by_id(id: &str) -> Option<String> {
    dns_provider_by_id(id).map(provider_dns)
}

fn manual_dns(primary: Option<&str>, secondary: Option<&str>) -> Result<String, &'static str> {
    let Some(primary) = primary else {
        return Err("primary DNS is required");
    };
    let primary = primary.trim();
    let secondary = secondary.unwrap_or_default().trim();
    if primary.is_empty() {
        return Err("primary DNS is required");
    }
    if primary.parse::<Ipv4Addr>().is_err()
        || (!secondary.is_empty() && secondary.parse::<Ipv4Addr>().is_err())
    {
        return Err("DNS must be a valid IPv4 address");
    }
    Ok(if secondary.is_empty() {
        primary.to_owned()
    } else {
        format!("{primary},{secondary}")
    })
}

pub(crate) fn deploy_dns_profile_or_yandex(existing_dns: &str) -> String {
    let addresses: Vec<_> = existing_dns
        .split(',')
        .map(str::trim)
        .filter(|address| !address.is_empty())
        .collect();
    if addresses
        .iter()
        .any(|&a| a == "95.182.120.241" || a == "37.230.192.51")
    {
        return "193.233.112.67,193.233.112.88".to_owned();
    }
    if addresses
        .iter()
        .any(|&a| a == "111.88.96.50" || a == "111.88.96.51")
    {
        return "111.88.96.54,111.88.96.55".to_owned();
    }
    let first = addresses.first().copied();
    let selected = DNS_PROVIDERS
        .iter()
        .filter_map(|provider| {
            let matches = addresses
                .iter()
                .filter(|address| **address == provider.primary || **address == provider.secondary)
                .count();
            (matches > 0).then_some((
                provider,
                (
                    matches,
                    usize::from(first == Some(provider.primary)),
                    usize::from(first == Some(provider.secondary)),
                ),
            ))
        })
        .max_by_key(|(_, score)| *score)
        .map(|(provider, _)| *provider)
        .unwrap_or(DNS_PROVIDERS[0]);
    provider_dns(selected)
}

const WEB_BODY_LIMIT_BYTES: usize = 16 * 1024;
/// A routing rule (card p3-panel-rule-size): three lists of [model::ROUTING_LIST_MAX] of the longest names, 2.3 MB, and room.
const RULE_BODY_LIMIT_BYTES: usize = 4 * 1024 * 1024;
const RULE_TOO_BIG: &str = "Правило слишком большое: все его списки вместе занимают больше 4 МБ. Сократите списки.";
/// The panel's own copy of its store: what is exported is loaded again, so the export keeps to it too, and the import takes
/// it with what the page wraps around it.
const EXPORT_LIMIT_BYTES: usize = 8 * 1024 * 1024;
const IMPORT_BODY_LIMIT_BYTES: usize = EXPORT_LIMIT_BYTES + 64 * 1024;
const IMPORT_TOO_BIG: &str = "Файл слишком большой: панель загружает копии не больше 8 МБ.";
const EXPORT_TOO_BIG: &str =
    "Копия больше 8 МБ, загрузить её обратно панель не сможет. Сократите списки в правилах маршрутизации.";
/// How long a large body may take on its way.
const BIG_BODY_TIMEOUT: Duration = Duration::from_secs(120);
const MAX_LOGIN_FIELD_BYTES: usize = 256;
const MAX_CLIENT_NAME_BYTES: usize = 128;
const MAX_PROXY_PROFILE_NAME_BYTES: usize = 64;

fn validate_text_field(
    value: &str,
    max_bytes: usize,
    message: &'static str,
) -> Result<(), &'static str> {
    if value.len() > max_bytes || value.chars().any(char::is_control) {
        return Err(message);
    }
    Ok(())
}

fn validate_login_request(request: &LoginRequest) -> Result<(), &'static str> {
    validate_text_field(
        &request.user,
        MAX_LOGIN_FIELD_BYTES,
        "login fields are too long or invalid",
    )?;
    validate_text_field(
        &request.pass,
        MAX_LOGIN_FIELD_BYTES,
        "login fields are too long or invalid",
    )
}

fn validate_client_name(name: &str) -> Result<(), &'static str> {
    validate_text_field(
        name,
        MAX_CLIENT_NAME_BYTES,
        "client name is too long or invalid",
    )
}

fn validate_proxy_profile_name(name: &str) -> Result<(), &'static str> {
    validate_text_field(
        name,
        MAX_PROXY_PROFILE_NAME_BYTES,
        "proxy profile name is too long or invalid",
    )
}

#[derive(Serialize)]
struct ClientInfo {
    password: String,
    down: i64,
    up: i64,
    expires: i64,
    active: bool,
    /// switched off by the owner; a key with neither this nor `active` is past its term
    is_deactivated: bool,
    active_sessions: usize,
    /// how many of its devices are connected (apps that send no device id count as one)
    devices_on: usize,
    vk_hash: String,
    ports: String,
    ip: String,
    name: String,
    vk_hashes: String,
    vk_token: bool,
    peer_port: u16,
    local_port: u16,
    #[serde(default)]
    group_id: String,
    #[serde(default)]
    routing_rule_id: String,
    #[serde(default)]
    link: String,
    /// card p3-swg-server §4: the link for other apps, only while it differs from `link`
    #[serde(skip_serializing_if = "Option::is_none")]
    link_plain: Option<String>,
    #[serde(default)]
    sub_uuid: String,
    #[serde(default)]
    workers: Option<u32>,
    /// B6b: the password's device limit in force; none for the owner's main password, which has no limit
    #[serde(default)]
    device_limit: Option<u32>,
    /// Card p3-limits-server: its own number; none: `device_limit` is its group's or the server's
    #[serde(default)]
    device_limit_own: Option<u32>,
    /// Card p3-bind-per-key: whether it is bound to its devices; none for the owner's main password, which never is
    #[serde(default)]
    bind_devices: Option<bool>,
    /// Its own choice; none: its group's or the server's
    #[serde(default)]
    bind_devices_own: Option<bool>,
    /// when it last came with an app that sends no device id, which a bound key turns away
    #[serde(skip_serializing_if = "Option::is_none")]
    no_id_at: Option<i64>,
    /// Card p3-controls-server: the devices that hold its places, only while it is bound
    #[serde(skip_serializing_if = "Option::is_none")]
    bound_devices: Option<Vec<BoundInfo>>,
    /// The owner's main password. The panel opens the owner's sheet for it: the server neither renames it, nor ends
    /// its term, nor deletes it, nor switches it off (the last two answer 404).
    is_owner: bool,
}

fn url_encode(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for b in input.bytes() {
        match b {
            b'a'..=b'z' | b'A'..=b'Z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char);
            }
            _ => {
                use std::fmt::Write;
                let _ = write!(out, "%{:02X}", b);
            }
        }
    }
    out
}

pub const CSQTT_CIPHER_KEY_SEED: &str = "csqtt-chiper-key";

pub fn encrypt_csqtt_link(payload: &str) -> String {
    use aws_lc_rs::aead::{AES_256_GCM, Aad, LessSafeKey, Nonce, UnboundKey};
    use base64::Engine;
    use hmac::{Hmac, KeyInit, Mac};
    use sha2::{Digest, Sha256};

    let key_hash = Sha256::digest(CSQTT_CIPHER_KEY_SEED.as_bytes());
    let unbound = match UnboundKey::new(&AES_256_GCM, &key_hash) {
        Ok(k) => k,
        Err(_) => {
            let b64 = base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(payload.as_bytes());
            return format!("csqtt://{b64}");
        }
    };
    let key = LessSafeKey::new(unbound);

    let mut iv = [0u8; 12];
    type HmacSha256 = Hmac<Sha256>;
    if let Ok(mut mac) = HmacSha256::new_from_slice(&key_hash) {
        mac.update(payload.as_bytes());
        let result = mac.finalize().into_bytes();
        iv.copy_from_slice(&result[..12]);
    } else {
        use rand::RngCore;
        rand::rngs::OsRng.fill_bytes(&mut iv);
    }
    let nonce = match Nonce::try_assume_unique_for_key(&iv) {
        Ok(n) => n,
        Err(_) => {
            let b64 = base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(payload.as_bytes());
            return format!("csqtt://{b64}");
        }
    };

    let mut in_out = payload.as_bytes().to_vec();
    if key
        .seal_in_place_append_tag(nonce, Aad::empty(), &mut in_out)
        .is_err()
    {
        let b64 = base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(payload.as_bytes());
        return format!("csqtt://{b64}");
    }

    let mut combined = Vec::with_capacity(12 + in_out.len());
    combined.extend_from_slice(&iv);
    combined.extend_from_slice(&in_out);

    let b64 = base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(&combined);
    format!("csqtt://{b64}")
}

#[allow(dead_code)]
pub fn decrypt_csqtt_link(raw_link: &str) -> Option<String> {
    use aws_lc_rs::aead::{AES_256_GCM, Aad, LessSafeKey, Nonce, UnboundKey};
    use base64::Engine;
    use sha2::{Digest, Sha256};

    let payload = raw_link.trim().strip_prefix("csqtt://")?.trim();
    let clean = payload.replace(['\n', '\r'], "");
    let bytes = base64::engine::general_purpose::URL_SAFE_NO_PAD
        .decode(&clean)
        .or_else(|_| base64::engine::general_purpose::URL_SAFE.decode(&clean))
        .or_else(|_| base64::engine::general_purpose::STANDARD_NO_PAD.decode(&clean))
        .or_else(|_| base64::engine::general_purpose::STANDARD.decode(&clean))
        .ok()?;

    if bytes.len() >= 28 {
        let key_hash = Sha256::digest(CSQTT_CIPHER_KEY_SEED.as_bytes());
        if let Ok(unbound) = UnboundKey::new(&AES_256_GCM, &key_hash) {
            let key = LessSafeKey::new(unbound);
            let mut iv = [0u8; 12];
            iv.copy_from_slice(&bytes[..12]);
            if let Ok(nonce) = Nonce::try_assume_unique_for_key(&iv) {
                let mut ciphertext = bytes[12..].to_vec();
                if let Ok(decrypted) = key.open_in_place(nonce, Aad::empty(), &mut ciphertext)
                    && let Ok(s) = String::from_utf8(decrypted.to_vec())
                {
                    return Some(s);
                }
            }
        }
    }

    None
}

fn make_client_link(
    host: &str,
    port: u16,
    password: &str,
    vk_hashes: &str,
    vk_token: bool,
    owner_hashes: &str,
    vk_calls: &str,
    calls: &crate::teams_links::LinkCalls,
    title: &str,
) -> String {
    let mut payload = format!(
        "connect?v=2&host={}&peer={}",
        url_encode(host),
        if port == 0 { 46000 } else { port },
    );
    if !password.is_empty() {
        payload.push_str("&password=");
        payload.push_str(&url_encode(password));
    }
    // A link never carries a VK token (M-169): the sealed link is obfuscation only, so a token in it is readable by every
    // participant. A token-mode entry without its own hashes gets the owner's hashes (its group's, else the server's
    // default) instead.
    let hashes = model::link_hashes(vk_hashes, vk_token, owner_hashes);
    if !hashes.is_empty() {
        payload.push_str("&hashes=");
        payload.push_str(
            &hashes
                .iter()
                .map(|h| url_encode(h))
                .collect::<Vec<_>>()
                .join("+"),
        );
    }
    // «Звонки VK» (plan VK-ACCOUNT-ENTRY §4a.1, §4c D7): «Свой звонок» writes nothing — no parameter means it, the app's
    // own default and what an older server's link means; «По хешам» and «С сервера» are said
    match vk_calls {
        model::VK_CALLS_HASHES => payload.push_str("&calls=hashes"),
        model::VK_CALLS_SERVER => payload.push_str("&calls=server"),
        _ => {}
    }
    // the server's VK Teams links (card p3-teams-links): a key of their own, never in `hashes=` — an app before the card
    // would take them for VK hashes, and it ignores a key it does not know
    if !calls.teams.is_empty() {
        payload.push_str("&teams=");
        payload.push_str(&calls.teams.iter().map(|link| url_encode(link)).collect::<Vec<_>>().join("+"));
    }
    // card p3-dion (plan §17.2 R1): the server's Dion room, whole, a key of its own as the Teams links', and its main
    // provider when it is Dion (VK, the default, is said by nothing) — an app or csq-socks before the card ignores both
    if !calls.dion.is_empty() {
        payload.push_str("&dion=");
        payload.push_str(&calls.dion.iter().map(|link| url_encode(link)).collect::<Vec<_>>().join("+"));
    }
    if !calls.prov.is_empty() {
        payload.push_str("&prov=");
        payload.push_str(calls.prov);
    }
    // card p3-link-titles (S11): the connection's title, last; none written when it is empty, so the link is the one a
    // server before the card made — an app before the card ignores the key, as any it does not know
    if !title.is_empty() {
        payload.push_str("&name=");
        payload.push_str(&url_encode(title));
    }
    encrypt_csqtt_link(&payload)
}

/// The name `{client}` stands for (card p3-link-titles): the password's own, «Владелец» for the main one — the names the
/// clients list and the feeds give them; a client with none gives none.
const OWNER_NAME: &str = "Владелец";

/// The title of a link (card p3-link-titles, S11): «Название подключения»'s template made from the entry's names — the main
/// password's with `entry` None — and `host`, the address the link dials. Empty = no title.
fn link_title(db: &model::Database, entry: Option<&model::PasswordEntry>, host: &str) -> String {
    let (client, group) = title_names(db, entry);
    model::make_link_title(db.link_title_template(), client, group, host)
}

/// What `{client}` and `{group}` stand for in an entry's title — the main password's with `entry` None.
fn title_names<'a>(db: &'a model::Database, entry: Option<&'a model::PasswordEntry>) -> (&'a str, &'a str) {
    match entry {
        Some(entry) => (entry.name.as_str(), db.groups.get(&entry.group_id).map_or("", |g| g.name.as_str())),
        None => (OWNER_NAME, ""),
    }
}

#[inline]
fn make_main_link(host: &str, port: u16, db: &model::Database) -> String {
    let (own, token_mode, owner) = db.main_link_inputs();
    make_client_link(host, port, &db.main_password, own, token_mode, owner, db.vk_calls(), &crate::teams_links::link_calls(db), &link_title(db, None, host))
}

/// The owner's hashes a token-mode participant of `group_id` gets: the group's own, else the server's default.
fn owner_hashes<'a>(db: &'a model::Database, group_id: &str) -> &'a str {
    db.owner_hashes(group_id)
}

#[inline]
fn make_entry_link(
    host: &str,
    port: u16,
    password: &str,
    entry: &model::PasswordEntry,
    db: &model::Database,
) -> String {
    let (own, token_mode, owner) = db.entry_link_inputs(entry);
    make_client_link(host, port, password, own, token_mode, owner, db.vk_calls(), &crate::teams_links::link_calls(db), &link_title(db, Some(entry), host))
}

/// Card p3-controls-server: a device that holds a place of its key, as the panels name it back to unbind it.
#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq)]
struct BoundInfo {
    device: String,
    bound_at: i64,
    #[serde(default)]
    last_at: i64,
}

fn bound_info(db: &model::Database, entry: &PasswordEntry) -> Option<Vec<BoundInfo>> {
    db.binds(entry).then(|| {
        let bound = entry.bound.iter();
        bound.map(|b| BoundInfo { device: device_hex(b.device), bound_at: b.bound_at, last_at: b.last_at }).collect()
    })
}

/// Card p3-controls-server: the body of «unbind»: none — the old call, which only ends the key's sessions; one exact binding — that
/// device is unbound, cut and refused for a while. `Ok(Some(done))`: false when the key has no such binding (any more).
/// Card p3-unbind-all: exactly `{"all": true}` — every device the key has bound now; `done` is how many. Anything else with «all» in it
/// is an error, so that no mistake in a body unbinds them all.
async fn unbind_asked(state: &WebState, password: &str, body: &[u8]) -> Result<Option<serde_json::Value>, &'static str> {
    // a body that names neither (`{}`, say) was answered as none before the card, and still is
    let value = serde_json::from_slice::<serde_json::Value>(body).unwrap_or_default();
    if value.get("all").is_some() {
        if value != serde_json::json!({ "all": true }) {
            return Err("all must be true and stand alone");
        }
        return Ok(Some(crate::protocol::unbind_all(&state.app, password).await.into()));
    }
    if value.get("device").is_none() && value.get("bound_at").is_none() {
        return Ok(None);
    }
    let asked = serde_json::from_value::<BoundInfo>(value).map_err(|_| "device and bound_at are required")?;
    let device = device_from_hex(&asked.device).ok_or("device must be 32 hex digits")?;
    Ok(Some(crate::protocol::unbind_device(&state.app, password, device, asked.bound_at).await.into()))
}

/// Whether this server's links carry keys our app alone reads (card p3-swg-server §4): the way of calls, the server's VK
/// Teams links and Dion room, the provider. MCRF Android 2.1.1 refuses a link with any key it does not know
/// (CsqttLinkQuery.kt: `v host peer password hashes token workers name`), so a client on another app needs a link without them.
///
/// Card p3-controls-server: under «only apps that follow the restrictions» no other app is let in, so no link is offered for one.
fn links_carry_app_keys(db: &model::Database) -> bool {
    if db.strict_apps {
        return false;
    }
    db.vk_calls() != model::VK_CALLS_OWN || crate::teams_links::link_calls(db) != crate::teams_links::LinkCalls::default()
}

/// «Для других приложений» (card p3-swg-server §4; the operator, 2026-12-16: «B, but rename the csqtt link header "Ссылка
/// для CSQTT"»): the owner's link as every app takes it — the same hashes, password and title, none of our app's keys — or
/// None while the link carries none of them, and so is every app's already.
fn make_main_link_plain(host: &str, port: u16, db: &model::Database) -> Option<String> {
    links_carry_app_keys(db).then(|| {
        let (own, token_mode, owner) = db.main_link_inputs();
        let calls = crate::teams_links::LinkCalls::default();
        make_client_link(host, port, &db.main_password, own, token_mode, owner, model::VK_CALLS_OWN, &calls, &link_title(db, None, host))
    })
}

/// The same for a client's link.
fn make_entry_link_plain(host: &str, port: u16, password: &str, entry: &model::PasswordEntry, db: &model::Database) -> Option<String> {
    links_carry_app_keys(db).then(|| {
        let (own, token_mode, owner) = db.entry_link_inputs(entry);
        let calls = crate::teams_links::LinkCalls::default();
        make_client_link(host, port, password, own, token_mode, owner, model::VK_CALLS_OWN, &calls, &link_title(db, Some(entry), host))
    })
}

const CAESAR_SHIFT: u8 = 47;
pub(crate) const MAX_WEB_SESSIONS: usize = 256;
pub(crate) const MAX_LOGIN_LIMITS: usize = 4_096;
const MAX_WEB_CONNECTIONS: usize = 64;

fn caesar_decode(value: &str) -> String {
    if let Some(rest) = value.strip_prefix("c1:")
        && let Ok(bytes) = base64::engine::general_purpose::STANDARD.decode(rest)
    {
        let decoded: Vec<u8> = bytes.iter().map(|b| b.wrapping_sub(CAESAR_SHIFT)).collect();
        if let Ok(s) = String::from_utf8(decoded) {
            return s;
        }
    }
    value.to_owned()
}

fn hash_token(token: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(token.as_bytes());
    hex::encode(hasher.finalize())
}

fn cookie_tokens(headers: &HeaderMap) -> Vec<String> {
    headers
        .get_all(header::COOKIE)
        .iter()
        .filter_map(|v| v.to_str().ok())
        .flat_map(|value| value.split(';'))
        .map(str::trim)
        .filter_map(|part| {
            part.strip_prefix(crate::swgpanel::session_cookie().as_str())
                .and_then(|rest| rest.strip_prefix('='))
                .map(str::to_owned)
        })
        .collect()
}

fn authorized(app: &App, headers: &HeaderMap) -> bool {
    if cookie_tokens(headers).iter().any(|token| {
        app.web_sessions
            .get(&hash_token(token))
            .map(|expiry| *expiry > now())
            .unwrap_or(false)
    }) {
        return true;
    }

    if let Some(key) = headers
        .get("x-api-key")
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        && !key.is_empty()
    {
        if secret_eq(key, &app.web_pass) || secret_eq(key, &app.startup_main_password) {
            return true;
        }
        if let Ok(db) = app.db.try_read()
            && secret_eq(key, &db.main_password)
        {
            return true;
        }
        if app
            .web_sessions
            .get(&hash_token(key))
            .is_some_and(|expiry| *expiry > now())
        {
            return true;
        }
    }

    if let Some(auth) = headers
        .get(header::AUTHORIZATION)
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        && let Some(token) = auth
            .strip_prefix("Bearer ")
            .or_else(|| auth.strip_prefix("bearer "))
    {
        let token = token.trim();
        if !token.is_empty() {
            if secret_eq(token, &app.web_pass) || secret_eq(token, &app.startup_main_password) {
                return true;
            }
            if let Ok(db) = app.db.try_read()
                && secret_eq(token, &db.main_password)
            {
                return true;
            }
            if app
                .web_sessions
                .get(&hash_token(token))
                .is_some_and(|expiry| *expiry > now())
            {
                return true;
            }
        }
    }

    false
}

/// Whether a request comes from who signed in to the panel or has its password; the main password, which [authorized] takes too, is
/// not that (card p3-backup).
fn signed_in_to_panel(app: &App, headers: &HeaderMap) -> bool {
    let session = |token: &str| app.web_sessions.get(&hash_token(token)).is_some_and(|expiry| *expiry > now());
    let header = |name: &str| headers.get(name).and_then(|value| value.to_str().ok()).map(str::trim);
    let bearer = header("authorization").and_then(|value| value.strip_prefix("Bearer ").or_else(|| value.strip_prefix("bearer ")));
    cookie_tokens(headers).iter().any(|token| session(token))
        || [header("x-api-key"), bearer].into_iter().flatten().map(str::trim).any(|key| !key.is_empty() && (secret_eq(key, &app.web_pass) || session(key)))
}

async fn auth_middleware(
    State(state): State<WebState>,
    request: Request<Body>,
    next: Next,
) -> Response {
    if authorized(&state.app, request.headers()) {
        return next.run(request).await;
    }
    let has_auth_header = request.headers().contains_key("x-api-key")
        || request
            .headers()
            .get(header::AUTHORIZATION)
            .and_then(|v| v.to_str().ok())
            .map(|s| s.starts_with("Bearer ") || s.starts_with("bearer "))
            .unwrap_or(false)
        || !cookie_tokens(request.headers()).is_empty();

    if !has_auth_header {
        if let Some(token) = request.extensions().get::<Arc<StealthAbortController>>() {
            token.abort();
        }
        return stealth_abort_response();
    }

    let mut response = StatusCode::UNAUTHORIZED.into_response();
    if !cookie_tokens(request.headers()).is_empty() {
        response.headers_mut().insert(
            header::SET_COOKIE,
            expired_session_cookie().parse().unwrap(),
        );
    }
    response
}

fn expired_session_cookie() -> String {
    format!("{}=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax; Secure", crate::swgpanel::session_cookie())
}

const STEALTH_ABORT_HEADER: &str = "x-csqtt-stealth-rst";

fn stealth_abort_response() -> Response {
    (
        StatusCode::OK,
        [
            (header::HeaderName::from_static(STEALTH_ABORT_HEADER), "1"),
            (header::CONNECTION, "close"),
        ],
        "",
    )
        .into_response()
}

fn render_root(state: &WebState, headers: &HeaderMap) -> Response {
    if authorized(&state.app, headers) {
        let mut response = Html(PANEL_HTML).into_response();
        response.headers_mut().insert(
            header::CACHE_CONTROL,
            header::HeaderValue::from_static("no-store, no-cache, must-revalidate, private"),
        );
        return response;
    }
    let mut response = Html(LOGIN_HTML).into_response();
    response.headers_mut().insert(
        header::CACHE_CONTROL,
        header::HeaderValue::from_static("no-store, no-cache, must-revalidate, private"),
    );
    if !cookie_tokens(headers).is_empty() {
        response.headers_mut().insert(
            header::SET_COOKIE,
            expired_session_cookie().parse().unwrap(),
        );
    }
    response
}

async fn panel_root(State(state): State<WebState>, headers: HeaderMap) -> Response {
    render_root(&state, &headers)
}

async fn favicon() -> Response {
    pwa_response(PWA_ICON_SVG, "image/svg+xml", "public, max-age=604800")
}

async fn fallback_reject(token: Option<Extension<Arc<StealthAbortController>>>) -> Response {
    if let Some(Extension(controller)) = token {
        controller.abort();
    }
    stealth_abort_response()
}

fn pwa_response(
    body: impl IntoResponse,
    content_type: &'static str,
    cache_control: &'static str,
) -> Response {
    let mut response = body.into_response();
    let headers = response.headers_mut();
    headers.insert(
        header::CONTENT_TYPE,
        header::HeaderValue::from_static(content_type),
    );
    headers.insert(
        header::CACHE_CONTROL,
        header::HeaderValue::from_static(cache_control),
    );
    response
}

fn pwa_binary_response(
    body: Vec<u8>,
    content_type: &'static str,
    cache_control: &'static str,
) -> Response {
    let mut response = body.into_response();
    let headers = response.headers_mut();
    headers.insert(
        header::CONTENT_TYPE,
        header::HeaderValue::from_static(content_type),
    );
    headers.insert(
        header::CACHE_CONTROL,
        header::HeaderValue::from_static(cache_control),
    );
    response
}

async fn root_with_secret(
    State(state): State<WebState>,
    headers: HeaderMap,
    token: Option<Extension<Arc<StealthAbortController>>>,
) -> Response {
    if authorized(&state.app, &headers) {
        let secret = state.app.web_secret_path.trim().trim_matches('/');
        let target = if secret.is_empty() {
            "/".to_string()
        } else {
            format!("/{}/", secret)
        };
        return Redirect::temporary(&target).into_response();
    }
    fallback_reject(token).await
}

/// `/<secret>` without its slash: the panel's pages link their files relative to themselves, so they are served at
/// `/<secret>/` alone (card p3-panel-no-fingerprint).
async fn secret_without_slash(State(state): State<WebState>) -> Response {
    let secret = state.app.web_secret_path.trim().trim_matches('/');
    Redirect::temporary(&format!("/{}/", secret)).into_response()
}

/// The manifest names no product and carries no path: its addresses are relative to where it is served, so the one
/// text fits a panel at the root and one under its secret path (card p3-panel-no-fingerprint). With no `id` the
/// installed app's identity is its `start_url`, the panel's own address, as it was.
async fn pwa_manifest() -> Response {
    pwa_response(
        PWA_MANIFEST,
        "application/manifest+json; charset=utf-8",
        "no-cache",
    )
}

async fn pwa_service_worker() -> Response {
    let mut response = pwa_response(
        PWA_SERVICE_WORKER,
        "application/javascript; charset=utf-8",
        "no-cache",
    );
    response.headers_mut().insert(
        header::HeaderName::from_static("service-worker-allowed"),
        header::HeaderValue::from_static("/"),
    );
    response
}

async fn pwa_icon() -> Response {
    pwa_response(PWA_ICON_SVG, "image/svg+xml", "public, max-age=604800")
}

async fn pwa_icon_192() -> Response {
    pwa_binary_response(
        PWA_ICON_192_PNG.clone(),
        "image/png",
        "public, max-age=604800",
    )
}

async fn pwa_icon_512() -> Response {
    pwa_binary_response(
        PWA_ICON_512_PNG.clone(),
        "image/png",
        "public, max-age=604800",
    )
}

/// Card p3-third-party: every third-party component the app and the server are built with (ci/third-party.sh makes the
/// file from what the builds compile in), for «О панели» → «Сторонние компоненты», which shows the server's. Behind the login
/// and fetched when that dialog opens: never part of a page (it names the product, and every visit would carry its 127 KB).
const THIRD_PARTY_TXT: &str = include_str!("../app/src/main/assets/THIRD-PARTY.txt");

/// The list gzipped once, on its first request: 129 KB → about 25 KB, so that it comes within the panel's 8-s request limit
/// on a slow link too (the verify's backlog).
static THIRD_PARTY_GZ: LazyLock<Vec<u8>> = LazyLock::new(|| {
    use std::io::Write;
    let mut gz = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::best());
    match gz.write_all(THIRD_PARTY_TXT.as_bytes()) {
        Ok(()) => gz.finish().unwrap_or_default(),
        Err(_) => Vec::new(),
    }
});

async fn third_party_get(headers: axum::http::HeaderMap) -> Response {
    let gzip = headers
        .get(header::ACCEPT_ENCODING)
        .and_then(|v| v.to_str().ok())
        .is_some_and(|v| v.split(',').any(|e| e.split(';').next().map(str::trim) == Some("gzip")));
    // asked again on each panel load that opens it: after an update the server's new list shows at once (the review's F8)
    let mut response = if gzip && !THIRD_PARTY_GZ.is_empty() {
        let mut r = pwa_binary_response(THIRD_PARTY_GZ.clone(), "text/plain; charset=utf-8", "private, no-cache");
        r.headers_mut().insert(header::CONTENT_ENCODING, header::HeaderValue::from_static("gzip"));
        r
    } else {
        pwa_response(THIRD_PARTY_TXT, "text/plain; charset=utf-8", "private, no-cache")
    };
    response.headers_mut().insert(header::VARY, header::HeaderValue::from_static("accept-encoding"));
    response
}

async fn qrcode_js() -> Response {
    pwa_response(
        QRCODE_JS,
        "application/javascript; charset=utf-8",
        "public, max-age=604800, immutable",
    )
}

/// Whose failed logins count against whom. Behind an HTTP reverse proxy on this host (D22 `--web-bind 127.0.0.1`)
/// every visitor arrives from 127.0.0.1, and one shared bucket lets anyone's three wrong passwords lock the owner out.
/// Such a proxy appends the address it saw to X-Forwarded-For, so its LAST entry is the visitor's. The header is believed
/// only when the owner says the proxy is an HTTP one (`CSQTT_TRUST_XFF=1`) and the peer is on loopback: a TLS
/// passthrough (nginx stream, HAProxy tcp, an Xray fallback) adds no header, and a visitor could then pick its own.
fn login_source(peer: std::net::IpAddr, forwarded_for: Option<&str>, trust_xff: bool) -> String {
    if trust_xff
        && peer.to_canonical().is_loopback()
        && let Some(visitor) = forwarded_for
            .and_then(|list| list.rsplit(',').next())
            .and_then(|last| last.trim().parse::<std::net::IpAddr>().ok())
    {
        return visitor.to_string();
    }
    peer.to_string()
}

fn trust_xff() -> bool {
    std::env::var("CSQTT_TRUST_XFF").is_ok_and(|value| value == "1" || value.eq_ignore_ascii_case("true"))
}

async fn login(
    State(state): State<WebState>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    Json(request): Json<LoginRequest>,
) -> Response {
    if let Err(message) = validate_login_request(&request) {
        return (StatusCode::BAD_REQUEST, message).into_response();
    }
    let trust_xff = trust_xff();
    let source = login_source(addr.ip(), headers.get("x-forwarded-for").and_then(|v| v.to_str().ok()), trust_xff);
    if trust_xff
        && let Some(forwarded) = headers
            .get("x-forwarded-for")
            .and_then(|v| v.to_str().ok())
            .and_then(|s| s.split(',').next())
            .map(str::trim)
            .filter(|s| !s.is_empty())
    {
        log_event(
            &state.app,
            "INFO",
            "AUTH",
            &format!("Login attempt from {source} (XFF: {forwarded})"),
        );
    }

    let current = now();
    if let Some(value) = state.app.login_limits.get(&source)
        && value.1 > current
        && value.0 >= 3
    {
        return (StatusCode::TOO_MANY_REQUESTS, "too many attempts").into_response();
    }

    let user = caesar_decode(&request.user);
    let pass = caesar_decode(&request.pass);
    let valid = secret_eq(&user, &state.app.web_user) & secret_eq(&pass, &state.app.web_pass);

    if !valid {
        if !state.record_failed_login(source, current) {
            return (StatusCode::TOO_MANY_REQUESTS, "too many login sources").into_response();
        }
        return (StatusCode::UNAUTHORIZED, "invalid credentials").into_response();
    }

    state.app.login_limits.remove(&source);
    let token = random_token(32);
    if !state.web_session_insert(token.clone()) {
        return (
            StatusCode::TOO_MANY_REQUESTS,
            "too many active web sessions",
        )
            .into_response();
    }
    let cookie =
        format!("{}={token}; Path=/; Max-Age=86400; HttpOnly; SameSite=Lax; Secure", crate::swgpanel::session_cookie());
    let mut response = (StatusCode::OK, [(header::SET_COOKIE, cookie)], "ok").into_response();
    response.headers_mut().insert(
        header::CACHE_CONTROL,
        header::HeaderValue::from_static("no-store, no-cache, must-revalidate, private"),
    );
    response
}

impl WebState {
    fn record_failed_login(&self, source: String, current: i64) -> bool {
        let _admission = lock_unpoison(&self.app.web_auth_admission);
        self.app.login_limits.retain(|_, value| value.1 > current);
        if !self.app.login_limits.contains_key(&source)
            && self.app.login_limits.len() >= MAX_LOGIN_LIMITS
        {
            return false;
        }
        self.app
            .login_limits
            .entry(source)
            .and_modify(|value| {
                if value.1 <= current {
                    *value = (1, current + 180);
                } else {
                    value.0 = value.0.saturating_add(1);
                }
            })
            .or_insert((1, current + 180));
        true
    }

    fn web_session_insert(&self, token: String) -> bool {
        let _admission = lock_unpoison(&self.app.web_auth_admission);
        let current = now();
        self.app.web_sessions.retain(|_, expiry| *expiry > current);
        if self.app.web_sessions.len() >= MAX_WEB_SESSIONS {
            return false;
        }
        let key = hash_token(&token);
        self.app.web_sessions.insert(key, current + 86400);
        true
    }
}

async fn logout(State(state): State<WebState>, headers: HeaderMap) -> Response {
    let tokens = cookie_tokens(&headers);
    if !tokens.is_empty() {
        for token in &tokens {
            state.app.web_sessions.remove(&hash_token(token));
        }
    }
    (
        StatusCode::OK,
        [(header::SET_COOKIE, expired_session_cookie())],
        "ok",
    )
        .into_response()
}

async fn logout_all(State(state): State<WebState>) -> Response {
    state.app.web_sessions.clear();
    (
        StatusCode::OK,
        [(header::SET_COOKIE, expired_session_cookie())],
        "ok",
    )
        .into_response()
}

async fn refresh_credentials_report(state: &WebState) -> Result<(), String> {
    match crate::protocol::refresh_credentials(&state.app).await {
        Ok(()) => Ok(()),
        Err(error) => {
            let message = format!("{error:#}");
            log_event(
                &state.app,
                "ERROR",
                "AUTH",
                &format!("Change saved but credential reload failed: {message}"),
            );
            Err(message)
        }
    }
}

async fn wait_for_persistence(state: &WebState, revision: u64) -> Result<(), Response> {
    match tokio::time::timeout(
        Duration::from_secs(15),
        state.app.db_persistence.wait(revision),
    )
    .await
    {
        Ok(Ok(())) => Ok(()),
        Ok(Err(error)) => {
            eprintln!("[WEB] Failed to persist database mutation: {error:#}");
            Err((
                StatusCode::INTERNAL_SERVER_ERROR,
                "failed to persist change",
            )
                .into_response())
        }
        Err(_) => Err((
            StatusCode::GATEWAY_TIMEOUT,
            "database persistence is taking too long; refresh before retrying",
        )
            .into_response()),
    }
}

fn proc_kib(text: &str, field: &str) -> Option<u64> {
    text.lines()
        .find(|line| line.starts_with(field))?
        .split_whitespace()
        .nth(1)?
        .parse()
        .ok()
}

fn read_proc_text<'a>(path: &str, buffer: &'a mut [u8]) -> Option<&'a str> {
    let mut file = std::fs::File::open(path).ok()?;
    let len = file.read(buffer).ok()?;
    std::str::from_utf8(&buffer[..len]).ok()
}

#[derive(Clone, Copy, Default)]
struct ProcessMemory {
    rss: u64,
    peak: u64,
    anonymous: u64,
    file: u64,
    shared: u64,
    swap: u64,
}

fn process_memory(text: &str) -> ProcessMemory {
    ProcessMemory {
        rss: proc_kib(text, "VmRSS:").unwrap_or(0),
        peak: proc_kib(text, "VmHWM:").unwrap_or(0),
        anonymous: proc_kib(text, "RssAnon:").unwrap_or(0),
        file: proc_kib(text, "RssFile:").unwrap_or(0),
        shared: proc_kib(text, "RssShmem:").unwrap_or(0),
        swap: proc_kib(text, "VmSwap:").unwrap_or(0),
    }
}

#[derive(Clone, Copy, Default)]
struct ProcessMemoryRollup {
    pss: u64,
    pss_anon: u64,
    anonymous: u64,
    file: u64,
    shmem: u64,
    private: u64,
    shared: u64,
    swap_pss: u64,
}

fn process_memory_rollup(text: &str) -> ProcessMemoryRollup {
    let private_clean = proc_kib(text, "Private_Clean:").unwrap_or(0);
    let private_dirty = proc_kib(text, "Private_Dirty:").unwrap_or(0);
    let shared_clean = proc_kib(text, "Shared_Clean:").unwrap_or(0);
    let shared_dirty = proc_kib(text, "Shared_Dirty:").unwrap_or(0);
    ProcessMemoryRollup {
        pss: proc_kib(text, "Pss:").unwrap_or(0),
        pss_anon: proc_kib(text, "Pss_Anon:").unwrap_or(0),
        anonymous: proc_kib(text, "Anonymous:").unwrap_or(0),
        file: proc_kib(text, "Pss_File:").unwrap_or(0),
        shmem: proc_kib(text, "Pss_Shmem:").unwrap_or(0),
        private: private_clean.saturating_add(private_dirty),
        shared: shared_clean.saturating_add(shared_dirty),
        swap_pss: proc_kib(text, "SwapPss:").unwrap_or(0),
    }
}

#[derive(Default)]
struct SystemStatsCache {
    sampled_at: Option<Instant>,
    process_memory: ProcessMemory,
    process_rollup: ProcessMemoryRollup,
    total_ram: u64,
}

static SYSTEM_STATS_CACHE: LazyLock<Mutex<SystemStatsCache>> =
    LazyLock::new(|| Mutex::new(SystemStatsCache::default()));
const SYSTEM_STATS_CACHE_TTL: Duration = Duration::from_secs(60);

fn cached_system_stats() -> (ProcessMemory, ProcessMemoryRollup, u64) {
    let mut cache = lock_unpoison(&SYSTEM_STATS_CACHE);
    let refresh = cache
        .sampled_at
        .is_none_or(|sampled_at| sampled_at.elapsed() >= SYSTEM_STATS_CACHE_TTL);
    if refresh {
        let mut buffer = [0_u8; 4096];
        cache.process_memory = read_proc_text("/proc/self/status", &mut buffer)
            .map(process_memory)
            .unwrap_or_default();
        cache.process_rollup = read_proc_text("/proc/self/smaps_rollup", &mut buffer)
            .map(process_memory_rollup)
            .unwrap_or_default();
        cache.total_ram = read_proc_text("/proc/meminfo", &mut buffer)
            .and_then(|text| proc_kib(text, "MemTotal:"))
            .unwrap_or(0);
        cache.sampled_at = Some(Instant::now());
    }
    (cache.process_memory, cache.process_rollup, cache.total_ram)
}

fn format_memory_kib(kib: u64) -> String {
    let (value, unit) = if kib >= 1024 * 1024 {
        (kib as f64 / (1024.0 * 1024.0), "GB")
    } else {
        (kib as f64 / 1024.0, "MB")
    };
    let mut value = format!("{value:.2}");
    while value.ends_with('0') {
        value.pop();
    }
    if value.ends_with('.') {
        value.pop();
    }
    format!("{value} {unit}")
}

fn format_total_memory_kib(kib: u64) -> String {
    if kib >= 1024 * 1024 {
        let mut value = format!("{:.1}", kib as f64 / (1024.0 * 1024.0));
        if value.ends_with(".0") {
            value.truncate(value.len() - 2);
        }
        format!("{value} GB")
    } else {
        format!("{} MB", (kib + 512) / 1024)
    }
}

async fn stats(State(state): State<WebState>, _headers: HeaderMap) -> impl IntoResponse {
    let (process_memory, process_rollup, total_ram) = cached_system_stats();
    let io = *read_unpoison(&protocol::GLOBAL_IO_COUNTERS);

    let cpu_total = state.app.cpu_percent.load(Ordering::Relaxed);
    let cpu_cores = state.app.cpu_cores.load(Ordering::Relaxed).max(1);
    let cpu_capacity = cpu_cores.saturating_mul(100);
    let cpu_normalized = cpu_total
        .saturating_mul(100)
        .checked_div(cpu_capacity)
        .unwrap_or(0)
        .min(100);
    let log_ring_bytes = crate::lock_unpoison(&state.app.logs)
        .iter()
        .map(String::len)
        .sum::<usize>();
    let db = state.app.db.read().await;
    let (
        local_proxy_active,
        local_proxy_tcp_sessions,
        local_proxy_udp_flows,
        local_proxy_tcp_peak,
        local_proxy_udp_peak,
        local_proxy_tcp_total,
        local_proxy_udp_total,
    ) = {
        let route = state.app.proxy_route.read().await;
        let active = route.as_ref().is_some_and(|route| route.is_alive());
        let proxy_stats = route
            .as_ref()
            .map(|route| route.diagnostic_snapshot())
            .unwrap_or_default();
        (
            active,
            proxy_stats.tcp_active,
            proxy_stats.udp_active,
            proxy_stats.tcp_peak,
            proxy_stats.udp_peak,
            proxy_stats.tcp_total,
            proxy_stats.udp_total,
        )
    };
    Json(serde_json::json!({
        "ram": format!("{} / {}", format_memory_kib(process_memory.rss), format_total_memory_kib(total_ram)),
        "ram_used": format_memory_kib(process_memory.rss),
        "ram_total": format_total_memory_kib(total_ram),
        "ram_peak": format_memory_kib(process_memory.peak),
        "ram_anonymous": format_memory_kib(process_memory.anonymous),
        "ram_file": format_memory_kib(process_memory.file),
        "ram_shared": format_memory_kib(process_memory.shared),
        "ram_swap": format_memory_kib(process_memory.swap),
        "ram_pss": format_memory_kib(process_rollup.pss),
        "ram_private": format_memory_kib(process_rollup.private),
        "ram_shared_rollup": format_memory_kib(process_rollup.shared),
        "ram_anon_rollup": format_memory_kib(process_rollup.pss_anon),
        "ram_anonymous_rollup": format_memory_kib(process_rollup.anonymous),
        "ram_file_rollup": format_memory_kib(process_rollup.file),
        "ram_shmem_rollup": format_memory_kib(process_rollup.shmem),
        "ram_swap_pss": format_memory_kib(process_rollup.swap_pss),
        "ram_used_kib": process_memory.rss,
        "ram_peak_kib": process_memory.peak,
        "ram_anonymous_kib": process_memory.anonymous,
        "ram_file_kib": process_memory.file,
        "ram_shared_kib": process_memory.shared,
        "ram_swap_kib": process_memory.swap,
        "ram_pss_kib": process_rollup.pss,
        "ram_private_kib": process_rollup.private,
        "ram_shared_rollup_kib": process_rollup.shared,
        "ram_anon_rollup_kib": process_rollup.pss_anon,
        "ram_anonymous_rollup_kib": process_rollup.anonymous,
        "ram_file_rollup_kib": process_rollup.file,
        "ram_shmem_rollup_kib": process_rollup.shmem,
        "ram_swap_pss_kib": process_rollup.swap_pss,
        "cpu_total": cpu_total,
        "cpu_capacity": cpu_capacity,
        "cpu_normalized": cpu_normalized,
        "status": "Active",
        "peer_port": state.app.listen.port(),
        "public_ip": state.app.public_ip.read().await.clone(),
        "uptime": now().saturating_sub(state.app.started),
        "active": state.app.sessions.len(),
        "total": state.app.total_connections.load(Ordering::Relaxed),
        "up": state.app.bytes_from_client.load(Ordering::Relaxed),
        "down": state.app.bytes_to_client.load(Ordering::Relaxed),
        "udp_rx_packets": io.udp_rx_packets,
        "udp_rx_bytes": io.udp_rx_bytes,
        "udp_rx_errors": io.udp_rx_errors,
        "udp_tx_packets": io.udp_tx_packets,
        "udp_tx_bytes": io.udp_tx_bytes,
        "udp_tx_errors": io.udp_tx_errors,
        "passwords": db.passwords.len(),
        "transport": "RTP/SRTP",
        "tunnel": "userspace-tun",
        "allocator": crate::allocator_name(),
        "local_proxy_enabled": !db.local_proxy.active_profile_id.is_empty(),
        "local_proxy_port": db.local_proxy.active_profile().map(|p| p.port).unwrap_or(0),
        "local_proxy_active": local_proxy_active,
        "local_proxy_port_listening": state.app.proxy_port_listening.load(Ordering::Acquire),
        "local_proxy_health_error": crate::read_unpoison(&state.app.proxy_health_error).clone(),
        "local_proxy_tcp_sessions": local_proxy_tcp_sessions,
        "local_proxy_udp_flows": local_proxy_udp_flows,
        "local_proxy_tcp_peak": local_proxy_tcp_peak,
        "local_proxy_udp_peak": local_proxy_udp_peak,
        "local_proxy_tcp_total": local_proxy_tcp_total,
        "local_proxy_udp_total": local_proxy_udp_total,
        "hot_sessions": protocol::ACTIVE_SESSIONS_GAUGE.load(Ordering::Relaxed),
        "hot_session_capacity": protocol::HOT_SESSION_CAPACITY_GAUGE.load(Ordering::Relaxed),
        "public_session_capacity": state.app.sessions.capacity(),
        "mem_engine_epochs": protocol::epoch_snapshot_len(),
        "mem_password_epochs": state.app.password_epochs.len(),
        "mem_password_epoch_capacity": state.app.password_epochs.capacity(),
        "mem_derived_keys": state.app.derived_keys.len(),
        "mem_web_sessions": state.app.web_sessions.len(),
        "mem_web_session_capacity": MAX_WEB_SESSIONS,
        "mem_login_limits": state.app.login_limits.len(),
        "mem_login_limit_capacity": MAX_LOGIN_LIMITS,
        "mem_log_ring": crate::lock_unpoison(&state.app.logs).len(),
        "mem_log_bytes": log_ring_bytes,
        "mem_dpi_ring": protocol::dpi_ring_len(),
        "mem_stream_repairs": protocol::STREAM_REPAIRS_GAUGE.load(Ordering::Relaxed),
        "mem_stream_inventory": protocol::STREAM_INVENTORY_GAUGE.load(Ordering::Relaxed),
        "memory_trim_count": state.app.memory_trim_count.load(Ordering::Relaxed),
        "memory_trim_last_unix": state.app.memory_trim_last_unix.load(Ordering::Relaxed)
    }))
}

async fn memory_trim(State(state): State<WebState>) -> Response {
    match crate::trim_memory(&state.app).await {
        Ok(allocator_collected) => Json(serde_json::json!({
            "compacted": true,
            "allocator_collected": allocator_collected,
            "allocator_collection_scope": "not-supported-by-system-allocator",
            "trim_count": state.app.memory_trim_count.load(Ordering::Relaxed),
            "trimmed_at": state.app.memory_trim_last_unix.load(Ordering::Relaxed),
        }))
        .into_response(),
        Err(error) => {
            log_event(
                &state.app,
                "WARNING",
                "MEMORY",
                &format!("Memory trim skipped: {error:#}"),
            );
            (
                StatusCode::SERVICE_UNAVAILABLE,
                "memory trim is temporarily unavailable",
            )
                .into_response()
        }
    }
}

async fn settings_get(State(state): State<WebState>) -> impl IntoResponse {
    let db = state.app.db.read().await;
    let dns = db.dns.clone();
    let mut parts = dns.splitn(2, ',');
    let primary = parts.next().unwrap_or("77.88.8.8").trim().to_owned();
    let secondary = parts.next().unwrap_or("77.88.8.1").trim().to_owned();
    let provider = if db.dns_provider == "custom" || dns_provider_by_id(&db.dns_provider).is_some()
    {
        db.dns_provider.as_str()
    } else {
        dns_provider_id(&dns).unwrap_or("custom")
    };
    let vk_hashes = if !db.vk_hashes.is_empty() {
        db.vk_hashes.clone()
    } else {
        db.passwords
            .values()
            .find(|p| !p.vk_hashes.is_empty())
            .map(|p| p.vk_hashes.clone())
            .unwrap_or_default()
    };
    Json(serde_json::json!({
        "main_password": db.main_password,
        "dns_provider": provider,
        "dns_primary": primary,
        "dns_secondary": secondary,
        "auto_restart_interval_hours": db.auto_restart_interval_hours(),
        "vk_hashes": vk_hashes,
        // card p3-vk-link: the server's own alone, without a client's shown in their place
        "own_vk_hashes": &db.vk_hashes,
        // and what VK last said of each that was checked since the start: whether its call is there, and when
        "vk_links_checked": crate::teams_links::vk_links(&db.vk_hashes).into_iter()
            .filter_map(|link| Some((link, state.app.vk.vk_checked_at(link)?))).collect::<std::collections::BTreeMap<_, _>>(),
        "vk_calls": db.vk_calls(),
        // a moment that is still to come was noted by a clock that ran ahead: it hides nobody
        "expired_seen": if db.expired_seen > now() { 0 } else { db.expired_seen },
        // card p3-link-titles: «Название подключения», the template in force (`{client}` = «Имя клиента»)
        "link_title": db.link_title_template(),
        "device_limit": db.server_device_limit(),
        // card p3-teams-links: the server's own VK Teams links, read only — each with when it was last joined (made or
        // checked) since the server started, null before its first check
        "teams_links": crate::teams_links::stored(&db.teams_links).iter().map(|link| serde_json::json!({
            "url": link,
            "checked": state.app.vk.teams_checked_at(link),
        })).collect::<Vec<_>>(),
        // card p3-keeper-again: a lacking one is asked for again within minutes, whatever `vk_account.guests` says
        "teams_soon": state.app.vk.teams_soon.load(std::sync::atomic::Ordering::Relaxed),
        "vk_account": state.app.vk.status(),
        // card p3-dion: the main provider, who made the last login, the Dion account (never a token) and its room
        "prov": db.prov(),
        "minting": state.app.vk.minting(),
        "dion_account": state.app.vk.dion.status(),
        "dion_room": (!db.dion_room.is_empty()).then(|| serde_json::json!({
            "url": crate::dion::link_of(&db.dion_room),
            "checked": state.app.vk.dion.checked_at(&db.dion_room),
        })),
        "peer_port": state.app.listen.port(),
        "restart_required": db.main_password != state.app.startup_main_password,
        "ice_lock": ice_lock_view(&db, &state.app, now()),
        // card p3-controls-server
        "strict_apps": switch_view(&db, db.strict_apps, |entry| entry.no_word_at, now()),
        "bind_devices": bind_view(&db, now()),
        "client_set": &db.client_set,
        // card p3-panel-controls-2: the rule for everyone, and the names to choose from
        "routing_rule_id": &db.default_routing_rule_id,
        "routing_rules": db.routing_rules.values().map(|rule| serde_json::json!({ "id": rule.id, "name": rule.name })).collect::<Vec<_>>(),
        // card p3-dns-question: the switch, and what the server's own check found last (null: not looked yet, or off)
        "net_dns": {
            "on": !db.net_dns_off,
            "found": crate::dns_listener::found().map(|found| serde_json::json!({ "works": found.works(), "words": found.words() })),
        },
        "cert_notice": crate::panel_cert::notice(&state.app.config_dir),
    }))
}

/// Card p3-controls-server: one of the owner's two switches for the panel, as «Защита от сканеров»: the keys it would cut, each
/// with when a client it turns away last came in the last 7 days, most recent first, and since when the server notes them. The
/// owner's main password is exempt, and is not among them.
fn switch_view(db: &model::Database, on: bool, seen: impl Fn(&PasswordEntry) -> Option<i64>, now: i64) -> serde_json::Value {
    let mut keys: Vec<(i64, &str)> = db
        .passwords
        .iter()
        .filter(|(password, _)| **password != db.main_password)
        .filter_map(|(_, entry)| Some((seen(entry).filter(|at| now.saturating_sub(*at) < ICE_LIST_SECS)?, entry.name.as_str())))
        .collect();
    keys.sort_by_key(|(at, name)| (std::cmp::Reverse(*at), *name));
    serde_json::json!({
        "on": on,
        "keys": keys.iter().map(|(at, name)| serde_json::json!({ "name": name, "at": at })).collect::<Vec<_>>(),
        "since": db.words_since,
    })
}

/// Card p3-bind-per-key: «Привязка к устройству» of the server: the keys it turns away or, while it is off, would — not those
/// whose own or group's choice decides otherwise — and how many groups and keys have a choice of their own.
fn bind_view(db: &model::Database, now: i64) -> serde_json::Value {
    let on = db.bind_devices;
    let mut view = switch_view(db, on, |entry| entry.no_id_at.filter(|_| if on { db.binds(entry) } else { db.binds_by_choice(entry).is_none() }), now);
    view["own_groups"] = db.groups.values().filter(|group| group.bind_devices.is_some()).count().into();
    view["own_keys"] = db.passwords.values().filter(|entry| entry.bind_devices.is_some()).count().into();
    view
}

/// Card p3-ice-in-channel (plan §3b.2): how far back the lock's list looks.
const ICE_LIST_SECS: i64 = 7 * 86_400;

/// Card p3-ice-in-channel (plan §3b.3): «Защита от сканеров» for the panel — the switch; the keys the lock would cut, each
/// with when it last came on an app that sends no checks (`old_app`) or with its phone's clock off (`clock_off`) in the
/// last 7 days, most recent first; the addresses no key could be tied to since the server started; and since when the
/// server counts (the panel says so while that is under 7 days).
fn ice_lock_view(db: &model::Database, app: &App, now: i64) -> serde_json::Value {
    let recent = |at: Option<i64>| at.filter(|at| now.saturating_sub(*at) < ICE_LIST_SECS);
    let owner = ("Владелец", [db.main_old_app_at, db.main_clock_off_at, db.main_wrap_at]);
    let mut keys: Vec<(&str, [Option<i64>; 3])> = std::iter::once(owner)
        .chain(
            db.passwords
                .iter()
                .filter(|(password, _)| **password != db.main_password)
                .map(|(_, entry)| (entry.name.as_str(), [entry.old_app_at, entry.clock_off_at, entry.wrap_at])),
        )
        .map(|(name, times)| (name, times.map(recent)))
        .filter(|(_, times)| times.iter().any(Option::is_some))
        .collect();
    keys.sort_by_key(|(name, times)| (std::cmp::Reverse(times.iter().flatten().max().copied().unwrap_or(0)), *name));
    serde_json::json!({
        "on": !db.ice_lock_off,
        "dtls_only": !db.dtls_only_off,
        "keys": keys.iter().map(|(name, [old_app, clock_off, wrap])| serde_json::json!({
            "name": name,
            "old_app": old_app,
            "clock_off": clock_off,
            "wrap": wrap,
        })).collect::<Vec<_>>(),
        "unknown": app.ice_unknown.load(Ordering::Relaxed),
        "since": db.ice_count_since,
    })
}

/// «Аккаунт VK сервера» (D2): its state — never its cookies or token.
async fn vk_account_get(State(state): State<WebState>) -> Response {
    Json(state.app.vk.status()).into_response()
}

/// The owner gives the server its VK account: from the app (its «Войти в VK», paste, «Перенести») or the panel's paste.
/// Checked with VK before it is kept; a refusal says why (422).
async fn vk_account_post(State(state): State<WebState>, Json(given): Json<crate::vk_server::Given>) -> Response {
    match state.app.vk.give(given).await {
        Ok(status) => {
            log_event(&state.app, "INFO", "VK", &format!("Аккаунт VK сервера задан: id {}", status.user_id));
            Json(status).into_response()
        }
        Err(error) => (StatusCode::UNPROCESSABLE_ENTITY, format!("{error:#}")).into_response(),
    }
}

/// «Убрать»: the account leaves the server. «С сервера» stays while VK Teams guests give logins (card p3-teams-guests);
/// with guests closed it leaves with the account (D8): the server's way goes back to «Свой звонок», so its links stop
/// sending clients to logins it can no longer make.
async fn vk_account_delete(State(state): State<WebState>) -> Response {
    let status = match state.app.vk.remove().await {
        Ok(status) => status,
        Err(error) => return (StatusCode::INTERNAL_SERVER_ERROR, format!("{error:#}")).into_response(),
    };
    let revision = {
        let mut db = state.app.db.write().await;
        if db.vk_calls() != model::VK_CALLS_SERVER || state.app.vk.works() {
            None
        } else {
            db.vk_calls = String::new();
            Some(state.app.db_persistence.submit(db.clone()))
        }
    };
    if let Some(revision) = revision
        && let Err(error) = state.app.db_persistence.wait(revision).await
    {
        eprintln!("[SETTINGS] Failed to persist settings: {error}");
    }
    log_event(&state.app, "INFO", "VK", "Аккаунт VK сервера убран");
    Json(status).into_response()
}

/// Card p3-links-server: the owner's press makes one VK Teams link, a new Dion room or a VK link; 422 says why not. In a task of its own: a
/// page closed meanwhile never leaves a link that is made and not kept.
async fn call_link_make(State(state): State<WebState>, Json(wanted): Json<crate::teams_links::Wanted>) -> Response {
    let made = tokio::spawn(async move { crate::teams_links::made(&state.app, &wanted).await }).await;
    match made {
        Ok(Ok(url)) => Json(serde_json::json!({ "url": url })).into_response(),
        Ok(Err(why)) => (StatusCode::UNPROCESSABLE_ENTITY, why).into_response(),
        Err(error) => (StatusCode::INTERNAL_SERVER_ERROR, format!("{error}")).into_response(),
    }
}

/// Card p3-vk-link: «Проверить» at the owner's VK links; the settings carry what VK said of each, 422 why not all were asked. In a task
/// of its own as [call_link_make]: a page closed meanwhile never cuts off a mint of the account's token.
async fn call_links_check(State(state): State<WebState>) -> Response {
    match tokio::spawn(async move { crate::teams_links::vk_checked(&state.app).await }).await {
        Ok(Ok(())) => StatusCode::NO_CONTENT.into_response(),
        Ok(Err(why)) => (StatusCode::UNPROCESSABLE_ENTITY, why).into_response(),
        Err(error) => (StatusCode::INTERNAL_SERVER_ERROR, format!("{error}")).into_response(),
    }
}

/// «Убрать» at one of the server's VK Teams links.
#[derive(Deserialize)]
struct CallLinkRemoved {
    url: String,
}

async fn call_link_remove(State(state): State<WebState>, Json(removed): Json<CallLinkRemoved>) -> Response {
    match crate::teams_links::removed(&state.app, &removed.url).await {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(why) => (StatusCode::INTERNAL_SERVER_ERROR, why).into_response(),
    }
}

/// «Аккаунт Dion сервера» (card p3-dion, D29): its state — never a token.
async fn dion_account_get(State(state): State<WebState>) -> Response {
    Json(state.app.vk.dion.status()).into_response()
}

/// What the owner gives for the server's Dion account: its two cookies, pasted (the panel, the app's «Вставить») or sent
/// by the owner's app after its «Войти в Dion».
#[derive(Deserialize)]
struct DionGiven {
    #[serde(default)]
    cookies: String,
}

/// The owner gives the server its Dion account: checked with Dion before it is kept; a refusal says why (422). The keeper
/// looks at once, so the server's room is made now, not at the next hour.
async fn dion_account_post(State(state): State<WebState>, Json(given): Json<DionGiven>) -> Response {
    match state.app.vk.dion.give(&given.cookies).await {
        Ok(status) => {
            log_event(&state.app, "INFO", "DION", "Аккаунт Dion сервера задан");
            state.app.vk.teams_wake.notify_one();
            Json(status).into_response()
        }
        Err(error) => (StatusCode::UNPROCESSABLE_ENTITY, format!("{error:#}")).into_response(),
    }
}

/// «Убрать»: the Dion account leaves the server; its room stays (guests need no account). «С сервера» leaves with it only
/// when nothing else can make a login (as the VK account's «Убрать»).
async fn dion_account_delete(State(state): State<WebState>) -> Response {
    let status = match state.app.vk.dion.remove().await {
        Ok(status) => status,
        Err(error) => return (StatusCode::INTERNAL_SERVER_ERROR, format!("{error:#}")).into_response(),
    };
    let revision = {
        let mut db = state.app.db.write().await;
        if db.vk_calls() != model::VK_CALLS_SERVER || state.app.vk.works() {
            None
        } else {
            db.vk_calls = String::new();
            Some(state.app.db_persistence.submit(db.clone()))
        }
    };
    if let Some(revision) = revision
        && let Err(error) = state.app.db_persistence.wait(revision).await
    {
        eprintln!("[SETTINGS] Failed to persist settings: {error}");
    }
    log_event(&state.app, "INFO", "DION", "Аккаунт Dion сервера убран");
    Json(status).into_response()
}

/// A template «Название подключения» takes (card p3-link-titles): at most `LINK_TITLE_TEMPLATE_MAX` characters, the panel
/// field's own limit.
fn link_title_template_ok(template: &str) -> Result<(), &'static str> {
    if template.chars().count() > model::LINK_TITLE_TEMPLATE_MAX {
        return Err("Название подключения: не длиннее 200 знаков");
    }
    Ok(())
}

/// The row «Название подключения»'s example is made for (card p3-link-titles): the first by name of the named clients in a
/// group, else of the named clients, else the main password — so the example fills every token it can.
fn link_title_example_entry(db: &model::Database) -> Option<&model::PasswordEntry> {
    fn first<'a>(entries: impl Iterator<Item = &'a model::PasswordEntry>) -> Option<&'a model::PasswordEntry> {
        entries.min_by(|a, b| a.name.cmp(&b.name))
    }
    let named = || db.passwords.values().filter(|entry| !entry.name.trim().is_empty());
    first(named().filter(|entry| db.groups.contains_key(&entry.group_id))).or_else(|| first(named()))
}

/// `POST /api/settings/link-title-preview` (card p3-link-titles): the title a template not yet stored gives the example
/// row — made by the links' own rule, so the panel repeats none of it.
async fn link_title_preview(
    State(state): State<WebState>,
    headers: HeaderMap,
    Json(request): Json<LinkTitlePreviewRequest>,
) -> Response {
    if let Err(message) = link_title_template_ok(&request.link_title) {
        return (StatusCode::BAD_REQUEST, message).into_response();
    }
    let host = resolve_client_host(&headers, &state).await;
    let db = state.app.db.read().await;
    let (client, group) = title_names(&db, link_title_example_entry(&db));
    let title = model::make_link_title(&request.link_title, client, group, &host);
    Json(serde_json::json!({ "title": title })).into_response()
}

/// `POST /api/settings/net-dns-look` (card p3-dns-question): the owner looks at «Запасной путь через DNS» — the server checks
/// it now; what it finds is in the settings some seconds later.
async fn net_dns_look() -> StatusCode {
    crate::dns_listener::look();
    StatusCode::NO_CONTENT
}

async fn settings_post(
    State(state): State<WebState>,
    Json(request): Json<SettingsRequest>,
) -> Response {
    if let Some(password) = request.main_password.as_ref()
        && !password.is_empty()
        && password.len() > 128
    {
        return (
            StatusCode::BAD_REQUEST,
            "password length must be 1..128 or empty",
        )
            .into_response();
    }
    let dns = match request.dns_provider.as_deref() {
        Some("custom") | None
            if request.dns_primary.is_some() || request.dns_secondary.is_some() =>
        {
            match manual_dns(
                request.dns_primary.as_deref(),
                request.dns_secondary.as_deref(),
            ) {
                Ok(dns) => Some((dns, "custom".to_owned())),
                Err(message) => return (StatusCode::BAD_REQUEST, message).into_response(),
            }
        }
        Some("custom") => {
            return (StatusCode::BAD_REQUEST, "primary DNS is required").into_response();
        }
        Some(provider_id) => {
            let Some(provider) = dns_provider_by_id(provider_id) else {
                return (StatusCode::BAD_REQUEST, "unknown DNS provider").into_response();
            };
            Some((provider_dns(provider), provider_id.to_owned()))
        }
        None => None,
    };
    if let Some(hours) = request.auto_restart_interval_hours
        && !matches!(hours, 0 | 12 | 24 | 48 | 72)
    {
        return (
            StatusCode::BAD_REQUEST,
            "auto restart interval must be 0, 12, 24, 48, or 72 hours",
        )
            .into_response();
    }
    if let Some(response) = refuse_vk_token(request.vk_token.as_deref()) {
        return response;
    }
    let requested_vk_hashes = match request.vk_hashes {
        Some(raw) => match normalize_client_vk_hashes(&raw) {
            Ok(hashes) => Some(hashes),
            Err(message) => return (StatusCode::BAD_REQUEST, message).into_response(),
        },
        None => None,
    };
    let requested_vk_calls = match request.vk_calls.as_deref() {
        None => None,
        Some(model::VK_CALLS_OWN) => Some(String::new()),
        Some(model::VK_CALLS_HASHES) => Some(model::VK_CALLS_HASHES.to_owned()),
        // D8 (card p3-teams-guests): «С сервера» while VK Teams guests or a working VK account give logins
        Some(model::VK_CALLS_SERVER) if state.app.vk.works() => Some(model::VK_CALLS_SERVER.to_owned()),
        Some(model::VK_CALLS_SERVER) => {
            return (StatusCode::CONFLICT, "«С сервера» недоступен: VK не пускает гостей, а рабочих аккаунтов VK и Dion у сервера нет")
                .into_response();
        }
        Some(_) => return (StatusCode::BAD_REQUEST, "vk_calls must be own, hashes or server").into_response(),
    };
    let requested_prov = match request.prov.as_deref() {
        None => None,
        Some(model::PROV_VK) => Some(String::new()),
        Some(model::PROV_DION) => Some(model::PROV_DION.to_owned()),
        Some(_) => return (StatusCode::BAD_REQUEST, "prov must be vk or dion").into_response(),
    };
    if let Some(template) = request.link_title.as_deref()
        && let Err(message) = link_title_template_ok(template)
    {
        return (StatusCode::BAD_REQUEST, message).into_response();
    }
    if let Some(limit) = request.device_limit
        && !model::DEVICE_LIMIT_RANGE.contains(&limit)
    {
        return (StatusCode::BAD_REQUEST, "device_limit must be between 1 and 100").into_response();
    }
    if request.client_set.as_ref().is_some_and(|set| !set.streams_ok()) {
        return (StatusCode::BAD_REQUEST, "client_set.streams must be 0 or between 3 and 100").into_response();
    }
    let requested_auto_restart_interval = request.auto_restart_interval_hours;
    let (revision, retired_main_password, applied_dns) = {
        let mut db = state.app.db.write().await;
        if request.routing_rule_id.as_deref().is_some_and(|id| !id.is_empty() && !db.routing_rules.contains_key(id)) {
            return (StatusCode::BAD_REQUEST, NO_SUCH_RULE).into_response();
        }
        let retired_main_password = if let Some(password) = request.main_password {
            if db.passwords.contains_key(&password) {
                return (
                    StatusCode::BAD_REQUEST,
                    "Пароль совпадает с паролем клиента",
                )
                    .into_response();
            }
            (db.main_password != password)
                .then(|| std::mem::replace(&mut db.main_password, password))
        } else {
            None
        };
        let applied_dns = dns
            .as_ref()
            .and_then(|(dns, _)| (db.dns != *dns).then(|| dns.clone()));
        if let Some((dns, provider)) = dns.as_ref() {
            db.dns.clone_from(dns);
            db.dns_provider.clone_from(provider);
        }
        if let Some(hours) = requested_auto_restart_interval {
            db.set_auto_restart_interval_hours(hours);
        }
        if let Some(hashes) = requested_vk_hashes {
            db.vk_hashes = hashes;
        }
        if request.device_limit.is_some() {
            db.device_limit = request.device_limit;
        }
        if let Some(calls) = requested_vk_calls {
            db.vk_calls = calls;
        }
        if let Some(prov) = requested_prov {
            db.prov = prov;
        }
        if let Some(on) = request.ice_lock {
            db.ice_lock_off = !on;
        }
        if let Some(on) = request.dtls_only {
            db.dtls_only_off = !on;
        }
        if let Some(on) = request.net_dns {
            db.net_dns_off = !on;
        }
        if let Some(template) = request.link_title {
            db.set_link_title(template);
        }
        if let Some(on) = request.strict_apps {
            db.strict_apps = on;
        }
        if let Some(on) = request.bind_devices {
            db.set_bind_devices(on);
        }
        if let Some(set) = request.client_set {
            db.client_set = set;
        }
        if let Some(rule) = request.routing_rule_id {
            db.default_routing_rule_id = rule;
        }
        (
            state.app.db_persistence.submit(db.clone()),
            retired_main_password,
            applied_dns,
        )
    };
    match state.app.db_persistence.wait(revision).await {
        Ok(()) => {}
        Err(error) => {
            eprintln!("[SETTINGS] Failed to persist settings: {error}");
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                "failed to persist settings",
            )
                .into_response();
        }
    }
    if let Some(hours) = requested_auto_restart_interval {
        state.app.auto_restart_interval_tx.send_replace(hours);
    }
    // card p3-ice-in-channel: the dataplane takes the switch on its next tick (100 ms), only once the store has it — the
    // panel never says «on» over a server that would come back up open — and takes the store's value, not this request's:
    // two posts that overlap end on what the store holds (the review's F4)
    if let Some(on) = request.ice_lock {
        state.app.ice_lock.store(!state.app.db.read().await.ice_lock_off, Ordering::Relaxed);
        log_event(&state.app, "INFO", "ICE", if on { "«Только приложения с проверкой»: включено (проверка по DTLS)" } else { "«Только приложения с проверкой»: выключено (проверка по DTLS)" });
    }
    // card p3-server-panel-fixes: «Без WRAP» the same way
    if let Some(on) = request.dtls_only {
        state.app.dtls_only.store(!state.app.db.read().await.dtls_only_off, Ordering::Relaxed);
        log_event(&state.app, "INFO", "ICE", if on { "«Без WRAP»: включено (только DTLS)" } else { "«Без WRAP»: выключено (WRAP работает)" });
    }
    // card p3-controls-server: from the change of the store on no such client is let in; those that are in go now
    if let Some(on) = request.strict_apps {
        if on {
            crate::protocol::drop_unfollowing_sessions(&state.app).await;
        }
        log_event(&state.app, "INFO", "SESSION", if on { "Только новые приложения: включено" } else { "Только новые приложения: выключено" });
    }
    if let Some(on) = request.bind_devices {
        log_event(&state.app, "INFO", "SESSION", if on { "Привязка к устройству включена" } else { "Привязка к устройству выключена" });
    }
    // the way or the provider changed: the keeper looks at once — the server's VK Teams links (only under «По ссылкам»,
    // D21) and its Dion room (card p3-dion)
    if request.vk_calls.is_some() || request.prov.is_some() {
        state.app.vk.teams_wake.notify_one();
    }
    // card p3-dns-question: port 53 is taken or let go now, and looked at
    if request.vk_calls.is_some() || request.net_dns.is_some() {
        crate::dns_listener::look();
    }
    if let Some(on) = request.net_dns {
        log_event(&state.app, "INFO", "DNS", if on { "Запасной путь через DNS включён" } else { "Запасной путь через DNS выключен" });
    }
    let main_password_changed = retired_main_password.is_some();
    if let Some(password) = retired_main_password
        && !password.is_empty()
    {
        state.app.derived_keys.remove(&password);
    }
    if main_password_changed && let Err(message) = refresh_credentials_report(&state).await {
        let warning = format!("saved but reload failed: {message}");
        return (StatusCode::OK, [("x-csqtt-reload-error", warning)], "saved").into_response();
    }
    if let Some(dns) = applied_dns {
        *state.app.dns.write().await = dns;
        match crate::protocol::broadcast_tunnel_configuration(&state.app).await {
            Ok(sent) => log_event(
                &state.app,
                "INFO",
                "DNS",
                &format!("DNS configuration applied to {sent} active paths"),
            ),
            Err(error) => {
                let warning = format!("saved but DNS apply failed: {error:#}");
                return (StatusCode::OK, [("x-csqtt-reload-error", warning)], "saved")
                    .into_response();
            }
        }
    }
    let restart_required = {
        let db = state.app.db.read().await;
        db.main_password != state.app.startup_main_password
    };
    Json(serde_json::json!({ "restart_required": restart_required })).into_response()
}

fn is_valid_hostname(name: &str) -> bool {
    if name.is_empty() || name.len() > 253 {
        return false;
    }
    name.split('.').all(|label| {
        !label.is_empty()
            && label.len() <= 63
            && label
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'-')
            && !label.starts_with('-')
            && !label.ends_with('-')
    })
}

fn parse_host_header(host: &str) -> Option<(String, Option<String>)> {
    let host = host.trim();
    if host.is_empty() || host.len() > 255 {
        return None;
    }
    let (name, port) = if let Some(rest) = host.strip_prefix('[') {
        let (name, rest) = rest.split_once(']')?;
        let port = match rest.strip_prefix(':') {
            Some(p) => Some(p.to_string()),
            None if rest.is_empty() => None,
            None => return None,
        };
        (name.to_string(), port)
    } else if let Some((name, port)) = host.rsplit_once(':') {
        (name.to_string(), Some(port.to_string()))
    } else {
        (host.to_string(), None)
    };

    if let Some(port) = port.as_deref()
        && (port.is_empty() || port.len() > 5 || !port.bytes().all(|b| b.is_ascii_digit()))
    {
        return None;
    }

    if name.parse::<std::net::IpAddr>().is_err() && !is_valid_hostname(&name) {
        return None;
    }
    Some((name, port))
}

/// The host a client link names. An address the server was started with (`--public-ip`, CSQTT_PUBLIC_IP: the app's «Адрес
/// подключения», which may be a forwarder in front of this server, or an address apart from the panel's) is the answer
/// whatever address the panel was opened at: stock named the request's Host first, so a panel opened at its own address
/// handed out links that went round the address set for clients. With none configured, as stock: the request's Host unless
/// it is a local one, then the address detected at start, the listen address, the Host as it is.
fn client_host(configured: &str, host_header: &str, detected: &str, listen_ip: &str) -> String {
    let usable = |address: &str| !address.is_empty() && address != "0.0.0.0" && address != "127.0.0.1";
    if usable(configured) {
        return configured.to_string();
    }

    let is_local_or_unspecified = host_header.is_empty()
        || host_header == "0.0.0.0"
        || host_header == "127.0.0.1"
        || host_header == "localhost"
        || host_header == "::1";

    if !is_local_or_unspecified {
        return host_header.to_string();
    }

    if usable(detected) {
        return detected.to_string();
    }

    if listen_ip != "0.0.0.0" && listen_ip != "127.0.0.1" {
        return listen_ip.to_string();
    }

    if !host_header.is_empty() {
        return host_header.to_string();
    }

    "0.0.0.0".to_string()
}

async fn resolve_client_host(headers: &HeaderMap, state: &WebState) -> String {
    let host_header = headers
        .get(header::HOST)
        .and_then(|h| h.to_str().ok())
        .and_then(parse_host_header)
        .map(|(name, _)| name)
        .unwrap_or_default();
    let detected = state.app.public_ip.read().await.clone();
    client_host(
        &state.app.configured_public_ip,
        &host_header,
        &detected,
        &state.app.listen.ip().to_string(),
    )
}

#[derive(Deserialize, Default)]
struct ClientListQuery {
    #[serde(default)]
    group_id: Option<String>,
    #[serde(default)]
    active: Option<bool>,
    #[serde(default)]
    search: Option<String>,
}

fn count_active_sessions(
    sessions: &dashmap::DashMap<u64, Arc<crate::protocol::Session>>,
    password: &str,
) -> usize {
    if password.is_empty() {
        return 0;
    }
    let mut count = 0;
    for entry in sessions.iter() {
        if entry.value().password == password {
            count += 1;
        }
    }
    count
}

/// What of a key is on now: its streams, and how many devices they are of.
fn on_now(sessions: &dashmap::DashMap<u64, Arc<crate::protocol::Session>>, password: &str) -> (usize, usize) {
    let devices: std::collections::HashSet<_> =
        sessions.iter().filter(|session| session.password == password).map(|session| session.device).collect();
    (count_active_sessions(sessions, password), devices.len())
}

/// A client's password as an entry of the client list.
fn entry_client_info(
    db: &model::Database,
    host: &str,
    default_peer_port: u16,
    (active_sessions, devices_on): (usize, usize),
    password: &str,
    entry: &PasswordEntry,
) -> ClientInfo {
    let peer_port = if entry.dtls_port == 0 {
        default_peer_port
    } else {
        entry.dtls_port
    };
    ClientInfo {
        password: password.to_string(),
        down: entry.down_bytes,
        up: entry.up_bytes,
        expires: entry.expires_at,
        active: !entry.is_deactivated && !is_expired(entry),
        is_deactivated: entry.is_deactivated,
        active_sessions,
        devices_on,
        vk_hash: entry.vk_hash.clone(),
        ports: entry.ports.clone(),
        ip: if entry.ip.is_empty() {
            crate::swgpanel::subnet_addr(3)
        } else {
            entry.ip.clone()
        },
        name: entry.name.clone(),
        vk_hashes: entry.vk_hashes.clone(),
        vk_token: entry.vk_token_enabled,
        peer_port,
        local_port: entry.local_port,
        group_id: entry.group_id.clone(),
        routing_rule_id: entry.routing_rule_id.clone(),
        link: make_entry_link(host, peer_port, password, entry, db),
        link_plain: make_entry_link_plain(host, peer_port, password, entry, db),
        sub_uuid: entry.sub_uuid.clone(),
        workers: entry.workers,
        device_limit: Some(db.device_limit_of(entry, crate::swgpanel::run_by_swg())),
        device_limit_own: entry.device_limit,
        bind_devices: Some(db.binds(entry)),
        bind_devices_own: entry.bind_devices,
        no_id_at: entry.no_id_at,
        bound_devices: bound_info(db, entry),
        is_owner: false,
    }
}

/// The owner's main password as an entry of the client list: flagged, without a term and without a device limit.
fn owner_client_info(
    db: &model::Database,
    host: &str,
    peer_port: u16,
    name: &str,
    (session_up, session_down): (i64, i64),
    (active_sessions, devices_on): (usize, usize),
) -> ClientInfo {
    ClientInfo {
        password: db.main_password.clone(),
        down: db.main_down_bytes + session_down,
        up: db.main_up_bytes + session_up,
        expires: 0,
        active: true,
        is_deactivated: false,
        active_sessions,
        devices_on,
        vk_hash: String::new(),
        ports: String::new(),
        ip: crate::model::owner_tunnel_ip(),
        name: name.to_string(),
        vk_hashes: if db.main_vk_hashes.is_empty() {
            db.vk_hashes.clone()
        } else {
            db.main_vk_hashes.clone()
        },
        vk_token: db.main_vk_token_enabled,
        peer_port,
        local_port: 0,
        group_id: String::new(),
        routing_rule_id: db.main_routing_rule_id.clone(),
        link: make_main_link(host, peer_port, db),
        link_plain: make_main_link_plain(host, peer_port, db),
        sub_uuid: db.main_sub_uuid.clone(),
        workers: db.main_workers,
        device_limit: None,
        device_limit_own: None,
        bind_devices: None,
        bind_devices_own: None,
        no_id_at: None,
        bound_devices: None,
        is_owner: true,
    }
}

async fn clients_get(
    State(state): State<WebState>,
    headers: HeaderMap,
    Query(query): Query<ClientListQuery>,
) -> impl IntoResponse {
    let db = state.app.db.read().await;
    let host = resolve_client_host(&headers, &state).await;

    let mut list: Vec<ClientInfo> = db
        .passwords
        .iter()
        .map(|(password, entry)| {
            entry_client_info(
                &db,
                &host,
                state.app.listen.port(),
                on_now(&state.app.sessions, password),
                password,
                entry,
            )
        })
        .collect();
    if !db.main_password.is_empty() {
        let mut session_up = 0;
        let mut session_down = 0;
        for s in state.app.sessions.iter() {
            let sess = s.value();
            if secret_eq(&sess.password, &db.main_password) {
                session_up += sess.up_bytes.load(Ordering::Relaxed) as i64;
                session_down += sess.down_bytes.load(Ordering::Relaxed) as i64;
            }
        }

        list.push(owner_client_info(
            &db,
            &host,
            state.app.listen.port(),
            "Владелец",
            (session_up, session_down),
            on_now(&state.app.sessions, &db.main_password),
        ));
    }

    if let Some(ref gid) = query.group_id {
        let g = gid.trim();
        if g == "root" || g == "ungrouped" {
            list.retain(|c| c.group_id.is_empty());
        } else {
            list.retain(|c| c.group_id == g);
        }
    }
    if let Some(act) = query.active {
        list.retain(|c| c.active == act);
    }
    if let Some(ref s) = query.search {
        let q = s.trim().to_lowercase();
        if !q.is_empty() {
            list.retain(|c| {
                c.name.to_lowercase().contains(&q) || c.password.to_lowercase().contains(&q)
            });
        }
    }

    Json(list)
}

async fn group_clients_get(
    State(state): State<WebState>,
    Path(id): Path<String>,
    headers: HeaderMap,
) -> Response {
    let db = state.app.db.read().await;
    if !db.groups.contains_key(&id) {
        return (
            StatusCode::NOT_FOUND,
            Json(serde_json::json!({ "error": "group not found" })),
        )
            .into_response();
    }
    let host = resolve_client_host(&headers, &state).await;
    let list: Vec<ClientInfo> = db
        .passwords
        .iter()
        .filter(|(_, entry)| entry.group_id == id)
        .map(|(password, entry)| {
            entry_client_info(
                &db,
                &host,
                state.app.listen.port(),
                on_now(&state.app.sessions, password),
                password,
                entry,
            )
        })
        .collect();
    Json(list).into_response()
}

fn normalize_client_vk_hashes(raw: &str) -> Result<String, &'static str> {
    let value = raw.trim();
    if value.is_empty() {
        return Ok(String::new());
    }
    if value.len() > 1024 {
        return Err("VK hashes are too long");
    }
    if value.chars().any(char::is_whitespace) {
        return Err("VK hashes must be comma-separated without spaces");
    }
    let hashes: Vec<_> = value.split(',').collect();
    if hashes.len() > 6 || hashes.iter().any(|hash| hash.len() < 16) {
        return Err("provide 1 to 6 valid VK hashes");
    }
    // card p3-teams-links: a VK Teams link would ride in `hashes=`, where an app before the card takes it for a VK hash;
    // the server makes and gives its own
    if hashes.iter().any(|hash| hash.to_ascii_lowercase().contains(crate::vk_teams::LINK_HOST)) {
        return Err("Ссылки VK Teams сервер создаёт сам: здесь только ссылки на звонки VK");
    }
    Ok(hashes.join(","))
}

const OWNER_HASHES_FIRST: &str =
    "set the owner's VK hashes first: the server no longer stores a VK token, token-mode clients get the owner's hashes";

/// M-169: the server never stores a VK token. A request that still carries one (an older panel page) is refused; an
/// empty value is accepted, because older pages send it to switch token mode off.
fn refuse_vk_token(token: Option<&str>) -> Option<Response> {
    match token.map(str::trim) {
        Some(token) if !token.is_empty() => Some(
            (
                StatusCode::BAD_REQUEST,
                "VK tokens are no longer stored on the server: participants get the owner's VK hashes instead",
            )
                .into_response(),
        ),
        _ => None,
    }
}

/// The end of a term of so many days from now; 0: none.
fn term_of(days: i64) -> i64 {
    if days == 0 { 0 } else { now().saturating_add(days.saturating_mul(86400)) }
}

async fn clients_create(
    State(state): State<WebState>,
    headers: HeaderMap,
    Json(request): Json<CreateClientRequest>,
) -> Response {
    if let Err(message) = validate_client_name(&request.name) {
        return (StatusCode::BAD_REQUEST, message).into_response();
    }
    if request.days.is_some_and(|days| !(0..=3650).contains(&days)) {
        return (StatusCode::BAD_REQUEST, "days must be 0..3650").into_response();
    }
    let Some(days) = request.days else {
        return (StatusCode::BAD_REQUEST, "days is required").into_response();
    };
    let vk_hashes = match normalize_client_vk_hashes(&request.hash) {
        Ok(value) => value,
        Err(message) => return (StatusCode::BAD_REQUEST, message).into_response(),
    };
    if request.vk_token && !vk_hashes.is_empty() {
        return (StatusCode::BAD_REQUEST, "choose VK hashes or VK token").into_response();
    }

    let default_peer_port = state.app.listen.port();
    let peer_port = request.peer_port.unwrap_or(default_peer_port);
    let local_port = request.local_port.unwrap_or(0);
    let ports = format!("{},0,{}", peer_port, local_port);
    let group_id = request.group_id.unwrap_or_default();
    let validated_workers = match validate_workers(request.workers) {
        Ok(w) => w,
        Err(msg) => return (StatusCode::BAD_REQUEST, msg).into_response(),
    };
    let device_limit = match validate_device_limit(request.device_limit) {
        Ok(limit) => limit,
        Err(msg) => return (StatusCode::BAD_REQUEST, msg).into_response(),
    };

    let host = resolve_client_host(&headers, &state).await;

    let (password, expires, revision, link, sub_uuid) = {
        let mut db = state.app.db.write().await;
        if request.routing_rule_id.as_deref().is_some_and(|id| !db.is_rule_choice(id)) {
            return (StatusCode::BAD_REQUEST, NO_SUCH_RULE).into_response();
        }
        if request.vk_token && owner_hashes(&db, &group_id).trim().is_empty() {
            return (StatusCode::BAD_REQUEST, OWNER_HASHES_FIRST).into_response();
        }
        let client_name = if request.name.trim().is_empty() {
            model::generate_unique_client_name(model::existing_client_names_in_scope(
                &db, &group_id, None,
            ))
        } else {
            let trimmed = request.name.trim().to_string();
            if model::is_client_name_taken(
                model::existing_client_names_in_scope(&db, &group_id, None),
                &trimmed,
            ) {
                return (
                    StatusCode::BAD_REQUEST,
                    "Участник с таким именем уже существует",
                )
                    .into_response();
            }
            trimmed
        };

        let password = if let Some(ref custom_pw) = request.password {
            let pw = custom_pw.trim();
            if pw.is_empty() || pw.len() > 128 {
                return (
                    StatusCode::BAD_REQUEST,
                    "password must be 1..128 characters",
                )
                    .into_response();
            }
            if db.passwords.contains_key(pw) || pw == db.main_password {
                return (StatusCode::BAD_REQUEST, "password already exists").into_response();
            }
            pw.to_string()
        } else {
            let candidate = (0..64)
                .map(|_| random_password())
                .find(|c| !db.passwords.contains_key(c) && c != &db.main_password);
            let Some(p) = candidate else {
                return StatusCode::INTERNAL_SERVER_ERROR.into_response();
            };
            p
        };

        let expires = term_of(days);
        let sub_uuid = model::random_uuid_v4();
        let ip = db.take_ip(&crate::protocol::held_addresses(&state.app)).unwrap_or_default();
        db.passwords.insert(
            password.clone(),
            PasswordEntry {
                ip,
                expires_at: expires,
                down_bytes: 0,
                up_bytes: 0,
                vk_hash: vk_hashes.clone(),
                ports,
                is_deactivated: false,
                name: client_name,
                vk_hashes: vk_hashes.clone(),
                vk_token_enabled: request.vk_token,
                dtls_port: peer_port,
                wg_port: 0,
                local_port,
                group_id: group_id.clone(),
                routing_rule_id: request.routing_rule_id.unwrap_or_default(),
                sub_uuid: sub_uuid.clone(),
                workers: validated_workers,
                device_limit,
                bind_devices: request.bind_devices.flatten(),
                ..Default::default()
            },
        );
        // the entry just stored, through the one maker of a client's link (its hashes, group and title)
        let link = make_entry_link(&host, peer_port, &password, &db.passwords[&password], &db);
        let revision = state.app.db_persistence.submit(db.clone());
        (password, expires, revision, link, sub_uuid)
    };
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    let reload_error = refresh_credentials_report(&state).await.err();

    Json(serde_json::json!({
        "password": password,
        "expires": expires,
        "peer_port": peer_port,
        "local_port": local_port,
        "vk_hashes": vk_hashes,
        "vk_token": request.vk_token,
        "group_id": group_id,
        "workers": validated_workers.unwrap_or(0),
        "reload_error": reload_error,
        "link": link,
        "sub_uuid": sub_uuid,
    }))
    .into_response()
}

async fn client_update(
    State(state): State<WebState>,
    Path(password): Path<String>,
    Json(request): Json<CreateClientRequest>,
) -> Response {
    if let Err(message) = validate_client_name(&request.name) {
        return (StatusCode::BAD_REQUEST, message).into_response();
    }
    if request.days.is_some_and(|days| !(0..=3650).contains(&days)) {
        return (StatusCode::BAD_REQUEST, "days must be 0..3650").into_response();
    }
    let vk_hashes = match normalize_client_vk_hashes(&request.hash) {
        Ok(value) => value,
        Err(message) => return (StatusCode::BAD_REQUEST, message).into_response(),
    };
    if request.vk_token && !vk_hashes.is_empty() {
        return (StatusCode::BAD_REQUEST, "choose VK hashes or VK token").into_response();
    }
    let validated_workers = match validate_workers(request.workers) {
        Ok(w) => w,
        Err(msg) => return (StatusCode::BAD_REQUEST, msg).into_response(),
    };
    let device_limit = match validate_device_limit(request.device_limit) {
        Ok(limit) => limit,
        Err(msg) => return (StatusCode::BAD_REQUEST, msg).into_response(),
    };

    let revision = {
        let mut db = state.app.db.write().await;
        if request.routing_rule_id.as_deref().is_some_and(|id| !db.is_rule_choice(id)) {
            return (StatusCode::BAD_REQUEST, NO_SUCH_RULE).into_response();
        }
        // only a request that turns token mode ON needs owner hashes: the panel resends a token-mode client's flag on
        // every edit, and a 2.5 owner whose token was erased must still be able to rename, extend or move such a client
        let token_mode_now = if secret_eq(&password, &db.main_password) {
            db.main_vk_token_enabled
        } else {
            db.passwords.get(&password).is_some_and(|entry| entry.vk_token_enabled)
        };
        let group_of_entry = request
            .group_id
            .clone()
            .or_else(|| db.passwords.get(&password).map(|entry| entry.group_id.clone()))
            .unwrap_or_default();
        if request.vk_token && !token_mode_now && owner_hashes(&db, &group_of_entry).trim().is_empty() {
            return (StatusCode::BAD_REQUEST, OWNER_HASHES_FIRST).into_response();
        }
        if secret_eq(&password, &db.main_password) {
            db.main_vk_hashes = vk_hashes;
            db.main_vk_token_enabled = request.vk_token;
            db.main_workers = validated_workers;
            state.app.db_persistence.submit(db.clone())
        } else {
            let current_group_id = match db.passwords.get(&password) {
                Some(e) => e.group_id.clone(),
                None => return StatusCode::NOT_FOUND.into_response(),
            };
            let target_group_id = request.group_id.as_deref().unwrap_or(&current_group_id);
            let scope_names =
                model::existing_client_names_in_scope(&db, target_group_id, Some(&password));
            let client_name = if request.name.trim().is_empty() {
                model::generate_unique_client_name(&scope_names)
            } else {
                let trimmed = request.name.trim().to_string();
                if model::is_client_name_taken(&scope_names, &trimmed) {
                    return (
                        StatusCode::BAD_REQUEST,
                        "Участник с таким именем уже существует",
                    )
                        .into_response();
                }
                trimmed
            };

            let entry = db.passwords.get_mut(&password).unwrap();

            let default_peer_port = state.app.listen.port();
            let fallback_port = if entry.dtls_port == 0 {
                default_peer_port
            } else {
                entry.dtls_port
            };
            let peer_port = request.peer_port.unwrap_or(fallback_port);
            let local_port = request.local_port.unwrap_or(0);

            entry.name = client_name;
            if let Some(days) = request.days {
                entry.expires_at = term_of(days);
            }
            entry.vk_hash = vk_hashes.clone();
            entry.vk_hashes = vk_hashes;
            entry.vk_token_enabled = request.vk_token;
            entry.dtls_port = peer_port;
            entry.wg_port = 0;
            entry.local_port = local_port;
            entry.ports = format!("{},0,{}", peer_port, local_port);
            if let Some(ref g_id) = request.group_id {
                entry.group_id = g_id.clone();
            }
            entry.workers = validated_workers;
            // B6b: lowering the limit cuts nobody; it holds for the next device that connects
            if request.device_limit.is_some() {
                entry.device_limit = device_limit;
            }
            if let Some(own) = request.bind_devices {
                entry.bind_devices = own;
            }
            if let Some(rule) = request.routing_rule_id {
                entry.routing_rule_id = rule;
            }
            // its choice or its group may have ended the binding
            db.forget_unbound();
            state.app.db_persistence.submit(db.clone())
        }
    };
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    if let Err(message) = refresh_credentials_report(&state).await {
        let warning = format!("saved but reload failed: {message}");
        return (StatusCode::OK, [("x-csqtt-reload-error", warning)], "saved").into_response();
    }
    StatusCode::OK.into_response()
}

async fn client_toggle(State(state): State<WebState>, Path(password): Path<String>) -> Response {
    let revision = {
        let mut db = state.app.db.write().await;
        let Some(entry) = db.passwords.get_mut(&password) else {
            return StatusCode::NOT_FOUND.into_response();
        };
        entry.is_deactivated = !entry.is_deactivated;
        state.app.db_persistence.submit(db.clone())
    };
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }

    crate::protocol::drop_password_sessions(&state.app, &password);
    if let Err(message) = refresh_credentials_report(&state).await {
        let warning = format!("saved but reload failed: {message}");
        return (StatusCode::OK, [("x-csqtt-reload-error", warning)], "saved").into_response();
    }

    StatusCode::OK.into_response()
}

async fn client_unbind(State(state): State<WebState>, Path(password): Path<String>, body: axum::body::Bytes) -> Response {
    match unbind_asked(&state, &password, &body).await {
        Err(message) => return (StatusCode::BAD_REQUEST, message).into_response(),
        Ok(Some(done)) => return Json(serde_json::json!({ "ok": true, "unbound": done })).into_response(),
        Ok(None) => {}
    }
    crate::protocol::drop_password_sessions(&state.app, &password);
    crate::protocol::forget_idle_password_epoch(&state.app, &password);
    StatusCode::OK.into_response()
}

async fn client_delete(State(state): State<WebState>, Path(password): Path<String>) -> Response {
    let revision = {
        let mut db = state.app.db.write().await;
        if db.passwords.remove(&password).is_none() {
            return StatusCode::NOT_FOUND.into_response();
        };
        state.app.derived_keys.remove(&password);
        state.app.db_persistence.submit(db.clone())
    };
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }

    crate::protocol::drop_password_sessions(&state.app, &password);
    if let Err(message) = refresh_credentials_report(&state).await {
        let warning = format!("saved but reload failed: {message}");
        return (StatusCode::OK, [("x-csqtt-reload-error", warning)], "saved").into_response();
    }

    StatusCode::OK.into_response()
}

async fn client_get(
    State(state): State<WebState>,
    headers: HeaderMap,
    Path(password): Path<String>,
) -> Response {
    let db = state.app.db.read().await;
    let host = resolve_client_host(&headers, &state).await;

    if secret_eq(&password, &db.main_password) {
        let mut session_up = 0;
        let mut session_down = 0;
        for entry in state.app.sessions.iter() {
            let sess = entry.value();
            if secret_eq(&sess.password, &db.main_password) {
                session_up += sess.up_bytes.load(Ordering::Relaxed) as i64;
                session_down += sess.down_bytes.load(Ordering::Relaxed) as i64;
            }
        }

        let info = owner_client_info(
            &db,
            &host,
            state.app.listen.port(),
            "Главный пароль",
            (session_up, session_down),
            on_now(&state.app.sessions, &db.main_password),
        );
        return Json(info).into_response();
    }

    if let Some(entry) = db.passwords.get(&password) {
        let info = entry_client_info(
            &db,
            &host,
            state.app.listen.port(),
            on_now(&state.app.sessions, &password),
            &password,
            entry,
        );
        return Json(info).into_response();
    }

    (StatusCode::NOT_FOUND, "client not found").into_response()
}

async fn client_reset_traffic(
    State(state): State<WebState>,
    Path(password): Path<String>,
) -> Response {
    let result = {
        let mut db = state.app.db.write().await;
        if secret_eq(&password, &db.main_password) {
            db.main_up_bytes = 0;
            db.main_down_bytes = 0;
            crate::protocol::zero_unsaved_traffic(&state.app, &password);
            let revision = state.app.db_persistence.submit(db.clone());
            Some(revision)
        } else if let Some(entry) = db.passwords.get_mut(&password) {
            entry.up_bytes = 0;
            entry.down_bytes = 0;
            crate::protocol::zero_unsaved_traffic(&state.app, &password);
            let revision = state.app.db_persistence.submit(db.clone());
            Some(revision)
        } else {
            None
        }
    };

    let Some(revision) = result else {
        return (StatusCode::NOT_FOUND, "client not found").into_response();
    };

    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    Json(serde_json::json!({ "ok": true })).into_response()
}

async fn client_extend(
    State(state): State<WebState>,
    Path(password): Path<String>,
    Json(request): Json<ExtendClientRequest>,
) -> Response {
    if !(0..=3650).contains(&request.days) {
        return (StatusCode::BAD_REQUEST, "days must be 0..3650").into_response();
    }
    let current = now();
    let result = {
        let mut db = state.app.db.write().await;
        if let Some(entry) = db.passwords.get_mut(&password) {
            let base = if entry.expires_at > current {
                entry.expires_at
            } else {
                current
            };
            let new_expires = if request.days == 0 { 0 } else { base.saturating_add(request.days.saturating_mul(86400)) };
            entry.expires_at = new_expires;
            let revision = state.app.db_persistence.submit(db.clone());
            Some((new_expires, revision))
        } else {
            None
        }
    };

    let Some((expires, revision)) = result else {
        return (StatusCode::NOT_FOUND, "client not found").into_response();
    };

    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    let _ = refresh_credentials_report(&state).await;
    Json(serde_json::json!({ "ok": true, "expires": expires })).into_response()
}

#[derive(Serialize)]
struct ClientLinkItem {
    name: String,
    password: String,
    link: String,
    expires: i64,
    peer_port: u16,
    group_id: String,
    #[serde(default)]
    sub_uuid: String,
}

async fn api_links_get(State(state): State<WebState>, headers: HeaderMap) -> impl IntoResponse {
    let db = state.app.db.read().await;
    let host = resolve_client_host(&headers, &state).await;
    let mut list: Vec<ClientLinkItem> = db
        .passwords
        .iter()
        .map(|(password, entry)| {
            let client_peer_port = if entry.dtls_port == 0 {
                state.app.listen.port()
            } else {
                entry.dtls_port
            };
            ClientLinkItem {
                name: entry.name.clone(),
                password: password.clone(),
                link: make_entry_link(
                    &host,
                    client_peer_port,
                    password,
                    entry,
                    &db,
                ),
                expires: entry.expires_at,
                peer_port: client_peer_port,
                group_id: entry.group_id.clone(),
                sub_uuid: entry.sub_uuid.clone(),
            }
        })
        .collect();
    if !db.main_password.is_empty() {
        let main_peer_port = state.app.listen.port();
        list.push(ClientLinkItem {
            name: "Владелец".to_owned(),
            password: db.main_password.clone(),
            link: make_main_link(&host, main_peer_port, &db),
            expires: 0,
            peer_port: main_peer_port,
            group_id: String::new(),
            sub_uuid: db.main_sub_uuid.clone(),
        });
    }
    Json(list)
}

#[derive(Deserialize)]
struct BatchVkRequest {
    #[serde(default)]
    vk_token: Option<String>,
    #[serde(default)]
    vk_hashes: Option<String>,
    #[serde(default)]
    apply_to_all_clients: Option<bool>,
}

async fn api_links_batch_vk(
    State(state): State<WebState>,
    Json(request): Json<BatchVkRequest>,
) -> Response {
    if let Some(response) = refuse_vk_token(request.vk_token.as_deref()) {
        return response;
    }
    // only an empty token can reach here: it switches token mode off, as it always did
    let token = request.vk_token;
    let hashes = match request.vk_hashes {
        Some(h) => match normalize_client_vk_hashes(&h) {
            Ok(v) => Some(v),
            Err(e) => return (StatusCode::BAD_REQUEST, e).into_response(),
        },
        None => None,
    };
    let apply_all = request.apply_to_all_clients.unwrap_or(true);
    let mut updated_count = 0usize;
    let revision = {
        let mut db = state.app.db.write().await;
        if let Some(ref h) = hashes {
            db.vk_hashes = h.clone();
        }
        if apply_all {
            if let Some(ref h) = hashes {
                db.main_vk_hashes = h.clone();
            }
            if let Some(ref t) = token {
                db.main_vk_token_enabled = !t.is_empty();
            }
            for entry in db.passwords.values_mut() {
                if let Some(ref h) = hashes {
                    entry.vk_hashes = h.clone();
                }
                if let Some(ref t) = token {
                    entry.vk_token_enabled = !t.is_empty();
                }
                updated_count += 1;
            }
        }
        state.app.db_persistence.submit(db.clone())
    };
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    let _ = refresh_credentials_report(&state).await;
    Json(serde_json::json!({
        "ok": true,
        "updated_clients": updated_count
    }))
    .into_response()
}

#[derive(Deserialize)]
struct ClientVkUpdateRequest {
    #[serde(default)]
    vk_token: Option<bool>,
    #[serde(default)]
    vk_hashes: Option<String>,
}

async fn api_client_vk_update(
    State(state): State<WebState>,
    Path(password): Path<String>,
    Json(request): Json<ClientVkUpdateRequest>,
) -> Response {
    let hashes = match request.vk_hashes {
        Some(h) => match normalize_client_vk_hashes(&h) {
            Ok(v) => Some(v),
            Err(e) => return (StatusCode::BAD_REQUEST, e).into_response(),
        },
        None => None,
    };
    let revision = {
        let mut db = state.app.db.write().await;
        if secret_eq(&password, &db.main_password) {
            if let Some(h) = hashes {
                db.main_vk_hashes = h;
            }
            if let Some(token_enabled) = request.vk_token {
                db.main_vk_token_enabled = token_enabled;
            }
            state.app.db_persistence.submit(db.clone())
        } else {
            let Some(entry) = db.passwords.get_mut(&password) else {
                return (StatusCode::NOT_FOUND, "client not found").into_response();
            };
            if let Some(h) = hashes {
                entry.vk_hashes = h;
            }
            if let Some(token_enabled) = request.vk_token {
                entry.vk_token_enabled = token_enabled;
            }
            state.app.db_persistence.submit(db.clone())
        }
    };
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    let _ = refresh_credentials_report(&state).await;
    Json(serde_json::json!({ "ok": true })).into_response()
}

#[derive(Deserialize)]
struct ApiDnsRequest {
    #[serde(default)]
    dns_provider: Option<String>,
    #[serde(default)]
    dns_primary: Option<String>,
    #[serde(default)]
    dns_secondary: Option<String>,
}

async fn api_settings_dns(
    State(state): State<WebState>,
    Json(request): Json<ApiDnsRequest>,
) -> Response {
    let dns = match request.dns_provider.as_deref() {
        Some("custom") | None
            if request.dns_primary.is_some() || request.dns_secondary.is_some() =>
        {
            match manual_dns(
                request.dns_primary.as_deref(),
                request.dns_secondary.as_deref(),
            ) {
                Ok(dns) => (dns, "custom".to_owned()),
                Err(msg) => return (StatusCode::BAD_REQUEST, msg).into_response(),
            }
        }
        Some("custom") => {
            return (StatusCode::BAD_REQUEST, "primary DNS is required").into_response();
        }
        Some(provider_id) => {
            let Some(provider) = dns_provider_by_id(provider_id) else {
                return (StatusCode::BAD_REQUEST, "unknown DNS provider").into_response();
            };
            (provider_dns(provider), provider_id.to_owned())
        }
        None => return (StatusCode::BAD_REQUEST, "missing DNS parameters").into_response(),
    };
    let (revision, applied_dns) = {
        let mut db = state.app.db.write().await;
        let applied_dns = (db.dns != dns.0).then(|| dns.0.clone());
        db.dns = dns.0;
        db.dns_provider = dns.1;
        (state.app.db_persistence.submit(db.clone()), applied_dns)
    };
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    if let Some(new_dns) = applied_dns {
        *state.app.dns.write().await = new_dns;
        let _ = crate::protocol::broadcast_tunnel_configuration(&state.app).await;
    }
    Json(serde_json::json!({ "ok": true })).into_response()
}

#[derive(Deserialize)]
struct RestartIntervalRequest {
    interval_hours: u8,
}

async fn api_settings_restart_interval(
    State(state): State<WebState>,
    Json(request): Json<RestartIntervalRequest>,
) -> Response {
    if !matches!(request.interval_hours, 0 | 12 | 24 | 48 | 72) {
        return (
            StatusCode::BAD_REQUEST,
            "auto restart interval must be 0, 12, 24, 48, or 72 hours",
        )
            .into_response();
    }
    let revision = {
        let mut db = state.app.db.write().await;
        db.set_auto_restart_interval_hours(request.interval_hours);
        state.app.db_persistence.submit(db.clone())
    };
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    state
        .app
        .auto_restart_interval_tx
        .send_replace(request.interval_hours);
    Json(serde_json::json!({ "ok": true, "interval_hours": request.interval_hours }))
        .into_response()
}

#[derive(Deserialize)]
struct MasterPasswordRequest {
    password: String,
}

async fn api_settings_master_password(
    State(state): State<WebState>,
    Json(request): Json<MasterPasswordRequest>,
) -> Response {
    if !request.password.is_empty() && request.password.len() > 128 {
        return (
            StatusCode::BAD_REQUEST,
            "password length must be 1..128 or empty",
        )
            .into_response();
    }
    let (revision, retired_password) = {
        let mut db = state.app.db.write().await;
        if !request.password.is_empty() && db.passwords.contains_key(&request.password) {
            return (
                StatusCode::BAD_REQUEST,
                "Пароль совпадает с паролем клиента",
            )
                .into_response();
        }
        let retired = (db.main_password != request.password)
            .then(|| std::mem::replace(&mut db.main_password, request.password));
        (state.app.db_persistence.submit(db.clone()), retired)
    };
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    if let Some(p) = retired_password
        && !p.is_empty()
    {
        state.app.derived_keys.remove(&p);
    }
    let _ = refresh_credentials_report(&state).await;
    Json(serde_json::json!({ "ok": true })).into_response()
}

#[derive(Serialize, Deserialize, Clone)]
struct ServerExportData {
    version: u32,
    exported_at: i64,
    // card p3-controls-panel: the panel saves «Клиенты» or «Настройки» alone too; what such a file leaves out is empty here, and
    // an import takes nothing from an empty field
    #[serde(default)]
    main_password: String,
    #[serde(default)]
    dns: String,
    #[serde(default)]
    dns_provider: String,
    #[serde(default)]
    auto_restart_interval_hours: Option<u8>,
    #[serde(default)]
    vk_access_token: String,
    #[serde(default)]
    vk_hashes: String,
    /// «Звонки VK» (card p3-vk-account-entry): `own`, `hashes` or `server`; none in a file written before it, which keeps
    /// the server's own (the review's F6). The server's VK account is never in the file (D2: the export carries no
    /// account), so `server` is taken only by a server that holds a working one
    #[serde(default)]
    vk_calls: String,
    /// «Провайдер» (card p3-dion): `vk` or `dion`; none in an older file, which keeps the server's own. The Dion account
    /// and its room are never in the file
    #[serde(default)]
    prov: String,
    /// «Название подключения» (card p3-link-titles): the template; none in an older file, which keeps the server's own
    #[serde(default)]
    link_title: Option<String>,
    /// Card p3-limits-server: the server's connections number; a file without it keeps the server's own
    #[serde(default)]
    device_limit: Option<u32>,
    /// Card p3-controls-panel: the owner's two switches and the client settings, with the settings; a file without them keeps the
    /// server's own. The bindings themselves are not in it: a device takes its place on each server anew
    #[serde(default)]
    strict_apps: Option<bool>,
    #[serde(default)]
    bind_devices: Option<bool>,
    /// «Запасной путь через DNS» (card p3-dns-question); a file without it keeps the server's own
    #[serde(default)]
    net_dns: Option<bool>,
    #[serde(default)]
    client_set: Option<ClientSet>,
    /// Card p3-panel-controls-2: the rule for everyone, empty for none; a file without it, or of a rule that is not here, keeps the
    /// server's own
    #[serde(default)]
    default_routing_rule_id: Option<String>,
    #[serde(default)]
    groups: std::collections::BTreeMap<String, ClientGroup>,
    #[serde(default)]
    routing_rules: std::collections::BTreeMap<String, RoutingRule>,
    #[serde(default)]
    clients: Vec<ExportClientEntry>,
}

#[derive(Serialize, Deserialize, Clone)]
struct ExportClientEntry {
    password: String,
    name: String,
    expires_at: i64,
    down_bytes: i64,
    up_bytes: i64,
    #[serde(default)]
    vk_hash: String,
    #[serde(default)]
    vk_hashes: String,
    #[serde(default)]
    vk_token_enabled: bool,
    #[serde(default)]
    ports: String,
    #[serde(default)]
    dtls_port: u16,
    #[serde(default)]
    local_port: u16,
    #[serde(default)]
    group_id: String,
    #[serde(default)]
    routing_rule_id: String,
    #[serde(default)]
    is_deactivated: bool,
    #[serde(default)]
    sub_uuid: String,
    #[serde(default)]
    workers: Option<u32>,
    #[serde(default)]
    ip: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    device_limit: Option<u32>,
    /// Card p3-bind-per-key: its own choice; a file of 2.6.1 or older has none
    #[serde(default, skip_serializing_if = "Option::is_none")]
    bind_devices: Option<bool>,
}

/// The store as an export carries it: `/api/export`, and what «Добавить к имеющимся» takes from a copy.
fn export_of(db: &model::Database, exported_at: i64) -> ServerExportData {
    let clients: Vec<ExportClientEntry> = db
        .passwords
        .iter()
        .map(|(pwd, entry)| ExportClientEntry {
            password: pwd.clone(),
            name: entry.name.clone(),
            expires_at: entry.expires_at,
            down_bytes: entry.down_bytes,
            up_bytes: entry.up_bytes,
            vk_hash: entry.vk_hash.clone(),
            vk_hashes: entry.vk_hashes.clone(),
            vk_token_enabled: entry.vk_token_enabled,
            ports: entry.ports.clone(),
            dtls_port: entry.dtls_port,
            local_port: entry.local_port,
            group_id: entry.group_id.clone(),
            routing_rule_id: entry.routing_rule_id.clone(),
            is_deactivated: entry.is_deactivated,
            sub_uuid: entry.sub_uuid.clone(),
            workers: entry.workers,
            ip: entry.ip.clone(),
            device_limit: entry.device_limit,
            bind_devices: entry.bind_devices,
        })
        .collect();
    ServerExportData {
        version: EXPORT_VERSION,
        exported_at,
        main_password: db.main_password.clone(),
        dns: db.dns.clone(),
        dns_provider: db.dns_provider.clone(),
        auto_restart_interval_hours: db.auto_restart_interval_hours,
        vk_access_token: String::new(), // never exported: the server holds no VK token (M-169)
        vk_hashes: db.vk_hashes.clone(),
        vk_calls: db.vk_calls().to_owned(),
        prov: db.prov().to_owned(),
        link_title: Some(db.link_title_template().to_owned()),
        device_limit: Some(db.server_device_limit()),
        strict_apps: Some(db.strict_apps),
        bind_devices: Some(db.bind_devices),
        net_dns: Some(!db.net_dns_off),
        client_set: Some(db.client_set.clone()),
        default_routing_rule_id: Some(db.default_routing_rule_id.clone()),
        groups: db.groups.clone(),
        routing_rules: db.routing_rules.clone(),
        clients,
    }
}

async fn api_export_get(State(state): State<WebState>) -> Response {
    let export = export_of(&*state.app.db.read().await, now());
    match serde_json::to_vec(&export) {
        Ok(file) if file.len() > EXPORT_LIMIT_BYTES => (StatusCode::CONFLICT, EXPORT_TOO_BIG).into_response(),
        Ok(file) => ([(header::CONTENT_TYPE, "application/json")], file).into_response(),
        Err(error) => (StatusCode::INTERNAL_SERVER_ERROR, error.to_string()).into_response(),
    }
}

/// «Звонки VK» of an imported file as the store keeps it («Свой звонок» is the empty default); none for a file that
/// names no such setting, one this server does not know, or «С сервера» on a server without a working VK account (D8).
fn imported_vk_calls(value: &str, account_works: bool) -> Option<String> {
    match value {
        model::VK_CALLS_OWN => Some(String::new()),
        model::VK_CALLS_HASHES => Some(model::VK_CALLS_HASHES.to_owned()),
        model::VK_CALLS_SERVER if account_works => Some(model::VK_CALLS_SERVER.to_owned()),
        _ => None,
    }
}

/// The version an export says. 2 since card p3-limits-server: a key's `device_limit` in it is the key's own number.
const EXPORT_VERSION: u32 = 2;

/// A key's own connections number as an imported file has it. A version 1 file is of a server whose dialogs wrote a 3 into
/// every key, and is read as such a store is (`read_stored_default_limits_once`): a 3 is no own number.
fn imported_device_limit(limit: Option<u32>, version: u32) -> Option<u32> {
    model::device_limit_in_range(limit).filter(|limit| version >= EXPORT_VERSION || *limit != model::DEFAULT_DEVICE_LIMIT)
}

/// A client of an export as the store keeps it, everything the file says of it.
fn imported_entry(c: ExportClientEntry, version: u32) -> PasswordEntry {
    PasswordEntry {
        ip: c.ip,
        expires_at: c.expires_at,
        down_bytes: c.down_bytes,
        up_bytes: c.up_bytes,
        vk_hash: c.vk_hash,
        ports: c.ports,
        is_deactivated: c.is_deactivated,
        name: c.name,
        vk_hashes: c.vk_hashes,
        vk_token_enabled: c.vk_token_enabled,
        dtls_port: c.dtls_port,
        wg_port: 0,
        local_port: c.local_port,
        group_id: c.group_id,
        routing_rule_id: c.routing_rule_id,
        sub_uuid: c.sub_uuid,
        workers: c.workers.filter(|&w| (3..=100).contains(&w)),
        device_limit: imported_device_limit(c.device_limit, version),
        bind_devices: c.bind_devices,
        ..Default::default()
    }
}

/// The settings of an export over the store's; what the file leaves out stays.
fn import_settings(db: &mut model::Database, export: &ServerExportData, vk_works: bool) {
    if !export.main_password.is_empty() && !db.passwords.contains_key(&export.main_password) {
        db.main_password = export.main_password.clone();
    }
    if !export.dns.is_empty() {
        db.dns = export.dns.clone();
        db.dns_provider = export.dns_provider.clone();
    }
    if let Some(hours) = export.auto_restart_interval_hours {
        db.set_auto_restart_interval_hours(hours);
    }
    if !export.vk_hashes.is_empty() {
        db.vk_hashes = export.vk_hashes.clone();
    }
    if let Some(stored) = imported_vk_calls(&export.vk_calls, vk_works) {
        db.vk_calls = stored;
    }
    match export.prov.as_str() {
        model::PROV_VK => db.prov = String::new(),
        model::PROV_DION => db.prov = model::PROV_DION.to_owned(),
        _ => {}
    }
    if let Some(template) = &export.link_title
        && link_title_template_ok(template).is_ok()
    {
        db.set_link_title(template.clone());
    }
    if let Some(limit) = model::device_limit_in_range(export.device_limit) {
        db.device_limit = Some(limit);
    }
    if let Some(on) = export.strict_apps {
        db.strict_apps = on;
    }
    if let Some(on) = export.bind_devices {
        db.set_bind_devices(on);
    }
    if let Some(on) = export.net_dns {
        db.net_dns_off = !on;
    }
    if let Some(set) = &export.client_set {
        db.client_set = set.clone().cleaned();
    }
    if let Some(id) = &export.default_routing_rule_id
        && (id.is_empty() || db.routing_rules.contains_key(id))
    {
        db.default_routing_rule_id = id.clone();
    }
}

#[derive(Deserialize)]
struct ServerImportPayload {
    #[serde(default)]
    import_clients: Option<bool>,
    #[serde(default)]
    import_settings: Option<bool>,
    #[serde(default)]
    config: Option<ServerExportData>,
    #[serde(flatten)]
    direct_config: Option<ServerExportData>,
}

/// The body of a route with a limit of its own, read after the login check: a refusal the owner can read, in place of axum's.
async fn read_big_json<T: serde::de::DeserializeOwned>(request: Request<Body>, too_big: &'static str) -> Result<Json<T>, Response> {
    match tokio::time::timeout(BIG_BODY_TIMEOUT, Json::<T>::from_request(request, &())).await {
        Ok(Ok(json)) => Ok(json),
        Ok(Err(refused)) if refused.status() == StatusCode::PAYLOAD_TOO_LARGE => {
            Err((StatusCode::PAYLOAD_TOO_LARGE, too_big).into_response())
        }
        Ok(Err(refused)) => Err(refused.into_response()),
        Err(_) => Err((StatusCode::REQUEST_TIMEOUT, "Данные не пришли за 2 минуты. Попробуйте ещё раз.").into_response()),
    }
}

/// One file at a time: read and taken apart, one of 8 MB costs several times its size. The next waits, unread; refused at
/// once, its browser would still be sending it and would show a broken connection.
static IMPORTING: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

async fn api_import_route(state: State<WebState>, request: Request<Body>) -> Response {
    let _one = IMPORTING.lock().await;
    match read_big_json(request, IMPORT_TOO_BIG).await {
        Ok(payload) => api_import_post(state, payload).await,
        Err(refused) => refused,
    }
}

async fn api_import_post(
    State(state): State<WebState>,
    Json(payload): Json<ServerImportPayload>,
) -> Response {
    let export_opt = payload.config.or(payload.direct_config);
    let Some(mut export) = export_opt else {
        return (StatusCode::BAD_REQUEST, "invalid or empty config").into_response();
    };
    let do_clients = payload.import_clients.unwrap_or(true);
    let do_settings = payload.import_settings.unwrap_or(true);
    let mut added_clients = 0usize;
    let mut applied_dns = None;
    let mut applied_interval = None;

    let revision = {
        let mut db = state.app.db.write().await;
        if do_clients {
            let held = crate::protocol::held_addresses(&state.app);
            for c in std::mem::take(&mut export.clients) {
                if !db.passwords.contains_key(&c.password) {
                    let password = c.password.clone();
                    let mut entry = imported_entry(c, export.version);
                    if entry.sub_uuid.trim().is_empty() {
                        entry.sub_uuid = model::random_uuid_v4();
                    }
                    entry.ip = model::import_ip(&mut db, &entry.ip, &held);
                    let group = entry.group_id.clone();
                    if entry.name.trim().is_empty()
                        || model::is_client_name_taken(model::existing_client_names_in_scope(&db, &group, None), &entry.name)
                    {
                        entry.name = model::generate_unique_client_name(model::existing_client_names_in_scope(&db, &group, None));
                    }
                    db.passwords.insert(password, entry);
                    added_clients += 1;
                }
            }
            for (gid, mut g) in std::mem::take(&mut export.groups) {
                g.vk_token = None; // a 2.5 export carries group tokens; the server keeps none (M-169)
                db.groups.entry(gid).or_insert(g);
            }
            for (rid, r) in std::mem::take(&mut export.routing_rules) {
                db.routing_rules.entry(rid).or_insert(r);
            }
        }
        if do_settings {
            applied_dns = (!export.dns.is_empty() && db.dns != export.dns).then(|| export.dns.clone());
            applied_interval = export.auto_restart_interval_hours;
            let vk_works = state.app.vk.works();
            import_settings(&mut db, &export, vk_works);
            if imported_vk_calls(&export.vk_calls, vk_works).is_some() {
                // the keeper of the server's VK Teams links looks at once (card p3-teams-links; the review's F7)
                state.app.vk.teams_wake.notify_one();
            }
        }
        // a group that came may be one a key here already names
        db.forget_unbound();
        state.app.db_persistence.submit(db.clone())
    };

    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    crate::dns_listener::look();
    if let Some(dns) = applied_dns {
        *state.app.dns.write().await = dns;
        let _ = crate::protocol::broadcast_tunnel_configuration(&state.app).await;
    }
    if let Some(hours) = applied_interval {
        state.app.auto_restart_interval_tx.send_replace(hours);
    }
    // as the switch in «Настройки»: the apps it turns away go now
    if do_settings && export.strict_apps == Some(true) {
        crate::protocol::drop_unfollowing_sessions(&state.app).await;
    }
    let _ = refresh_credentials_report(&state).await;

    Json(serde_json::json!({
        "ok": true,
        "added_clients": added_clients,
        "settings_imported": do_settings
    }))
    .into_response()
}

#[derive(Serialize)]
struct GroupInfo {
    id: String,
    name: String,
    routing_rule_id: String,
    admin_uuid: String,
    sub_uuid: String,
    member_count: usize,
    up: i64,
    down: i64,
    active_sessions: usize,
    /// The streams limit of the group's keys that set none of their own; none: no limit
    workers: Option<u32>,
    /// The connections number of the group's keys that set none of their own; none: the server's
    device_limit: Option<u32>,
    /// «Привязка к устройству» of the group's keys that set none of their own; none: the server's
    bind_devices: Option<bool>,
}

fn group_info(group: &ClientGroup, member_count: usize, (up, down): (i64, i64), active_sessions: usize) -> GroupInfo {
    GroupInfo {
        id: group.id.clone(),
        name: group.name.clone(),
        routing_rule_id: group.routing_rule_id.clone(),
        admin_uuid: group.admin_uuid.clone(),
        sub_uuid: group.sub_uuid.clone(),
        member_count,
        up,
        down,
        active_sessions,
        workers: group.workers,
        device_limit: group.device_limit,
        bind_devices: group.bind_devices,
    }
}

async fn groups_get(State(state): State<WebState>) -> Response {
    let db = state.app.db.read().await;
    let mut list = Vec::new();
    for group in db.groups.values() {
        let mut member_count = 0;
        let mut up = 0i64;
        let mut down = 0i64;
        let mut active_sessions = 0;
        for (_pass, p_entry) in &db.passwords {
            if p_entry.group_id == group.id {
                member_count += 1;
                up += p_entry.up_bytes;
                down += p_entry.down_bytes;
                active_sessions += count_active_sessions(&state.app.sessions, _pass);
            }
        }
        list.push(group_info(group, member_count, (up, down), active_sessions));
    }
    Json(list).into_response()
}

#[derive(Deserialize)]
struct CreateGroupRequest {
    name: String,
}

async fn groups_create(
    State(state): State<WebState>,
    Json(request): Json<CreateGroupRequest>,
) -> Response {
    let name = request.name.trim();
    if name.is_empty() || name.len() > 64 {
        return (StatusCode::BAD_REQUEST, "invalid group name").into_response();
    }
    let id = format!("grp_{}", random_token(8));
    let group = ClientGroup {
        id: id.clone(),
        name: name.to_string(),
        routing_rule_id: String::new(),
        admin_uuid: String::new(),
        sub_uuid: model::random_uuid_v4(),
        workers: None,
        device_limit: None,
        bind_devices: None,
        vk_token: None,
        vk_hashes: None,
    };
    let revision = {
        let mut db = state.app.db.write().await;
        db.groups.insert(id, group.clone());
        state.app.db_persistence.submit(db.clone())
    };
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    Json(group).into_response()
}

#[derive(Deserialize)]
struct UpdateGroupRequest {
    name: Option<String>,
    routing_rule_id: Option<String>,
    /// 0: no limit; 3–100: the streams limit of the group's keys that set none of their own
    workers: Option<u32>,
    /// 0: the server's; 1–100: the connections number of the group's keys that set none of their own
    device_limit: Option<u32>,
    /// true, false, or null for the server's (card p3-bind-per-key)
    #[serde(default, deserialize_with = "given")]
    bind_devices: Option<Option<bool>>,
}

/// What a request changes in a group. All of it is checked before any of it is taken: a refused value leaves the group
/// as it was, where a name taken before a refused limit would have stayed in memory, unsaved, until the restart.
fn apply_group_update(group: &mut ClientGroup, request: UpdateGroupRequest) -> Result<(), &'static str> {
    let name = match request.name {
        Some(name) => {
            let name = name.trim();
            if name.is_empty() || name.len() > 64 {
                return Err("invalid group name");
            }
            Some(name.to_string())
        }
        None => None,
    };
    let workers = match request.workers {
        Some(workers) => Some(validate_workers(Some(workers))?),
        None => None,
    };
    let device_limit = match request.device_limit {
        Some(limit) => Some(validate_device_limit(Some(limit))?),
        None => None,
    };
    if let Some(name) = name {
        group.name = name;
    }
    if let Some(routing_rule_id) = request.routing_rule_id {
        group.routing_rule_id = routing_rule_id;
    }
    if let Some(workers) = workers {
        group.workers = workers;
    }
    if let Some(device_limit) = device_limit {
        group.device_limit = device_limit;
    }
    if let Some(bind_devices) = request.bind_devices {
        group.bind_devices = bind_devices;
    }
    Ok(())
}

async fn groups_update(
    State(state): State<WebState>,
    Path(id): Path<String>,
    Json(request): Json<UpdateGroupRequest>,
) -> Response {
    let revision = {
        let mut db = state.app.db.write().await;
        let no_such_rule = request.routing_rule_id.as_deref().is_some_and(|id| !db.is_rule_choice(id));
        let Some(group) = db.groups.get_mut(&id) else {
            return StatusCode::NOT_FOUND.into_response();
        };
        if no_such_rule {
            return (StatusCode::BAD_REQUEST, NO_SUCH_RULE).into_response();
        }
        if let Err(message) = apply_group_update(group, request) {
            return (StatusCode::BAD_REQUEST, message).into_response();
        }
        db.forget_unbound();
        state.app.db_persistence.submit(db.clone())
    };
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    let _ = crate::protocol::broadcast_tunnel_configuration(&state.app).await;
    StatusCode::OK.into_response()
}

async fn groups_delete(State(state): State<WebState>, Path(id): Path<String>) -> Response {
    let (revision, deleted_passwords) = {
        let mut db = state.app.db.write().await;
        if db.groups.remove(&id).is_none() {
            return StatusCode::NOT_FOUND.into_response();
        }
        let mut deleted = Vec::new();
        db.passwords.retain(|pwd, entry| {
            if entry.group_id == id {
                deleted.push(pwd.clone());
                false
            } else {
                true
            }
        });
        for pwd in &deleted {
            state.app.derived_keys.remove(pwd);
        }
        let rev = state.app.db_persistence.submit(db.clone());
        (rev, deleted)
    };
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    for pwd in &deleted_passwords {
        crate::protocol::drop_password_sessions(&state.app, pwd);
    }
    if let Err(message) = refresh_credentials_report(&state).await {
        let warning = format!("saved but reload failed: {message}");
        return (StatusCode::OK, [("x-csqtt-reload-error", warning)], "saved").into_response();
    }
    StatusCode::OK.into_response()
}

// ── S9 (card p3-b8-notices): «Сообщения» — the owner's messages to the clients ──

#[derive(Deserialize)]
struct NoticeToRequest {
    kind: String,
    #[serde(default)]
    group: String,
    #[serde(default)]
    passwords: Vec<String>,
}

#[derive(Deserialize)]
struct NoticeRequest {
    text: String,
    to: NoticeToRequest,
    /// days it is shown, counted from now, 1–90; on an edit none keeps the date it has
    #[serde(default)]
    days: Option<i64>,
}

/// Under `--desired` the messages are swg-panel's (desired.json `notices`): the panel's writes are refused
fn notices_are_swg_panels() -> Option<Response> {
    crate::swgpanel::desired_path()
        .is_some()
        .then(|| (StatusCode::CONFLICT, "Сообщения задаёт swgPanel").into_response())
}

/// A request's text, targets and expiry, checked whole before any of it is taken
fn notice_from_request(
    db: &model::Database,
    request: NoticeRequest,
    now: i64,
    keep_expiry: Option<i64>,
) -> Result<(String, model::NoticeTo, i64), &'static str> {
    let text = model::clean_notice_text(&request.text)?;
    let to = match request.to.kind.as_str() {
        "all" => model::NoticeTo::All,
        "group" if db.groups.contains_key(&request.to.group) => model::NoticeTo::Group(request.to.group),
        "group" => return Err("Нет такой группы"),
        "passwords" => {
            // a key deleted (or the owner's changed) since the message was written is left out, not refused: the edit of
            // a message to Маша and Олег goes on after Олег is gone (the review's F2)
            let mut chosen: Vec<String> = Vec::new();
            for password in request.to.passwords {
                if (password == db.main_password || db.passwords.contains_key(&password)) && !chosen.contains(&password) {
                    chosen.push(password);
                }
            }
            if chosen.is_empty() {
                return Err("Выберите хотя бы одного клиента");
            }
            model::NoticeTo::Passwords(chosen)
        }
        _ => return Err("Кому — всем, группе или выбранным"),
    };
    let expires_at = match (request.days, keep_expiry) {
        (Some(days), _) if (1..=model::NOTICE_DAYS_MAX).contains(&days) => now + days * 86_400,
        (Some(_), _) => return Err("Показывать от 1 до 90 дней"),
        (None, Some(kept)) => kept,
        (None, None) => now + 7 * 86_400,
    };
    Ok((text, to, expires_at))
}

/// One message as the page shows it: whom it is for in names, until when, «доставлено N из M»
fn notice_info(db: &model::Database, notice: &model::Notice, now: i64) -> serde_json::Value {
    let name_of = |password: &str| {
        if password == db.main_password {
            "Владелец".to_owned()
        } else {
            db.passwords.get(password).map(|entry| entry.name.clone()).filter(|name| !name.is_empty()).unwrap_or_else(|| "Без имени".to_owned())
        }
    };
    let to = match &notice.to {
        model::NoticeTo::All => serde_json::json!({ "kind": "all" }),
        model::NoticeTo::Group(group) => serde_json::json!({
            "kind": "group",
            "group": group,
            "name": db.groups.get(group).map(|g| g.name.clone()),
        }),
        model::NoticeTo::Passwords(list) => {
            // the keys the server still has, as the names are (the verify's V2): a key deleted since is no target
            let kept: Vec<&String> = list.iter().filter(|p| **p == db.main_password || db.passwords.contains_key(*p)).collect();
            serde_json::json!({
                "kind": "passwords",
                "passwords": kept,
                "names": kept.iter().map(|p| name_of(p)).collect::<Vec<_>>(),
            })
        }
    };
    // the owner's key counts as a client standalone only; under --desired it is the instance's (a panel there is a belt)
    let (delivered, targeted) = db.notice_counts(notice, now, crate::swgpanel::desired_path().is_none());
    serde_json::json!({
        "id": notice.id,
        "text": notice.text,
        "created_at": notice.created_at,
        "expires_at": notice.expires_at,
        "to": to,
        "delivered": delivered,
        "targeted": targeted,
    })
}

async fn notices_get(State(state): State<WebState>) -> Response {
    let now = now();
    let db = state.app.db.read().await;
    let mut live: Vec<&model::Notice> = db.notices.values().filter(|n| n.expires_at > now).collect();
    live.sort_by(|a, b| b.created_at.cmp(&a.created_at).then_with(|| a.id.cmp(&b.id)));
    let notices: Vec<serde_json::Value> = live.into_iter().map(|n| notice_info(&db, n, now)).collect();
    Json(serde_json::json!({ "notices": notices })).into_response()
}

/// After a saved change: the store written, then every connected phone that reads messages gets its set again
async fn notices_saved(state: &WebState, revision: u64) -> Response {
    if let Err(response) = wait_for_persistence(state, revision).await {
        return response;
    }
    protocol::push_notices(&state.app);
    StatusCode::OK.into_response()
}

async fn notices_create(State(state): State<WebState>, Json(request): Json<NoticeRequest>) -> Response {
    if let Some(refused) = notices_are_swg_panels() {
        return refused;
    }
    let now = now();
    let revision = {
        let mut db = state.app.db.write().await;
        db.drop_expired_notices(now);
        if db.live_notice_count(now) >= model::NOTICES_LIVE_MAX {
            return (StatusCode::CONFLICT, "Активных уже 20 — удалите одно, чтобы отправить новое.").into_response();
        }
        let (text, to, expires_at) = match notice_from_request(&db, request, now, None) {
            Ok(checked) => checked,
            Err(message) => return (StatusCode::BAD_REQUEST, message).into_response(),
        };
        let id = model::new_notice_id();
        db.notices.insert(id.clone(), model::Notice { id, rev: 1, text, created_at: now, expires_at, to, ..Default::default() });
        state.app.db_persistence.submit(db.clone())
    };
    notices_saved(&state, revision).await
}

/// An edit keeps the id; a new text raises rev, so the phones show it as new and its old acks go
async fn notices_update(State(state): State<WebState>, Path(id): Path<String>, Json(request): Json<NoticeRequest>) -> Response {
    if let Some(refused) = notices_are_swg_panels() {
        return refused;
    }
    let now = now();
    let revision = {
        let mut db = state.app.db.write().await;
        db.drop_expired_notices(now);
        let Some(kept) = db.notices.get(&id).map(|n| n.expires_at) else {
            return (StatusCode::NOT_FOUND, "Сообщение уже удалено или истекло").into_response();
        };
        let (text, to, expires_at) = match notice_from_request(&db, request, now, Some(kept)) {
            Ok(checked) => checked,
            Err(message) => return (StatusCode::BAD_REQUEST, message).into_response(),
        };
        let Some(notice) = db.notices.get_mut(&id) else {
            return StatusCode::NOT_FOUND.into_response();
        };
        if notice.text != text {
            notice.text = text;
            notice.rev = notice.rev.saturating_add(1);
            notice.acks.clear();
        }
        notice.to = to;
        notice.expires_at = expires_at;
        state.app.db_persistence.submit(db.clone())
    };
    notices_saved(&state, revision).await
}

async fn notices_delete(State(state): State<WebState>, Path(id): Path<String>) -> Response {
    if let Some(refused) = notices_are_swg_panels() {
        return refused;
    }
    let revision = {
        let mut db = state.app.db.write().await;
        db.drop_expired_notices(now());
        if db.notices.remove(&id).is_none() {
            return (StatusCode::NOT_FOUND, "Сообщение уже удалено или истекло").into_response();
        }
        state.app.db_persistence.submit(db.clone())
    };
    notices_saved(&state, revision).await
}

async fn group_admin_link_post(State(state): State<WebState>, Path(id): Path<String>) -> Response {
    let mut db = state.app.db.write().await;
    let Some(group) = db.groups.get_mut(&id) else {
        return (StatusCode::NOT_FOUND, "group not found").into_response();
    };
    if group.admin_uuid.is_empty() {
        group.admin_uuid = model::random_uuid_v4();
    }
    let admin_uuid = group.admin_uuid.clone();
    let snapshot = db.clone();
    drop(db);
    state.app.db_persistence.submit(snapshot);
    (
        StatusCode::OK,
        Json(serde_json::json!({
            "ok": true,
            "admin_uuid": admin_uuid
        })),
    )
        .into_response()
}

async fn group_admin_link_regenerate(
    State(state): State<WebState>,
    Path(id): Path<String>,
) -> Response {
    let mut db = state.app.db.write().await;
    let Some(group) = db.groups.get_mut(&id) else {
        return (StatusCode::NOT_FOUND, "group not found").into_response();
    };
    group.admin_uuid = model::random_uuid_v4();
    let admin_uuid = group.admin_uuid.clone();
    let snapshot = db.clone();
    drop(db);
    state.app.db_persistence.submit(snapshot);
    (
        StatusCode::OK,
        Json(serde_json::json!({
            "ok": true,
            "admin_uuid": admin_uuid
        })),
    )
        .into_response()
}

async fn group_admin_link_delete(
    State(state): State<WebState>,
    Path(id): Path<String>,
) -> Response {
    let mut db = state.app.db.write().await;
    let Some(group) = db.groups.get_mut(&id) else {
        return (StatusCode::NOT_FOUND, "group not found").into_response();
    };
    group.admin_uuid.clear();
    let snapshot = db.clone();
    drop(db);
    state.app.db_persistence.submit(snapshot);
    (
        StatusCode::OK,
        Json(serde_json::json!({
            "ok": true
        })),
    )
        .into_response()
}

async fn group_admin_page(
    State(state): State<WebState>,
    Path(admin_uuid): Path<String>,
    token: Option<Extension<Arc<StealthAbortController>>>,
) -> Response {
    let db = state.app.db.read().await;
    let exists = db
        .groups
        .values()
        .any(|g| !g.admin_uuid.is_empty() && g.admin_uuid == admin_uuid);
    if !exists {
        if let Some(Extension(ctrl)) = token {
            ctrl.abort();
        }
        return stealth_abort_response();
    }
    Html(public_page(GROUP_ADMIN_HTML)).into_response()
}

/// A page at a link's own address (`/<uuid>/…`): with a secret path nothing else answers outside it, so the page
/// carries its QR script and its icon itself (card p3-panel-no-fingerprint).
fn public_page(template: &str) -> String {
    let icon = format!(
        "data:image/svg+xml;base64,{}",
        base64::engine::general_purpose::STANDARD.encode(PWA_ICON_SVG)
    );
    template
        .replace("__PWA_ICON__", &icon)
        .replace("__QRCODE_JS__", QRCODE_JS)
}

fn html_escape(input: &str) -> String {
    input
        .replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
        .replace('\'', "&#39;")
}

fn render_client_sub_html(client_name: &str, csqtt_link: &str, plain_link: Option<&str>, expired: bool) -> String {
    let name_esc = html_escape(client_name);
    let link_esc = html_escape(csqtt_link);
    // card p3-swg-server §4: the link for other apps and «Ссылка для CSQTT» over the first, only while the two differ. The
    // name goes in last: a name that reads like one of the page's parts stays a name
    public_page(CLIENT_SUB_HTML)
        .replace("__CSQTT_LINK_PLAIN__", &html_escape(plain_link.unwrap_or_default()))
        .replace("__PLAIN_HIDDEN__", if plain_link.is_some() { "" } else { " hidden" })
        .replace("__EXPIRED_HIDDEN__", if expired { "" } else { " hidden" })
        .replace("__CSQTT_LINK__", &link_esc)
        .replace("__CLIENT_NAME__", &name_esc)
}

fn render_group_sub_html(group_name: &str, clients_json: &str, count: usize) -> String {
    let name_esc = html_escape(group_name);
    let json_esc = js_json_embed(clients_json);
    public_page(GROUP_SUB_HTML)
        .replace("__GROUP_NAME__", &name_esc)
        .replace("__CLIENTS_COUNT__", &count.to_string())
        .replace("__CLIENTS_JSON__", &json_esc)
}

fn js_json_embed(json: &str) -> String {
    json.replace('<', "\\u003C")
        .replace('>', "\\u003E")
        .replace('&', "\\u0026")
        .replace('\u{2028}', "\\u2028")
        .replace('\u{2029}', "\\u2029")
}

async fn client_sub_page(
    State(state): State<WebState>,
    Path(sub_uuid): Path<String>,
    headers: HeaderMap,
    token: Option<Extension<Arc<StealthAbortController>>>,
) -> Response {
    let sub_uuid = sub_uuid.trim();
    if sub_uuid.is_empty() {
        if let Some(Extension(ctrl)) = token {
            ctrl.abort();
        }
        return stealth_abort_response();
    }
    let db = state.app.db.read().await;
    let host = resolve_client_host(&headers, &state).await;

    if !db.main_sub_uuid.is_empty() && db.main_sub_uuid == sub_uuid && !db.main_password.is_empty()
    {
        let main_peer_port = state.app.listen.port();
        let link = make_main_link(&host, main_peer_port, &db);
        let plain = make_main_link_plain(&host, main_peer_port, &db);
        return Html(render_client_sub_html("Владелец", &link, plain.as_deref(), false)).into_response();
    }

    let client_entry = db
        .passwords
        .iter()
        .find(|(_, entry)| !entry.sub_uuid.is_empty() && entry.sub_uuid == sub_uuid);
    let Some((password, entry)) = client_entry else {
        if let Some(Extension(ctrl)) = token {
            ctrl.abort();
        }
        return stealth_abort_response();
    };
    let client_peer_port = if entry.dtls_port == 0 {
        state.app.listen.port()
    } else {
        entry.dtls_port
    };
    let link = make_entry_link(&host, client_peer_port, password, entry, &db);
    let plain = make_entry_link_plain(&host, client_peer_port, password, entry, &db);
    let client_name = if entry.name.is_empty() {
        "Клиент".to_string()
    } else {
        entry.name.clone()
    };
    Html(render_client_sub_html(&client_name, &link, plain.as_deref(), is_expired(entry))).into_response()
}

async fn client_sub_json(
    State(state): State<WebState>,
    Path(sub_uuid): Path<String>,
    headers: HeaderMap,
    token: Option<Extension<Arc<StealthAbortController>>>,
) -> Response {
    let sub_uuid = sub_uuid.trim();
    if sub_uuid.is_empty() {
        if let Some(Extension(ctrl)) = token {
            ctrl.abort();
        }
        return stealth_abort_response();
    }
    let db = state.app.db.read().await;
    let host = resolve_client_host(&headers, &state).await;

    if !db.main_sub_uuid.is_empty() && db.main_sub_uuid == sub_uuid && !db.main_password.is_empty()
    {
        let main_peer_port = state.app.listen.port();
        let link = make_main_link(&host, main_peer_port, &db);
        // card p3-link-titles: the feed names its item by the link's title, else as before
        let title = link_title(&db, None, &host);
        return (
            StatusCode::OK,
            Json(serde_json::json!({
                "ok": true,
                "name": if title.is_empty() { OWNER_NAME } else { title.as_str() },
                "link": link,
                "sub_uuid": db.main_sub_uuid,
            })),
        )
            .into_response();
    }

    let client_entry = db
        .passwords
        .iter()
        .find(|(_, entry)| !entry.sub_uuid.is_empty() && entry.sub_uuid == sub_uuid);
    let Some((password, entry)) = client_entry else {
        if let Some(Extension(ctrl)) = token {
            ctrl.abort();
        }
        return stealth_abort_response();
    };
    let client_peer_port = if entry.dtls_port == 0 {
        state.app.listen.port()
    } else {
        entry.dtls_port
    };
    let link = make_entry_link(&host, client_peer_port, password, entry, &db);
    // card p3-link-titles: the feed names its item by the link's title, else as before
    let title = link_title(&db, Some(entry), &host);
    let client_name = if !title.is_empty() {
        title
    } else if entry.name.is_empty() {
        "Клиент".to_string()
    } else {
        entry.name.clone()
    };
    (
        StatusCode::OK,
        Json(serde_json::json!({
            "ok": true,
            "name": client_name,
            "link": link,
            "sub_uuid": entry.sub_uuid,
        })),
    )
        .into_response()
}

#[derive(Serialize)]
struct GroupSubClientItem {
    name: String,
    link: String,
    /// card p3-swg-server §4: the link for other apps — the page's alone (the feed is our app's), only while it differs
    #[serde(skip_serializing_if = "Option::is_none")]
    link_plain: Option<String>,
    sub_uuid: String,
    /// its term is over (the page's alone)
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    expired: bool,
}

async fn group_sub_page(
    State(state): State<WebState>,
    Path(group_sub_uuid): Path<String>,
    headers: HeaderMap,
    token: Option<Extension<Arc<StealthAbortController>>>,
) -> Response {
    let group_sub_uuid = group_sub_uuid.trim();
    if group_sub_uuid.is_empty() {
        if let Some(Extension(ctrl)) = token {
            ctrl.abort();
        }
        return stealth_abort_response();
    }
    let db = state.app.db.read().await;
    let group_entry = db
        .groups
        .values()
        .find(|g| !g.sub_uuid.is_empty() && g.sub_uuid == group_sub_uuid);
    let Some(group) = group_entry else {
        if let Some(Extension(ctrl)) = token {
            ctrl.abort();
        }
        return stealth_abort_response();
    };

    let host = resolve_client_host(&headers, &state).await;
    let mut items = Vec::new();
    for (password, entry) in &db.passwords {
        if entry.group_id == group.id {
            let client_peer_port = if entry.dtls_port == 0 {
                state.app.listen.port()
            } else {
                entry.dtls_port
            };
            let link =
                make_entry_link(&host, client_peer_port, password, entry, &db);
            let link_plain = make_entry_link_plain(&host, client_peer_port, password, entry, &db);
            let name = if entry.name.is_empty() {
                "Клиент".to_string()
            } else {
                entry.name.clone()
            };
            items.push(GroupSubClientItem {
                name,
                link,
                link_plain,
                sub_uuid: entry.sub_uuid.clone(),
                expired: is_expired(entry),
            });
        }
    }
    items.sort_by(|a, b| a.name.cmp(&b.name));
    let count = items.len();
    let clients_json = serde_json::to_string(&items).unwrap_or_else(|_| "[]".to_string());
    Html(render_group_sub_html(&group.name, &clients_json, count)).into_response()
}

async fn group_sub_json(
    State(state): State<WebState>,
    Path(group_sub_uuid): Path<String>,
    headers: HeaderMap,
    token: Option<Extension<Arc<StealthAbortController>>>,
) -> Response {
    let group_sub_uuid = group_sub_uuid.trim();
    if group_sub_uuid.is_empty() {
        if let Some(Extension(ctrl)) = token {
            ctrl.abort();
        }
        return stealth_abort_response();
    }
    let db = state.app.db.read().await;
    let group_entry = db
        .groups
        .values()
        .find(|g| !g.sub_uuid.is_empty() && g.sub_uuid == group_sub_uuid);
    let Some(group) = group_entry else {
        if let Some(Extension(ctrl)) = token {
            ctrl.abort();
        }
        return stealth_abort_response();
    };

    let host = resolve_client_host(&headers, &state).await;
    let mut items = Vec::new();
    for (password, entry) in &db.passwords {
        if entry.group_id == group.id {
            let client_peer_port = if entry.dtls_port == 0 {
                state.app.listen.port()
            } else {
                entry.dtls_port
            };
            let link =
                make_entry_link(&host, client_peer_port, password, entry, &db);
            // card p3-link-titles: the feed names its item by the link's title, else as before
            let title = link_title(&db, Some(entry), &host);
            let name = if !title.is_empty() {
                title
            } else if entry.name.is_empty() {
                "Клиент".to_string()
            } else {
                entry.name.clone()
            };
            items.push(GroupSubClientItem {
                name,
                link,
                link_plain: None,
                sub_uuid: entry.sub_uuid.clone(),
                expired: false,
            });
        }
    }
    items.sort_by(|a, b| a.name.cmp(&b.name));

    (
        StatusCode::OK,
        Json(serde_json::json!({
            "ok": true,
            "group": {
                "id": group.id,
                "name": group.name,
                "sub_uuid": group.sub_uuid,
            },
            "clients": items,
        })),
    )
        .into_response()
}

async fn universal_sub_json(
    State(state): State<WebState>,
    Path(uuid): Path<String>,
    headers: HeaderMap,
    token: Option<Extension<Arc<StealthAbortController>>>,
) -> Response {
    let trimmed = uuid.trim();
    if trimmed.is_empty() {
        if let Some(Extension(ctrl)) = token {
            ctrl.abort();
        }
        return stealth_abort_response();
    }
    let is_client = {
        let db = state.app.db.read().await;
        (!db.main_sub_uuid.is_empty() && db.main_sub_uuid == trimmed)
            || db
                .passwords
                .values()
                .any(|p| !p.sub_uuid.is_empty() && p.sub_uuid == trimmed)
    };
    if is_client {
        return client_sub_json(State(state), Path(uuid), headers, token).await;
    }
    let is_group = {
        let db = state.app.db.read().await;
        db.groups
            .values()
            .any(|g| !g.sub_uuid.is_empty() && g.sub_uuid == trimmed)
    };
    if is_group {
        return group_sub_json(State(state), Path(uuid), headers, token).await;
    }
    if let Some(Extension(ctrl)) = token {
        ctrl.abort();
    }
    stealth_abort_response()
}

/// A new password for a key that got into wrong hands (card p3-panel-controls-2): [model::Database::renew_password].
async fn client_new_password(State(state): State<WebState>, Path(old): Path<String>) -> Response {
    if crate::swgpanel::run_by_swg() {
        return (StatusCode::CONFLICT, "Ключами этого сервера управляет swgPanel").into_response();
    }
    let (revision, password, sub_uuid) = {
        let mut db = state.app.db.write().await;
        let Some((password, confirmed)) = db.renew_password(&old) else {
            return StatusCode::NOT_FOUND.into_response();
        };
        let (up, down) = crate::protocol::take_unsaved_traffic(&state.app, &old);
        let entry = db.passwords.get_mut(&password).expect("put there just now");
        entry.up_bytes = entry.up_bytes.saturating_add(up as i64);
        entry.down_bytes = entry.down_bytes.saturating_add(down as i64);
        let sub_uuid = entry.sub_uuid.clone();
        state.app.derived_keys.remove(&old);
        let revision = state.app.db_persistence.submit(db.clone());
        state.app.db_persistence.submit_notice_acks(confirmed);
        (revision, password, sub_uuid)
    };
    // the old one ends whether or not the disk took the new one: it is not in the memory any more
    crate::protocol::drop_password_sessions(&state.app, &old);
    let reload = refresh_credentials_report(&state).await;
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    let answer = Json(serde_json::json!({ "ok": true, "password": password, "sub_uuid": sub_uuid }));
    match reload {
        Ok(_) => answer.into_response(),
        Err(message) => ([("x-csqtt-reload-error", format!("saved but reload failed: {message}"))], answer).into_response(),
    }
}

async fn client_sub_link_regenerate(
    State(state): State<WebState>,
    Path(password): Path<String>,
) -> Response {
    let (revision, new_sub) = {
        let mut db = state.app.db.write().await;
        if secret_eq(&password, &db.main_password) {
            db.main_sub_uuid = model::random_uuid_v4();
            let new_sub = db.main_sub_uuid.clone();
            let rev = state.app.db_persistence.submit(db.clone());
            (rev, new_sub)
        } else if let Some(entry) = db.passwords.get_mut(&password) {
            entry.sub_uuid = model::random_uuid_v4();
            let new_sub = entry.sub_uuid.clone();
            let rev = state.app.db_persistence.submit(db.clone());
            (rev, new_sub)
        } else {
            return StatusCode::NOT_FOUND.into_response();
        }
    };
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    (
        StatusCode::OK,
        Json(serde_json::json!({
            "ok": true,
            "sub_uuid": new_sub
        })),
    )
        .into_response()
}

async fn group_sub_link_regenerate(
    State(state): State<WebState>,
    Path(id): Path<String>,
) -> Response {
    let (revision, new_sub) = {
        let mut db = state.app.db.write().await;
        let Some(group) = db.groups.get_mut(&id) else {
            return (StatusCode::NOT_FOUND, "group not found").into_response();
        };
        group.sub_uuid = model::random_uuid_v4();
        let new_sub = group.sub_uuid.clone();
        let rev = state.app.db_persistence.submit(db.clone());
        (rev, new_sub)
    };
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    (
        StatusCode::OK,
        Json(serde_json::json!({
            "ok": true,
            "sub_uuid": new_sub
        })),
    )
        .into_response()
}

#[derive(Deserialize)]
struct BatchToggleRequest {
    passwords: Vec<String>,
    active: bool,
}

async fn api_clients_batch_toggle(
    State(state): State<WebState>,
    Json(req): Json<BatchToggleRequest>,
) -> Response {
    let mut updated = 0usize;
    let mut passwords_to_disconnect = Vec::new();
    let revision = {
        let mut db = state.app.db.write().await;
        for pwd in &req.passwords {
            if let Some(entry) = db.passwords.get_mut(pwd) {
                entry.is_deactivated = !req.active;
                updated += 1;
                if !req.active {
                    passwords_to_disconnect.push(pwd.clone());
                }
            }
        }
        if updated > 0 {
            Some(state.app.db_persistence.submit(db.clone()))
        } else {
            None
        }
    };
    if let Some(rev) = revision {
        let _ = wait_for_persistence(&state, rev).await;
    }
    for pwd in &passwords_to_disconnect {
        crate::protocol::drop_password_sessions(&state.app, pwd);
    }
    if updated > 0 {
        let _ = refresh_credentials_report(&state).await;
    }
    (
        StatusCode::OK,
        Json(serde_json::json!({ "ok": true, "updated": updated })),
    )
        .into_response()
}

#[derive(Deserialize)]
struct BatchExtendRequest {
    passwords: Vec<String>,
    days: i64,
}

async fn api_clients_batch_extend(
    State(state): State<WebState>,
    Json(req): Json<BatchExtendRequest>,
) -> Response {
    if req.days <= 0 || req.days > 3650 {
        return (StatusCode::BAD_REQUEST, "days must be between 1 and 3650").into_response();
    }
    let add_secs = req.days.saturating_mul(86400);
    let current_time = now();
    let mut updated = 0usize;
    let revision = {
        let mut db = state.app.db.write().await;
        for pwd in &req.passwords {
            if let Some(entry) = db.passwords.get_mut(pwd) {
                let base = if entry.expires_at > current_time {
                    entry.expires_at
                } else {
                    current_time
                };
                entry.expires_at = base.saturating_add(add_secs);
                updated += 1;
            }
        }
        if updated > 0 {
            Some(state.app.db_persistence.submit(db.clone()))
        } else {
            None
        }
    };
    if let Some(rev) = revision {
        let _ = wait_for_persistence(&state, rev).await;
    }
    (
        StatusCode::OK,
        Json(serde_json::json!({ "ok": true, "updated": updated })),
    )
        .into_response()
}

#[derive(Deserialize)]
struct BatchPasswordsRequest {
    passwords: Vec<String>,
}

async fn api_clients_batch_reset_traffic(
    State(state): State<WebState>,
    Json(req): Json<BatchPasswordsRequest>,
) -> Response {
    let mut updated = 0usize;
    let revision = {
        let mut db = state.app.db.write().await;
        for pwd in &req.passwords {
            if pwd == &db.main_password {
                db.main_down_bytes = 0;
                db.main_up_bytes = 0;
                crate::protocol::zero_unsaved_traffic(&state.app, pwd);
                updated += 1;
            } else if let Some(entry) = db.passwords.get_mut(pwd) {
                entry.down_bytes = 0;
                entry.up_bytes = 0;
                crate::protocol::zero_unsaved_traffic(&state.app, pwd);
                updated += 1;
            }
        }
        if updated > 0 {
            Some(state.app.db_persistence.submit(db.clone()))
        } else {
            None
        }
    };
    if let Some(rev) = revision {
        let _ = wait_for_persistence(&state, rev).await;
    }
    (
        StatusCode::OK,
        Json(serde_json::json!({ "ok": true, "updated": updated })),
    )
        .into_response()
}

/// «Скрыть» over the keys whose term is over: the page names the latest end it showed, so one that ended since then is still told.
#[derive(Deserialize)]
struct ExpiredSeen {
    until: i64,
}

async fn api_clients_expired_seen(State(state): State<WebState>, Json(seen): Json<ExpiredSeen>) -> Response {
    let revision = {
        let mut db = state.app.db.write().await;
        db.expired_seen = seen.until.clamp(0, now());
        state.app.db_persistence.submit(db.clone())
    };
    match wait_for_persistence(&state, revision).await {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(response) => response,
    }
}

async fn api_clients_batch_delete(
    State(state): State<WebState>,
    Json(req): Json<BatchPasswordsRequest>,
) -> Response {
    let mut deleted = 0usize;
    let revision = {
        let mut db = state.app.db.write().await;
        for pwd in &req.passwords {
            if db.passwords.remove(pwd).is_some() {
                state.app.derived_keys.remove(pwd);
                deleted += 1;
            }
        }
        if deleted > 0 {
            Some(state.app.db_persistence.submit(db.clone()))
        } else {
            None
        }
    };
    if let Some(rev) = revision {
        let _ = wait_for_persistence(&state, rev).await;
    }
    for pwd in &req.passwords {
        crate::protocol::drop_password_sessions(&state.app, pwd);
    }
    if deleted > 0 {
        let _ = refresh_credentials_report(&state).await;
    }
    (
        StatusCode::OK,
        Json(serde_json::json!({ "ok": true, "deleted": deleted })),
    )
        .into_response()
}

#[derive(Deserialize)]
struct BatchGroupAssignRequest {
    passwords: Vec<String>,
    group_id: String,
}

async fn api_clients_batch_group(
    State(state): State<WebState>,
    Json(req): Json<BatchGroupAssignRequest>,
) -> Response {
    let mut moved = 0usize;
    let revision = {
        let mut db = state.app.db.write().await;
        let gid = req.group_id.trim();
        if !gid.is_empty() && !db.groups.contains_key(gid) {
            return (StatusCode::BAD_REQUEST, "target group not found").into_response();
        }
        for pwd in &req.passwords {
            if let Some(entry) = db.passwords.get_mut(pwd) {
                entry.group_id = gid.to_string();
                moved += 1;
            }
        }
        if moved > 0 {
            db.forget_unbound();
            Some(state.app.db_persistence.submit(db.clone()))
        } else {
            None
        }
    };
    if let Some(rev) = revision {
        let _ = wait_for_persistence(&state, rev).await;
    }
    (
        StatusCode::OK,
        Json(serde_json::json!({ "ok": true, "moved": moved })),
    )
        .into_response()
}

#[derive(Deserialize, Default)]
struct DpiDiagnosticsQuery {
    #[serde(default)]
    limit: Option<usize>,
}

async fn api_diagnostics_dpi(Query(query): Query<DpiDiagnosticsQuery>) -> impl IntoResponse {
    let limit = query.limit.unwrap_or(20).clamp(1, 100);
    let frames: Vec<protocol::DpiFrame> = protocol::DPI_RING
        .read()
        .map(|ring| {
            let count = limit.min(ring.len());
            ring.iter().skip(ring.len() - count).cloned().collect()
        })
        .unwrap_or_default();
    Json(serde_json::json!({
        "ok": true,
        "ring_len": protocol::dpi_ring_len(),
        "frames": frames,
    }))
}

async fn group_admin_data_get(
    State(state): State<WebState>,
    Path(admin_uuid): Path<String>,
) -> Response {
    let db = state.app.db.read().await;
    let Some(group) = db
        .groups
        .values()
        .find(|g| !g.admin_uuid.is_empty() && g.admin_uuid == admin_uuid)
    else {
        return stealth_abort_response();
    };
    let server_ip = state.app.public_ip.read().await.clone();
    let host = if server_ip.is_empty() {
        "0.0.0.0".to_string()
    } else {
        server_ip.clone()
    };
    let peer_port = state.app.listen.port();
    let effective_vk_hashes = group.vk_hashes.as_deref().unwrap_or(&db.vk_hashes);
    let mut clients = Vec::new();
    for (_pass, p_entry) in &db.passwords {
        if p_entry.group_id == group.id {
            let link = make_entry_link(&host, peer_port, _pass, p_entry, &db);
            let link_plain = make_entry_link_plain(&host, peer_port, _pass, p_entry, &db);
            let mut client = serde_json::json!({
                "password": _pass,
                "name": p_entry.name,
                "expires": p_entry.expires_at,
                "up": p_entry.up_bytes,
                "down": p_entry.down_bytes,
                "active": !p_entry.is_deactivated && !model::is_expired(p_entry),
                "is_deactivated": p_entry.is_deactivated,
                "active_sessions": count_active_sessions(&state.app.sessions, _pass),
                "ip": if p_entry.ip.is_empty() { crate::swgpanel::subnet_addr(3) } else { p_entry.ip.clone() },
                "device_ip": if p_entry.ip.is_empty() { crate::swgpanel::subnet_addr(3) } else { p_entry.ip.clone() },
                "group_id": p_entry.group_id,
                "peer_port": p_entry.wg_port,
                "vk_hashes": p_entry.vk_hashes,
                "vk_token": p_entry.vk_token_enabled,
                "sub_uuid": p_entry.sub_uuid,
                "workers": p_entry.workers.unwrap_or(0),
                // card p3-limits-server: the number in force; the group's owner sees it and cannot change it
                "device_limit": db.device_limit_of(p_entry, crate::swgpanel::run_by_swg()),
                "link": link,
                "link_plain": link_plain,
            });
            // card p3-controls-server: only while the key is bound
            if let Some(bound) = bound_info(&db, p_entry) {
                client["bound_devices"] = serde_json::json!(bound);
            }
            clients.push(client);
        }
    }
    (
        StatusCode::OK,
        Json(serde_json::json!({
            "ok": true,
            "group": {
                "id": group.id,
                "name": group.name,
                "workers": group.workers.unwrap_or(0),
                "vk_hashes": effective_vk_hashes,
            },
            "clients": clients,
            "server_ip": server_ip,
            "peer_port": peer_port
        })),
    )
        .into_response()
}

#[derive(Deserialize)]
struct GroupAdminSettingsRequest {
    #[serde(default)]
    vk_token: Option<String>,
    #[serde(default)]
    vk_hashes: Option<String>,
    #[serde(default)]
    workers: Option<u32>,
}

async fn group_admin_settings_post(
    State(state): State<WebState>,
    Path(admin_uuid): Path<String>,
    Json(payload): Json<GroupAdminSettingsRequest>,
) -> Response {
    let mut db = state.app.db.write().await;
    let Some(group) = db
        .groups
        .values_mut()
        .find(|g| !g.admin_uuid.is_empty() && g.admin_uuid == admin_uuid)
    else {
        return stealth_abort_response();
    };
    if let Some(response) = refuse_vk_token(payload.vk_token.as_deref()) {
        return response;
    }
    if let Some(hashes) = payload.vk_hashes {
        let normalized = match normalize_client_vk_hashes(&hashes) {
            Ok(h) => h,
            Err(e) => return (StatusCode::BAD_REQUEST, e).into_response(),
        };
        group.vk_hashes = Some(normalized);
    }
    if let Some(w) = payload.workers {
        match validate_workers(Some(w)) {
            Ok(validated) => group.workers = validated,
            Err(msg) => return (StatusCode::BAD_REQUEST, msg).into_response(),
        }
    }
    let snapshot = db.clone();
    drop(db);
    state.app.db_persistence.submit(snapshot);
    let _ = refresh_credentials_report(&state).await;
    (StatusCode::OK, Json(serde_json::json!({ "ok": true }))).into_response()
}

#[derive(Deserialize)]
struct GroupAdminCreateClientRequest {
    #[serde(default)]
    name: String,
    #[serde(default)]
    days: i64,
    #[serde(default)]
    workers: Option<u32>,
}

async fn group_admin_client_create(
    State(state): State<WebState>,
    Path(admin_uuid): Path<String>,
    Json(payload): Json<GroupAdminCreateClientRequest>,
) -> Response {
    let mut db = state.app.db.write().await;
    let Some(group_id) = db
        .groups
        .values()
        .find(|g| !g.admin_uuid.is_empty() && g.admin_uuid == admin_uuid)
        .map(|g| g.id.clone())
    else {
        return stealth_abort_response();
    };
    let client_name = if payload.name.trim().is_empty() {
        model::generate_unique_client_name(model::existing_client_names_in_scope(
            &db, &group_id, None,
        ))
    } else {
        let trimmed = payload.name.trim().to_string();
        if let Err(msg) = validate_client_name(&trimmed) {
            return (StatusCode::BAD_REQUEST, msg).into_response();
        }
        if model::is_client_name_taken(
            model::existing_client_names_in_scope(&db, &group_id, None),
            &trimmed,
        ) {
            return (
                StatusCode::BAD_REQUEST,
                "Участник с таким именем уже существует в этой группе",
            )
                .into_response();
        }
        trimmed
    };
    let validated_workers = match validate_workers(payload.workers) {
        Ok(w) => w,
        Err(msg) => return (StatusCode::BAD_REQUEST, msg).into_response(),
    };
    let mut pass = model::random_password();
    while db.passwords.contains_key(&pass) {
        pass = model::random_password();
    }
    let now_ts = model::now();
    let expires_at = if payload.days > 0 {
        now_ts.saturating_add(payload.days.min(3650) * 86400)
    } else {
        0
    };
    let sub_uuid = model::random_uuid_v4();
    let ip = db.take_ip(&crate::protocol::held_addresses(&state.app)).unwrap_or_default();
    let entry = model::PasswordEntry {
        ip,
        expires_at,
        down_bytes: 0,
        up_bytes: 0,
        vk_hash: String::new(),
        ports: String::new(),
        is_deactivated: false,
        name: client_name,
        vk_hashes: String::new(),
        vk_token_enabled: false,
        dtls_port: 0,
        wg_port: 0,
        local_port: 0,
        group_id,
        routing_rule_id: String::new(),
        sub_uuid: sub_uuid.clone(),
        workers: validated_workers,
        ..Default::default()
    };
    db.passwords.insert(pass.clone(), entry);
    let snapshot = db.clone();
    drop(db);
    state.app.db_persistence.submit(snapshot);
    if let Err(message) = refresh_credentials_report(&state).await {
        let warning = format!("saved but reload failed: {message}");
        return (
            StatusCode::OK,
            [("x-csqtt-reload-error", warning)],
            Json(serde_json::json!({
                "ok": true,
                "password": pass,
                "sub_uuid": sub_uuid
            })),
        )
            .into_response();
    }
    (
        StatusCode::OK,
        Json(serde_json::json!({
            "ok": true,
            "password": pass,
            "sub_uuid": sub_uuid
        })),
    )
        .into_response()
}

async fn group_admin_client_toggle(
    State(state): State<WebState>,
    Path((admin_uuid, password)): Path<(String, String)>,
) -> Response {
    let mut db = state.app.db.write().await;
    let Some(group) = db
        .groups
        .values()
        .find(|g| !g.admin_uuid.is_empty() && g.admin_uuid == admin_uuid)
    else {
        return stealth_abort_response();
    };
    let group_id = group.id.clone();
    let Some(entry) = db.passwords.get_mut(&password) else {
        return (StatusCode::NOT_FOUND, "client not found").into_response();
    };
    if entry.group_id != group_id {
        return (StatusCode::FORBIDDEN, "forbidden").into_response();
    }
    entry.is_deactivated = !entry.is_deactivated;
    let is_deactivated = entry.is_deactivated;
    let snapshot = db.clone();
    drop(db);
    state.app.db_persistence.submit(snapshot);
    if is_deactivated {
        crate::protocol::drop_password_sessions(&state.app, &password);
    }
    let _ = refresh_credentials_report(&state).await;
    (
        StatusCode::OK,
        Json(serde_json::json!({
            "ok": true,
            "is_deactivated": is_deactivated
        })),
    )
        .into_response()
}

async fn group_admin_client_reset_traffic(
    State(state): State<WebState>,
    Path((admin_uuid, password)): Path<(String, String)>,
) -> Response {
    let mut db = state.app.db.write().await;
    let Some(group) = db
        .groups
        .values()
        .find(|g| !g.admin_uuid.is_empty() && g.admin_uuid == admin_uuid)
    else {
        return stealth_abort_response();
    };
    let group_id = group.id.clone();
    let Some(entry) = db.passwords.get_mut(&password) else {
        return (StatusCode::NOT_FOUND, "client not found").into_response();
    };
    if entry.group_id != group_id {
        return (StatusCode::FORBIDDEN, "forbidden").into_response();
    }
    entry.up_bytes = 0;
    entry.down_bytes = 0;
    crate::protocol::zero_unsaved_traffic(&state.app, &password);
    let snapshot = db.clone();
    drop(db);
    state.app.db_persistence.submit(snapshot);
    (StatusCode::OK, Json(serde_json::json!({ "ok": true }))).into_response()
}

async fn group_admin_client_extend(
    State(state): State<WebState>,
    Path((admin_uuid, password)): Path<(String, String)>,
) -> Response {
    let mut db = state.app.db.write().await;
    let Some(group) = db
        .groups
        .values()
        .find(|g| !g.admin_uuid.is_empty() && g.admin_uuid == admin_uuid)
    else {
        return stealth_abort_response();
    };
    let group_id = group.id.clone();
    let Some(entry) = db.passwords.get_mut(&password) else {
        return (StatusCode::NOT_FOUND, "client not found").into_response();
    };
    if entry.group_id != group_id {
        return (StatusCode::FORBIDDEN, "forbidden").into_response();
    }
    let now_ts = model::now();
    let base = if entry.expires_at > now_ts {
        entry.expires_at
    } else {
        now_ts
    };
    entry.expires_at = base.saturating_add(30 * 86400);
    let expires = entry.expires_at;
    let snapshot = db.clone();
    drop(db);
    state.app.db_persistence.submit(snapshot);
    let _ = refresh_credentials_report(&state).await;
    (
        StatusCode::OK,
        Json(serde_json::json!({ "ok": true, "expires": expires })),
    )
        .into_response()
}

async fn group_admin_client_unbind(
    State(state): State<WebState>,
    Path((admin_uuid, password)): Path<(String, String)>,
    body: axum::body::Bytes,
) -> Response {
    let db = state.app.db.read().await;
    let Some(group) = db
        .groups
        .values()
        .find(|g| !g.admin_uuid.is_empty() && g.admin_uuid == admin_uuid)
    else {
        return stealth_abort_response();
    };
    let group_id = group.id.clone();
    let Some(entry) = db.passwords.get(&password) else {
        return (StatusCode::NOT_FOUND, "client not found").into_response();
    };
    if entry.group_id != group_id {
        return (StatusCode::FORBIDDEN, "forbidden").into_response();
    }
    drop(db);
    match unbind_asked(&state, &password, &body).await {
        Err(message) => return (StatusCode::BAD_REQUEST, message).into_response(),
        Ok(Some(done)) => return (StatusCode::OK, Json(serde_json::json!({ "ok": true, "unbound": done }))).into_response(),
        Ok(None) => {}
    }
    crate::protocol::drop_password_sessions(&state.app, &password);
    crate::protocol::forget_idle_password_epoch(&state.app, &password);
    let _ = refresh_credentials_report(&state).await;
    (StatusCode::OK, Json(serde_json::json!({ "ok": true }))).into_response()
}

#[derive(Deserialize)]
struct GroupAdminUpdateClientRequest {
    #[serde(default)]
    name: Option<String>,
    #[serde(default)]
    days: Option<i64>,
    #[serde(default)]
    workers: Option<u32>,
    #[serde(default)]
    hash: Option<String>,
    #[serde(default)]
    vk_token: Option<bool>,
}

async fn group_admin_client_update(
    State(state): State<WebState>,
    Path((admin_uuid, password)): Path<(String, String)>,
    Json(payload): Json<GroupAdminUpdateClientRequest>,
) -> Response {
    let mut db = state.app.db.write().await;
    let Some(group) = db
        .groups
        .values()
        .find(|g| !g.admin_uuid.is_empty() && g.admin_uuid == admin_uuid)
    else {
        return stealth_abort_response();
    };
    let group_id = group.id.clone();
    let current_group_id = match db.passwords.get(&password) {
        Some(e) => e.group_id.clone(),
        None => return (StatusCode::NOT_FOUND, "client not found").into_response(),
    };
    if current_group_id != group_id {
        return (StatusCode::FORBIDDEN, "forbidden").into_response();
    }
    let validated_name = if let Some(name) = payload.name {
        let trimmed = name.trim().to_string();
        let scope_names = model::existing_client_names_in_scope(&db, &group_id, Some(&password));
        let client_name = if trimmed.is_empty() {
            model::generate_unique_client_name(&scope_names)
        } else {
            if let Err(msg) = validate_client_name(&trimmed) {
                return (StatusCode::BAD_REQUEST, msg).into_response();
            }
            if model::is_client_name_taken(&scope_names, &trimmed) {
                return (
                    StatusCode::BAD_REQUEST,
                    "Участник с таким именем уже существует в этой группе",
                )
                    .into_response();
            }
            trimmed
        };
        Some(client_name)
    } else {
        None
    };

    let entry = db.passwords.get_mut(&password).unwrap();
    if let Some(name) = validated_name {
        entry.name = name;
    }
    if let Some(days) = payload.days {
        if days > 0 {
            entry.expires_at = model::now().saturating_add(days.min(3650) * 86400);
        } else {
            entry.expires_at = 0;
        }
    }
    if let Some(w) = payload.workers {
        match validate_workers(Some(w)) {
            Ok(validated) => entry.workers = validated,
            Err(msg) => return (StatusCode::BAD_REQUEST, msg).into_response(),
        }
    }
    if let Some(ref h) = payload.hash {
        let vk_hashes = match normalize_client_vk_hashes(h) {
            Ok(v) => v,
            Err(msg) => return (StatusCode::BAD_REQUEST, msg).into_response(),
        };
        entry.vk_hash = vk_hashes.clone();
        entry.vk_hashes = vk_hashes;
    }
    if let Some(vt) = payload.vk_token {
        entry.vk_token_enabled = vt;
        if vt {
            entry.vk_hash.clear();
            entry.vk_hashes.clear();
        }
    }
    let snapshot = db.clone();
    drop(db);
    state.app.db_persistence.submit(snapshot);
    let _ = refresh_credentials_report(&state).await;
    (StatusCode::OK, Json(serde_json::json!({ "ok": true }))).into_response()
}

async fn group_admin_client_delete(
    State(state): State<WebState>,
    Path((admin_uuid, password)): Path<(String, String)>,
) -> Response {
    let mut db = state.app.db.write().await;
    let Some(group) = db
        .groups
        .values()
        .find(|g| !g.admin_uuid.is_empty() && g.admin_uuid == admin_uuid)
    else {
        return stealth_abort_response();
    };
    let group_id = group.id.clone();
    let Some(entry) = db.passwords.get(&password) else {
        return (StatusCode::NOT_FOUND, "client not found").into_response();
    };
    if entry.group_id != group_id {
        return (StatusCode::FORBIDDEN, "forbidden").into_response();
    }
    db.passwords.remove(&password);
    let snapshot = db.clone();
    drop(db);
    state.app.db_persistence.submit(snapshot);
    crate::protocol::drop_password_sessions(&state.app, &password);
    let _ = refresh_credentials_report(&state).await;
    (StatusCode::OK, Json(serde_json::json!({ "ok": true }))).into_response()
}

#[derive(Serialize)]
struct RoutingRuleInfo {
    id: String,
    name: String,
    is_whitelist: bool,
    mode: String,
    packages: Vec<String>,
    template_domains: bool,
    direct_domains: Vec<String>,
    domains: Vec<String>,
    domains_is_whitelist: bool,
    domains_mode: String,
    ip_is_whitelist: bool,
    ip_mode: String,
    ips: Vec<String>,
    forced: bool,
    template_apps: bool,
    assigned_groups: Vec<String>,
    target_group_ids: Vec<String>,
    assigned_clients: Vec<String>,
    target_client_passwords: Vec<String>,
}

async fn routing_rules_get(State(state): State<WebState>) -> Response {
    let db = state.app.db.read().await;
    let mut list = Vec::new();
    for rule in db.routing_rules.values() {
        let mut assigned_groups = Vec::new();
        for group in db.groups.values() {
            if group.routing_rule_id == rule.id {
                assigned_groups.push(group.id.clone());
            }
        }
        let mut assigned_clients = Vec::new();
        if !db.main_password.is_empty() && db.main_routing_rule_id == rule.id {
            assigned_clients.push(db.main_password.clone());
        }
        for (pass, entry) in &db.passwords {
            if entry.routing_rule_id == rule.id {
                assigned_clients.push(pass.clone());
            }
        }
        list.push(RoutingRuleInfo {
            id: rule.id.clone(),
            name: rule.name.clone(),
            is_whitelist: rule.is_whitelist,
            mode: if rule.is_whitelist {
                "whitelist".to_string()
            } else {
                "blacklist".to_string()
            },
            packages: rule.packages.clone(),
            template_domains: rule.template_domains,
            direct_domains: rule.direct_domains.clone(),
            domains: rule.direct_domains.clone(),
            domains_is_whitelist: rule.domains_is_whitelist,
            domains_mode: if rule.domains_is_whitelist {
                "whitelist".to_string()
            } else {
                "blacklist".to_string()
            },
            ip_is_whitelist: rule.ip_is_whitelist,
            ip_mode: if rule.ip_is_whitelist {
                "whitelist".to_string()
            } else {
                "blacklist".to_string()
            },
            ips: rule.ips.clone(),
            forced: rule.forced,
            template_apps: rule.template_apps,
            assigned_groups: assigned_groups.clone(),
            target_group_ids: assigned_groups,
            assigned_clients: assigned_clients.clone(),
            target_client_passwords: assigned_clients,
        });
    }
    Json(list).into_response()
}

const TEMPLATE_DOMAINS_TXT: &str = include_str!("../app/src/main/assets/domains.txt");

async fn template_domains_get() -> impl IntoResponse {
    (
        [(
            axum::http::header::CONTENT_TYPE,
            "text/plain; charset=utf-8",
        )],
        TEMPLATE_DOMAINS_TXT,
    )
}

async fn template_apps_get() -> impl IntoResponse {
    ([(header::CONTENT_TYPE, "text/plain; charset=utf-8")], model::TEMPLATE_APPS_TXT)
}

#[derive(Deserialize)]
struct CreateRoutingRuleRequest {
    #[serde(default)]
    name: String,
    #[serde(default)]
    is_whitelist: bool,
    #[serde(default)]
    mode: Option<String>,
    #[serde(default)]
    packages: Vec<String>,
    #[serde(default)]
    template_domains: bool,
    #[serde(default)]
    direct_domains: Vec<String>,
    #[serde(default)]
    domains: Option<Vec<String>>,
    #[serde(default)]
    domains_mode: Option<String>,
    #[serde(default)]
    domains_is_whitelist: bool,
    #[serde(default)]
    ip_mode: Option<String>,
    #[serde(default)]
    ip_is_whitelist: bool,
    #[serde(default)]
    ips: Vec<String>,
    /// Card p3-controls-server: in force whatever the user chose; absent: off (create) or the stored mark kept (update)
    #[serde(default)]
    forced: Option<bool>,
    /// Card p3-panel-controls-2: the ready list of Russian apps beside `packages`; absent: as `forced`
    #[serde(default)]
    template_apps: Option<bool>,
    #[serde(default)]
    assigned_groups: Vec<String>,
    #[serde(default)]
    target_group_ids: Option<Vec<String>>,
    #[serde(default)]
    assigned_clients: Vec<String>,
    #[serde(default)]
    target_client_passwords: Option<Vec<String>>,
}

async fn routing_rules_create_route(state: State<WebState>, request: Request<Body>) -> Response {
    match read_big_json(request, RULE_TOO_BIG).await {
        Ok(rule) => routing_rules_create(state, rule).await,
        Err(refused) => refused,
    }
}

async fn routing_rules_update_route(state: State<WebState>, id: Path<String>, request: Request<Body>) -> Response {
    match read_big_json(request, RULE_TOO_BIG).await {
        Ok(rule) => routing_rules_update(state, id, rule).await,
        Err(refused) => refused,
    }
}

async fn routing_rules_create(
    State(state): State<WebState>,
    Json(request): Json<CreateRoutingRuleRequest>,
) -> Response {
    let name_str = request.name.trim();
    let name = if name_str.is_empty() {
        "Правило".to_string()
    } else {
        name_str.chars().take(64).collect::<String>()
    };
    let is_whitelist = if let Some(ref m) = request.mode {
        m == "whitelist"
    } else {
        request.is_whitelist
    };
    let direct_domains = if !request.direct_domains.is_empty() {
        request.direct_domains
    } else {
        request.domains.unwrap_or_default()
    };
    let domains_is_whitelist = if let Some(ref m) = request.domains_mode {
        m == "whitelist"
    } else {
        request.domains_is_whitelist
    };
    let ip_is_whitelist = if let Some(ref m) = request.ip_mode {
        m == "whitelist"
    } else {
        request.ip_is_whitelist
    };
    let assigned_groups = if !request.assigned_groups.is_empty() {
        request.assigned_groups
    } else {
        request.target_group_ids.unwrap_or_default()
    };
    let assigned_clients = if !request.assigned_clients.is_empty() {
        request.assigned_clients
    } else {
        request.target_client_passwords.unwrap_or_default()
    };
    let id = format!("rule_{}", random_token(8));
    let mut rule = RoutingRule {
        id: id.clone(),
        name,
        is_whitelist,
        packages: request.packages,
        template_domains: request.template_domains,
        direct_domains,
        domains_is_whitelist,
        ip_is_whitelist,
        ips: request.ips,
        forced: request.forced.unwrap_or(false),
        template_apps: request.template_apps.unwrap_or(false),
    };
    if let Err(message) = rule.check_for_save() {
        return (StatusCode::BAD_REQUEST, message).into_response();
    }
    let revision = {
        let mut db = state.app.db.write().await;
        for g_id in &assigned_groups {
            if let Some(g) = db.groups.get_mut(g_id) {
                g.routing_rule_id = id.clone();
            }
        }
        for c_pass in &assigned_clients {
            if let Some(p) = db.passwords.get_mut(c_pass) {
                p.routing_rule_id = id.clone();
            }
        }
        if !db.main_password.is_empty() && assigned_clients.contains(&db.main_password) {
            db.main_routing_rule_id = id.clone();
        }
        db.routing_rules.insert(id, rule.clone());
        state.app.db_persistence.submit(db.clone())
    };
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    Json(rule).into_response()
}

async fn routing_rules_update(
    State(state): State<WebState>,
    Path(id): Path<String>,
    Json(request): Json<CreateRoutingRuleRequest>,
) -> Response {
    let name_str = request.name.trim();
    let name = if name_str.is_empty() {
        "Правило".to_string()
    } else {
        name_str.chars().take(64).collect::<String>()
    };
    let is_whitelist = if let Some(ref m) = request.mode {
        m == "whitelist"
    } else {
        request.is_whitelist
    };
    let direct_domains = if !request.direct_domains.is_empty() {
        request.direct_domains
    } else {
        request.domains.unwrap_or_default()
    };
    let domains_is_whitelist = if let Some(ref m) = request.domains_mode {
        m == "whitelist"
    } else {
        request.domains_is_whitelist
    };
    let ip_is_whitelist = if let Some(ref m) = request.ip_mode {
        m == "whitelist"
    } else {
        request.ip_is_whitelist
    };
    let assigned_groups = if !request.assigned_groups.is_empty() {
        request.assigned_groups
    } else {
        request.target_group_ids.unwrap_or_default()
    };
    let assigned_clients = if !request.assigned_clients.is_empty() {
        request.assigned_clients
    } else {
        request.target_client_passwords.unwrap_or_default()
    };
    let mut candidate = RoutingRule {
        id: id.clone(),
        name,
        is_whitelist,
        packages: request.packages,
        template_domains: request.template_domains,
        direct_domains,
        domains_is_whitelist,
        ip_is_whitelist,
        ips: request.ips,
        forced: false,
        template_apps: false,
    };
    let revision = {
        let mut db = state.app.db.write().await;
        let Some(rule) = db.routing_rules.get_mut(&id) else {
            return StatusCode::NOT_FOUND.into_response();
        };
        candidate.forced = request.forced.unwrap_or(rule.forced);
        candidate.template_apps = request.template_apps.unwrap_or(rule.template_apps);
        if let Err(message) = candidate.check_for_save() {
            return (StatusCode::BAD_REQUEST, message).into_response();
        }
        *rule = candidate;

        for group in db.groups.values_mut() {
            if assigned_groups.contains(&group.id) {
                group.routing_rule_id = id.clone();
            } else if group.routing_rule_id == id {
                group.routing_rule_id.clear();
            }
        }
        for (pass, entry) in db.passwords.iter_mut() {
            if assigned_clients.contains(pass) {
                entry.routing_rule_id = id.clone();
            } else if entry.routing_rule_id == id {
                entry.routing_rule_id.clear();
            }
        }
        if !db.main_password.is_empty() {
            if assigned_clients.contains(&db.main_password) {
                db.main_routing_rule_id = id.clone();
            } else if db.main_routing_rule_id == id {
                db.main_routing_rule_id.clear();
            }
        }
        state.app.db_persistence.submit(db.clone())
    };
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    StatusCode::OK.into_response()
}

async fn routing_rules_delete(State(state): State<WebState>, Path(id): Path<String>) -> Response {
    let revision = {
        let mut db = state.app.db.write().await;
        if db.routing_rules.remove(&id).is_none() {
            return StatusCode::NOT_FOUND.into_response();
        }
        for group in db.groups.values_mut() {
            if group.routing_rule_id == id {
                group.routing_rule_id.clear();
            }
        }
        for entry in db.passwords.values_mut() {
            if entry.routing_rule_id == id {
                entry.routing_rule_id.clear();
            }
        }
        if db.main_routing_rule_id == id {
            db.main_routing_rule_id.clear();
        }
        if db.default_routing_rule_id == id {
            db.default_routing_rule_id.clear();
        }
        state.app.db_persistence.submit(db.clone())
    };
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    StatusCode::OK.into_response()
}

async fn reboot(State(state): State<WebState>) -> Response {
    if state.app.restart_pending.swap(true, Ordering::AcqRel) {
        return (
            StatusCode::ACCEPTED,
            [
                (header::RETRY_AFTER, "3"),
                (header::CACHE_CONTROL, "no-store"),
            ],
        )
            .into_response();
    }

    match crate::request_managed_restart(&state.app, "panel") {
        Ok(()) => (
            StatusCode::ACCEPTED,
            [
                (header::RETRY_AFTER, "3"),
                (header::CACHE_CONTROL, "no-store"),
            ],
        )
            .into_response(),
        Err(error) => {
            state.app.restart_pending.store(false, Ordering::Release);
            (
                StatusCode::INTERNAL_SERVER_ERROR,
                format!("restart failed: {error:#}"),
            )
                .into_response()
        }
    }
}

async fn web_session_janitor(app: Arc<App>) {
    let mut timer = tokio::time::interval(Duration::from_secs(300));
    loop {
        timer.tick().await;
        let current = now();
        app.web_sessions.retain(|_, expiry| *expiry > current);
        app.login_limits.retain(|_, value| value.1 > current);
        app.web_sessions.shrink_to_fit();
        app.login_limits.shrink_to_fit();
    }
}

#[derive(Debug)]
pub struct StealthAbortController {
    aborted: AtomicBool,
    last_activity_ms: AtomicU64,
    birth_ms: AtomicU64,
    #[cfg(unix)]
    raw_fd: std::sync::Mutex<Option<std::os::fd::RawFd>>,
}

static WEB_CONNECTION_CONTROLLERS: Mutex<Vec<std::sync::Weak<StealthAbortController>>> =
    Mutex::new(Vec::new());

const WEB_IDLE_ABORT_MS: u64 = 120_000;
const WEB_MAX_CONNECTION_LIFETIME_MS: u64 = 30 * 60_000;

fn web_watchdog_now_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::SystemTime::UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}

async fn web_slowloris_watchdog() {
    let mut timer = tokio::time::interval(Duration::from_millis(5_000));
    loop {
        timer.tick().await;
        let now = web_watchdog_now_ms();
        let stale = {
            let mut registry = WEB_CONNECTION_CONTROLLERS
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner);
            registry.shrink_to_fit();
            let mut stale = Vec::new();
            registry.retain(|weak| match weak.upgrade() {
                Some(controller) => {
                    stale.push(controller);
                    true
                }
                None => false,
            });
            stale
        };
        if stale.is_empty() {
            continue;
        }
        for controller in stale {
            if controller.aborted.load(Ordering::Relaxed) {
                continue;
            }
            let idle_for = now.saturating_sub(controller.last_activity_ms.load(Ordering::Acquire));
            if idle_for > WEB_IDLE_ABORT_MS {
                controller.abort();
                continue;
            }
            let registered_at = controller.birth_ms.load(Ordering::Acquire);
            if registered_at != 0
                && now.saturating_sub(registered_at) > WEB_MAX_CONNECTION_LIFETIME_MS
            {
                controller.abort();
            }
        }
    }
}

fn register_web_controller(controller: &Arc<StealthAbortController>) {
    let time = web_watchdog_now_ms();
    controller.last_activity_ms.store(time, Ordering::Release);
    controller.birth_ms.store(time, Ordering::Release);
    let mut registry = WEB_CONNECTION_CONTROLLERS
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner);
    if registry.len() > 4 * MAX_WEB_CONNECTIONS {
        registry.retain(|weak| weak.strong_count() > 0);
    }
    registry.push(Arc::downgrade(controller));
}

impl StealthAbortController {
    pub fn new(#[allow(unused_variables)] stream: &tokio::net::TcpStream) -> Self {
        #[cfg(unix)]
        {
            use std::os::fd::AsRawFd;
            Self {
                aborted: AtomicBool::new(false),
                last_activity_ms: AtomicU64::new(web_watchdog_now_ms()),
                birth_ms: AtomicU64::new(0),
                raw_fd: std::sync::Mutex::new(Some(stream.as_raw_fd())),
            }
        }
        #[cfg(not(unix))]
        {
            Self {
                aborted: AtomicBool::new(false),
                last_activity_ms: AtomicU64::new(web_watchdog_now_ms()),
                birth_ms: AtomicU64::new(0),
            }
        }
    }

    pub fn touch(&self) {
        self.last_activity_ms
            .store(web_watchdog_now_ms(), Ordering::Release);
    }

    pub fn abort(&self) {
        if self.aborted.swap(true, Ordering::SeqCst) {
            return;
        }
        #[cfg(unix)]
        {
            let guard = self
                .raw_fd
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner);
            if let Some(fd) = *guard {
                let linger = libc::linger {
                    l_onoff: 1,
                    l_linger: 0,
                };
                unsafe {
                    libc::setsockopt(
                        fd,
                        libc::SOL_SOCKET,
                        libc::SO_LINGER,
                        (&linger as *const libc::linger).cast(),
                        std::mem::size_of::<libc::linger>() as libc::socklen_t,
                    );
                    libc::shutdown(fd, libc::SHUT_RDWR);
                }
            }
        }
    }

    fn detach(&self) {
        #[cfg(unix)]
        {
            *self
                .raw_fd
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner) = None;
        }
    }

    pub fn is_aborted(&self) -> bool {
        self.aborted.load(Ordering::Relaxed)
    }
}

pub enum DualProtocolStream {
    #[allow(dead_code)]
    Plain {
        stream: tokio::net::TcpStream,
        controller: Arc<StealthAbortController>,
        _permit: tokio::sync::OwnedSemaphorePermit,
    },
    Tls {
        stream: Box<tokio_rustls::server::TlsStream<tokio::net::TcpStream>>,
        controller: Arc<StealthAbortController>,
        _permit: tokio::sync::OwnedSemaphorePermit,
    },
}

impl DualProtocolStream {
    pub fn controller(&self) -> &Arc<StealthAbortController> {
        match self {
            DualProtocolStream::Plain { controller, .. } => controller,
            DualProtocolStream::Tls { controller, .. } => controller,
        }
    }

    #[allow(deprecated)]
    fn abort_tcp(&self) {
        self.controller().abort();
        match self {
            DualProtocolStream::Plain { stream, .. } => {
                let _ = stream.set_linger(Some(Duration::ZERO));
            }
            DualProtocolStream::Tls { stream, .. } => {
                let _ = stream.get_ref().0.set_linger(Some(Duration::ZERO));
            }
        }
    }
}

impl Drop for DualProtocolStream {
    fn drop(&mut self) {
        self.controller().detach();
    }
}

impl tokio::io::AsyncRead for DualProtocolStream {
    fn poll_read(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
        buf: &mut tokio::io::ReadBuf<'_>,
    ) -> std::task::Poll<std::io::Result<()>> {
        if self.controller().is_aborted() {
            self.abort_tcp();
            return std::task::Poll::Ready(Err(std::io::Error::new(
                std::io::ErrorKind::ConnectionReset,
                "stealth connection reset",
            )));
        }
        match &mut *self {
            DualProtocolStream::Plain { stream, .. } => {
                let poll = std::pin::Pin::new(stream).poll_read(cx, buf);
                if matches!(poll, std::task::Poll::Ready(Ok(())) if !buf.filled().is_empty()) {
                    self.controller().touch();
                }
                poll
            }
            DualProtocolStream::Tls { stream, .. } => {
                let stream = stream.as_mut();
                let poll = std::pin::Pin::new(stream).poll_read(cx, buf);
                if matches!(poll, std::task::Poll::Ready(Ok(())) if !buf.filled().is_empty()) {
                    self.controller().touch();
                }
                poll
            }
        }
    }
}

impl tokio::io::AsyncWrite for DualProtocolStream {
    fn poll_write(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
        buf: &[u8],
    ) -> std::task::Poll<std::io::Result<usize>> {
        if self.controller().is_aborted()
            || buf
                .windows(STEALTH_ABORT_HEADER.len())
                .any(|w| w == STEALTH_ABORT_HEADER.as_bytes())
        {
            self.abort_tcp();
            return std::task::Poll::Ready(Err(std::io::Error::new(
                std::io::ErrorKind::ConnectionReset,
                "stealth connection reset",
            )));
        }
        match &mut *self {
            DualProtocolStream::Plain { stream, .. } => {
                let poll = std::pin::Pin::new(stream).poll_write(cx, buf);
                if poll.is_ready() {
                    self.controller().touch();
                }
                poll
            }
            DualProtocolStream::Tls { stream, .. } => {
                let stream = stream.as_mut();
                let poll = std::pin::Pin::new(stream).poll_write(cx, buf);
                if poll.is_ready() {
                    self.controller().touch();
                }
                poll
            }
        }
    }

    fn poll_write_vectored(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
        bufs: &[std::io::IoSlice<'_>],
    ) -> std::task::Poll<std::io::Result<usize>> {
        if self.controller().is_aborted() {
            self.abort_tcp();
            return std::task::Poll::Ready(Err(std::io::Error::new(
                std::io::ErrorKind::ConnectionReset,
                "stealth connection reset",
            )));
        }
        match &mut *self {
            DualProtocolStream::Plain { stream, .. } => {
                std::pin::Pin::new(stream).poll_write_vectored(cx, bufs)
            }
            DualProtocolStream::Tls { stream, .. } => {
                std::pin::Pin::new(stream.as_mut()).poll_write_vectored(cx, bufs)
            }
        }
    }

    fn is_write_vectored(&self) -> bool {
        match self {
            DualProtocolStream::Plain { stream, .. } => stream.is_write_vectored(),
            DualProtocolStream::Tls { stream, .. } => stream.is_write_vectored(),
        }
    }

    fn poll_flush(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<std::io::Result<()>> {
        if self.controller().is_aborted() {
            self.abort_tcp();
            return std::task::Poll::Ready(Err(std::io::Error::new(
                std::io::ErrorKind::ConnectionReset,
                "stealth connection reset",
            )));
        }
        match &mut *self {
            DualProtocolStream::Plain { stream, .. } => std::pin::Pin::new(stream).poll_flush(cx),
            DualProtocolStream::Tls { stream, .. } => {
                std::pin::Pin::new(stream.as_mut()).poll_flush(cx)
            }
        }
    }

    fn poll_shutdown(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<std::io::Result<()>> {
        if self.controller().is_aborted() {
            self.abort_tcp();
            return std::task::Poll::Ready(Err(std::io::Error::new(
                std::io::ErrorKind::ConnectionReset,
                "stealth connection reset",
            )));
        }
        match &mut *self {
            DualProtocolStream::Plain { stream, .. } => {
                std::pin::Pin::new(stream).poll_shutdown(cx)
            }
            DualProtocolStream::Tls { stream, .. } => {
                std::pin::Pin::new(stream.as_mut()).poll_shutdown(cx)
            }
        }
    }
}

fn collapse_consecutive_slashes(path: &str) -> String {
    if !path.contains("//") {
        return path.to_string();
    }
    let mut result = String::with_capacity(path.len());
    let mut prev_slash = false;
    for c in path.chars() {
        if c == '/' {
            if !prev_slash {
                result.push(c);
                prev_slash = true;
            }
        } else {
            result.push(c);
            prev_slash = false;
        }
    }
    result
}

#[derive(Clone)]
pub struct StealthConnectionService<S> {
    inner: S,
    controller: Arc<StealthAbortController>,
}

impl<S, ReqBody> tower_service::Service<axum::http::Request<ReqBody>>
    for StealthConnectionService<S>
where
    S: tower_service::Service<axum::http::Request<ReqBody>>,
{
    type Response = S::Response;
    type Error = S::Error;
    type Future = S::Future;

    fn poll_ready(
        &mut self,
        cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<Result<(), Self::Error>> {
        self.inner.poll_ready(cx)
    }

    fn call(&mut self, mut req: axum::http::Request<ReqBody>) -> Self::Future {
        req.extensions_mut().insert(self.controller.clone());
        let uri = req.uri().clone();
        let path = uri.path();
        if path.contains("//") {
            let new_path = collapse_consecutive_slashes(path);
            let new_uri_str = if let Some(query) = uri.query() {
                format!("{}?{}", new_path, query)
            } else {
                new_path
            };
            if let Ok(new_uri) = new_uri_str.parse() {
                *req.uri_mut() = new_uri;
            }
        }
        self.inner.call(req)
    }
}

#[derive(Clone)]
pub struct DualAcceptor {
    tls_acceptor: axum_server::tls_rustls::RustlsAcceptor,
    connections: Arc<tokio::sync::Semaphore>,
    app: Arc<App>,
}

impl DualAcceptor {
    pub fn new(config: axum_server::tls_rustls::RustlsConfig, app: Arc<App>) -> Self {
        Self {
            tls_acceptor: axum_server::tls_rustls::RustlsAcceptor::new(config),
            connections: Arc::new(tokio::sync::Semaphore::new(MAX_WEB_CONNECTIONS)),
            app,
        }
    }
}

async fn is_valid_secret_path(raw_path: &str, app: &Arc<App>) -> bool {
    let path_no_query = raw_path.split('?').next().unwrap_or("").trim();
    let normalized = collapse_consecutive_slashes(path_no_query);
    let secret = app.web_secret_path.trim().trim_matches('/');
    if !secret.is_empty() {
        let prefix = format!("/{}", secret);
        if normalized == prefix || normalized.starts_with(&format!("{}/", prefix)) {
            return true;
        }
    } else {
        return true;
    }

    let trimmed = normalized.trim_matches('/');
    let first_segment = trimmed.split('/').next().unwrap_or("");
    if !first_segment.is_empty() {
        let db = app.db.read().await;
        if !db.main_sub_uuid.is_empty() && db.main_sub_uuid == first_segment {
            return true;
        }
        if db
            .passwords
            .values()
            .any(|p| !p.sub_uuid.is_empty() && p.sub_uuid == first_segment)
        {
            return true;
        }
        if db.groups.values().any(|g| {
            (!g.sub_uuid.is_empty() && g.sub_uuid == first_segment)
                || (!g.admin_uuid.is_empty() && g.admin_uuid == first_segment)
        }) {
            return true;
        }
    }

    false
}

impl<S> axum_server::accept::Accept<tokio::net::TcpStream, S> for DualAcceptor
where
    S: Send + Clone + 'static,
{
    type Stream = DualProtocolStream;
    type Service = StealthConnectionService<S>;
    type Future = std::pin::Pin<
        Box<
            dyn std::future::Future<Output = std::io::Result<(Self::Stream, Self::Service)>> + Send,
        >,
    >;

    #[allow(deprecated)]
    fn accept(&self, mut stream: tokio::net::TcpStream, service: S) -> Self::Future {
        let tls_acceptor = self.tls_acceptor.clone();
        let connections = self.connections.clone();
        let app = self.app.clone();
        Box::pin(async move {
            let permit = connections.try_acquire_owned().map_err(|_| {
                std::io::Error::new(
                    std::io::ErrorKind::ConnectionAborted,
                    "web connection limit",
                )
            })?;
            let mut buf = [0u8; 1];
            let _ = tokio::time::timeout(Duration::from_secs(10), stream.peek(&mut buf))
                .await
                .map_err(|_| {
                    let _ = stream.set_linger(Some(Duration::ZERO));
                    std::io::Error::new(std::io::ErrorKind::TimedOut, "web connection timed out")
                })??;
            if buf[0] == 0x16 {
                let controller = Arc::new(StealthAbortController::new(&stream));
                register_web_controller(&controller);
                let (tls_stream, service) = tokio::time::timeout(
                    Duration::from_secs(10),
                    tls_acceptor.accept(stream, service),
                )
                .await
                .map_err(|_| {
                    std::io::Error::new(std::io::ErrorKind::TimedOut, "TLS handshake timed out")
                })??;
                Ok((
                    DualProtocolStream::Tls {
                        stream: Box::new(tls_stream),
                        controller: controller.clone(),
                        _permit: permit,
                    },
                    StealthConnectionService {
                        inner: service,
                        controller,
                    },
                ))
            } else {
                let mut http_buf = [0u8; 2048];
                let n =
                    match tokio::time::timeout(Duration::from_secs(5), stream.read(&mut http_buf))
                        .await
                    {
                        Ok(Ok(n)) if n > 0 => n,
                        _ => {
                            let _ = stream.set_linger(Some(Duration::ZERO));
                            drop(stream);
                            return Err(std::io::Error::new(
                                std::io::ErrorKind::ConnectionReset,
                                "plain HTTP rejected",
                            ));
                        }
                    };
                let req_str = String::from_utf8_lossy(&http_buf[..n]);
                let first_line = req_str.lines().next().unwrap_or("");
                let mut parts = first_line.split_whitespace();
                let _method = parts.next().unwrap_or("");
                let raw_path = parts.next().unwrap_or("");

                let host_header = req_str
                    .lines()
                    .find(|l| l.to_ascii_lowercase().starts_with("host:"))
                    .and_then(|l| l.split_once(':'))
                    .map(|(_, h)| h.trim())
                    .unwrap_or("");

                if is_valid_secret_path(raw_path, &app).await {
                    let public_ip = app.public_ip.read().await.clone();
                    let target_host = match parse_host_header(host_header) {
                        Some((name, _))
                            if name.parse::<std::net::IpAddr>().is_ok() || name == public_ip =>
                        {
                            if host_header.contains(':')
                                || app.web_port == 443
                                || app.web_port == 80
                            {
                                host_header.to_string()
                            } else {
                                format!("{}:{}", host_header, app.web_port)
                            }
                        }
                        _ => {
                            let ip_str = if !public_ip.is_empty() && public_ip != "0.0.0.0" {
                                public_ip
                            } else {
                                "127.0.0.1".to_string()
                            };
                            if app.web_port == 443 {
                                ip_str
                            } else {
                                format!("{}:{}", ip_str, app.web_port)
                            }
                        }
                    };

                    let redirect_url = format!("https://{}{}", target_host, raw_path);
                    let resp = format!(
                        "HTTP/1.1 301 Moved Permanently\r\nLocation: {redirect_url}\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"
                    );
                    let _ = tokio::time::timeout(
                        Duration::from_secs(2),
                        stream.write_all(resp.as_bytes()),
                    )
                    .await;
                    let _ = stream.flush().await;
                    let _ = stream.shutdown().await;
                    drop(stream);
                    Err(std::io::Error::other("redirected HTTP to HTTPS"))
                } else {
                    let _ = stream.set_linger(Some(Duration::ZERO));
                    drop(stream);
                    Err(std::io::Error::new(
                        std::io::ErrorKind::ConnectionReset,
                        "plain HTTP rejected (dead RST)",
                    ))
                }
            }
        })
    }
}

#[derive(Deserialize)]
struct LogsToggleRequest {
    active: bool,
}

async fn logs_get(State(state): State<WebState>) -> impl IntoResponse {
    let lines = lock_unpoison(&state.app.logs)
        .iter()
        .cloned()
        .collect::<Vec<String>>();
    Json(serde_json::json!({
        "path": state.app.log_file_path.to_string_lossy(),
        "active": state.app.logging_active.load(Ordering::Relaxed),
        "lines": lines
    }))
}

async fn logs_toggle(
    State(state): State<WebState>,
    Json(request): Json<LogsToggleRequest>,
) -> Response {
    let revision = {
        let mut db = state.app.db.write().await;
        db.logging_active = Some(request.active);
        state.app.db_persistence.submit(db.clone())
    };
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    state
        .app
        .logging_active
        .store(request.active, Ordering::Relaxed);

    StatusCode::OK.into_response()
}

async fn logs_clear(State(state): State<WebState>) -> Response {
    lock_unpoison(&state.app.logs).clear();

    let path = state.app.log_file_path.clone();
    tokio::spawn(async move {
        let _ = tokio::fs::remove_file(&path).await;
    });

    StatusCode::OK.into_response()
}

#[derive(Deserialize)]
struct ProfileRequest {
    #[serde(default)]
    name: String,
    port: u16,
    #[serde(default)]
    username: String,
    #[serde(default)]
    password: String,
    /// D7: absent = keep (update) / on (create)
    #[serde(default)]
    fail_closed: Option<bool>,
    /// M-19: the SOCKS5 server's IPv4 address; absent or blank = keep (update) / 127.0.0.1 (create)
    #[serde(default)]
    host: Option<String>,
}

impl ProfileRequest {
    fn host(&self) -> Option<String> {
        self.host.as_deref().map(str::trim).filter(|h| !h.is_empty()).map(str::to_owned)
    }
}

async fn local_proxy_get(State(state): State<WebState>) -> impl IntoResponse {
    let (proxy_state, active, tcp_sessions, udp_flows) = {
        let db = state.app.db.read().await;
        let route = state.app.proxy_route.read().await;
        let active = route.as_ref().is_some_and(|r| r.is_alive());
        let (tcp_sessions, udp_flows) =
            route.as_ref().map(|r| r.stats_snapshot()).unwrap_or((0, 0));
        (db.local_proxy.clone(), active, tcp_sessions, udp_flows)
    };
    let profiles: Vec<serde_json::Value> = proxy_state
        .profiles
        .iter()
        .map(|p| {
            serde_json::json!({
                "id": p.id,
                "name": p.name,
                "port": p.port,
                "host": p.host,
                "username": p.username,
                "password": p.password,
                "fail_closed": p.fail_closed,
            })
        })
        .collect();
    Json(serde_json::json!({
        "active_profile_id": proxy_state.active_profile_id,
        "profiles": profiles,
        "route_active": active,
        "port_listening": state.app.proxy_port_listening.load(std::sync::atomic::Ordering::Acquire),
        "health_error": crate::read_unpoison(&state.app.proxy_health_error).clone(),
        "tcp_sessions": tcp_sessions,
        "udp_flows": udp_flows,
    }))
}

async fn local_proxy_create(
    State(state): State<WebState>,
    Json(request): Json<ProfileRequest>,
) -> Response {
    if let Err(message) = validate_proxy_profile_name(&request.name) {
        return (StatusCode::BAD_REQUEST, message).into_response();
    }
    let host = request.host();
    let port = if request.port == 0 {
        crate::model::DEFAULT_LOCAL_PROXY_PORT
    } else {
        request.port
    };
    let profile = crate::model::LocalProxyProfile {
        id: crate::model::LocalProxyProfile::new_id(),
        name: if request.name.is_empty() {
            format!("SOCKS5 :{port}")
        } else {
            request.name
        },
        port,
        host: host.unwrap_or_else(|| crate::model::DEFAULT_PROXY_HOST.to_owned()),
        fail_closed: request.fail_closed.unwrap_or(true),
        username: request.username,
        password: request.password,
    };
    if let Err(error) = crate::proxy_route::validate_config(&profile) {
        return (StatusCode::BAD_REQUEST, error.to_string()).into_response();
    }
    let id = profile.id.clone();
    let socks_addr = profile.socks_addr();
    let revision = {
        let mut db = state.app.db.write().await;
        if db.local_proxy.profiles.len() >= 20 {
            return (StatusCode::BAD_REQUEST, "Too many profiles (max 20)").into_response();
        }
        db.local_proxy.profiles.push(profile);
        state.app.db_persistence.submit(db.clone())
    };
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    log_event(
        &state.app,
        "INFO",
        "PROXY",
        &format!("SOCKS5 profile created: {id}"),
    );
    let port_listening = crate::proxy_route::port_is_listening(socks_addr).await;
    Json(serde_json::json!({ "id": id, "port_listening": port_listening })).into_response()
}

async fn local_proxy_update(
    State(state): State<WebState>,
    Path(id): Path<String>,
    Json(request): Json<ProfileRequest>,
) -> Response {
    if let Err(message) = validate_proxy_profile_name(&request.name) {
        return (StatusCode::BAD_REQUEST, message).into_response();
    }
    let host = request.host();
    let port = if request.port == 0 {
        crate::model::DEFAULT_LOCAL_PROXY_PORT
    } else {
        request.port
    };
    let temp_profile = crate::model::LocalProxyProfile {
        id: id.clone(),
        name: request.name.clone(),
        port,
        username: request.username.clone(),
        password: request.password.clone(),
        fail_closed: request.fail_closed.unwrap_or(true),
        // an absent host keeps the stored one, which was checked when it was saved
        host: host.clone().unwrap_or_else(|| crate::model::DEFAULT_PROXY_HOST.to_owned()),
    };
    if let Err(error) = crate::proxy_route::validate_config(&temp_profile) {
        return (StatusCode::BAD_REQUEST, error.to_string()).into_response();
    }
    let (was_active, socks_addr, revision) = {
        let mut db = state.app.db.write().await;
        let was_active = db.local_proxy.active_profile_id == id;
        let Some(profile) = db.local_proxy.find_profile_mut(&id) else {
            return (StatusCode::NOT_FOUND, "Profile not found").into_response();
        };
        if !request.name.is_empty() {
            profile.name = request.name;
        }
        profile.port = port;
        profile.username = request.username;
        profile.password = request.password;
        if let Some(fail_closed) = request.fail_closed {
            profile.fail_closed = fail_closed;
        }
        if let Some(host) = host {
            profile.host = host;
        }
        let socks_addr = profile.socks_addr();
        (was_active, socks_addr, state.app.db_persistence.submit(db.clone()))
    };
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    if was_active {
        state.app.proxy_trigger.notify_one();
    }
    log_event(
        &state.app,
        "INFO",
        "PROXY",
        &format!("SOCKS5 profile updated: {id}"),
    );
    let port_listening = crate::proxy_route::port_is_listening(socks_addr).await;
    Json(serde_json::json!({ "updated": true, "port_listening": port_listening })).into_response()
}

async fn local_proxy_delete(State(state): State<WebState>, Path(id): Path<String>) -> Response {
    let (was_active, revision) = {
        let mut db = state.app.db.write().await;
        let was_active = db.local_proxy.active_profile_id == id;
        if !db.local_proxy.remove_profile(&id) {
            return (StatusCode::NOT_FOUND, "Profile not found").into_response();
        }
        (was_active, state.app.db_persistence.submit(db.clone()))
    };
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    if was_active {
        state.app.proxy_trigger.notify_one();
    }
    log_event(
        &state.app,
        "INFO",
        "PROXY",
        &format!("SOCKS5 profile deleted: {id}"),
    );
    Json(serde_json::json!({ "deleted": true })).into_response()
}

async fn wait_proxy_route_applied(state: &WebState, want_active: bool) -> Result<(), String> {
    tokio::time::sleep(Duration::from_millis(250)).await;
    let deadline = std::time::Instant::now() + Duration::from_secs(8);
    loop {
        let route_active = state.app.proxy_route.read().await.is_some();
        let health_error = read_unpoison(&state.app.proxy_health_error).clone();
        if want_active {
            if route_active && health_error.is_none() {
                return Ok(());
            }
            if let Some(error) = health_error {
                return Err(error);
            }
        } else if !route_active {
            return Ok(());
        }
        if std::time::Instant::now() >= deadline {
            return Err("route is still applying; check status in a few seconds".to_owned());
        }
        tokio::time::sleep(Duration::from_millis(150)).await;
    }
}

async fn local_proxy_activate(State(state): State<WebState>, Path(id): Path<String>) -> Response {
    let revision = {
        let mut db = state.app.db.write().await;
        if db.local_proxy.find_profile(&id).is_none() {
            return (StatusCode::NOT_FOUND, "Profile not found").into_response();
        }
        db.local_proxy.active_profile_id = id.clone();
        state.app.db_persistence.submit(db.clone())
    };
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    log_event(
        &state.app,
        "INFO",
        "PROXY",
        "Local SOCKS5 settings saved; applying TPROXY route",
    );
    state.app.proxy_trigger.notify_one();
    match wait_proxy_route_applied(&state, true).await {
        Ok(()) => Json(serde_json::json!({ "activated": true })).into_response(),
        Err(error) => (StatusCode::BAD_GATEWAY, error).into_response(),
    }
}

async fn local_proxy_deactivate(State(state): State<WebState>) -> Response {
    let revision = {
        let mut db = state.app.db.write().await;
        db.local_proxy.active_profile_id.clear();
        state.app.db_persistence.submit(db.clone())
    };
    if let Err(response) = wait_for_persistence(&state, revision).await {
        return response;
    }
    log_event(
        &state.app,
        "INFO",
        "PROXY",
        "Local SOCKS5 routing disabled; restoring direct route",
    );
    state.app.proxy_trigger.notify_one();
    match wait_proxy_route_applied(&state, false).await {
        Ok(()) => Json(serde_json::json!({ "deactivated": true })).into_response(),
        Err(error) => (StatusCode::BAD_GATEWAY, error).into_response(),
    }
}

async fn logs_download(State(state): State<WebState>) -> impl IntoResponse {
    let path = state.app.log_file_path.clone();
    if let Ok(file) = tokio::fs::File::open(&path).await {
        let body = axum::body::Body::from_stream(tokio_util::io::ReaderStream::new(file));
        let headers = [
            (
                axum::http::header::CONTENT_TYPE,
                "text/plain; charset=utf-8",
            ),
            (
                axum::http::header::CONTENT_DISPOSITION,
                "attachment; filename=\"csqtt.log\"",
            ),
        ];
        (headers, body).into_response()
    } else {
        (axum::http::StatusCode::NOT_FOUND, "Log file not found").into_response()
    }
}

async fn security_headers(mut request: Request<Body>, next: Next) -> Response {
    let controller = request
        .extensions()
        .get::<Arc<StealthAbortController>>()
        .cloned();
    let uri = request.uri().clone();
    let path = uri.path();
    if path.contains("//") {
        let new_path = collapse_consecutive_slashes(path);
        let new_uri_str = if let Some(query) = uri.query() {
            format!("{}?{}", new_path, query)
        } else {
            new_path
        };
        if let Ok(new_uri) = new_uri_str.parse() {
            *request.uri_mut() = new_uri;
        }
    }
    let mut response = next.run(request).await;
    if response.headers().contains_key(STEALTH_ABORT_HEADER) {
        if let Some(controller) = controller {
            controller.abort();
        }
        return response;
    }
    let h = response.headers_mut();
    if !h.contains_key(header::CACHE_CONTROL) {
        h.insert(
            header::CACHE_CONTROL,
            header::HeaderValue::from_static("no-store"),
        );
    }
    h.insert(
        header::X_CONTENT_TYPE_OPTIONS,
        header::HeaderValue::from_static("nosniff"),
    );
    h.insert(
        header::X_FRAME_OPTIONS,
        header::HeaderValue::from_static("DENY"),
    );
    h.insert(
        header::REFERRER_POLICY,
        header::HeaderValue::from_static("no-referrer"),
    );
    h.insert(
        header::CONTENT_SECURITY_POLICY,
        header::HeaderValue::from_static(
            "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; font-src 'self'; connect-src 'self'; frame-ancestors 'none'",
        ),
    );
    h.insert(
        header::HeaderName::from_static("strict-transport-security"),
        header::HeaderValue::from_static("max-age=15552000"),
    );
    response
}

pub async fn run(
    app: Arc<App>,
    tls_config: axum_server::tls_rustls::RustlsConfig,
) -> anyhow::Result<()> {
    let router = web_router(&app);
    tokio::spawn(web_session_janitor(app.clone()));
    tokio::spawn(web_slowloris_watchdog());
    let bind = SocketAddr::new(app.web_bind, app.web_port);
    println!("[WEB] HTTP/HTTPS listening on {bind}");
    let acceptor = DualAcceptor::new(tls_config, app.clone());
    axum_server::Server::bind(bind)
        .acceptor(acceptor)
        .serve(router.into_make_service_with_connect_info::<SocketAddr>())
        .await?;
    Ok(())
}

/// What the web port answers. With a secret path, nothing but the pages under it and the links' own addresses
/// (`/<uuid>/…`); anything else, the root's `/favicon.ico` and `/manifest.webmanifest` included, is an RST (card
/// p3-panel-no-fingerprint, O1 of the DPI audit: they named the product and the manifest gave the path away).
fn web_router(app: &Arc<App>) -> Router {
    let state = WebState { app: app.clone() };
    let protected = Router::new()
        .route("/api/stats", get(stats))
        .route("/api/memory/trim", post(memory_trim))
        .route("/api/settings", get(settings_get).post(settings_post))
        .route("/api/settings/link-title-preview", post(link_title_preview))
        .route("/api/settings/net-dns-look", post(net_dns_look))
        .route("/api/vk-account", get(vk_account_get).post(vk_account_post).delete(vk_account_delete))
        .route("/api/dion-account", get(dion_account_get).post(dion_account_post).delete(dion_account_delete))
        .route("/api/call-links", post(call_link_make).delete(call_link_remove))
        .route("/api/call-links/check", post(call_links_check))
        .route("/api/clients", get(clients_get).post(clients_create))
        .route(
            "/api/clients/{password}",
            get(client_get).post(client_update).delete(client_delete),
        )
        .route("/api/clients/{password}/toggle", post(client_toggle))
        .route("/api/clients/{password}/unbind", post(client_unbind))
        .route(
            "/api/clients/{password}/reset-traffic",
            post(client_reset_traffic),
        )
        .route("/api/clients/{password}/extend", post(client_extend))
        .route("/api/clients/{password}/new-password", post(client_new_password))
        .route(
            "/api/clients/{password}/sub-link/regenerate",
            post(client_sub_link_regenerate),
        )
        .route("/api/groups", get(groups_get).post(groups_create))
        .route("/api/groups/{id}", put(groups_update).delete(groups_delete))
        .route("/api/notices", get(notices_get).post(notices_create))
        .route("/api/notices/{id}", put(notices_update).delete(notices_delete))
        .route(
            "/api/groups/{id}/admin-link",
            post(group_admin_link_post).delete(group_admin_link_delete),
        )
        .route(
            "/api/groups/{id}/admin-link/regenerate",
            post(group_admin_link_regenerate),
        )
        .route(
            "/api/groups/{id}/sub-link/regenerate",
            post(group_sub_link_regenerate),
        )
        .route(
            "/api/routing-rules",
            get(routing_rules_get).post(routing_rules_create_route).layer(DefaultBodyLimit::max(RULE_BODY_LIMIT_BYTES)),
        )
        .route(
            "/api/routing-rules/{id}",
            put(routing_rules_update_route).delete(routing_rules_delete).layer(DefaultBodyLimit::max(RULE_BODY_LIMIT_BYTES)),
        )
        .route("/api/template-domains", get(template_domains_get))
        .route("/api/template-apps", get(template_apps_get))
        .route("/api/logs", get(logs_get))
        .route("/api/third-party", get(third_party_get))
        .route("/api/logs/toggle", post(logs_toggle))
        .route("/api/logs/clear", post(logs_clear))
        .route("/api/logs/download", get(logs_download))
        .route(
            "/api/local-proxy",
            get(local_proxy_get).post(local_proxy_create),
        )
        .route(
            "/api/local-proxy/profiles/{id}",
            put(local_proxy_update).delete(local_proxy_delete),
        )
        .route("/api/local-proxy/activate/{id}", post(local_proxy_activate))
        .route("/api/local-proxy/deactivate", post(local_proxy_deactivate))
        .route("/api/logout", post(logout))
        .route("/api/logout_all", post(logout_all))
        .route("/api/links", get(api_links_get))
        .route("/api/links/batch-vk", post(api_links_batch_vk))
        .route("/api/clients/{password}/vk", put(api_client_vk_update))
        .route("/api/settings/dns", post(api_settings_dns))
        .route(
            "/api/settings/restart-interval",
            post(api_settings_restart_interval),
        )
        .route(
            "/api/settings/master-password",
            post(api_settings_master_password),
        )
        .route("/api/clients/batch-toggle", post(api_clients_batch_toggle))
        .route("/api/clients/batch-extend", post(api_clients_batch_extend))
        .route(
            "/api/clients/batch-reset-traffic",
            post(api_clients_batch_reset_traffic),
        )
        .route("/api/clients/batch-delete", post(api_clients_batch_delete))
        .route("/api/clients/expired-seen", post(api_clients_expired_seen))
        .route("/api/clients/batch-group", post(api_clients_batch_group))
        .route("/api/groups/{id}/clients", get(group_clients_get))
        .route("/api/diagnostics/dpi", get(api_diagnostics_dpi))
        .route("/api/export", get(api_export_get))
        .route("/api/import", post(api_import_route).layer(DefaultBodyLimit::max(IMPORT_BODY_LIMIT_BYTES)))
        .route("/api/backup", get(backup::backup_get).post(backup::backup_post))
        .route("/api/restore/check", post(backup::restore_check).layer(DefaultBodyLimit::max(backup::BODY_LIMIT_BYTES)))
        .route("/api/restore/apply", post(backup::restore_apply).layer(DefaultBodyLimit::max(backup::BODY_LIMIT_BYTES)))
        .route("/api/restore/add", post(backup::restore_add).layer(DefaultBodyLimit::max(backup::BODY_LIMIT_BYTES)))
        .route("/api/reboot", post(reboot))
        .route_layer(middleware::from_fn_with_state(
            state.clone(),
            auth_middleware,
        ));

    // the panel's page is at `/` or at `/<secret>/`, never `/<secret>` (its files are linked relative to it)
    let panel_routes = Router::new()
        .route("/manifest.webmanifest", get(pwa_manifest))
        .route("/sw.js", get(pwa_service_worker))
        .route("/pwa-icon.svg", get(pwa_icon))
        .route("/pwa-icon-192.png", get(pwa_icon_192))
        .route("/pwa-icon-512.png", get(pwa_icon_512))
        .route("/qrcode.min.js", get(qrcode_js))
        .route("/favicon.ico", get(favicon))
        .route("/api/login", post(login))
        .merge(protected);

    let mut router = Router::new();
    let secret = app.web_secret_path.trim().trim_matches('/');
    if secret.is_empty() {
        router = router.route("/", get(panel_root)).merge(panel_routes);
    } else {
        let prefix = format!("/{}", secret);
        let trailing_prefix = format!("{}/", prefix);
        router = router
            .route("/", get(root_with_secret))
            .route(&prefix, get(secret_without_slash))
            .route(&trailing_prefix, get(panel_root))
            .nest(&prefix, panel_routes);
    }

    router
        .route("/{uuid}/admin", get(group_admin_page))
        .route("/{uuid}/admin/", get(group_admin_page))
        .route("/{uuid}/api/data", get(group_admin_data_get))
        .route("/api/group-admin/{uuid}/data", get(group_admin_data_get))
        .route("/{uuid}/api/settings", post(group_admin_settings_post))
        .route(
            "/api/group-admin/{uuid}/settings",
            post(group_admin_settings_post),
        )
        .route("/{uuid}/api/clients", post(group_admin_client_create))
        .route(
            "/api/group-admin/{uuid}/clients",
            post(group_admin_client_create),
        )
        .route(
            "/{uuid}/api/clients/{password}",
            put(group_admin_client_update).delete(group_admin_client_delete),
        )
        .route(
            "/api/group-admin/{uuid}/clients/{password}",
            put(group_admin_client_update).delete(group_admin_client_delete),
        )
        .route(
            "/{uuid}/api/clients/{password}/toggle",
            post(group_admin_client_toggle),
        )
        .route(
            "/api/group-admin/{uuid}/clients/{password}/toggle",
            post(group_admin_client_toggle),
        )
        .route(
            "/{uuid}/api/clients/{password}/reset-traffic",
            post(group_admin_client_reset_traffic),
        )
        .route(
            "/api/group-admin/{uuid}/clients/{password}/reset-traffic",
            post(group_admin_client_reset_traffic),
        )
        .route(
            "/{uuid}/api/clients/{password}/extend",
            post(group_admin_client_extend),
        )
        .route(
            "/api/group-admin/{uuid}/clients/{password}/extend",
            post(group_admin_client_extend),
        )
        .route(
            "/{uuid}/api/clients/{password}/unbind",
            post(group_admin_client_unbind),
        )
        .route(
            "/api/group-admin/{uuid}/clients/{password}/unbind",
            post(group_admin_client_unbind),
        )
        .route("/{uuid}/sub", get(client_sub_page))
        .route("/{uuid}/sub/", get(client_sub_page))
        .route("/{uuid}/json", get(universal_sub_json))
        .route("/{uuid}/json/", get(universal_sub_json))
        .route("/{uuid}/sub.json", get(client_sub_json))
        .route("/api/sub/{uuid}", get(client_sub_json))
        .route("/api/sub/{uuid}/", get(client_sub_json))
        .route("/{uuid}/sub-group", get(group_sub_page))
        .route("/{uuid}/sub-group/", get(group_sub_page))
        .route("/{uuid}/sub-group.json", get(group_sub_json))
        .route("/api/sub-group/{uuid}", get(group_sub_json))
        .route("/api/sub-group/{uuid}/", get(group_sub_json))
        .fallback(fallback_reject)
        // a known path asked with another method: the RST too, never axum's own 405 (a `POST /` answered with one)
        .method_not_allowed_fallback(fallback_reject)
        .layer(DefaultBodyLimit::max(WEB_BODY_LIMIT_BYTES))
        .layer(middleware::from_fn(security_headers))
        .with_state(state)
}

const PWA_MANIFEST: &str = r##"{
  "name": "Панель управления",
  "short_name": "Панель",
  "description": "Панель управления сервером",
  "lang": "ru",
  "start_url": "./",
  "scope": "./",
  "display": "standalone",
  "display_override": ["window-controls-overlay", "standalone"],
  "prefer_related_applications": false,
  "background_color": "#0a0a0c",
  "theme_color": "#0a0a0c",
  "icons": [
    {
      "src": "pwa-icon-192.png",
      "sizes": "192x192",
      "type": "image/png",
      "purpose": "any maskable"
    },
    {
      "src": "pwa-icon-512.png",
      "sizes": "512x512",
      "type": "image/png",
      "purpose": "any maskable"
    },
    {
      "src": "pwa-icon.svg",
      "sizes": "any",
      "type": "image/svg+xml",
      "purpose": "any maskable"
    }
  ]
}"##;

const PWA_ICON_SVG: &str = r##"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 512 512"><rect width="512" height="512" rx="122" fill="#0a0a0c"/><defs><linearGradient id="c" x1="128" y1="152" x2="390" y2="360" gradientUnits="userSpaceOnUse"><stop stop-color="#55adff"/><stop offset="1" stop-color="#0875f5"/></linearGradient></defs><path fill="url(#c)" d="M374 151a148 148 0 1 0 0 210l-44-37a91 91 0 1 1 0-136z"/></svg>"##;

static PWA_ICON_192_PNG: LazyLock<Vec<u8>> = LazyLock::new(|| {
    base64::engine::general_purpose::STANDARD
        .decode("iVBORw0KGgoAAAANSUhEUgAAAMAAAADACAYAAABS3GwHAAAHzUlEQVR42u2d13MTRxyA9RjAyE0YMJaMjXCjkwqpkxDsCS3tKcNMekKfkEmAdCyUgGlppCd/Cbbgn8JYxjOb/Z3uZE0gILD2tHv7PXzvtu777vakLanFi1sUgK+k+BCAAAAIAIAAAAgAgAAACACAAAAIAIAAAAgAgAAACACAAAAIAIAAAAgAgAAACACAAAAIAIAAAAgAgAAACACAAAAIAIAAAAgAgAAACACAAAAIwA2WbRjjcyCAZNG1cUz1v1qssu33W+qJGh7/bZ7HhF9vqUdreOSXCiMfX1O5fcUqfLYEYLXwm05cV9v/nFPb/7gVsE14QPmFh6/Ms/XKrNr686zaosntPRPAZ08ATWONFn7zyevqSS18RBzyR2z+aZ4eHUPneoZSBGCY5fpOL9I/9ddcgA3ybxJ+nFUbQ3r28GQggAaTf62ong6lt1n+jT/Mqg0h+WMl1bGOpwIBLFT8v+eck19Y/30FQiCABxL/GRHfcfmFdcLlWdV/VEIYRWwCuPsYX8RPmvwjl8tV+o6UkJsA/iP+pjG15dT1xMs/fGmelbsKSE4AerjzerEqvi/yD12ssFo/DdpHGBZ5G8DWmru+b/ILg8KFMhH4FoAMeZ79Zw75tfwDIb2HeTfwIgDkv11+Ye35ssodIoJEByBDHuS/s/wReU0bQ6LkBYD89cmfnyirNRNEkKgAkP/+5A84N+N9BCnk91f+/hCfI0ghv9/yC31ndQTDowSA/H7KH+FjBCnkR36h+8AUTwC+50d+AkB+5CcAe0F+xvzeBmDzxLaBj0oqqxeuZ+vYyUFWb63afSYA+Qmg7qGPTfIPHi8F25ZkGrRTQ/fuQgDyE8AdsUX+Rkp/txhkHn+j5V+lx/vI72AANqzkyu2LfyuSDv0LrYTQKPkR3sEAmr2G14btCmUxi8zlR34PA4ju/nHLP6z37MxYthPbipcKyO9TANHdvxny2/qZyNOgXvkZ7zseQDPkzziy/2b2YAn5kxxAM3Zsyzi2+WxWD2+QP6EBbNZjf+S/Nz1hBMifoABk7I/89SMvurzsJiiA2u3JkR+8CwD5wdsA5FQW37/qBI8DiOsXXi4+WBeAHEQXh/wMfcDKAGT4Y1p+hj5gbQBxzOrk7g/WB5CkKc1AAHXRHw5/TC5m4e4PVgdgUv6h42wLDhYHYHoNL3d/sDsAw7s3cLHB+gBMyZ/by8svWByAjP9N7ttDAGB/AAY3reJCg90BvFI0ul0hFxqsDmD9J9eMyS9bFnKhweoATG5Um2X8Dy4EYGqX5h4CANsDMLlFOQGAMwGY2J+fAMCJAEwdTkEAYH0AJk9m6dlDAGB7AAaPJSIAsD4Ak2dyEQA4E4CJA+kIAJwIwNRpjHIQHRcarA5gRO/UYOoo0vwxpkKA5QH0vlw0eg4vFxqsD8DkIdRcaLA6ADmIzuQJ7HLsKBcbrF4SaUp+OXmdAMD6AEzJH8HFBrsDMCj/8KWy6ljH0UFgcQCycN2U/ELfEb4OBQcCMCG/MHRRPwVGeAqAxZvjmpRfWLmLl2FwIAAT8guDmnaeAmBrALKA3aT8gxfKqvcw7wJgaQCdegNbk/IPhPAUAGsPyTMtv7D2PL8LgKUByBpe0/ILuUMMhcDSg7JNyy/kNW0MhQjAxj9K5vCblj8/UVZrJoiAACz8o+RlOA75A87NOB9B65uTKq1B6IQEED0F4pC/P8TVCET+ti+mqywZ2InYSQhA1vLGJb/Qd1ZHMDzqtPytn1cgggQEIMQpf4QrEfyf/EKaCJIRgExhjlP+1cJ3M6r7wylrP5MWLXZ7jfh3kj/9WQUicDwAof9oKVb5e0MkglbLngbpF8brln+pcGpatezn5djpAOQpELf8Qu7bCpmxghV3/da3Ju9f/oj9V5Hd1QAEWczSDPmFbLFCZrTQFPHbRPwvpx9c/lM31JKTGiJwNwChmfILPcKZGdWxs6DSQ6PGhzoifoeI3wj5QxZLBGt5L3AyAFnN1Wz5VwXcDOh6b7KhMaR3jAeI9BENlV84cUMt0hCBgwEIq/Vcfhvk7y7Ms1IYv6ky7+qhig6i/cV7D5VaBkdV645CQOdX01XikH8REbgbgGCj/CsiTt9Uy2vo+maeZcLXOpQamiX/Q59WIAIHA5DFLMi/cPmrvHGVAFyNAPkXKD8RuBlAsI2KXtCC/A2Q3/MIUi7/8dmDJeRvhPwevxOkXP8HsgemkB/5/Q0gWEccRoD8yO9lAMH6AR0B8iO/twFEUSA/8nsbgCDTmJEf+b0NIFgtpefxIz9fd3obQBQB8iO/twFErPhgCvkZ8vgbgCCLWbz+hRf5/Q4gmG+v5+0vf3/KK/kXPXcayQng9hASLz9jfQK45wozvXglkbM6Ge4QwH1NrdYhOC8/4hPAQmnTSxmdXMyC+ATQSJbq9bqd70xaLT8vtwQQz1NBL1rveHvSCvkD6bnbE0DTdmcb3BlsW9Ie7tdjfOsSEZ47PQHYvEmtbGCVfn5cLdUsaMe2SHaEJ4Akwi7NBABAAAAEAEAAAAQAQAAABABAAAAEAEAAAAQAQAAABABAAAAEAEAAAAQAQAAABABAAAAEAEAAAAQAQAAABABAAAAEAEAAAAQAQAAABAAEwIcABABAAAAEAEAAAAQAQAAABACQWP4FTDjEgh+CERkAAAAASUVORK5CYII=")
        .unwrap_or_default()
});

static PWA_ICON_512_PNG: LazyLock<Vec<u8>> = LazyLock::new(|| {
    base64::engine::general_purpose::STANDARD
        .decode("iVBORw0KGgoAAAANSUhEUgAAAgAAAAIACAYAAAD0eNT6AAAW3UlEQVR42u3d6Xdc9X3H8Tws4EWyhbBlWbYsY1my8dYlbbqSEEsBg7P0UUOTNE0CYTvgpJBuKZbUJBBCNtLS7S+JPOafCtjY50zvb2auNJJGQsss997v68HrSc7JE1n2+3N/9zfDpx58cF8dAIjlU34IAGAAAAAGAABgAAAABgAAYAAAAAYAAGAAAAAGAABgAAAABgAAYAAAAAYAAGAAAAAGAABgAAAABgAAYAAAAAYAAGAAAAAGAABgAAAABgAAYAAAAAYAAGAAAAAGAABgAAAABgAAYAAAAAYAAGAAAAAGAABgAAAABgAAYAAAAAYAAGAAAAAGAABgAAAABgAAYAAAAAYAAGAAAAAGAAAYAACAAQAAGAAAgAEAABgAAIABAAAYAACAAQAAGAAAgAEAABgAAIABAAAYAACAAQAAGAAAgAEAABgAAIABAAAYAABgAPghAIABAAAYAACAAQAAGAAAgAEAABgAAIABAAAYAACAAQAAGAAAgAEAABgAAIABAAAYAACAAQAAGAAAgAEAAAYAAGAAAD00+aWljs5//3b90/95r6M/avcfG/1hy+z3btdPfnFpjRMtfvaAAQA9dOrLSysey6L+J+/fa/jjLXz6/Xt7jv8Gv7lX/4MtzNy4XZ+4vrTCnx0YAMA2jF6YXwn9Z/4ri/x6798rbPx/P3mvsyuZieuLDSPn5/1ZgwEAYt+M/f1G8NtVKf5X3vt4rV83TTyz2GAUgAEAlQ/+xdc/qH/mv++vChr/5PI606/VDAIwAKAa7+5T8P80C31O/DvHf8WvPq5fajnzaq1+PBsEfpfAAIBSPOW3B1/8dxf/TsazMXDY6QAYAFCU6E9l0f+zTaIv/t2J/8V2vzQGwACAQUb/f+43iX9f49/ugjEABgD02proi38h4r/e+NPuDIABAF1wOov+pTc+2Bh+8S9c/C/8YtXpV2rGABgAsLvw/3mn6It/4eP/2DqGABgAsKVHsnf76Wk/hV/8qxH/dulU4NA5dwXAAID28P9gNfziX734n09+3mQIgAFA9GP+r2TH/P97v0n8Q8R/vbFrXg+AAUDM8It/2Pifa2MIgAFApPCLv/gn764yBMAAoOrhF3/xXxf/prv12czYtQV/d8AAoMyX+y6ny33iL/47iH/u1MvpsuCcv0tgAFC28P9Fp/CLv/hvI/5rhsBLhgAYABReHn7xF/9uxH/2Z3frMy2T2RDwdwwMAAr4nj8Pv/iLf6/j3879ADAAKNhxv/iLf6/jnzuZXgvMei0ABgCFeOoXf/HvR/zPJu80HX3KaQAYAPT1qX99+MVf/Psd/3ZOAzAAoI+X/MRf/IsQ/2T6neZrAX9HMQCg20/9Fzs/9Yu/+Bch/u2GnQZgAECX3vX/9ZL4i38p4t/w07v1I0+6G4ABAHt66t/syF/8xb+o8c+deLHmNAADAHZ15P9/98Vf/EsZ/zNtjAAMANimK+mpX/zFvwLxz6XTAH+3MQBgi6d+8Rf/qsW/4e279YkXvBLAAICO8f/LFH7xF/8Kxv/RNkYABgC03fIXf/GPEP+cTwlgAOB9f3bkL/7iHyn+ufRKwL8BGACIv/iLf6D4n24xAjAACPm+X/zFP3L8G95qGnIvAAMA8Rd/8Y8VfyMAAwDxF3/xDxr/qRYjAAMA8Rd/8Q8WfyMAA4DKfsxP/MVf/LeO/9Rbd+pTP7lTH/2CjwliAFCRm/7iL/7iv73458afv+XfEAwAxF/8xT9S/E+1GAEYAIi/+It/sPgbARgAiL/4i3/Q+BsBGACIv/iLf9D4J5OZY0YABgDiL/7iHyv+kz9uMgIwAPBRP/EX/2Dxz43O+4ggBgC+5Ef8xT9U/HNDM74sCAMA8Rd/8Q8V/5MtRgAGAOIv/uIfLP4NPzICMAAQf/EX/3DxNwAwABgI8Rd/8Rd/MACCftxP/MVf/Psf/7Hnbok/BgDiL/7iHy3+/h3CAGBgn/UXf/EXf/EHAyDYpT/xF3/xF38wAMRf/MVf/Hsc/4d98x8GAIN87y/+4i/+PucPBoD4i7/4i7/4gwFQ5aN/8Rd/8Rd/MADEX/zFX/x7GH+X/TAAGLjL6ehf/EsX/zOv1urjzyyucfj8/I7//NP/Z/zpxYZjybXF+ulXauIv/mAAVP3z/uJf7Pin0B/P4p4M6vdkLBsFyVQ2DMRf/DEAqMLRv/gXLv6Djv3ORsGC+O8g/j7mhwFAIYh/MeI//VqtPpEFf2QXx/dFcejcXGMMnHq5Jv6bxN9lPwwACv3eX/z7E/88+lX9/UpjYPKlmviLPwYAhTr6vzAv/gOIf9Wjv50xIP5gAFCwo3/x7138y368383XBEefWggT/7HnXfbDAKBIt/6/siT+fYp/xKf97WofAuIPBgADOPoX/+7G/+yNmvDvwJFsCJzMXg+IPxgA9PHin/h3L/4p/I75d294dq45BEoefx/zwwCg8Ef/4t+9+E9c98TftROBJxdKG3+X/TAAKPzFP/HvTvyFv7dDQPzBAKCLR//iv/f4p+N+v1f9ceLFmviDAcBeL/6J/97j7z3/YO4HFDH+LvthAFCKp3/x31v8J64v+X0qwGsB8QcDgB08/Yv/3uLvqb+YpwHiDwYAWzz9i//u4z9z47bfo4KaeKE2kPj7mB8GgB9CKT72J/67j7+n/uIbyk4D+hl/l/3AACgF8d9d/NNTv/iXawRMfLcm/mAAsOnTv/hvK/5+f8rpeDYCxB8MAE//4r/j+LvlX36j2acEuhl/l/3AACj307/4f2L8HflX65WA+IMB4Olf/MU/8AgQfzAAYj79i7/4Bx8B4g8GQLynf/EXfzqOgK3i77IfGACl/dY/8Rd/Nh8B4g8GQCVdSt/6J/7iT8cRIP5gAFT36V/8xZ/NR0AW+fXhP5a97xd/MADK/fT/xgfiL/7sYAQcc9kPDIBKXP4Tf/Fn2yNA/MEAqMZH/768JP7iD2AARHz6F39H/wAGQLWNZt/8J/4b+d0AMADiHP+Lv6N/AAMg2PG/+Pu8P4ABEOz4X/wbrjj6BzAAwhz/i/9K/B39AxgAMY7/xX8l/mdv1PxOABgAMY7/xb8Z/yvvfex3AsAAiOFUdvwv/s34T1xf9DsBYADEIP7N+Hv6BzAAwg+AiPH39A9gAIQ+/o8Yfxf/AAyAUC6+/kH4+Cc+9gdgAIQ9/o8af0//AAZA2I//RY1/493/M979AxgAAd//R47/lV+7+Q9gAAR8/x89/p7+AQyAcKLH39M/gAEQ8v1/9Ph7+gcwAEK+/48c/8RH/wAMgJgDIHD8p1/z0T8AAyDi+//A8b/s+B/AAIg7AOLG/7LLfwAGQNgLgIHj7/gfwAAI/P4/Zvwd/wMYAOEHQMT4O/4HMABCv/+PGn/H/wAGQFhR4+/4H8AAMAACxv+yL/8BMAAiv/+PGv/Lv/L+H8AAiD4AAsb/uON/AAMg9AAIGP9LBgCAARDZY9+/HTL+lxz/AxgAoS8ABo2/AQBgAIQfABHjf+ZVn/8HMAACixh/7/8BDAADIGD8DQAAAyC0yS8thYy/9/8ABoABEDD+BgCAAWAABIz/RQMAwAAwAOLF3ycAAAwAAyBY/JNxFwABDIDoAyBa/A0AAAMgvPPZ1wBHi//FXxoAAAZAcBHjbwAAGAAGQMD4J4fPz/vzBzAADIBI8U/82QMYAAZAsPhfMAAADAADIF78DQAAA8AACBh/AwDAAAgvYvwNAAADwAAIGH8DAMAAMAACxv/CLwwAAAMg+gAIGH8DAMAAMAACxt8AADAADICA8X/MAAAwAAyAePE3AAAMAAMgYPwNAAADILyI8U/8x4AADAADIFj8k/Gn/eeAAQyAwGa/dztc/A0AAAMgvJNfXAoX/+SYAQBgABgAseJ/Pg2AawYAgAEQfQAEi//5n39cP/1KzZ8/gAEQewBEi3/Onz+AARDWiS0GQJXjbwAAGAAGQMD4GwAABkB4EeOfjLkICGAAGACx4n/OAAAwAAyAePFPpnwSAMAAiD4AosW/4V33AAAMgMBmbtwOGX8DAMAACG3i+lLI+CfuAQAYAAZAsPg3B8CC3wEAA8AAiBT/c+/erc9m/A4AGABhRY1/cujcnN8BAAMg7gCIGP/EawAAAyCsqPFPTr3s+wAADICw9wAWQ8Z/1j0AAAPAAIgZ/9mfeQ0AYAAENXJ+Pmz8ZzKTL3kNAGAARL0HEDT+Ob8DAAZA6AEQMf4zXgMAGABh7wE8sxg2/l4DABgABkDA+Od8KRCAARDyImDk+J/NHH3KawAAAyCgyPE/+06T3wMAAyCc6ddqoeOfOAUAMABi3gMIHH+nAAAGQNh7ANHjnxxxCgBgAEQTPf7TmZM+EghgAERz5tVa6Pjnhmd9JBDAAAjkeHYPIHr8nQIAGAChXwNEjX/DT7O7AE+6CwBgAAQbANHjn/P7AGAAhDGevQYQ/7v1M04BAAyASA5nHwcU/1V+JwAMgDDEf9WJF10IBDAAIr0GEP8VPhYIYADEeQ0g/k1v360/+rZXAQAGQBDivxr/xIVAAAMgzGsA8V/LqwAAAyDEawDx38jvBoABEOM1gPivMfGCTwUAGABVfw3w9KL4tzndMuRVAIABUPlTAPFfE/+Gt4wAAAOg4k6/UhP/dfFPJr7rVQCAAVDx1wDivzb+ueNGAIABUGXivzH+Uy2jvh8AwACIcAog/qvxz7kPAGAAVPoUQPw3xn/qrTv1qZ/cMQJYse/M1frBry/7WYABUJ3LgOLfOf45I4AU/+F//rA+lDlgBIABUAWHzs2L/xbxP9ViBIj/UJs0AtL/7ucDBkClTgHEf238jQDxH9qEEQAGQGVOAcS/c/yNAPHf4J8+rB/MPGQEgAFQZuL/yfFPJtMImDECxL8Z/4NGABgAZTd2bVH8txH/yR83GQHiv96Br7kcCAZASYn/9uJvBIj/ZvYbAWAAlPYUQPy3FX8jQPw3nAC0GAFgAJTzFED8tx3/ky0Pz/va4LI78NmbXYl/wz9mI+BvjQAwAEp5CiD+241/w4/u1Meeu+X3p6TSt/t1M/7tXA4EA6BUxH9n8c+lEeCVQPm+2rdX8W+cBBgBYACU6xRgQfx3GP/cicxBI6A07/t7Hf/9RgAYAGVz6uWa+O8i/jmvBIp/5N+v+Df8IPvWwMdv+vljALCvBN8OOCf+u4x/O6cBxXzq73f8c/uedTkQA4AynAK8VBP/PcT/xL/fqU9kRnxKYPC3/D93c/DxzxkBGACU4RRA/PcW/3ZOAwb01P8vHxYn/kYABgBlMdnhFED8dx7/3NHvuBvQt3f931guZvwbftfwoMuBGAAUmfh3J/7J8WQpey0w57VAT4/7U/gLHv+HkjeyEfCoEYABQIE/Fij+3Yt/O0OgR+EvSfxzRgAGAIV1MnsVIP7djX/uSPZa4MBZ9wP29IU++XF/CeO/MgL+6k1/nhgAFPBC4Oyc+Pcg/uNt0hA47ERgR0/8G8Jf0vg3BkDy7G/92WIAUDxHn1oQ/x7Ff8Vi0+GrhsBW4T+0PvpViH/uq0YABgAFJP69j39yrOVQNgS8Hmge8+fhr3T8X28xAjAAKOKrAPHvT/yPLX604pFvLzfGQMSn/aHsmD8Pf4j4t3M5EAOAol0IFP/+xb9h4aP6WMvot6o9Bg48sTH6EeP/QIsRgAFAoYj/YOK/Xj4GyvyaYN/01Ub0h1P0//XDjuGPGn8jAAOAwhlOrwLEf6DxT462u/lRYwyU4XQgBT85nAU/J/6d478yAnxMEAOAojjy5IL4Fyj+7Y60jPx99jG5bBAMD3AUHHxiIdN8wm8PvvhvP/4P/MPv6r+X/I3LgRgAFMSJF2viX9D4r/HmqkcyI99crg99fmGN/bt4jbB/eq4+lAV+qBH5pkN/t1wf+eFHqzaJvvjvMP5GAAYARXsVIP7liv9mRpN/6+zhdj/caGQz4t/d+BsBGAAUdgSIv/iLf2/j38blQAwAivEqQPzFX/z7Fn8jAAOAwph4oSb+4i/+fYy/EYABQGFeBYi/+It/f+Ofe8DHBDEAKNIIEH/xF//ex9/lQAwACvP9AOIv/uLf5/gbARgAFOU+gPiLv/j3Of5GAAYAhRkB4i/+4t/f+LePAJcDMQAYFPEXf/EfQPx9QgADgEEbyi4Fir/4i/9g4m8EYAAw8BEg/uIv/oOJvwGAAUBBRoD4i7/4iz8GAPFGgPiLv/iLPwYA8Yx+YUH8xV/8+8A3A2IAUDjjz98Sf/EX/15/BNC/NRgAlGUEiL/4i7/4YwAQbASIv/iLv/hjABBsBIi/+Iu/+GMAENCxNALEX/zFX/wxADACxF/8xV/8MQCI8hHB+QXxF3/x91E/DABCflnQzJz4i7/4+5IfDADCjgDxF3/xF38MAIwA8Rd/8Rd/DACCjQDxF3/xF38MAAIae+6W+It/7Pi76Y8BgBEg/uIv/mAAEMpI9jFB8Rf/SPH3MT8MAGg5mN0LEH/xjxB/7/sxAKDDCDj6nVviL/7VjH868hd/DADYXD4CxF/8KxV/f7cxAGB7pwHiL/5ViL+nfgwA2OkIODtXP5KdBoi/+Jcy/o78MQBgj58SmFsQf/EvVfzd8scAgC45kJ0GiL/4lyH+nvoxAKAH0isB8Rf/QsbfRT8MAOjDaYD4i3+B4u+pHwMA+ujQ1QXxF/+Bxt+7fjAAGOBpwCPfXhZ/8e9v/N3wBwOAAp0GiL/49yH+nvrBAKCARr+1LP7i75IfGABEfS3QPgTEX/wd94MBQLAh8HA2BMRf/IUfDACC3g8Qf/H3nh8MAIIPAfEXf+EHA4CAhrMhIP7iL/xgABB5CIh/6PgLPxgABL8sOPLNZfGPEn+X+8AAgHb7OwwB8a9Q/IUfDAD4JEOfXxD/isTfMT8YALDzIfDEQv1wdiog/iWLf/a0L/xgAEDXxoD4Fzv+og8GAPTursD0XHMMiH8h4t+Ivnf7YADAIMaA+Pc3/qIPBgAUxr5sDBxsHwPi39X4iz4YAFCO7xd44mZ9+BvL4r/b+LvIBwYAlP904OrKIBD/TeL/1exz+p7ywQCASg+CM9kg+NzNhqjxb8Re8MEAAKNgdRRULv5iDwYAsMNPGnz25ooDX18ubvyf/e1q6L27BwMA6PHJQTYMOtn/teW9x//Z5fpDj9/MvNnw4OMCDxgAAGAA+CEAgAEAABgAAIABAAAYAACAAQAAGAAAgAEAABgAAIABAAAYAACAAQAAGAAAgAEAABgAAIABAAAYAACAAQAABgAAYAAAAAYAAGAAAAAGAABgAAAABgAAYAAAAAYAAGAAAAAGAABgAAAABgAAYAAAAAYAAGAAAAAGAABgAAAABgAAYAAAAAYAAGAAAAAGAAAYAACAAQAAGAAAgAEAABgAAIABAAAYAACAAQAAGAAAgAEAABgAAIABAAAYAACAAQAAGAAAgAEAABgAAGAAAAAGAABgAAAABgAAYAAAAAYAAGAAAAAGAABgAAAABgAAYAAAAAYAAGAAAAAGAABgAAAABgAAYAAAgAHgBwEABgAAYAAAAAYAAGAAAAAGAABgAAAABgAAYAAAAAYAAGAAAAAGAABgAAAABgAAYAAAAAYAAGAAAIAB4IcAAAYAAGAAAAAGAABgAAAABgAAYAAAAAYAAGAAAAAGAABgAAAABgAAYAAAAAYAAGAAAAAGAABgAAAABgAAGAAAQAz/Dxw3WBbFbYk0AAAAAElFTkSuQmCC")
        .unwrap_or_default()
});

// card p3-third-party: pwa6 — the QR script gained its licence line; a browser that installed the panel serves its cached copy
// cache-first until the name changes (the review's F8)
const PWA_SERVICE_WORKER: &str = r##"const CACHE_NAME = 'panel-shell-pwa6';
const base = self.location.pathname.replace(/\/sw\.js$/, '');
const SHELL_ASSETS = ['/manifest.webmanifest', '/pwa-icon.svg', '/pwa-icon-192.png', '/pwa-icon-512.png', '/qrcode.min.js'].map(p => (base ? base : '') + p);

self.addEventListener('install', event => {
  event.waitUntil((async () => {
    try {
      const cache = await caches.open(CACHE_NAME);
      // past the browser's HTTP cache: the QR script is sent «immutable» for a week, and a new cache name must take the new
      // copy (card p3-third-party, the verify's finding 7)
      await cache.addAll(SHELL_ASSETS.map(u => new Request(u, { cache: 'reload' })));
    } catch (_) {}
    await self.skipWaiting();
  })());
});

self.addEventListener('activate', event => {
  event.waitUntil((async () => {
    const names = await caches.keys();
    await Promise.all(names.filter(name => name !== CACHE_NAME).map(name => caches.delete(name)));
    await self.clients.claim();
  })());
});

self.addEventListener('fetch', event => {
  const request = event.request;
  if (request.method !== 'GET') return;
  const url = new URL(request.url);
  if (url.origin !== self.location.origin || url.pathname.startsWith('/api/') || url.pathname.includes('/api/')) return;

  if (SHELL_ASSETS.includes(url.pathname)) {
    event.respondWith(caches.match(request).then(cached => cached || fetch(request)));
  }
});
"##;

// qrcode-generator by Kazuhiko Arase (MIT), minified as amurcanov's 2.5.0 carried it; its first line names it and its licence
// wherever it goes, the panel's /qrcode.min.js and each link's own page (card p3-third-party; NOTICE)
const QRCODE_JS: &str = r##"/*! qrcode-generator · Copyright (c) 2009 Kazuhiko Arase · MIT License · https://github.com/kazuhikoarase/qrcode-generator */
var qrcode=function(){function i(t,r){function a(t,r){g=function(t){for(var r=new Array(t),e=0;e<t;e+=1){r[e]=new Array(t);for(var n=0;n<t;n+=1)r[e][n]=null}return r}(l=4*u+17),e(0,0),e(l-7,0),e(0,l-7),i(),o(),v(t,r),7<=u&&h(t),null==n&&(n=w(u,f,c)),d(n,r)}var u=t,f=y[r],g=null,l=0,n=null,c=[],s={},e=function(t,r){for(var e=-1;e<=7;e+=1)if(!(t+e<=-1||l<=t+e))for(var n=-1;n<=7;n+=1)r+n<=-1||l<=r+n||(g[t+e][r+n]=0<=e&&e<=6&&(0==n||6==n)||0<=n&&n<=6&&(0==e||6==e)||2<=e&&e<=4&&2<=n&&n<=4)},o=function(){for(var t=8;t<l-8;t+=1)null==g[t][6]&&(g[t][6]=t%2==0);for(var r=8;r<l-8;r+=1)null==g[6][r]&&(g[6][r]=r%2==0)},i=function(){for(var t=B.getPatternPosition(u),r=0;r<t.length;r+=1)for(var e=0;e<t.length;e+=1){var n=t[r],o=t[e];if(null==g[n][o])for(var i=-2;i<=2;i+=1)for(var a=-2;a<=2;a+=1)g[n+i][o+a]=-2==i||2==i||-2==a||2==a||0==i&&0==a}},h=function(t){for(var r=B.getBCHTypeNumber(u),e=0;e<18;e+=1){var n=!t&&1==(r>>e&1);g[Math.floor(e/3)][e%3+l-8-3]=n}for(e=0;e<18;e+=1){n=!t&&1==(r>>e&1);g[e%3+l-8-3][Math.floor(e/3)]=n}},v=function(t,r){for(var e=f<<3|r,n=B.getBCHTypeInfo(e),o=0;o<15;o+=1){var i=!t&&1==(n>>o&1);o<6?g[o][8]=i:o<8?g[o+1][8]=i:g[l-15+o][8]=i}for(o=0;o<15;o+=1){i=!t&&1==(n>>o&1);o<8?g[8][l-o-1]=i:o<9?g[8][15-o-1+1]=i:g[8][15-o-1]=i}g[l-8][8]=!t},d=function(t,r){for(var e=-1,n=l-1,o=7,i=0,a=B.getMaskFunction(r),u=l-1;0<u;u-=2)for(6==u&&(u-=1);;){for(var f=0;f<2;f+=1)if(null==g[n][u-f]){var c=!1;i<t.length&&(c=1==(t[i]>>>o&1)),a(n,u-f)&&(c=!c),g[n][u-f]=c,-1==(o-=1)&&(i+=1,o=7)}if((n+=e)<0||l<=n){n-=e,e=-e;break}}},w=function(t,r,e){for(var n=b.getRSBlocks(t,r),o=M(),i=0;i<e.length;i+=1){var a=e[i];o.put(a.getMode(),4),o.put(a.getLength(),B.getLengthInBits(a.getMode(),t)),a.write(o)}var u=0;for(i=0;i<n.length;i+=1)u+=n[i].dataCount;if(o.getLengthInBits()>8*u)throw"code length overflow. ("+o.getLengthInBits()+">"+8*u+")";for(o.getLengthInBits()+4<=8*u&&o.put(0,4);o.getLengthInBits()%8!=0;)o.putBit(!1);for(;!(o.getLengthInBits()>=8*u||(o.put(236,8),o.getLengthInBits()>=8*u));)o.put(17,8);return function(t,r){for(var e=0,n=0,o=0,i=new Array(r.length),a=new Array(r.length),u=0;u<r.length;u+=1){var f=r[u].dataCount,c=r[u].totalCount-f;n=Math.max(n,f),o=Math.max(o,c),i[u]=new Array(f);for(var g=0;g<i[u].length;g+=1)i[u][g]=255&t.getBuffer()[g+e];e+=f;var l=B.getErrorCorrectPolynomial(c),h=C(i[u],l.getLength()-1).mod(l);a[u]=new Array(l.getLength()-1);for(g=0;g<a[u].length;g+=1){var s=g+h.getLength()-a[u].length;a[u][g]=0<=s?h.getAt(s):0}}var v=0;for(g=0;g<r.length;g+=1)v+=r[g].totalCount;var d=new Array(v),w=0;for(g=0;g<n;g+=1)for(u=0;u<r.length;u+=1)g<i[u].length&&(d[w]=i[u][g],w+=1);for(g=0;g<o;g+=1)for(u=0;u<r.length;u+=1)g<a[u].length&&(d[w]=a[u][g],w+=1);return d}(o,n)};s.addData=function(t,r){var e=null;switch(r=r||"Byte"){case"Numeric":e=x(t);break;case"Alphanumeric":e=m(t);break;case"Byte":e=L(t);break;case"Kanji":e=D(t);break;default:throw"mode:"+r}c.push(e),n=null},s.isDark=function(t,r){if(t<0||l<=t||r<0||l<=r)throw t+","+r;return g[t][r]},s.getModuleCount=function(){return l},s.make=function(){if(u<1){for(var t=1;t<40;t++){for(var r=b.getRSBlocks(t,f),e=M(),n=0;n<c.length;n++){var o=c[n];e.put(o.getMode(),4),e.put(o.getLength(),B.getLengthInBits(o.getMode(),t)),o.write(e)}var i=0;for(n=0;n<r.length;n++)i+=r[n].dataCount;if(e.getLengthInBits()<=8*i)break}u=t}a(!1,function(){for(var t=0,r=0,e=0;e<8;e+=1){a(!0,e);var n=B.getLostPoint(s);(0==e||n<t)&&(t=n,r=e)}return r}())},s.createTableTag=function(t,r){t=t||2;var e="";e+='<table style="',e+=" border-width: 0px; border-style: none;",e+=" border-collapse: collapse;",e+=" padding: 0px; margin: "+(r=void 0===r?4*t:r)+"px;",e+='">',e+="<tbody>";for(var n=0;n<s.getModuleCount();n+=1){e+="<tr>";for(var o=0;o<s.getModuleCount();o+=1)e+='<td style="',e+=" border-width: 0px; border-style: none;",e+=" border-collapse: collapse;",e+=" padding: 0px; margin: 0px;",e+=" width: "+t+"px;",e+=" height: "+t+"px;",e+=" background-color: ",e+=s.isDark(n,o)?"#000000":"#ffffff",e+=";",e+='"/>';e+="</tr>"}return e+="</tbody>",e+="</table>"},s.createSvgTag=function(t,r,e,n){var o={};"object"==typeof t&&(t=(o=t).cellSize,r=o.margin,e=o.alt,n=o.title),t=t||2,r=void 0===r?4*t:r,(e="string"==typeof e?{text:e}:e||{}).text=e.text||null,e.id=e.text?e.id||"qrcode-description":null,(n="string"==typeof n?{text:n}:n||{}).text=n.text||null,n.id=n.text?n.id||"qrcode-title":null;var i,a,u,f,c=s.getModuleCount()*t+2*r,g="";for(f="l"+t+",0 0,"+t+" -"+t+",0 0,-"+t+"z ",g+='<svg version="1.1" xmlns="http://www.w3.org/2000/svg"',g+=o.scalable?"":' width="'+c+'px" height="'+c+'px"',g+=' viewBox="0 0 '+c+" "+c+'" ',g+=' preserveAspectRatio="xMinYMin meet"',g+=n.text||e.text?' role="img" aria-labelledby="'+p([n.id,e.id].join(" ").trim())+'"':"",g+=">",g+=n.text?'<title id="'+p(n.id)+'">'+p(n.text)+"</title>":"",g+=e.text?'<description id="'+p(e.id)+'">'+p(e.text)+"</description>":"",g+='<rect width="100%" height="100%" fill="white" cx="0" cy="0"/>',g+='<path d="',a=0;a<s.getModuleCount();a+=1)for(u=a*t+r,i=0;i<s.getModuleCount();i+=1)s.isDark(a,i)&&(g+="M"+(i*t+r)+","+u+f);return g+='" stroke="transparent" fill="black"/>',g+="</svg>"},s.createDataURL=function(o,t){o=o||2,t=void 0===t?4*o:t;var r=s.getModuleCount()*o+2*t,i=t,a=r-t;return I(r,r,function(t,r){if(i<=t&&t<a&&i<=r&&r<a){var e=Math.floor((t-i)/o),n=Math.floor((r-i)/o);return s.isDark(n,e)?0:1}return 1})},s.createImgTag=function(t,r,e){t=t||2,r=void 0===r?4*t:r;var n=s.getModuleCount()*t+2*r,o="";return o+="<img",o+=' src="',o+=s.createDataURL(t,r),o+='"',o+=' width="',o+=n,o+='"',o+=' height="',o+=n,o+='"',e&&(o+=' alt="',o+=p(e),o+='"'),o+="/>"};var p=function(t){for(var r="",e=0;e<t.length;e+=1){var n=t.charAt(e);switch(n){case"<":r+="&lt;";break;case">":r+="&gt;";break;case"&":r+="&amp;";break;case'"':r+="&quot;";break;default:r+=n}}return r};return s.createASCII=function(t,r){if((t=t||1)<2)return function(t){t=void 0===t?2:t;var r,e,n,o,i,a=1*s.getModuleCount()+2*t,u=t,f=a-t,c={"██":"█","█ ":"▀"," █":"▄","  ":" "},g={"██":"▀","█ ":"▀"," █":" ","  ":" "},l="";for(r=0;r<a;r+=2){for(n=Math.floor((r-u)/1),o=Math.floor((r+1-u)/1),e=0;e<a;e+=1)i="█",u<=e&&e<f&&u<=r&&r<f&&s.isDark(n,Math.floor((e-u)/1))&&(i=" "),u<=e&&e<f&&u<=r+1&&r+1<f&&s.isDark(o,Math.floor((e-u)/1))?i+=" ":i+="█",l+=t<1&&f<=r+1?g[i]:c[i];l+="\n"}return a%2&&0<t?l.substring(0,l.length-a-1)+Array(1+a).join("▀"):l.substring(0,l.length-1)}(r);t-=1,r=void 0===r?2*t:r;var e,n,o,i,a=s.getModuleCount()*t+2*r,u=r,f=a-r,c=Array(t+1).join("██"),g=Array(t+1).join("  "),l="",h="";for(e=0;e<a;e+=1){for(o=Math.floor((e-u)/t),h="",n=0;n<a;n+=1)i=1,u<=n&&n<f&&u<=e&&e<f&&s.isDark(o,Math.floor((n-u)/t))&&(i=0),h+=i?c:g;for(o=0;o<t;o+=1)l+=h+"\n"}return l.substring(0,l.length-1)},s.renderTo2dContext=function(t,r){r=r||2;for(var e=s.getModuleCount(),n=0;n<e;n++)for(var o=0;o<e;o++)t.fillStyle=s.isDark(n,o)?"black":"white",t.fillRect(n*r,o*r,r,r)},s}i.stringToBytes=(i.stringToBytesFuncs={default:function(t){for(var r=[],e=0;e<t.length;e+=1){var n=t.charCodeAt(e);r.push(255&n)}return r}}).default,i.createStringToBytes=function(u,f){var i=function(){function t(){var t=r.read();if(-1==t)throw"eof";return t}for(var r=S(u),e=0,n={};;){var o=r.read();if(-1==o)break;var i=t(),a=t()<<8|t();n[String.fromCharCode(o<<8|i)]=a,e+=1}if(e!=f)throw e+" != "+f;return n}(),a="?".charCodeAt(0);return function(t){for(var r=[],e=0;e<t.length;e+=1){var n=t.charCodeAt(e);if(n<128)r.push(n);else{var o=i[t.charAt(e)];"number"==typeof o?(255&o)==o?r.push(o):(r.push(o>>>8),r.push(255&o)):r.push(a)}}return r}};var r,t,a=1,u=2,o=4,f=8,y={L:1,M:0,Q:3,H:2},e=0,n=1,c=2,g=3,l=4,h=5,s=6,v=7,B=(r=[[],[6,18],[6,22],[6,26],[6,30],[6,34],[6,22,38],[6,24,42],[6,26,46],[6,28,50],[6,30,54],[6,32,58],[6,34,62],[6,26,46,66],[6,26,48,70],[6,26,50,74],[6,30,54,78],[6,30,56,82],[6,30,58,86],[6,34,62,90],[6,28,50,72,94],[6,26,50,74,98],[6,30,54,78,102],[6,28,54,80,106],[6,32,58,84,110],[6,30,58,86,114],[6,34,62,90,118],[6,26,50,74,98,122],[6,30,54,78,102,126],[6,26,52,78,104,130],[6,30,56,82,108,134],[6,34,60,86,112,138],[6,30,58,86,114,142],[6,34,62,90,118,146],[6,30,54,78,102,126,150],[6,24,50,76,102,128,154],[6,28,54,80,106,132,158],[6,32,58,84,110,136,162],[6,26,54,82,110,138,166],[6,30,58,86,114,142,170]],(t={}).getBCHTypeInfo=function(t){for(var r=t<<10;0<=d(r)-d(1335);)r^=1335<<d(r)-d(1335);return 21522^(t<<10|r)},t.getBCHTypeNumber=function(t){for(var r=t<<12;0<=d(r)-d(7973);)r^=7973<<d(r)-d(7973);return t<<12|r},t.getPatternPosition=function(t){return r[t-1]},t.getMaskFunction=function(t){switch(t){case e:return function(t,r){return(t+r)%2==0};case n:return function(t,r){return t%2==0};case c:return function(t,r){return r%3==0};case g:return function(t,r){return(t+r)%3==0};case l:return function(t,r){return(Math.floor(t/2)+Math.floor(r/3))%2==0};case h:return function(t,r){return t*r%2+t*r%3==0};case s:return function(t,r){return(t*r%2+t*r%3)%2==0};case v:return function(t,r){return(t*r%3+(t+r)%2)%2==0};default:throw"bad maskPattern:"+t}},t.getErrorCorrectPolynomial=function(t){for(var r=C([1],0),e=0;e<t;e+=1)r=r.multiply(C([1,w.gexp(e)],0));return r},t.getLengthInBits=function(t,r){if(1<=r&&r<10)switch(t){case a:return 10;case u:return 9;case o:case f:return 8;default:throw"mode:"+t}else if(r<27)switch(t){case a:return 12;case u:return 11;case o:return 16;case f:return 10;default:throw"mode:"+t}else{if(!(r<41))throw"type:"+r;switch(t){case a:return 14;case u:return 13;case o:return 16;case f:return 12;default:throw"mode:"+t}}},t.getLostPoint=function(t){for(var r=t.getModuleCount(),e=0,n=0;n<r;n+=1)for(var o=0;o<r;o+=1){for(var i=0,a=t.isDark(n,o),u=-1;u<=1;u+=1)if(!(n+u<0||r<=n+u))for(var f=-1;f<=1;f+=1)o+f<0||r<=o+f||0==u&&0==f||a==t.isDark(n+u,o+f)&&(i+=1);5<i&&(e+=3+i-5)}for(n=0;n<r-1;n+=1)for(o=0;o<r-1;o+=1){var c=0;t.isDark(n,o)&&(c+=1),t.isDark(n+1,o)&&(c+=1),t.isDark(n,o+1)&&(c+=1),t.isDark(n+1,o+1)&&(c+=1),0!=c&&4!=c||(e+=3)}for(n=0;n<r;n+=1)for(o=0;o<r-6;o+=1)t.isDark(n,o)&&!t.isDark(n,o+1)&&t.isDark(n,o+2)&&t.isDark(n,o+3)&&t.isDark(n,o+4)&&!t.isDark(n,o+5)&&t.isDark(n,o+6)&&(e+=40);for(o=0;o<r;o+=1)for(n=0;n<r-6;n+=1)t.isDark(n,o)&&!t.isDark(n+1,o)&&t.isDark(n+2,o)&&t.isDark(n+3,o)&&t.isDark(n+4,o)&&!t.isDark(n+5,o)&&t.isDark(n+6,o)&&(e+=40);var g=0;for(o=0;o<r;o+=1)for(n=0;n<r;n+=1)t.isDark(n,o)&&(g+=1);return e+=Math.abs(100*g/r/r-50)/5*10},t);function d(t){for(var r=0;0!=t;)r+=1,t>>>=1;return r}var w=function(){for(var r=new Array(256),e=new Array(256),t=0;t<8;t+=1)r[t]=1<<t;for(t=8;t<256;t+=1)r[t]=r[t-4]^r[t-5]^r[t-6]^r[t-8];for(t=0;t<255;t+=1)e[r[t]]=t;var n={glog:function(t){if(t<1)throw"glog("+t+")";return e[t]},gexp:function(t){for(;t<0;)t+=255;for(;256<=t;)t-=255;return r[t]}};return n}();function C(n,o){if(void 0===n.length)throw n.length+"/"+o;var r=function(){for(var t=0;t<n.length&&0==n[t];)t+=1;for(var r=new Array(n.length-t+o),e=0;e<n.length-t;e+=1)r[e]=n[e+t];return r}(),i={getAt:function(t){return r[t]},getLength:function(){return r.length},multiply:function(t){for(var r=new Array(i.getLength()+t.getLength()-1),e=0;e<i.getLength();e+=1)for(var n=0;n<t.getLength();n+=1)r[e+n]^=w.gexp(w.glog(i.getAt(e))+w.glog(t.getAt(n)));return C(r,0)},mod:function(t){if(i.getLength()-t.getLength()<0)return i;for(var r=w.glog(i.getAt(0))-w.glog(t.getAt(0)),e=new Array(i.getLength()),n=0;n<i.getLength();n+=1)e[n]=i.getAt(n);for(n=0;n<t.getLength();n+=1)e[n]^=w.gexp(w.glog(t.getAt(n))+r);return C(e,0).mod(t)}};return i}function p(){var e=[],o={writeByte:function(t){e.push(255&t)},writeShort:function(t){o.writeByte(t),o.writeByte(t>>>8)},writeBytes:function(t,r,e){r=r||0,e=e||t.length;for(var n=0;n<e;n+=1)o.writeByte(t[n+r])},writeString:function(t){for(var r=0;r<t.length;r+=1)o.writeByte(t.charCodeAt(r))},toByteArray:function(){return e},toString:function(){var t="";t+="[";for(var r=0;r<e.length;r+=1)0<r&&(t+=","),t+=e[r];return t+="]"}};return o}var k,A,b=(k=[[1,26,19],[1,26,16],[1,26,13],[1,26,9],[1,44,34],[1,44,28],[1,44,22],[1,44,16],[1,70,55],[1,70,44],[2,35,17],[2,35,13],[1,100,80],[2,50,32],[2,50,24],[4,25,9],[1,134,108],[2,67,43],[2,33,15,2,34,16],[2,33,11,2,34,12],[2,86,68],[4,43,27],[4,43,19],[4,43,15],[2,98,78],[4,49,31],[2,32,14,4,33,15],[4,39,13,1,40,14],[2,121,97],[2,60,38,2,61,39],[4,40,18,2,41,19],[4,40,14,2,41,15],[2,146,116],[3,58,36,2,59,37],[4,36,16,4,37,17],[4,36,12,4,37,13],[2,86,68,2,87,69],[4,69,43,1,70,44],[6,43,19,2,44,20],[6,43,15,2,44,16],[4,101,81],[1,80,50,4,81,51],[4,50,22,4,51,23],[3,36,12,8,37,13],[2,116,92,2,117,93],[6,58,36,2,59,37],[4,46,20,6,47,21],[7,42,14,4,43,15],[4,133,107],[8,59,37,1,60,38],[8,44,20,4,45,21],[12,33,11,4,34,12],[3,145,115,1,146,116],[4,64,40,5,65,41],[11,36,16,5,37,17],[11,36,12,5,37,13],[5,109,87,1,110,88],[5,65,41,5,66,42],[5,54,24,7,55,25],[11,36,12,7,37,13],[5,122,98,1,123,99],[7,73,45,3,74,46],[15,43,19,2,44,20],[3,45,15,13,46,16],[1,135,107,5,136,108],[10,74,46,1,75,47],[1,50,22,15,51,23],[2,42,14,17,43,15],[5,150,120,1,151,121],[9,69,43,4,70,44],[17,50,22,1,51,23],[2,42,14,19,43,15],[3,141,113,4,142,114],[3,70,44,11,71,45],[17,47,21,4,48,22],[9,39,13,16,40,14],[3,135,107,5,136,108],[3,67,41,13,68,42],[15,54,24,5,55,25],[15,43,15,10,44,16],[4,144,116,4,145,117],[17,68,42],[17,50,22,6,51,23],[19,46,16,6,47,17],[2,139,111,7,140,112],[17,74,46],[7,54,24,16,55,25],[34,37,13],[4,151,121,5,152,122],[4,75,47,14,76,48],[11,54,24,14,55,25],[16,45,15,14,46,16],[6,147,117,4,148,118],[6,73,45,14,74,46],[11,54,24,16,55,25],[30,46,16,2,47,17],[8,132,106,4,133,107],[8,75,47,13,76,48],[7,54,24,22,55,25],[22,45,15,13,46,16],[10,142,114,2,143,115],[19,74,46,4,75,47],[28,50,22,6,51,23],[33,46,16,4,47,17],[8,152,122,4,153,123],[22,73,45,3,74,46],[8,53,23,26,54,24],[12,45,15,28,46,16],[3,147,117,10,148,118],[3,73,45,23,74,46],[4,54,24,31,55,25],[11,45,15,31,46,16],[7,146,116,7,147,117],[21,73,45,7,74,46],[1,53,23,37,54,24],[19,45,15,26,46,16],[5,145,115,10,146,116],[19,75,47,10,76,48],[15,54,24,25,55,25],[23,45,15,25,46,16],[13,145,115,3,146,116],[2,74,46,29,75,47],[42,54,24,1,55,25],[23,45,15,28,46,16],[17,145,115],[10,74,46,23,75,47],[10,54,24,35,55,25],[19,45,15,35,46,16],[17,145,115,1,146,116],[14,74,46,21,75,47],[29,54,24,19,55,25],[11,45,15,46,46,16],[13,145,115,6,146,116],[14,74,46,23,75,47],[44,54,24,7,55,25],[59,46,16,1,47,17],[12,151,121,7,152,122],[12,75,47,26,76,48],[39,54,24,14,55,25],[22,45,15,41,46,16],[6,151,121,14,152,122],[6,75,47,34,76,48],[46,54,24,10,55,25],[2,45,15,64,46,16],[17,152,122,4,153,123],[29,74,46,14,75,47],[49,54,24,10,55,25],[24,45,15,46,46,16],[4,152,122,18,153,123],[13,74,46,32,75,47],[48,54,24,14,55,25],[42,45,15,32,46,16],[20,147,117,4,148,118],[40,75,47,7,76,48],[43,54,24,22,55,25],[10,45,15,67,46,16],[19,148,118,6,149,119],[18,75,47,31,76,48],[34,54,24,34,55,25],[20,45,15,61,46,16]],(A={}).getRSBlocks=function(t,r){var e=function(t,r){switch(r){case y.L:return k[4*(t-1)+0];case y.M:return k[4*(t-1)+1];case y.Q:return k[4*(t-1)+2];case y.H:return k[4*(t-1)+3];default:return}}(t,r);if(void 0===e)throw"bad rs block @ typeNumber:"+t+"/errorCorrectionLevel:"+r;for(var n,o,i=e.length/3,a=[],u=0;u<i;u+=1)for(var f=e[3*u+0],c=e[3*u+1],g=e[3*u+2],l=0;l<f;l+=1)a.push((n=g,o=void 0,(o={}).totalCount=c,o.dataCount=n,o));return a},A),M=function(){var e=[],n=0,o={getBuffer:function(){return e},getAt:function(t){var r=Math.floor(t/8);return 1==(e[r]>>>7-t%8&1)},put:function(t,r){for(var e=0;e<r;e+=1)o.putBit(1==(t>>>r-e-1&1))},getLengthInBits:function(){return n},putBit:function(t){var r=Math.floor(n/8);e.length<=r&&e.push(0),t&&(e[r]|=128>>>n%8),n+=1}};return o},x=function(t){var r=a,n=t,e={getMode:function(){return r},getLength:function(t){return n.length},write:function(t){for(var r=n,e=0;e+2<r.length;)t.put(o(r.substring(e,e+3)),10),e+=3;e<r.length&&(r.length-e==1?t.put(o(r.substring(e,e+1)),4):r.length-e==2&&t.put(o(r.substring(e,e+2)),7))}},o=function(t){for(var r=0,e=0;e<t.length;e+=1)r=10*r+i(t.charAt(e));return r},i=function(t){if("0"<=t&&t<="9")return t.charCodeAt(0)-"0".charCodeAt(0);throw"illegal char :"+t};return e},m=function(t){var r=u,n=t,e={getMode:function(){return r},getLength:function(t){return n.length},write:function(t){for(var r=n,e=0;e+1<r.length;)t.put(45*o(r.charAt(e))+o(r.charAt(e+1)),11),e+=2;e<r.length&&t.put(o(r.charAt(e)),6)}},o=function(t){if("0"<=t&&t<="9")return t.charCodeAt(0)-"0".charCodeAt(0);if("A"<=t&&t<="Z")return t.charCodeAt(0)-"A".charCodeAt(0)+10;switch(t){case" ":return 36;case"$":return 37;case"%":return 38;case"*":return 39;case"+":return 40;case"-":return 41;case".":return 42;case"/":return 43;case":":return 44;default:throw"illegal char :"+t}};return e},L=function(t){var r=o,e=i.stringToBytes(t),n={getMode:function(){return r},getLength:function(t){return e.length},write:function(t){for(var r=0;r<e.length;r+=1)t.put(e[r],8)}};return n},D=function(t){var r=f,e=i.stringToBytesFuncs.SJIS;if(!e)throw"sjis not supported.";!function(){var t=e("友");if(2!=t.length||38726!=(t[0]<<8|t[1]))throw"sjis not supported."}();var o=e(t),n={getMode:function(){return r},getLength:function(t){return~~(o.length/2)},write:function(t){for(var r=o,e=0;e+1<r.length;){var n=(255&r[e])<<8|255&r[e+1];if(33088<=n&&n<=40956)n-=33088;else{if(!(57408<=n&&n<=60351))throw"illegal char at "+(e+1)+"/"+n;n-=49472}n=192*(n>>>8&255)+(255&n),t.put(n,13),e+=2}if(e<r.length)throw"illegal char at "+(e+1)}};return n},S=function(t){var e=t,n=0,o=0,i=0,r={read:function(){for(;i<8;){if(n>=e.length){if(0==i)return-1;throw"unexpected end of file./"+i}var t=e.charAt(n);if(n+=1,"="==t)return i=0,-1;t.match(/^\s$/)||(o=o<<6|a(t.charCodeAt(0)),i+=6)}var r=o>>>i-8&255;return i-=8,r}},a=function(t){if(65<=t&&t<=90)return t-65;if(97<=t&&t<=122)return t-97+26;if(48<=t&&t<=57)return t-48+52;if(43==t)return 62;if(47==t)return 63;throw"c:"+t};return r},I=function(t,r,e){for(var n=function(t,r){var n=t,o=r,l=new Array(t*r),e={setPixel:function(t,r,e){l[r*n+t]=e},write:function(t){t.writeString("GIF87a"),t.writeShort(n),t.writeShort(o),t.writeByte(128),t.writeByte(0),t.writeByte(0),t.writeByte(0),t.writeByte(0),t.writeByte(0),t.writeByte(255),t.writeByte(255),t.writeByte(255),t.writeString(","),t.writeShort(0),t.writeShort(0),t.writeShort(n),t.writeShort(o),t.writeByte(0);var r=i(2);t.writeByte(2);for(var e=0;255<r.length-e;)t.writeByte(255),t.writeBytes(r,e,255),e+=255;t.writeByte(r.length-e),t.writeBytes(r,e,r.length-e),t.writeByte(0),t.writeString(";")}},i=function(t){for(var r=1<<t,e=1+(1<<t),n=t+1,o=h(),i=0;i<r;i+=1)o.add(String.fromCharCode(i));o.add(String.fromCharCode(r)),o.add(String.fromCharCode(e));var a=p(),u=function(t){var e=t,n=0,o=0,r={write:function(t,r){if(t>>>r!=0)throw"length over";for(;8<=n+r;)e.writeByte(255&(t<<n|o)),r-=8-n,t>>>=8-n,n=o=0;o|=t<<n,n+=r},flush:function(){0<n&&e.writeByte(o)}};return r}(a);u.write(r,n);var f=0,c=String.fromCharCode(l[f]);for(f+=1;f<l.length;){var g=String.fromCharCode(l[f]);f+=1,o.contains(c+g)?c+=g:(u.write(o.indexOf(c),n),o.size()<4095&&(o.size()==1<<n&&(n+=1),o.add(c+g)),c=g)}return u.write(o.indexOf(c),n),u.write(e,n),u.flush(),a.toByteArray()},h=function(){var r={},e=0,n={add:function(t){if(n.contains(t))throw"dup key:"+t;r[t]=e,e+=1},size:function(){return e},indexOf:function(t){return r[t]},contains:function(t){return void 0!==r[t]}};return n};return e}(t,r),o=0;o<r;o+=1)for(var i=0;i<t;i+=1)n.setPixel(i,o,e(i,o));var a=p();n.write(a);for(var u=function(){function e(t){a+=String.fromCharCode(r(63&t))}var n=0,o=0,i=0,a="",t={},r=function(t){if(t<0);else{if(t<26)return 65+t;if(t<52)return t-26+97;if(t<62)return t-52+48;if(62==t)return 43;if(63==t)return 47}throw"n:"+t};return t.writeByte=function(t){for(n=n<<8|255&t,o+=8,i+=1;6<=o;)e(n>>>o-6),o-=6},t.flush=function(){if(0<o&&(e(n<<6-o),o=n=0),i%3!=0)for(var t=3-i%3,r=0;r<t;r+=1)a+="="},t.toString=function(){return a},t}(),f=a.toByteArray(),c=0;c<f.length;c+=1)u.writeByte(f[c]);return u.flush(),"data:image/gif;base64,"+u};return i}();qrcode.stringToBytesFuncs["UTF-8"]=function(t){return function(t){for(var r=[],e=0;e<t.length;e++){var n=t.charCodeAt(e);n<128?r.push(n):n<2048?r.push(192|n>>6,128|63&n):n<55296||57344<=n?r.push(224|n>>12,128|n>>6&63,128|63&n):(e++,n=65536+((1023&n)<<10|1023&t.charCodeAt(e)),r.push(240|n>>18,128|n>>12&63,128|n>>6&63,128|63&n))}return r}(t)},function(t){"function"==typeof define&&define.amd?define([],t):"object"==typeof exports&&(module.exports=t())}(function(){return qrcode});"##;

/// The panel, the group admin page and the login page share one stylesheet (web_panel.css) and the brand's drawings.
/// Each drawing is written once and put into its pages by concat!: every detector reads the version label out of the
/// binary (`the_version_label_is_the_panel_headers_alone`), and that label is the panel header's alone.
macro_rules! icon_sprite {
    () => {
        concat!(
            "<!-- The icons are Lucide's, https://lucide.dev. Their licence:\n\n",
            include_str!("../app/src/main/assets/licenses/Lucide-LICENSE.txt"),
            "-->",
            r##"<svg width="0" height="0" style="position: absolute" aria-hidden="true"><symbol id="i-activity" viewBox="0 0 24 24"><path d="M22 12h-4l-3 9L9 3l-3 9H2"></path></symbol><symbol id="i-users" viewBox="0 0 24 24"><path d="M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2"></path><circle cx="9" cy="7" r="4"></circle><path d="M22 21v-2a4 4 0 0 0-3-3.87"></path><path d="M16 3.13a4 4 0 0 1 0 7.75"></path></symbol><symbol id="i-phone" viewBox="0 0 24 24"><rect x="6" y="2" width="12" height="20" rx="2.5"></rect><path d="M11 18h2"></path></symbol><symbol id="i-user" viewBox="0 0 24 24"><path d="M19 21v-2a4 4 0 0 0-4-4H9a4 4 0 0 0-4 4v2"></path><circle cx="12" cy="7" r="4"></circle></symbol><symbol id="i-terminal" viewBox="0 0 24 24"><path d="m4 17 6-6-6-6"></path><path d="M12 19h8"></path></symbol><symbol id="i-settings" viewBox="0 0 24 24"><path d="M12.22 2h-.44a2 2 0 0 0-2 2v.18a2 2 0 0 1-1 1.73l-.43.25a2 2 0 0 1-2 0l-.15-.08a2 2 0 0 0-2.73.73l-.22.38a2 2 0 0 0 .73 2.73l.15.1a2 2 0 0 1 1 1.72v.51a2 2 0 0 1-1 1.74l-.15.09a2 2 0 0 0-.73 2.73l.22.38a2 2 0 0 0 2.73.73l.15-.08a2 2 0 0 1 2 0l.43.25a2 2 0 0 1 1 1.73V20a2 2 0 0 0 2 2h.44a2 2 0 0 0 2-2v-.18a2 2 0 0 1 1-1.73l.43-.25a2 2 0 0 1 2 0l.15.08a2 2 0 0 0 2.73-.73l.22-.39a2 2 0 0 0-.73-2.73l-.15-.08a2 2 0 0 1-1-1.74v-.5a2 2 0 0 1 1-1.74l.15-.09a2 2 0 0 0 .73-2.73l-.22-.38a2 2 0 0 0-2.73-.73l-.15.08a2 2 0 0 1-2 0l-.43-.25a2 2 0 0 1-1-1.73V4a2 2 0 0 0-2-2z"></path><circle cx="12" cy="12" r="3"></circle></symbol><symbol id="i-search" viewBox="0 0 24 24"><circle cx="11" cy="11" r="8"></circle><path d="m21 21-4.3-4.3"></path></symbol><symbol id="i-x" viewBox="0 0 24 24"><path d="M18 6 6 18"></path><path d="m6 6 12 12"></path></symbol><symbol id="i-plus" viewBox="0 0 24 24"><path d="M5 12h14"></path><path d="M12 5v14"></path></symbol><symbol id="i-link" viewBox="0 0 24 24"><path d="M10 13a5 5 0 0 0 7.54.54l3-3a5 5 0 0 0-7.07-7.07l-1.72 1.71"></path><path d="M14 11a5 5 0 0 0-7.54-.54l-3 3a5 5 0 0 0 7.07 7.07l1.71-1.71"></path></symbol><symbol id="i-list" viewBox="0 0 24 24"><path d="M3 6h18"></path><path d="M7 12h10"></path><path d="M10 18h4"></path></symbol><symbol id="i-qr" viewBox="0 0 24 24"><rect width="5" height="5" x="3" y="3" rx="1"></rect><rect width="5" height="5" x="16" y="3" rx="1"></rect><rect width="5" height="5" x="3" y="16" rx="1"></rect><path d="M21 16h-3a2 2 0 0 0-2 2v3"></path><path d="M21 21v.01"></path><path d="M12 7v3a2 2 0 0 1-2 2H7"></path><path d="M3 12h.01"></path><path d="M12 3h.01"></path><path d="M12 16v.01"></path><path d="M16 12h1"></path><path d="M21 12v.01"></path><path d="M12 21v-1"></path></symbol><symbol id="i-copy" viewBox="0 0 24 24"><rect width="14" height="14" x="8" y="8" rx="2"></rect><path d="M4 16c-1.1 0-2-.9-2-2V4c0-1.1.9-2 2-2h10c1.1 0 2 .9 2 2"></path></symbol><symbol id="i-pencil" viewBox="0 0 24 24"><path d="M21.174 6.812a1 1 0 0 0-3.986-3.987L3.842 16.174a2 2 0 0 0-.5.83l-1.321 4.352a.5.5 0 0 0 .623.622l4.353-1.32a2 2 0 0 0 .83-.497z"></path></symbol><symbol id="i-trash" viewBox="0 0 24 24"><path d="M3 6h18"></path><path d="M19 6v14c0 1-1 2-2 2H7c-1 0-2-1-2-2V6"></path><path d="M8 6V4c0-1 1-2 2-2h4c1 0 2 1 2 2v2"></path></symbol><symbol id="i-check" viewBox="0 0 24 24"><path d="M20 6 9 17l-5-5"></path></symbol><symbol id="i-alert" viewBox="0 0 24 24"><circle cx="12" cy="12" r="10"></circle><path d="M12 8v4"></path><path d="M12 16h.01"></path></symbol><symbol id="i-refresh" viewBox="0 0 24 24"><path d="M3 12a9 9 0 0 1 9-9 9.75 9.75 0 0 1 6.74 2.74L21 8"></path><path d="M21 3v5h-5"></path><path d="M21 12a9 9 0 0 1-9 9 9.75 9.75 0 0 1-6.74-2.74L3 16"></path><path d="M8 16H3v5"></path></symbol><symbol id="i-power" viewBox="0 0 24 24"><path d="M12 2v10"></path><path d="M18.4 6.6a9 9 0 1 1-12.77.04"></path></symbol><symbol id="i-help" viewBox="0 0 24 24"><circle cx="12" cy="12" r="10"></circle><path d="M9.09 9a3 3 0 0 1 5.83 1c0 2-3 3-3 3"></path><path d="M12 17h.01"></path></symbol><symbol id="i-external" viewBox="0 0 24 24"><path d="M15 3h6v6"></path><path d="M10 14 21 3"></path><path d="M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6"></path></symbol><symbol id="i-download" viewBox="0 0 24 24"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"></path><path d="m7 10 5 5 5-5"></path><path d="M12 15V3"></path></symbol><symbol id="i-upload" viewBox="0 0 24 24"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"></path><path d="m17 8-5-5-5 5"></path><path d="M12 3v12"></path></symbol><symbol id="i-file" viewBox="0 0 24 24"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"></path><path d="M14 2v6h6"></path></symbol><symbol id="i-undo" viewBox="0 0 24 24"><path d="M9 14 4 9l5-5"></path><path d="M4 9h10.5a5.5 5.5 0 0 1 0 11H11"></path></symbol><symbol id="i-chevron-right" viewBox="0 0 24 24"><path d="m9 18 6-6-6-6"></path></symbol><symbol id="i-info" viewBox="0 0 24 24"><circle cx="12" cy="12" r="10"></circle><path d="M12 16v-4"></path><path d="M12 8h.01"></path></symbol><symbol id="i-server" viewBox="0 0 24 24"><rect width="20" height="8" x="2" y="2" rx="2"></rect><rect width="20" height="8" x="2" y="14" rx="2"></rect><path d="M6 6h.01"></path><path d="M6 18h.01"></path></symbol><symbol id="i-cpu" viewBox="0 0 24 24"><rect width="16" height="16" x="4" y="4" rx="2"></rect><rect width="6" height="6" x="9" y="9"></rect><path d="M15 2v2"></path><path d="M15 20v2"></path><path d="M2 15h2"></path><path d="M2 9h2"></path><path d="M20 15h2"></path><path d="M20 9h2"></path><path d="M9 2v2"></path><path d="M9 20v2"></path></symbol><symbol id="i-drive" viewBox="0 0 24 24"><path d="M22 12H2"></path><path d="M5.45 5.11 2 12v6a2 2 0 0 0 2 2h16a2 2 0 0 0 2-2v-6l-3.45-6.89A2 2 0 0 0 16.76 4H7.24a2 2 0 0 0-1.79 1.11z"></path><path d="M6 16h.01"></path><path d="M10 16h.01"></path></symbol><symbol id="i-updown" viewBox="0 0 24 24"><path d="m21 16-4 4-4-4"></path><path d="M17 20V4"></path><path d="m3 8 4-4 4 4"></path><path d="M7 4v16"></path></symbol><symbol id="i-clock" viewBox="0 0 24 24"><circle cx="12" cy="12" r="10"></circle><path d="M12 6v6l4 2"></path></symbol><symbol id="i-eye" viewBox="0 0 24 24"><path d="M2 12s3-7 10-7 10 7 10 7-3 7-10 7-10-7-10-7Z"></path><circle cx="12" cy="12" r="3"></circle></symbol><symbol id="i-eye-off" viewBox="0 0 24 24"><path d="M9.88 9.88a3 3 0 1 0 4.24 4.24"></path><path d="M10.73 5.08A10.43 10.43 0 0 1 12 5c7 0 10 7 10 7a13.16 13.16 0 0 1-1.67 2.68"></path><path d="M6.61 6.61A13.526 13.526 0 0 0 2 12s3 7 10 7a9.74 9.74 0 0 0 5.39-1.61"></path><path d="m2 2 20 20"></path></symbol><symbol id="i-play" viewBox="0 0 24 24"><path d="m6 3 14 9-14 9V3Z"></path></symbol><symbol id="i-stop" viewBox="0 0 24 24"><rect width="18" height="18" x="3" y="3" rx="2"></rect></symbol><symbol id="i-moon" viewBox="0 0 24 24"><path d="M12 3a6 6 0 0 0 9 9 9 9 0 1 1-9-9Z"></path></symbol><symbol id="i-code" viewBox="0 0 24 24"><path d="m16 18 6-6-6-6"></path><path d="m8 6-6 6 6 6"></path></symbol><symbol id="i-send" viewBox="0 0 24 24"><path d="m22 2-7 20-4-9-9-4Z"></path><path d="M22 2 11 13"></path></symbol><symbol id="i-message" viewBox="0 0 24 24"><path d="M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z"></path></symbol><symbol id="i-shield" viewBox="0 0 24 24"><path d="M20 13c0 5-3.5 7.5-7.66 8.95a1 1 0 0 1-.67-.01C7.5 20.5 4 18 4 13V6a1 1 0 0 1 1-1c2 0 4.5-1.2 6.24-2.72a1.17 1.17 0 0 1 1.52 0C14.51 3.81 17 5 19 5a1 1 0 0 1 1 1z"></path><path d="m9 12 2 2 4-4"></path></symbol></svg>"##
        )
    };
}
macro_rules! brand_logo {
    () => {
        r##"<svg class="brand-logo" viewBox="0 0 760 184" role="img" aria-label="CSQTT">
<defs>
<linearGradient id="csqttLogoGradient" gradientUnits="userSpaceOnUse" x1="0" y1="0" x2="68" y2="340">
<stop offset="0" stop-color="#3DBFFD"></stop><stop offset="0.32" stop-color="#299BFD"></stop><stop offset="0.66" stop-color="#1475FD"></stop><stop offset="1" stop-color="#0450FC"></stop>
</linearGradient>
</defs>
<path fill="url(#csqttLogoGradient)" fill-rule="evenodd" d="M79,11 L66,15 L48,25 L40,32 L27,49 L21,62 L17,78 L17,98 L19,108 L22,117 L33,136 L40,144 L56,156 L66,161 L84,166 L108,166 L118,164 L127,161 L143,152 L157,139 L160,135 L160,133 L137,116 L135,116 L123,128 L113,133 L106,135 L100,135 L99,136 L87,135 L73,130 L67,126 L57,116 L51,105 L48,93 L48,83 L51,71 L58,59 L67,50 L83,42 L105,41 L115,44 L129,53 L136,61 L160,44 L160,42 L155,35 L144,25 L135,19 L124,14 L108,10 Z M219,13 L208,18 L201,23 L191,35 L186,49 L186,66 L188,73 L193,82 L200,89 L208,94 L219,98 L248,103 L264,108 L270,113 L272,117 L272,125 L267,132 L260,136 L255,137 L234,137 L220,133 L212,129 L199,119 L181,141 L199,155 L212,161 L222,164 L232,165 L233,166 L257,166 L276,161 L285,156 L292,150 L298,142 L302,132 L303,112 L297,97 L287,87 L276,81 L258,76 L234,72 L224,68 L218,63 L216,58 L217,50 L222,44 L228,41 L237,39 L248,39 L258,41 L268,45 L279,53 L281,53 L299,32 L285,21 L270,14 L259,11 L233,10 Z M354,25 L344,34 L333,49 L328,60 L324,74 L324,79 L323,80 L324,103 L329,119 L336,132 L349,147 L360,155 L372,161 L391,166 L414,166 L430,162 L442,156 L460,174 L478,156 L462,140 L469,131 L474,122 L479,109 L481,99 L481,77 L479,68 L474,54 L466,41 L453,27 L441,19 L430,14 L414,10 L385,11 L372,15 Z M389,42 L411,41 L427,47 L442,61 L449,76 L450,96 L447,106 L444,112 L439,118 L421,100 L404,116 L405,119 L418,132 L416,134 L399,136 L385,133 L377,129 L363,116 L355,99 L354,83 L357,71 L361,63 L373,50 L379,46 Z M496,13 L496,44 L536,44 L537,45 L537,163 L568,163 L568,45 L569,44 L609,44 L610,43 L610,13 Z M628,13 L627,14 L627,37 L628,38 L627,43 L628,44 L666,44 L667,45 L667,163 L698,163 L699,162 L699,45 L700,44 L738,44 L738,13 Z"></path>
</svg>"##
    };
}
/// The version in the logo's hand, drawn from Cargo.toml's by build.rs (version_drawing.rs).
macro_rules! brand_version {
    () => {
        include_str!(concat!(env!("OUT_DIR"), "/brand_version.svg"))
    };
}
macro_rules! brand_by_art {
    () => {
        r##"<defs><linearGradient id="versionLogoGradient" gradientUnits="userSpaceOnUse" x1="0" y1="0" x2="516" y2="64"><stop offset="0" stop-color="#45B7FF"></stop><stop offset="0.45" stop-color="#2087FF"></stop><stop offset="1" stop-color="#075BFF"></stop></linearGradient></defs>
<path d="M158,12 V48 M158,31 Q163,24 170,24 Q180,24 180,36 Q180,48 170,48 Q163,48 158,41 M190,24 L200,47 M210,24 L200,47 L196,57 Q194,60 189,58 M250,30 Q246,24 239,24 Q228,24 228,36 Q228,48 239,48 Q246,48 250,42 M250,24 V48 M260,48 V24 M260,31 Q264,24 270,24 Q277,24 277,32 V48 M277,31 Q281,24 287,24 Q294,24 294,32 V48 M304,24 V39 Q304,48 314,48 Q324,48 324,39 V24 M334,48 V24 M334,32 Q338,24 348,24 M382,29 Q378,24 370,24 Q360,24 360,36 Q360,48 370,48 Q378,48 382,43 M414,30 Q410,24 403,24 Q392,24 392,36 Q392,48 403,48 Q410,48 414,42 M414,24 V48 M424,48 V24 M424,32 Q429,24 436,24 Q446,24 446,35 V48 M467,24 Q456,24 456,36 Q456,48 467,48 Q478,48 478,36 Q478,24 467,24 Z M488,24 L498,48 L508,24"></path>"##
    };
}

const LOGIN_HTML: &str = concat!(
    r##"
<!DOCTYPE html>
<html lang="ru">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <meta name="theme-color" content="#0a0a0c">
    <meta name="mobile-web-app-capable" content="yes">
    <meta name="apple-mobile-web-app-capable" content="yes">
    <meta name="apple-mobile-web-app-status-bar-style" content="black-translucent">
    <link rel="manifest" href="manifest.webmanifest">
    <link rel="icon" type="image/svg+xml" href="pwa-icon.svg">
    <link rel="apple-touch-icon" href="pwa-icon.svg">
    <link rel="icon" type="image/png" sizes="192x192" href="pwa-icon-192.png">
    <meta property="og:type" content="website">
    <meta property="og:image" content="pwa-icon.svg">
    <title>Вход</title>
    <style>
"##,
    include_str!("web_panel.css"),
    r##"    </style>
</head>
<body>
    <main class="login">
        <form id="f" class="card">
            <h1>Вход</h1>
            <div class="input-group">
                <label for="u">Пользователь</label>
                <input id="u" required autocomplete="username" autocapitalize="none" spellcheck="false">
            </div>
            <div class="input-group">
                <label for="p">Пароль</label>
                <input id="p" type="password" required autocomplete="current-password">
            </div>
            <div id="e" role="alert"></div>
            <button id="submitBtn" class="btn btn-primary" type="submit">Войти</button>
        </form>
    </main>
    <script>
        if (localStorage.getItem('panel-theme') === 'dark') { document.documentElement.setAttribute('data-theme', 'dark'); }
        const basePath = window.location.pathname.replace(/\/$/, '');
        function caesarEncode(s) {
            const bytes = new TextEncoder().encode(s);
            let bin = '';
            for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode((bytes[i] + 47) & 0xff);
            return 'c1:' + btoa(bin);
        }
        f.onsubmit = async x => {
            x.preventDefault();
            const btn = document.getElementById('submitBtn');
            const err = document.getElementById('e');
            err.textContent = '';
            try {
                let r = await fetch((basePath || '') + "/api/login", {
                    method: "POST",
                    headers: {"content-type": "application/json"},
                    credentials: "include",
                    body: JSON.stringify({user: caesarEncode(u.value), pass: caesarEncode(p.value)})
                });
                if (r.ok) {
                    btn.textContent = 'Успешно!';
                    setTimeout(() => {
                        window.location.href = (basePath || '') + '/';
                    }, 150);
                } else {
                    err.textContent = r.status === 429 ? "Подождите 3 минуты." : "Неверный логин или пароль";
                }
            } catch (error) { err.textContent = "Ошибка сети"; }
        };
    </script>
</body>
</html>

"##,
);

const CLIENT_SUB_HTML: &str = r##"<!DOCTYPE html>
<html lang="ru" data-theme="dark">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <meta name="theme-color" content="#0a0a0c">
    <link rel="icon" type="image/svg+xml" href="__PWA_ICON__">
    <link rel="apple-touch-icon" href="__PWA_ICON__">
    <meta property="og:title" content="CSQTT">
    <meta property="og:type" content="website">
    <title>Подписка: __CLIENT_NAME__</title>
    <script>__QRCODE_JS__</script>
    <style>
        :root {
            --bg: #0a0a0c;
            --surface: #141418;
            --surface-hover: #1c1c22;
            --border: #27272a;
            --text-main: #f4f4f5;
            --text-muted: #a1a1aa;
            --primary: #3b82f6;
            --primary-hover: #2563eb;
        }
        * { box-sizing: border-box; margin: 0; padding: 0; }
        body {
            font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Helvetica, Arial, sans-serif;
            background: var(--bg);
            color: var(--text-main);
            min-height: 100vh;
            display: flex;
            align-items: center;
            justify-content: center;
            padding: 16px;
        }
        dialog#qrDlg {
            display: block;
            position: static;
            background: var(--surface);
            color: var(--text-main);
            border: 1px solid var(--border);
            border-radius: 16px;
            padding: 24px;
            box-shadow: 0 16px 32px rgba(0, 0, 0, 0.4);
            box-sizing: border-box;
            max-width: 440px;
            width: min(440px, calc(100% - 24px));
            text-align: center;
        }
        .dlg-header {
            display: flex;
            align-items: center;
            justify-content: space-between;
        }
        .close-btn {
            background: none;
            border: none;
            color: var(--text-muted);
            cursor: pointer;
            padding: 4px;
            border-radius: 6px;
            display: flex;
            align-items: center;
            justify-content: center;
        }
        .close-btn:hover {
            color: var(--text-main);
            background: var(--surface-hover);
        }
        .link-block { width: 100%; display: flex; flex-direction: column; gap: 6px; text-align: left; }
        .row-label { font-size: 13px; color: var(--text-muted); padding-left: 2px; }
        .row-hint { font-size: 12.5px; color: var(--text-muted); padding-left: 2px; }
        [hidden] { display: none !important; }
        .qr-box {
            background: #ffffff;
            padding: 12px;
            border-radius: 12px;
            display: inline-flex;
            justify-content: center;
            align-items: center;
            width: 260px;
            height: 260px;
            margin: 0 auto;
        }
        .qr-box svg {
            width: 100%;
            height: 100%;
            display: block;
        }
        .btn {
            font-family: inherit;
            cursor: pointer;
            transition: all 0.15s ease;
            outline: none;
            display: inline-flex;
            align-items: center;
            justify-content: center;
            text-decoration: none;
        }
        .btn-primary {
            background: var(--primary);
            color: #ffffff;
            border: none;
            border-radius: 8px;
            font-size: 14px;
            font-weight: 500;
        }
        .btn-primary:hover {
            background: var(--primary-hover);
        }
        .btn-ghost {
            background: transparent;
            color: var(--text-main);
            border: 1px solid var(--border);
            border-radius: 8px;
        }
        .btn-ghost:hover {
            background: var(--surface-hover);
        }
        .toast {
            position: fixed;
            bottom: 24px;
            left: 50%;
            transform: translateX(-50%) translateY(100px);
            background: var(--surface);
            color: var(--text-main);
            padding: 10px 18px;
            border-radius: 8px;
            border: 1px solid var(--border);
            font-size: 13px;
            font-weight: 500;
            box-shadow: 0 4px 16px rgba(0, 0, 0, 0.4);
            opacity: 0;
            transition: transform 0.25s ease, opacity 0.25s ease;
            pointer-events: none;
            z-index: 1000;
        }
        .toast.show {
            transform: translateX(-50%) translateY(0);
            opacity: 1;
        }
    </style>
</head>
<body>
    <dialog id="qrDlg" style="max-width: 440px; width: min(440px, calc(100% - 24px)); text-align: center;" open="">
        <div class="dlg-header" style="justify-content: center;">
            <div style="display: flex; align-items: center; gap: 8px;">
                <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="var(--primary)" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                    <rect x="3" y="3" width="7" height="7"></rect>
                    <rect x="14" y="3" width="7" height="7"></rect>
                    <rect x="14" y="14" width="7" height="7"></rect>
                    <rect x="3" y="14" width="7" height="7"></rect>
                    <path d="M7 7h.01M17 7h.01M7 17h.01M17 17h.01"></path>
                </svg>
                <h2 id="qrDlgTitle" style="font-size: 18px; margin: 0;">Подписка: __CLIENT_NAME__</h2>
            </div>
        </div>
        <div style="display: flex; flex-direction: column; align-items: center; gap: 16px; margin: 16px 0;">
            <p class="over"__EXPIRED_HIDDEN__ style="margin: 0; padding: 10px 14px; border-radius: 10px; background: rgba(251, 146, 60, 0.14); color: #fdba74; font-size: 14px; line-height: 20px;">Срок этого ключа истёк, VPN с ним не включится. Попросите владельца сервера продлить ключ: ссылка останется прежней.</p>
            <div id="qrCodeContainer" class="qr-box"></div>
            <div class="link-block">
                <div class="row-label"__PLAIN_HIDDEN__>Ссылка для CSQTT</div>
                <div style="width: 100%; display: flex; gap: 8px; align-items: center;">
                    <input id="qrDlgLink" readonly="" value="__CSQTT_LINK__" style="flex: 1; height: 42px; font-size: 12px; font-family: ui-monospace, SFMono-Regular, Consolas, monospace; padding: 0 10px; background: var(--surface-hover); color: var(--text-muted); border-radius: 8px; border: 1px solid var(--border);" onclick="this.select()">
                    <button class="btn btn-ghost" id="qrDlgCopyBtn" onclick="copyQrDlgLink(this)" style="height: 42px; width: 44px; padding: 0; display: flex; align-items: center; justify-content: center; flex-shrink: 0; background: #27272a; border: 1px solid #3f3f46; color: #ffffff; border-radius: 8px;" title="Копировать ссылку">
                        <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="9" y="9" width="13" height="13" rx="2" ry="2"></rect><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"></path></svg>
                    </button>
                </div>
            </div>
            <!-- card p3-swg-server §4: the link for other apps, only while it differs from the first -->
            <div class="link-block"__PLAIN_HIDDEN__>
                <div class="row-label">Для других приложений</div>
                <div style="width: 100%; display: flex; gap: 8px; align-items: center;">
                    <input id="qrDlgLinkPlain" readonly="" value="__CSQTT_LINK_PLAIN__" style="flex: 1; height: 42px; font-size: 12px; font-family: ui-monospace, SFMono-Regular, Consolas, monospace; padding: 0 10px; background: var(--surface-hover); color: var(--text-muted); border-radius: 8px; border: 1px solid var(--border);" onclick="this.select()">
                    <button class="btn btn-ghost" onclick="copyQrDlgLink(this, 'qrDlgLinkPlain')" style="height: 42px; width: 44px; padding: 0; display: flex; align-items: center; justify-content: center; flex-shrink: 0; background: #27272a; border: 1px solid #3f3f46; color: #ffffff; border-radius: 8px;" title="Копировать ссылку">
                        <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="9" y="9" width="13" height="13" rx="2" ry="2"></rect><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"></path></svg>
                    </button>
                </div>
                <div class="row-hint">Без звонков сервера: их знает только приложение CSQTT.</div>
            </div>
        </div>
        <div class="dlg-actions" style="justify-content: center; display: flex; margin-top: 16px;">
            <a id="qrDlgConnectBtn" href="__CSQTT_LINK__" class="btn btn-primary" style="width: 100%; height: 42px; text-decoration: none; display: flex; align-items: center; justify-content: center; font-weight: 500; font-size: 14px; border-radius: 8px;">Подключить в приложении CSQTT</a>
        </div>
    </dialog>

    <div id="toast" class="toast"></div>

    <script>
                function showToast(msg) {
            const t = document.getElementById('toast');
            if (!t) return;
            t.textContent = msg;
            t.classList.add('show');
            setTimeout(() => { t.classList.remove('show'); }, 2000);
        }
        async function copyToClipboard(text) {
            if (navigator.clipboard && navigator.clipboard.writeText) {
                try {
                    await navigator.clipboard.writeText(text);
                    return true;
                } catch (e) {}
            }
            try {
                const ta = document.createElement('textarea');
                ta.value = text;
                ta.style.position = 'absolute';
                ta.style.left = '-9999px';
                ta.style.top = '0';
                ta.setAttribute('readonly', '');
                document.body.appendChild(ta);
                ta.select();
                ta.setSelectionRange(0, 99999);
                const success = document.execCommand('copy');
                document.body.removeChild(ta);
                return success;
            } catch (e) {
                return false;
            }
        }
        async function copyQrDlgLink(btn, field) {
            const link = document.getElementById(field || 'qrDlgLink')?.value || '';
            if (!link) return;
            if (await copyToClipboard(link)) {
                if (btn) {
                    btn.style.color = '#3b82f6';
                    btn.style.borderColor = '#3b82f6';
                    setTimeout(() => { btn.style.color = ''; btn.style.borderColor = ''; }, 1500);
                }
                showToast("Ссылка скопирована");
            } else {
                showToast("Не удалось скопировать");
            }
        }
        (function initQr() {
            const link = document.getElementById('qrDlgLink')?.value || '';
            if (!link) return;
            try {
                const qr = qrcode(0, 'L');
                qr.addData(link);
                qr.make();
                const svg = qr.createSvgTag({ cellSize: 4, margin: 2, scalable: true });
                document.getElementById('qrCodeContainer').innerHTML = svg;
            } catch (e) {
                document.getElementById('qrCodeContainer').innerHTML = '<div style="color:#ef4444;padding:16px;">Ошибка генерации QR</div>';
            }
        })();
    </script>
</body>
</html>
"##;

const GROUP_SUB_HTML: &str = r##"<!DOCTYPE html>
<html lang="ru" data-theme="dark">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <meta name="theme-color" content="#0a0a0c">
    <link rel="icon" type="image/svg+xml" href="__PWA_ICON__">
    <link rel="apple-touch-icon" href="__PWA_ICON__">
    <meta property="og:title" content="CSQTT">
    <meta property="og:type" content="website">
    <title>Подписка группы: __GROUP_NAME__</title>
    <script>__QRCODE_JS__</script>
    <style>
        :root {
            --bg: #0a0a0c;
            --surface: #141418;
            --surface-hover: #1c1c22;
            --border: #27272a;
            --text-main: #f4f4f5;
            --text-muted: #a1a1aa;
            --primary: #3b82f6;
            --primary-hover: #2563eb;
        }
        * { box-sizing: border-box; margin: 0; padding: 0; }
        body {
            font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Helvetica, Arial, sans-serif;
            background: var(--bg);
            color: var(--text-main);
            min-height: 100vh;
            display: flex;
            flex-direction: column;
            align-items: center;
            padding: 24px 16px 48px;
        }
        .header-bar {
            width: 100%;
            max-width: 1360px;
            display: flex;
            align-items: center;
            justify-content: space-between;
            flex-wrap: wrap;
            gap: 16px;
            margin-bottom: 24px;
            background: var(--surface);
            border: 1px solid var(--border);
            border-radius: 16px;
            padding: 16px 24px;
            box-shadow: 0 4px 20px rgba(0, 0, 0, 0.3);
        }
        .header-left {
            display: flex;
            align-items: center;
            gap: 12px;
        }
        .header-title {
            font-size: 19px;
            font-weight: 700;
            margin: 0;
            color: var(--text-main);
        }
        .badge {
            background: rgba(59, 130, 246, 0.15);
            color: var(--primary);
            border: 1px solid rgba(59, 130, 246, 0.3);
            border-radius: 9999px;
            padding: 4px 12px;
            font-size: 13px;
            font-weight: 600;
        }
        .group-grid {
            display: grid;
            grid-template-columns: repeat(auto-fill, minmax(290px, 1fr));
            gap: 20px;
            width: 100%;
            max-width: 1360px;
        }
        @media (min-width: 1024px) {
            .group-grid {
                grid-template-columns: repeat(3, 1fr);
            }
        }
        @media (min-width: 1360px) {
            .group-grid {
                grid-template-columns: repeat(4, 1fr);
            }
        }
        @media (max-width: 640px) {
            .group-grid {
                grid-template-columns: 1fr;
                gap: 16px;
            }
            body { padding: 16px 12px 32px; }
            .header-bar { padding: 14px 16px; margin-bottom: 16px; }
        }
        .client-card {
            background: var(--surface);
            border: 1px solid var(--border);
            border-radius: 16px;
            padding: 20px;
            display: flex;
            flex-direction: column;
            align-items: center;
            text-align: center;
            box-shadow: 0 8px 24px rgba(0, 0, 0, 0.3);
            transition: transform 0.2s ease, border-color 0.2s ease;
        }
        .client-card:hover {
            transform: translateY(-2px);
            border-color: rgba(59, 130, 246, 0.4);
        }
        .client-card-header {
            width: 100%;
            display: flex;
            align-items: center;
            justify-content: center;
            gap: 8px;
            margin-bottom: 12px;
        }
        .client-name {
            font-size: 16px;
            font-weight: 600;
            color: var(--text-main);
            word-break: break-word;
        }
        .divider {
            width: 100%;
            border: 0;
            border-top: 1px solid var(--border);
            margin: 0 0 16px;
        }
        .qr-box {
            background: #ffffff;
            padding: 10px;
            border-radius: 12px;
            display: inline-flex;
            justify-content: center;
            align-items: center;
            width: 220px;
            height: 220px;
            margin: 0 auto 16px;
        }
        .qr-box svg {
            width: 100%;
            height: 100%;
            display: block;
        }
        .row-label { width: 100%; text-align: left; font-size: 13px; color: var(--text-muted); padding-left: 2px; margin-bottom: 6px; }
        .row-hint { width: 100%; text-align: left; font-size: 12.5px; color: var(--text-muted); padding-left: 2px; margin: -6px 0 12px; }
        .input-row {
            width: 100%;
            display: flex;
            gap: 8px;
            align-items: center;
            margin-bottom: 12px;
        }
        .link-input {
            flex: 1;
            height: 40px;
            font-size: 12px;
            font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
            padding: 0 10px;
            background: var(--surface-hover);
            color: var(--text-muted);
            border-radius: 8px;
            border: 1px solid var(--border);
            outline: none;
        }
        .btn {
            font-family: inherit;
            cursor: pointer;
            transition: all 0.15s ease;
            outline: none;
            display: inline-flex;
            align-items: center;
            justify-content: center;
            text-decoration: none;
        }
        .btn-copy {
            height: 40px;
            width: 44px;
            padding: 0;
            display: flex;
            align-items: center;
            justify-content: center;
            flex-shrink: 0;
            background: #27272a;
            border: 1px solid #3f3f46;
            color: #ffffff;
            border-radius: 8px;
        }
        .btn-copy:hover {
            background: #3f3f46;
        }
        .btn-primary {
            background: var(--primary);
            color: #ffffff;
            border: none;
            border-radius: 8px;
            font-size: 14px;
            font-weight: 500;
            width: 100%;
            height: 42px;
        }
        .btn-primary:hover {
            background: var(--primary-hover);
        }
        .empty-state {
            grid-column: 1 / -1;
            text-align: center;
            padding: 60px 20px;
            color: var(--text-muted);
            font-size: 15px;
            background: var(--surface);
            border: 1px solid var(--border);
            border-radius: 16px;
        }
        .toast {
            position: fixed;
            bottom: 24px;
            left: 50%;
            transform: translateX(-50%) translateY(100px);
            background: var(--surface);
            color: var(--text-main);
            padding: 10px 18px;
            border-radius: 8px;
            border: 1px solid var(--border);
            font-size: 13px;
            font-weight: 500;
            box-shadow: 0 4px 16px rgba(0, 0, 0, 0.4);
            opacity: 0;
            transition: transform 0.25s ease, opacity 0.25s ease;
            pointer-events: none;
            z-index: 1000;
        }
        .toast.show {
            transform: translateX(-50%) translateY(0);
            opacity: 1;
        }
    </style>
</head>
<body>
    <header class="header-bar">
        <div class="header-left">
            <svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="var(--primary)" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                <circle cx="12" cy="7" r="3.5"></circle>
                <path d="M6 21v-2a4 4 0 0 1 8 0v2"></path>
                <path d="M5.5 10a3 3 0 0 1 0-6"></path>
                <path d="M2 21v-1.5a3.5 3.5 0 0 1 3-3.4"></path>
                <path d="M18.5 4a3 3 0 0 1 0 6"></path>
                <path d="M19 16.1a3.5 3.5 0 0 1 3 3.4V21"></path>
            </svg>
            <h1 class="header-title">Группа: __GROUP_NAME__</h1>
        </div>
        <div class="badge">__CLIENTS_COUNT__ клиентов</div>
    </header>

    <main class="group-grid" id="gridContainer"></main>

    <div id="toast" class="toast"></div>

    <script>

        const clients = __CLIENTS_JSON__;
        function esc(s) {
            return String(s || '').replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;').replace(/'/g, '&#39;');
        }
        function showToast(msg) {
            const t = document.getElementById('toast');
            if (!t) return;
            t.textContent = msg;
            t.classList.add('show');
            setTimeout(() => { t.classList.remove('show'); }, 2000);
        }
        async function copyToClipboard(text) {
            if (navigator.clipboard && navigator.clipboard.writeText) {
                try {
                    await navigator.clipboard.writeText(text);
                    return true;
                } catch (e) {}
            }
            try {
                const ta = document.createElement('textarea');
                ta.value = text;
                ta.style.position = 'absolute';
                ta.style.left = '-9999px';
                ta.style.top = '0';
                ta.setAttribute('readonly', '');
                document.body.appendChild(ta);
                ta.select();
                ta.setSelectionRange(0, 99999);
                const success = document.execCommand('copy');
                document.body.removeChild(ta);
                return success;
            } catch (e) {
                return false;
            }
        }
        async function copyCardLink(btn, link) {
            if (!link) return;
            if (await copyToClipboard(link)) {
                if (btn) {
                    btn.style.color = '#3b82f6';
                    btn.style.borderColor = '#3b82f6';
                    setTimeout(() => { btn.style.color = ''; btn.style.borderColor = ''; }, 1500);
                }
                showToast("Ссылка скопирована");
            } else {
                showToast("Не удалось скопировать");
            }
        }

        const grid = document.getElementById('gridContainer');
        if (!clients.length) {
            grid.innerHTML = '<div class="empty-state">В этой группе пока нет клиентов.</div>';
        } else {
            let html = '';
            clients.forEach((c, idx) => {
                html += `
                <div class="client-card">
                    <div class="client-card-header">
                        <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="var(--primary)" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                            <path d="M19 21v-2a4 4 0 0 0-4-4H9a4 4 0 0 0-4 4v2"></path>
                            <circle cx="12" cy="7" r="4"></circle>
                        </svg>
                        <h2 class="client-name">${esc(c.name || 'Клиент')}</h2>
                    </div>
                    <hr class="divider">
                    ${c.expired ? '<p style="margin: 0; padding: 10px 14px; border-radius: 10px; background: rgba(251, 146, 60, 0.14); color: #fdba74; font-size: 14px; line-height: 20px;">Срок этого ключа истёк, VPN с ним не включится. Попросите владельца сервера продлить ключ: ссылка останется прежней.</p>' : ''}
                    <div class="qr-box" id="qr-box-${idx}"></div>
                    ${c.link_plain ? '<div class="row-label">Ссылка для CSQTT</div>' : ''}
                    <div class="input-row">
                        <input class="link-input" readonly value="${esc(c.link)}" onclick="this.select()">
                        <button class="btn btn-copy" onclick="copyCardLink(this, '${esc(c.link)}')" title="Копировать ссылку">
                            <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="9" y="9" width="13" height="13" rx="2" ry="2"></rect><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"></path></svg>
                        </button>
                    </div>
                    ${c.link_plain ? `<div class="row-label">Для других приложений</div>
                    <div class="input-row">
                        <input class="link-input" readonly value="${esc(c.link_plain)}" onclick="this.select()">
                        <button class="btn btn-copy" onclick="copyCardLink(this, '${esc(c.link_plain)}')" title="Копировать ссылку">
                            <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="9" y="9" width="13" height="13" rx="2" ry="2"></rect><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"></path></svg>
                        </button>
                    </div>
                    <div class="row-hint">Без звонков сервера: их знает только приложение CSQTT.</div>` : ''}
                    <a href="${esc(c.link)}" class="btn btn-primary">Подключить в приложении CSQTT</a>
                </div>
                `;
            });
            grid.innerHTML = html;

            clients.forEach((c, idx) => {
                const el = document.getElementById('qr-box-' + idx);
                if (!el || !c.link) return;
                try {
                    const qr = qrcode(0, 'L');
                    qr.addData(c.link);
                    qr.make();
                    el.innerHTML = qr.createSvgTag({ cellSize: 4, margin: 2, scalable: true });
                } catch (e) {
                    el.innerHTML = '<div style="color:#ef4444;font-size:12px;">Ошибка QR</div>';
                }
            });
        }
    </script>
</body>
</html>
"##;

const GROUP_ADMIN_HTML: &str = concat!(
    r##"<!DOCTYPE html>
<html lang="ru">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <meta name="theme-color" content="#0a0a0c">
    <link rel="icon" type="image/svg+xml" href="__PWA_ICON__">
    <link rel="apple-touch-icon" href="__PWA_ICON__">
    <meta property="og:title" content="CSQTT">
    <meta property="og:type" content="website">
    <title>CSQTT — Панель группы</title>
    <script>__QRCODE_JS__</script>
    <style>
"##,
    include_str!("web_panel.css"),
    r##"    </style>
</head>
<body>
    "##,
    icon_sprite!(),
    r##"
    <header>
        <div class="header-container">
            <div class="brand" aria-label="CSQTT">
                "##,
    brand_logo!(),
    r##"
                "##,
    brand_version!(),
    r##"
            </div>
            <div class="header-actions">
                <button class="ib sm" onclick="toggleTheme()" title="Сменить тему" aria-label="Сменить тему"><svg class="ic" aria-hidden="true"><use href="#i-moon"></use></svg></button>
                <div class="version-badge">
                    <svg class="version-logo" viewBox="152 0 362 64" aria-hidden="true" fill="none" stroke="url(#versionLogoGradient)" stroke-width="6" stroke-linecap="round" stroke-linejoin="round">
                        "##,
    brand_by_art!(),
    r##"
                    </svg>
                    <span class="version-build">сборка SanityProtocol</span>
                </div>
            </div>
        </div>
    </header>

    <main class="narrow">
        <div class="page">
            <div class="wh">
                <h1 id="groupDlgTitle">Группа</h1>
                <span class="chip acc">админ</span>
            </div>
            <div id="statsSummary" class="stat">Загрузка данных...</div>
            <div class="btns">
                <button class="btn btn-primary grow" onclick="openNewClientModal()"><svg class="ic" aria-hidden="true"><use href="#i-plus"></use></svg>Создать доступ</button>
                <button class="btn grow" onclick="openLinksAndTokensDlg()"><svg class="ic" aria-hidden="true"><use href="#i-link"></use></svg>Настройка ссылок</button>
            </div>
            <div class="search">
                <svg class="ic" aria-hidden="true"><use href="#i-search"></use></svg>
                <input type="text" id="groupSearchInput" placeholder="Поиск в группе" aria-label="Поиск в группе" oninput="handleSearch(this.value)">
            </div>
            <div id="groupClientsCards" class="cells"></div>
        </div>
    </main>

    <dialog id="newClientModal" class="sheet">
        <div class="dlg-header">
            <h2>Создание доступа</h2>
            <button class="close-btn" onclick="document.getElementById('newClientModal').close()" aria-label="Закрыть"><svg class="ic" aria-hidden="true"><use href="#i-x"></use></svg></button>
        </div>
        <div class="input-group">
            <label for="newClientName">Имя клиента</label>
            <input type="text" id="newClientName" placeholder="Например: Маша">
        </div>
        <div class="input-group">
            <label for="newClientDays">Срок действия, дней</label>
            <input type="number" id="newClientDays" value="30" min="0" max="365">
            <span class="hint">0 — бессрочно · до 365</span>
        </div>
        <div class="hr"></div>
        <div class="dlg-actions">
            <button class="btn btn-ghost" onclick="document.getElementById('newClientModal').close()">Отмена</button>
            <button class="btn btn-primary btn-wide" onclick="submitNewClient()">Создать</button>
        </div>
    </dialog>

    <dialog id="editClientModal" class="sheet">
        <div class="dlg-header">
            <h2 id="editClientTitle">Доступ</h2>
            <button class="close-btn" onclick="document.getElementById('editClientModal').close()" aria-label="Закрыть"><svg class="ic" aria-hidden="true"><use href="#i-x"></use></svg></button>
        </div>
        <div class="input-group">
            <label for="editName">Имя клиента</label>
            <input type="text" id="editName">
        </div>
        <div class="input-group">
            <label for="editPass">Пароль (ключ)</label>
            <div class="field-row">
                <input type="text" id="editPass" class="mono" readonly>
                <button class="ib sm" type="button" onclick="copyPasswordText()" title="Копировать" aria-label="Копировать"><svg class="ic" aria-hidden="true"><use href="#i-copy"></use></svg></button>
                <button class="ib sm" type="button" onclick="openQrModalForActiveClient()" title="QR-код" aria-label="QR-код"><svg class="ic" aria-hidden="true"><use href="#i-qr"></use></svg></button>
            </div>
        </div>
        <div class="input-group">
            <label for="editDays">Срок действия, дней</label>
            <input type="number" id="editDays" min="0" max="365">
            <span class="hint" id="editDaysHint">0 — бессрочно · до 365</span>
        </div>
        <div id="editBound" class="bound" style="display: none;">
            <div class="sec"><span id="editBoundTitle"></span><button type="button" class="btn btn-sm" id="editUnbindAll" onclick="askUnbindAll()" hidden>Отвязать все</button></div>
            <div class="cells" id="editBoundList"></div>
            <span class="hint">Переустановленное приложение считается новым устройством.</span>
        </div>
        <div class="facts">
            <div><svg class="ic" aria-hidden="true"><use href="#i-info"></use></svg><span>Подключений одновременно: до <span id="editDeviceLimit">3</span></span></div>
            <div><svg class="ic" aria-hidden="true"><use href="#i-info"></use></svg><span>IP <span id="editIp">—</span> · трафик <span id="editTraffic">↑ 0 B / ↓ 0 B</span></span></div>
        </div>
        <div class="btns">
            <button class="btn btn-sm" onclick="executeExtend30()"><svg class="ic" aria-hidden="true"><use href="#i-clock"></use></svg>+30 дней</button>
            <button class="btn btn-sm" onclick="executeResetTraffic()">Сбросить трафик</button>
            <button class="btn btn-sm btn-tonal" id="editToggleBtn" onclick="executeToggleClient()">Выключить</button>
            <button class="btn btn-sm" type="button" onclick="copyClientSubLink(activeClient && activeClient.sub_uuid, this)" title="Скопировать ссылку подписки"><svg class="ic" aria-hidden="true"><use href="#i-copy"></use></svg>Ссылка подписки</button>
        </div>
        <div class="hr"></div>
        <div class="dlg-actions split">
            <button class="btn btn-ghost danger" onclick="executeDeleteClient()">Удалить</button>
            <span>
                <button class="btn btn-ghost" onclick="document.getElementById('editClientModal').close()">Отмена</button>
                <button class="btn btn-primary btn-wide" onclick="saveClientChanges()">Сохранить</button>
            </span>
        </div>
    </dialog>

    <dialog id="qrDlg" class="w440">
        <div class="dlg-header">
            <h2 id="qrDlgTitle">QR-код клиента</h2>
            <button class="close-btn" onclick="document.getElementById('qrDlg').close()" aria-label="Закрыть"><svg class="ic" aria-hidden="true"><use href="#i-x"></use></svg></button>
        </div>
        <div id="qrCodeContainer"></div>
        <div class="input-group">
            <label for="qrDlgLink" id="qrDlgLinkLabel">Ссылка</label>
            <div class="field-row">
                <input type="text" id="qrDlgLink" class="mono" readonly onclick="this.select()">
                <button class="ib sm" onclick="copyQrLink()" title="Копировать" aria-label="Копировать ссылку"><svg class="ic" aria-hidden="true"><use href="#i-copy"></use></svg></button>
            </div>
        <div class="input-group" id="qrDlgPlainGroup" style="display: none; margin-top: 8px;">
            <label for="qrDlgLinkPlain">Для других приложений</label>
            <div class="field-row">
                <input type="text" id="qrDlgLinkPlain" class="mono" readonly onclick="this.select()">
                <button class="ib sm" onclick="copyQrLink('qrDlgLinkPlain')" title="Копировать" aria-label="Копировать ссылку для других приложений"><svg class="ic" aria-hidden="true"><use href="#i-copy"></use></svg></button>
            </div>
            <span class="hint">Без звонков сервера: их знает только приложение CSQTT.</span>
        </div>
        </div>
        <div class="dlg-actions">
            <button class="btn btn-wide" onclick="document.getElementById('qrDlg').close()">Закрыть</button>
        </div>
    </dialog>

    <dialog id="linksAndTokensDlg" class="w820">
        <div class="dlg-header">
            <h2>Настройка ссылок</h2>
            <button class="close-btn" onclick="document.getElementById('linksAndTokensDlg').close()" aria-label="Закрыть"><svg class="ic" aria-hidden="true"><use href="#i-x"></use></svg></button>
        </div>
        <div class="settings-grid">
            <div class="card">
                <h3>Ссылки VK группы</h3>
                <span class="s">Ссылки на звонки VK для «По ссылкам»: в них телефон входит через аккаунт VK. «Ссылки группы» выдаёт их выбранным.</span>
                <div class="btns">
                    <button class="btn btn-sm" onclick="applyHubVkTokenDirect()">Ссылки группы</button>
                    <button class="btn btn-sm" onclick="promptBatchAction('clear-token')">Без ссылок группы</button>
                </div>
                <div class="input-group">
                    <label for="hubVkHashesInput">Ссылки VK группы (через запятую)</label>
                    <input id="hubVkHashesInput" placeholder="hash1,hash2,...,hash6" onchange="autoSaveHubVkHashes()" onblur="autoSaveHubVkHashes()">
                </div>
                <div class="btns">
                    <button class="btn btn-tonal btn-sm" onclick="applyHubVkHashesDirect()">Записать выбранным</button>
                    <button class="btn btn-sm" onclick="promptBatchAction('clear-hashes')">Очистить у выбранных</button>
                </div>
            </div>
            <div class="card">
                <h3>Потоки для выбранных</h3>
                <div class="input-group">
                    <label for="hubWorkersInput">Потоки</label>
                    <input type="number" id="hubWorkersInput" class="workers-input" min="3" max="100" step="1" inputmode="numeric" placeholder="как у группы" oninput="workersValue(this.id)">
                    <span class="hint">предел на каждое подключение, 3–100</span>
                </div>
                <div class="btns">
                    <button class="btn btn-tonal btn-sm" onclick="applyHubWorkersDirect()">Установить</button>
                    <button class="btn btn-sm" onclick="promptBatchAction('clear-workers')">Сбросить</button>
                </div>
            </div>
        </div>
        <div class="wbar">
            <label class="btns" for="hubSelectAll">
                <input type="checkbox" id="hubSelectAll" onchange="toggleSelectAllHubClients(this.checked)">
                <span class="t">Выбрать всех</span>
                <span class="s" id="hubSelectedCount">· выбрано 0</span>
            </label>
            <div class="search">
                <svg class="ic" aria-hidden="true"><use href="#i-search"></use></svg>
                <input type="text" id="hubSearchInput" placeholder="Клиент" aria-label="Клиент" oninput="handleHubSearch(this.value)">
                <button class="ib sm" id="hubSearchClearBtn" onclick="clearHubSearch()" style="display: none;" title="Очистить" aria-label="Очистить"><svg class="ic" aria-hidden="true"><use href="#i-x"></use></svg></button>
            </div>
        </div>
        <div id="hubClientsList" class="cells"></div>
    </dialog>

    <dialog id="batchConfirmDlg" class="w440">
        <h2 id="batchConfirmTitle">Подтверждение</h2>
        <p id="batchConfirmMessage"></p>
        <div class="dlg-actions">
            <button class="btn btn-ghost" onclick="document.getElementById('batchConfirmDlg').close()">Отмена</button>
            <button class="btn btn-primary btn-wide" id="batchConfirmSubmitBtn">Применить</button>
        </div>
    </dialog>

    <div id="toast" class="toast"></div>

    <script>
        function toggleTheme() {
            const isDark = document.documentElement.getAttribute('data-theme') === 'dark';
            document.documentElement.setAttribute('data-theme', isDark ? 'light' : 'dark');
            localStorage.setItem('panel-theme', isDark ? 'light' : 'dark');
        }
        // the theme under its own name, which the login page reads alone: once copied from «csqtt-theme», the name an
        // older build kept it under
        if (localStorage.getItem('panel-theme') === null && localStorage.getItem('csqtt-theme') !== null) {
            localStorage.setItem('panel-theme', localStorage.getItem('csqtt-theme'));
        }
        if (localStorage.getItem('panel-theme') === 'dark') {
            document.documentElement.setAttribute('data-theme', 'dark');
        }

        const adminUuid = window.location.pathname.split('/').filter(Boolean)[0];
        let currentData = null;
        let activeClient = null;

        function esc(s) {
            return String(s ?? "").replace(/[&<>"']/g, c => ({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&#39;"}[c]));
        }

        const ic = name => `<svg class="ic" aria-hidden="true"><use href="#i-${name}"></use></svg>`;
        // «Потоки» (card p3-server-panel-fixes; the operator, 2026-12-13: «Those must be numeric field, not dropdown. 0 or
        // empty means unlimited»): empty or 0 is 0 — no limit, or the group's for a key in one — as the server reads it;
        // 1, 2, over 100, a fraction or no number is refused at the field, its hint red, and nothing is sent (null)
        function workersValue(id) {
            const input = document.getElementById(id);
            if (!input) return 0;
            const text = input.value.trim();
            const n = text === '' ? 0 : Number(text);
            const ok = !input.validity.badInput && Number.isInteger(n) && (n === 0 || (n >= 3 && n <= 100));
            input.classList.toggle('bad', !ok);
            const hint = input.parentElement.querySelector('.hint');
            if (hint) {
                hint.dataset.said ??= hint.innerHTML;
                // what an empty field means here: no limit, or the group's (its placeholder says which; the review's B-F1)
                hint.innerHTML = ok ? hint.dataset.said : `3–100, пусто — ${esc(input.placeholder)}`;
                hint.classList.toggle('bad', !ok);
            }
            return ok ? n : null;
        }
        // a stored 0 shows as the empty field
        function setWorkers(id, value) {
            const input = document.getElementById(id);
            if (!input) return;
            input.value = value ? String(value) : '';
            workersValue(id);
        }
        const shortDate = seconds => new Date(seconds * 1000)
            .toLocaleDateString('ru-RU', { day: 'numeric', month: 'short', year: 'numeric' }).replace(/\.| г\./g, '');
        function termText(x) {
            if (!x.expires) return 'бессрочно';
            return (x.expires * 1000 <= Date.now() ? 'истёк ' : 'до ') + shortDate(x.expires);
        }

        function size(b) {
            if (!b || b <= 0) return '0 B';
            const units = ['B', 'KB', 'MB', 'GB', 'TB'];
            const i = Math.floor(Math.log(b) / Math.log(1024));
            return (b / Math.pow(1024, i)).toFixed(i === 0 ? 0 : 1) + ' ' + units[i];
        }

        function calcMatchScore(text, query) {
            if (!text || !query) return 0;
            const t = String(text).trim().toLowerCase();
            const q = String(query).trim().toLowerCase();
            if (!t || !q) return 0;
            if (t === q) return 1000;
            if (t.startsWith(q)) return 500 + Math.max(0, 100 - t.length);
            const words = t.split(/[\s,._\-#№]+|(?<=[^\d\s])(?=\d)|(?<=\d)(?=[^\d\s])/);
            for (const w of words) {
                if (w === q) return 450 + Math.max(0, 100 - w.length);
                if (w.startsWith(q)) return 400 + Math.max(0, 100 - w.length);
            }
            const idx = t.indexOf(q);
            if (idx !== -1) return 200 + Math.max(0, 100 - idx);
            return 0;
        }

        function generateUniqueClientName(existingNames) {
            const set = new Set((existingNames || []).map(n => String(n || '').trim().toLowerCase()));
            for (let i = 0; i < 1000; i++) {
                const candidate = 'Клиент' + Math.floor(100 + Math.random() * 900);
                if (!set.has(candidate.toLowerCase())) {
                    return candidate;
                }
            }
            return 'Клиент' + Math.floor(100 + Math.random() * 900);
        }

        function showToast(msg, isError) {
            const t = document.getElementById('toast');
            ((document.elementFromPoint(1, 1) || document.body).closest('dialog[open]') || document.body).appendChild(t);
            t.textContent = msg;
            t.style.borderColor = isError ? 'var(--danger)' : 'transparent';
            t.style.display = 'block';
            setTimeout(() => { t.style.display = 'none'; }, 2500);
        }

        async function copyToClipboard(text) {
            if (navigator.clipboard && navigator.clipboard.writeText) {
                try {
                    await navigator.clipboard.writeText(text);
                    return true;
                } catch (e) {}
            }
            try {
                const ta = document.createElement('textarea');
                ta.value = text;
                ta.style.position = 'absolute';
                ta.style.left = '-9999px';
                document.body.appendChild(ta);
                ta.select();
                document.execCommand('copy');
                document.body.removeChild(ta);
                return true;
            } catch (e) {
                return false;
            }
        }

        async function loadData() {
            try {
                const r = await fetch('/' + encodeURIComponent(adminUuid) + '/api' + '/data');
                if (!r.ok) {
                    document.getElementById('statsSummary').textContent = 'Ошибка загрузки данных группы';
                    return;
                }
                currentData = await r.json();
                renderView();
            } catch (e) {
                document.getElementById('statsSummary').textContent = 'Ошибка сети';
            }
        }

        function renderView() {
            if (!currentData) return;
            document.getElementById('groupDlgTitle').textContent = currentData.group.name || 'Группа';
            const clients = currentData.clients || [];
            let sumUp = 0, sumDown = 0, sumSessions = 0;
            for (const c of clients) {
                sumUp += (c.up || 0);
                sumDown += (c.down || 0);
                sumSessions += (c.active_sessions || 0);
            }
            document.getElementById('statsSummary').innerHTML = `<span>Участники: <b>${clients.length}</b></span><span>Трафик: <b>↑ ${size(sumUp)} · ↓ ${size(sumDown)}</b></span><span>Потоки: <b>${sumSessions}</b></span>`;
            renderCards(clients);
        }

        function renderCards(clients) {
            const query = (document.getElementById('groupSearchInput')?.value || '').trim().toLowerCase();
            const filtered = query ? clients.filter(c => (c.name || '').toLowerCase().includes(query) || c.password.toLowerCase().includes(query)) : clients;
            const container = document.getElementById('groupClientsCards');
            if (filtered.length === 0) {
                container.innerHTML = '<div class="empty-state">' + (query ? 'Ничего не найдено' : 'В группе пока нет клиентов. Нажмите «Создать доступ», чтобы добавить.') + '</div>';
                return;
            }
            container.innerHTML = filtered.map(c => {
                const expired = !c.is_deactivated && !c.active;
                const line = c.active
                    ? `${esc(c.ip || '—')} · ${termText(c)} · ↑ ${size(c.up)} / ↓ ${size(c.down)} · потоки ${c.active_sessions || 0}`
                    : `${expired ? 'срок истёк' : 'выключен'} · ${termText(c)}`;
                const chip = c.active ? '<span class="chip sm ok"><span class="dot"></span>активен</span>'
                    : expired ? '<span class="chip sm warn">срок истёк</span>' : '<span class="chip sm">выключен</span>';
                return `
                <button type="button" class="cell" onclick="openEditModal('${esc(c.password)}')">
                    <span class="grow"><span class="t">${esc(c.name || 'Клиент')}</span><span class="s">${line}</span></span>
                    ${chip}
                    ${ic('chevron-right')}
                </button>`;
            }).join('');
        }

        function handleSearch(val) {
            if (currentData) renderCards(currentData.clients || []);
        }

        function openNewClientModal() {
            const existing = (currentData?.clients || []).map(c => c.name);
            document.getElementById('newClientName').value = generateUniqueClientName(existing);
            document.getElementById('newClientDays').value = '30';
            document.getElementById('newClientModal').showModal();
        }

        async function submitNewClient() {
            let name = document.getElementById('newClientName').value.trim();
            if (!name) {
                const existing = (currentData?.clients || []).map(c => c.name);
                name = generateUniqueClientName(existing);
            }
            const days = parseInt(document.getElementById('newClientDays').value, 10) || 0;
            const workers = 0;
            try {
                const r = await fetch('/' + encodeURIComponent(adminUuid) + '/api' + '/clients', {
                    method: 'POST',
                    headers: { 'content-type': 'application/json' },
                    body: JSON.stringify({ name, days, workers })
                });
                if (r.ok) {
                    showToast('Ключ создан');
                    document.getElementById('newClientModal').close();
                    await loadData();
                } else {
                    const msg = await r.text().catch(() => '');
                    showToast(msg || 'Не удалось создать ключ', true);
                }
            } catch (e) {
                showToast('Ошибка сети', true);
            }
        }

        let shownDays = '';
        function openEditModal(password) {
            const c = (currentData?.clients || []).find(x => x.password === password);
            if (!c) return;
            activeClient = c;
            document.getElementById('editClientTitle').textContent = `Доступ «${c.name || 'Клиент'}»`;
            document.getElementById('editName').value = c.name || '';
            document.getElementById('editPass').value = c.password;
            // 0 is «бессрочно»; whose term is over has an empty field, and an untouched one changes nothing
            const left = c.expires ? Math.max(0, Math.ceil((c.expires * 1000 - Date.now()) / 86400000)) : 0;
            shownDays = c.expires && !left ? '' : String(left);
            document.getElementById('editDays').value = shownDays;
            document.getElementById('editDays').placeholder = shownDays ? '' : 'срок истёк';
            document.getElementById('editDaysHint').textContent = (c.expires ? termText(c) + ' · ' : '') + '0 — бессрочно · до 365';
            document.getElementById('editIp').textContent = c.ip || '—';
            document.getElementById('editTraffic').textContent = `↑ ${size(c.up)} / ↓ ${size(c.down)}`;
            document.getElementById('editDeviceLimit').textContent = c.device_limit;
            renderBound();
            const toggleBtn = document.getElementById('editToggleBtn');
            toggleBtn.textContent = c.is_deactivated ? 'Включить' : 'Выключить';
            document.getElementById('editClientModal').showModal();
        }

        async function copyPasswordText() {
            if (activeClient && await copyToClipboard(activeClient.password)) {
                showToast('Пароль скопирован');
            }
        }

        async function executeResetTraffic() {
            if (!activeClient) return;
            if (!confirm('Сбросить трафик для этого клиента?')) return;
            try {
                const r = await fetch('/' + encodeURIComponent(adminUuid) + '/api' + '/clients/' + encodeURIComponent(activeClient.password) + '/reset-traffic', { method: 'POST' });
                if (r.ok) {
                    showToast('Трафик сброшен');
                    document.getElementById('editClientModal').close();
                    await loadData();
                }
            } catch (e) { showToast('Ошибка сети', true); }
        }

        async function executeExtend30() {
            if (!activeClient) return;
            try {
                const r = await fetch('/' + encodeURIComponent(adminUuid) + '/api' + '/clients/' + encodeURIComponent(activeClient.password) + '/extend', { method: 'POST' });
                if (r.ok) {
                    showToast('Срок продлён на 30 дней');
                    document.getElementById('editClientModal').close();
                    await loadData();
                }
            } catch (e) { showToast('Ошибка сети', true); }
        }

        async function executeToggleClient() {
            if (!activeClient) return;
            try {
                const r = await fetch('/' + encodeURIComponent(adminUuid) + '/api' + '/clients/' + encodeURIComponent(activeClient.password) + '/toggle', { method: 'POST' });
                if (r.ok) {
                    showToast('Статус клиента изменён');
                    document.getElementById('editClientModal').close();
                    await loadData();
                }
            } catch (e) { showToast('Ошибка сети', true); }
        }

        // «Привязка к устройству», as in the panel: the server sends the devices only while the key is bound
        function renderBound() {
            const bound = activeClient.bound_devices;
            document.getElementById('editBound').style.display = bound ? '' : 'none';
            if (!bound) return;
            const day = (seconds) => new Date(seconds * 1000).toLocaleDateString('ru-RU', { day: 'numeric', month: 'long' });
            document.getElementById('editBoundTitle').textContent = `Привязанные устройства · ${bound.length} из ${activeClient.device_limit}`;
            document.getElementById('editUnbindAll').hidden = bound.length < 2;
            document.getElementById('editBoundList').innerHTML = bound.length ? bound.map((b, i) => `
                <div class="cell">${ic('phone')}
                    <span class="grow"><span class="t">Устройство ${esc(b.device.slice(0, 8))}</span><span class="s">привязано ${day(b.bound_at)} · подключалось ${day(b.last_at)}</span></span>
                    <button type="button" class="btn btn-sm" onclick="askUnbind(${i})">Отвязать</button>
                </div>`).join('') : '<div class="cell dense"><span class="grow s">Пока ни одного. Место займёт первое устройство, которое подключится.</span></div>';
        }

        function askUnbind(index) {
            const client = activeClient, bound = client.bound_devices[index];
            document.getElementById('batchConfirmTitle').textContent = 'Отвязать устройство?';
            document.getElementById('batchConfirmMessage').textContent = `Устройство ${bound.device.slice(0, 8)} отключится и 10 минут не сможет подключиться с этим ключом. За это время подключите новое устройство или выключите VPN на старом: иначе старое снова займёт место. Если вы сами подключены с этого устройства, ваш VPN отключится.`;
            const btn = document.getElementById('batchConfirmSubmitBtn');
            btn.textContent = 'Отвязать';
            btn.className = 'btn btn-danger';
            btn.onclick = () => { document.getElementById('batchConfirmDlg').close(); unbindDevice(client, bound); };
            document.getElementById('batchConfirmDlg').showModal();
        }

        async function unbindDevice(client, bound) {
            try {
                const r = await fetch('/' + encodeURIComponent(adminUuid) + '/api' + '/clients/' + encodeURIComponent(client.password) + '/unbind', {
                    method: 'POST',
                    headers: { 'content-type': 'application/json' },
                    body: JSON.stringify({ device: bound.device, bound_at: bound.bound_at }),
                    signal: typeof AbortSignal !== 'undefined' && AbortSignal.timeout ? AbortSignal.timeout(8000) : undefined
                });
                // the old call, which unbinds nothing, answers ok too: only this word says it was done
                const done = r.ok ? (await r.json()).unbound : undefined;
                if (done === undefined) { showToast('Не удалось отвязать', true); return; }
                showToast(done ? 'Устройство отвязано' : 'Это устройство уже отвязано');
                client.bound_devices = client.bound_devices.filter(b => b !== bound);
                if (activeClient === client) renderBound(); // what is typed in the dialog stays
                await loadData();
            } catch (e) {
                // the VPN this page is open through may have been this device's: its answer never comes
                showToast('Сервер не ответил. Обновите страницу и проверьте, осталось ли устройство.', true);
                if (activeClient === client) document.getElementById('editClientModal').close();
            }
        }

        function askUnbindAll() {
            const client = activeClient;
            document.getElementById('batchConfirmTitle').textContent = 'Отвязать все устройства?';
            document.getElementById('batchConfirmMessage').textContent = `Все привязанные устройства (${client.bound_devices.length}) отключатся и 10 минут не смогут подключиться с этим ключом. За это время подключите новые устройства или выключите VPN на старых: иначе старые снова займут места. Если вы сами подключены через этот ключ, ваш VPN отключится.`;
            const btn = document.getElementById('batchConfirmSubmitBtn');
            btn.textContent = 'Отвязать все';
            btn.className = 'btn btn-danger';
            btn.onclick = () => { document.getElementById('batchConfirmDlg').close(); unbindAll(client); };
            document.getElementById('batchConfirmDlg').showModal();
        }

        async function unbindAll(client) {
            try {
                const r = await fetch('/' + encodeURIComponent(adminUuid) + '/api' + '/clients/' + encodeURIComponent(client.password) + '/unbind', {
                    method: 'POST',
                    headers: { 'content-type': 'application/json' },
                    body: JSON.stringify({ all: true }),
                    signal: typeof AbortSignal !== 'undefined' && AbortSignal.timeout ? AbortSignal.timeout(8000) : undefined
                });
                // how many went is the server's word: the list here may be older
                const done = r.ok ? (await r.json()).unbound : undefined;
                if (done === undefined) { showToast('Не удалось отвязать', true); return; }
                showToast(done ? `Отвязано устройств: ${done}` : 'Все устройства уже отвязаны');
                client.bound_devices = [];
                if (activeClient === client) renderBound(); // what is typed in the dialog stays
                await loadData();
            } catch (e) {
                // the VPN this page is open through may have been one of them: its answer never comes, and the list here is old
                showToast('Сервер не ответил. Обновите страницу и проверьте, остались ли устройства.', true);
                if (activeClient === client) document.getElementById('editClientModal').close();
            }
        }

        async function executeDeleteClient() {
            if (!activeClient) return;
            if (!confirm('Удалить клиента? Это действие необратимо.')) return;
            const client = activeClient;
            // another client's card may be open when the answer comes
            const close = () => { if (activeClient === client) document.getElementById('editClientModal').close(); };
            try {
                const r = await fetch('/' + encodeURIComponent(adminUuid) + '/api' + '/clients/' + encodeURIComponent(client.password), {
                    method: 'DELETE',
                    signal: typeof AbortSignal !== 'undefined' && AbortSignal.timeout ? AbortSignal.timeout(8000) : undefined
                });
                if (r.ok || r.status === 404) {
                    showToast('Клиент удалён');
                    close();
                    await loadData();
                } else showToast('Не удалось удалить', true);
            } catch (e) {
                // the VPN this page is open through may have been this client's: its answer never comes
                showToast('Сервер не ответил. Обновите страницу и проверьте, остался ли клиент.', true);
                close();
            }
        }

        async function saveClientChanges() {
            if (!activeClient) return;
            let name = document.getElementById('editName').value.trim();
            if (!name) {
                const existing = (currentData?.clients || []).filter(c => c.password !== activeClient.password).map(c => c.name);
                name = generateUniqueClientName(existing);
            }
            const typed = document.getElementById('editDays').value.trim();
            const days = typed === '' || typed === shownDays ? undefined : parseInt(typed, 10);
            const workers = activeClient.workers || 0;
            try {
                const r = await fetch('/' + encodeURIComponent(adminUuid) + '/api' + '/clients/' + encodeURIComponent(activeClient.password), {
                    method: 'PUT',
                    headers: { 'content-type': 'application/json' },
                    body: JSON.stringify({ name, days, workers })
                });
                if (r.ok) {
                    showToast('Изменения сохранены');
                    document.getElementById('editClientModal').close();
                    await loadData();
                } else {
                    const msg = await r.text().catch(() => '');
                    showToast(msg || 'Ошибка сохранения', true);
                }
            } catch (e) { showToast('Ошибка сети', true); }
        }

        function generateQrSvg(text) {
            try {
                const qr = qrcode(0, 'L');
                qr.addData(text);
                qr.make();
                return qr.createSvgTag({ cellSize: 4, margin: 2, scalable: true });
            } catch (e) {
                return '<div style="color: var(--danger); padding: 16px;">Ошибка генерации QR</div>';
            }
        }

        function openQrModalForActiveClient() {
            if (!activeClient) return;
            const link = activeClient.link || '';
            if (!link) { showToast('Ссылка клиента недоступна', true); return; }
            document.getElementById('qrDlgTitle').textContent = 'QR-код · ' + (activeClient.name || 'Клиент');
            document.getElementById('qrDlgLink').value = link;
            const container = document.getElementById('qrCodeContainer');
            container.innerHTML = generateQrSvg(link);
            showPlainLink(activeClient.link_plain);
            document.getElementById('qrDlg').showModal();
        }

        // card p3-swg-server §4: the link for other apps under the client's own, only while the two differ; the first is
        // then «Ссылка для CSQTT»
        function showPlainLink(plain) {
            document.getElementById('qrDlgPlainGroup').style.display = plain ? '' : 'none';
            document.getElementById('qrDlgLinkPlain').value = plain || '';
            document.getElementById('qrDlgLinkLabel').textContent = plain ? 'Ссылка для CSQTT' : 'Ссылка';
        }

        async function copyClientSubLink(subUuid, btn) {
            if (!subUuid) {
                showToast("У клиента нет ссылки подписки", true);
                return;
            }
            const url = window.location.origin + '/' + subUuid + '/sub';
            if (await copyToClipboard(url)) {
                if (btn) {
                    btn.style.color = 'var(--ok)';
                    setTimeout(() => { btn.style.color = ''; }, 1500);
                }
                showToast("Ссылка подписки скопирована");
            } else {
                showToast("Не удалось скопировать", true);
            }
        }

        async function copyQrLink(field) {
            const link = document.getElementById(field || 'qrDlgLink')?.value || '';
            if (await copyToClipboard(link)) {
                showToast('Ссылка скопирована');
            }
        }

        let hubSelectedPasswords = new Set();
        let currentHubFilterQuery = '';
        let groupVkHashes = '';

        function openLinksAndTokensDlg() {
            hubSelectedPasswords.clear();
            currentHubFilterQuery = '';
            const searchInput = document.getElementById('hubSearchInput');
            if (searchInput) searchInput.value = '';
            const clearBtn = document.getElementById('hubSearchClearBtn');
            if (clearBtn) clearBtn.style.display = 'none';

            groupVkHashes = currentData?.group?.vk_hashes || '';

            const hashesInput = document.getElementById('hubVkHashesInput');
            if (hashesInput) hashesInput.value = groupVkHashes;
            setWorkers('hubWorkersInput', currentData?.group?.workers);
            const selectAll = document.getElementById('hubSelectAll');
            if (selectAll) selectAll.checked = false;

            renderHubClientsList();
            updateHubSelectedCount();
            document.getElementById('linksAndTokensDlg').showModal();
        }

        async function autoSaveHubVkHashes() {
            const input = document.getElementById('hubVkHashesInput');
            const raw = input ? input.value.trim() : '';
            if (raw === groupVkHashes) return true;
            try {
                const r = await fetch('/' + encodeURIComponent(adminUuid) + '/api' + '/settings', {
                    method: 'POST',
                    headers: { 'content-type': 'application/json' },
                    body: JSON.stringify({ vk_hashes: raw })
                });
                if (r.ok) {
                    groupVkHashes = raw;
                    if (currentData && currentData.group) {
                        currentData.group.vk_hashes = raw;
                    }
                    await loadData();
                    renderHubClientsList();
                    return true;
                }
            } catch (e) {}
            return false;
        }

        async function applyHubVkTokenDirect() {
            // the server keeps no VK token (M-169): token mode hands out the owner's hashes, which the action checks
            promptBatchAction('token');
        }

        async function applyHubVkHashesDirect() {
            const input = document.getElementById('hubVkHashesInput');
            const raw = input ? input.value.trim() : '';
            const hashes = raw.split(',').map(s => s.trim()).filter(Boolean);
            if (!hashes.length || hashes.length > 6 || hashes.some(h => h.length < 16 || /\s/.test(h))) {
                showToast("Укажите от 1 до 6 корректных ссылок VK через запятую (каждая от 16 символов без пробелов)", true);
                return;
            }
            await autoSaveHubVkHashes();
            promptBatchAction('hashes');
        }

        async function applyHubWorkersDirect() {
            if (workersValue('hubWorkersInput') === null) return;
            promptBatchAction('workers');
        }

        function handleHubSearch(val) {
            currentHubFilterQuery = val.trim();
            const clearBtn = document.getElementById('hubSearchClearBtn');
            if (clearBtn) clearBtn.style.display = currentHubFilterQuery ? 'flex' : 'none';
            renderHubClientsList();
        }

        function clearHubSearch() {
            const searchInput = document.getElementById('hubSearchInput');
            if (searchInput) searchInput.value = '';
            const clearBtn = document.getElementById('hubSearchClearBtn');
            if (clearBtn) clearBtn.style.display = 'none';
            currentHubFilterQuery = '';
            renderHubClientsList();
        }

        function renderHubClientsList(preservedChecked = null) {
            const container = document.getElementById('hubClientsList');
            if (!container) return;
            if (preservedChecked !== null) {
                hubSelectedPasswords.clear();
                preservedChecked.forEach(p => hubSelectedPasswords.add(p));
            }
            const allClients = currentData?.clients || [];
            if (!allClients.length) {
                container.innerHTML = '<div style="color: var(--text-muted); text-align: center; padding: 24px;">Нет созданных клиентов</div>';
                updateHubSelectedCount();
                return;
            }

            const groupName = currentData?.group?.name || 'Группа';
            let displayClients = [];
            const q = currentHubFilterQuery;

            if (!q) {
                displayClients = allClients.map(c => ({
                    client: c,
                    groupName: groupName,
                    score: 0
                }));
            } else {
                const bracketMatch = q.match(/^(.*?)\((.*?)\)(.*)$/);
                let mode = 'name_only';
                let namePart = '';
                let groupPart = '';

                if (bracketMatch) {
                    const outside = (bracketMatch[1] + ' ' + bracketMatch[3]).trim();
                    const inside = bracketMatch[2].trim();
                    if (!outside) {
                        mode = 'group_only';
                        groupPart = inside;
                    } else {
                        mode = 'name_and_group';
                        namePart = outside;
                        groupPart = inside;
                    }
                } else {
                    const openIdx = q.lastIndexOf('(');
                    if (openIdx !== -1) {
                        const outside = q.slice(0, openIdx).trim();
                        const inside = q.slice(openIdx + 1).trim();
                        if (!outside) {
                            mode = 'group_only';
                            groupPart = inside;
                        } else {
                            mode = 'name_and_group';
                            namePart = outside;
                            groupPart = inside;
                        }
                    } else {
                        mode = 'name_only';
                        namePart = q;
                    }
                }

                const scored = [];
                for (const c of allClients) {
                    const cName = c.name || 'Клиент';
                    let score = 0;

                    if (mode === 'name_only') {
                        score = calcMatchScore(cName, namePart);
                    } else if (mode === 'group_only') {
                        if (groupName) {
                            if (!groupPart) {
                                score = 100;
                            } else {
                                score = calcMatchScore(groupName, groupPart);
                            }
                        }
                    } else if (mode === 'name_and_group') {
                        const nScore = namePart ? calcMatchScore(cName, namePart) : 0;
                        const gScore = (groupPart && groupName) ? calcMatchScore(groupName, groupPart) : 0;
                        if (nScore > 0 && gScore > 0) {
                            score = 2000 + nScore + gScore;
                        } else if (nScore > 0) {
                            score = nScore;
                        } else if (gScore > 0) {
                            score = gScore;
                        }
                    }

                    if (score > 0) {
                        scored.push({ client: c, groupName: groupName, score });
                    }
                }

                scored.sort((a, b) => b.score - a.score);
                displayClients = scored;
            }

            if (!displayClients.length) {
                container.innerHTML = `<div style="color: var(--text-muted); text-align: center; padding: 24px;">По запросу «<b>${esc(q)}</b>» ничего не найдено</div>`;
                updateHubSelectedCount();
                return;
            }

            container.innerHTML = displayClients.map(item => {
                const c = item.client;
                const link = c.link || '';
                const hashes = String(c.vk_hashes || '').trim();
                let chips = `<span class="chip sm">${c.vk_token ? 'ссылки группы' : hashes ? 'свои ссылки' : 'без ссылок'}</span>`;
                if (c.workers && c.workers >= 3) {
                    chips += `<span class="chip sm">потоки ${c.workers}</span>`;
                }
                const isChecked = hubSelectedPasswords.has(c.password);

                return `
                <div class="cell wrap-tags hub-row">
                    <input type="checkbox" class="hub-client-cb" value="${esc(c.password)}" ${isChecked ? 'checked' : ''} onchange="handleHubClientCbChange(this)" aria-label="${esc(c.name || 'Клиент')}">
                    <span class="grow">
                        <span class="t">${esc(c.name || 'Клиент')}</span>
                        <span class="s mono ell">${esc(link)}</span>
                    </span>
                    <span class="tags">${chips}</span>
                    <button class="ib sm" onclick="copyHubClientLink('${esc(c.password)}', this)" title="Копировать ссылку" aria-label="Копировать ссылку">${ic('copy')}</button>
                    <button class="ib sm" onclick="openQrModalForClient('${esc(c.password)}')" title="QR-код" aria-label="QR-код">${ic('qr')}</button>
                </div>
                `;
            }).join('');

            updateHubSelectedCount();
        }

        function handleHubClientCbChange(cb) {
            if (cb.checked) {
                hubSelectedPasswords.add(cb.value);
            } else {
                hubSelectedPasswords.delete(cb.value);
            }
            updateHubSelectedCount();
        }

        function toggleSelectAllHubClients(checked) {
            const cbs = document.querySelectorAll('.hub-client-cb');
            cbs.forEach(cb => {
                cb.checked = checked;
                if (checked) {
                    hubSelectedPasswords.add(cb.value);
                } else {
                    hubSelectedPasswords.delete(cb.value);
                }
            });
            updateHubSelectedCount();
        }

        function updateHubSelectedCount() {
            const visibleCbs = document.querySelectorAll('.hub-client-cb');
            const checkedCount = hubSelectedPasswords.size;
            const countEl = document.getElementById('hubSelectedCount');
            if (countEl) countEl.textContent = `· выбрано ${checkedCount}`;
            const selectAll = document.getElementById('hubSelectAll');
            if (selectAll) {
                selectAll.checked = (visibleCbs.length > 0 && Array.from(visibleCbs).every(cb => cb.checked));
            }
        }

        async function copyHubClientLink(password, btn = null) {
            const client = (currentData?.clients || []).find(c => c.password === password);
            if (!client) return;
            const link = client.link || '';
            if (!link) { showToast('Ссылка клиента недоступна', true); return; }
            if (await copyToClipboard(link)) {
                showToast("Ссылка скопирована");
                if (btn) {
                    const orig = btn.innerHTML;
                    btn.innerHTML = `<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" style="color: var(--ok);" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round"><polyline points="20 6 9 17 4 12"></polyline></svg>`;
                    setTimeout(() => { btn.innerHTML = orig; }, 1500);
                }
            } else {
                showToast("Не удалось скопировать", true);
            }
        }

        function openQrModalForClient(password) {
            const client = (currentData?.clients || []).find(c => c.password === password);
            if (!client) return;
            const link = client.link || '';
            if (!link) { showToast('Ссылка клиента недоступна', true); return; }
            document.getElementById('qrDlgTitle').textContent = 'QR-код · ' + (client.name || 'Клиент');
            document.getElementById('qrDlgLink').value = link;
            const container = document.getElementById('qrCodeContainer');
            container.innerHTML = generateQrSvg(link);
            showPlainLink(client.link_plain);
            document.getElementById('qrDlg').showModal();
        }

        let currentBatchAction = null;

        function promptBatchAction(action) {
            if (!hubSelectedPasswords.size) {
                const checkedCbs = Array.from(document.querySelectorAll('.hub-client-cb:checked'));
                checkedCbs.forEach(cb => hubSelectedPasswords.add(cb.value));
            }
            if (!hubSelectedPasswords.size) {
                showToast("Выберите хотя бы одного клиента", true);
                return;
            }
            const count = hubSelectedPasswords.size;
            const titleEl = document.getElementById('batchConfirmTitle');
            const msgEl = document.getElementById('batchConfirmMessage');
            const submitBtn = document.getElementById('batchConfirmSubmitBtn');

            if (action === 'token') {
                const ownerHashes = (document.getElementById('hubVkHashesInput')?.value || groupVkHashes || '').trim();
                if (!ownerHashes) {
                    showToast("Сначала укажите ссылки VK группы", true);
                    return;
                }
                titleEl.textContent = "Выдать ссылки группы";
                msgEl.textContent = `Выбранные клиенты (${count} шт.) получат ссылки VK группы? Их собственные ссылки VK будут очищены.`;
                submitBtn.textContent = "Выдать";
                submitBtn.className = "btn btn-primary";
            } else if (action === 'clear-token') {
                titleEl.textContent = "Не выдавать ссылки группы";
                msgEl.textContent = `Выбранные клиенты (${count} шт.) перестанут получать ссылки VK группы?`;
                submitBtn.textContent = "Выключить";
                submitBtn.className = "btn btn-danger";
            } else if (action === 'hashes') {
                const raw = (document.getElementById('hubVkHashesInput')?.value || groupVkHashes || '').trim();
                const hashes = raw.split(',').map(s => s.trim()).filter(Boolean);
                if (!hashes.length || hashes.length > 6 || hashes.some(h => h.length < 16 || /\s/.test(h))) {
                    showToast("Укажите от 1 до 6 корректных ссылок VK через запятую (каждая от 16 символов без пробелов)", true);
                    return;
                }
                titleEl.textContent = "Применить ссылки VK";
                msgEl.textContent = `Установить указанные ссылки VK для выбранных клиентов (${count} шт.)? Ссылки группы им выдаваться не будут.`;
                submitBtn.textContent = "Применить ссылки";
                submitBtn.className = "btn btn-primary";
            } else if (action === 'clear-hashes') {
                titleEl.textContent = "Очистить ссылки VK";
                msgEl.textContent = `Очистить ссылки VK для выбранных клиентов (${count} шт.)?`;
                submitBtn.textContent = "Очистить ссылки";
                submitBtn.className = "btn btn-danger";
            } else if (action === 'workers') {
                const w = workersValue('hubWorkersInput');
                if (w === null) return;
                titleEl.textContent = "Установить число потоков";
                msgEl.textContent = w === 0
                    ? `Убрать собственное ограничение потоков у выбранных клиентов (${count} шт.)? Останется ограничение группы.`
                    : `Установить потоки (${w}) для выбранных клиентов (${count} шт.)?`;
                submitBtn.textContent = "Установить число потоков";
                submitBtn.className = "btn btn-primary";
            } else if (action === 'clear-workers') {
                titleEl.textContent = "Сбросить число потоков";
                msgEl.textContent = `Убрать собственное ограничение потоков у выбранных клиентов (${count} шт.)? Останется ограничение группы.`;
                submitBtn.textContent = "Сбросить число потоков";
                submitBtn.className = "btn btn-danger";
            }
            currentBatchAction = action;
            submitBtn.onclick = executeBatchAction;
            document.getElementById('batchConfirmDlg').showModal();
        }

        async function executeBatchAction() {
            const action = currentBatchAction;
            if (!action) return;
            const checkedPasses = Array.from(hubSelectedPasswords);
            const clients = (currentData?.clients || []).filter(c => checkedPasses.includes(c.password));

            const submitBtn = document.getElementById('batchConfirmSubmitBtn');
            submitBtn.disabled = true;
            submitBtn.textContent = "Применение...";

            let hashesVal = null;
            let tokenVal = null;
            let workersVal = null;

            if (action === 'token') {
                tokenVal = true;
                hashesVal = '';
            } else if (action === 'clear-token') {
                tokenVal = false;
            } else if (action === 'hashes') {
                const raw = (document.getElementById('hubVkHashesInput')?.value || groupVkHashes || '').trim();
                hashesVal = raw.split(',').map(s => s.trim()).filter(Boolean).join(',');
                tokenVal = false;
            } else if (action === 'clear-hashes') {
                hashesVal = '';
            } else if (action === 'workers') {
                workersVal = workersValue('hubWorkersInput') ?? 0;
            } else if (action === 'clear-workers') {
                workersVal = 0;
                setWorkers('hubWorkersInput', 0);
            }

            try {
                let successCount = 0;
                for (const c of clients) {
                    const payload = {};
                    if (hashesVal !== null) payload.hash = hashesVal;
                    if (tokenVal !== null) payload.vk_token = tokenVal;
                    if (workersVal !== null) payload.workers = workersVal;

                    const r = await fetch('/' + encodeURIComponent(adminUuid) + '/api' + '/clients/' + encodeURIComponent(c.password), {
                        method: 'PUT',
                        headers: { 'content-type': 'application/json' },
                        body: JSON.stringify(payload)
                    });
                    if (r.ok) {
                        successCount++;
                    }
                }
                if (workersVal !== null) {
                    fetch('/' + encodeURIComponent(adminUuid) + '/api' + '/settings', {
                        method: 'POST',
                        headers: { 'content-type': 'application/json' },
                        body: JSON.stringify({ workers: workersVal })
                    }).catch(() => {});
                }
                document.getElementById('batchConfirmDlg').close();
                showToast(`Обновлено клиентов: ${successCount} из ${clients.length}`);
                await loadData();
                renderHubClientsList();
                updateHubSelectedCount();
            } finally {
                submitBtn.disabled = false;
            }
        }

        document.getElementById('linksAndTokensDlg')?.addEventListener('close', () => {
            hubSelectedPasswords.clear();
            const selectAll = document.getElementById('hubSelectAll');
            if (selectAll) selectAll.checked = false;
        });

        // a message outlives the dialog it was shown in: it goes to the dialog now on top, or to the page
        document.querySelectorAll('dialog').forEach(dlg => {
            dlg.addEventListener('close', () => {
                const t = document.getElementById('toast');
                if (t.parentElement === dlg) {
                    ((document.elementFromPoint(1, 1) || document.body).closest('dialog[open]') || document.body).appendChild(t);
                }
            });
        });

        loadData();
    </script>
</body>
</html>
"##,
);

const PANEL_HTML: &str = concat!(
    r##"
<!DOCTYPE html>
<html lang="ru">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <meta name="theme-color" content="#0a0a0c">
    <meta name="mobile-web-app-capable" content="yes">
    <meta name="apple-mobile-web-app-capable" content="yes">
    <meta name="apple-mobile-web-app-status-bar-style" content="black-translucent">
    <link rel="manifest" href="manifest.webmanifest">
    <link rel="icon" type="image/svg+xml" href="pwa-icon.svg">
    <link rel="apple-touch-icon" href="pwa-icon.svg">
    <link rel="icon" type="image/png" sizes="192x192" href="pwa-icon-192.png">
    <meta property="og:title" content="CSQTT">
    <meta property="og:type" content="website">
    <meta property="og:image" content="pwa-icon.svg">
    <title>CSQTT</title>
    <script src="qrcode.min.js"></script>
    <style>
"##,
    include_str!("web_panel.css"),
    r##"    </style>
</head>
<body>
    "##,
    icon_sprite!(),
    r##"
    <header>
        <div class="header-container">
            <div class="brand" aria-label="CSQTT">
                "##,
    brand_logo!(),
    r##"
                "##,
    brand_version!(),
    r##"
            </div>
            <div class="header-actions">
                <button class="btn-api" onclick="openApiDocsDlg()" title="API Документация">
                    <svg class="ic" viewBox="0 0 24 24" aria-hidden="true"><polyline points="16 18 22 12 16 6"></polyline><polyline points="8 6 2 12 8 18"></polyline></svg>
                    <span>API</span>
                </button>
                <button class="ib sm" onclick="toggleTheme()" title="Сменить тему" aria-label="Сменить тему">
                    <svg id="themeIcon" class="ic" viewBox="0 0 24 24" aria-hidden="true"><path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z"></path></svg>
                </button>
                <div class="version-badge">
                    <svg class="version-logo" viewBox="152 0 362 64" role="img" aria-label="v"##,
    env!("CARGO_PKG_VERSION"),
    r##" by amurcanov" fill="none" stroke="url(#versionLogoGradient)" stroke-width="6" stroke-linecap="round" stroke-linejoin="round">
                        "##,
    brand_by_art!(),
    r##"
                    </svg>
                    <span class="version-build">сборка SanityProtocol</span>
                </div>
            </div>
        </div>
    </header>
    <nav class="tabs-container" aria-label="Разделы">
        <div class="tabs">
            <button class="tab-btn active" data-tab="monitoring" onclick="switchTab('monitoring')"><svg class="ic" aria-hidden="true"><use href="#i-activity"></use></svg><span>Мониторинг</span></button>
            <button class="tab-btn" data-tab="clients" onclick="switchTab('clients')"><svg class="ic" aria-hidden="true"><use href="#i-users"></use></svg><span>Клиенты</span></button>
            <button class="tab-btn" data-tab="messages" onclick="switchTab('messages')"><svg class="ic" aria-hidden="true"><use href="#i-message"></use></svg><span>Сообщения</span></button>
            <button class="tab-btn" data-tab="logs" onclick="switchTab('logs')"><svg class="ic" aria-hidden="true"><use href="#i-terminal"></use></svg><span>Логи</span></button>
            <button class="tab-btn" data-tab="settings" onclick="switchTab('settings')"><svg class="ic" aria-hidden="true"><use href="#i-settings"></use></svg><span>Настройки</span></button>
        </div>
    </nav>
    <div id="restartRequiredBanner" class="restart-required-banner" role="status">
        <svg class="ic" aria-hidden="true"><use href="#i-alert"></use></svg><span class="grow">Изменения применятся после перезапуска CSQTT.</span>
        <button class="btn btn-sm" onclick="document.getElementById('rebootDlg').showModal()"><svg class="ic" aria-hidden="true"><use href="#i-refresh"></use></svg>Перезапустить</button>
    </div>

    <main>
        <div id="monitoring-section" style="display: none;">
            <div class="page">
                <div class="wh">
                    <h1>Мониторинг</h1>
                    <div class="wh-side">
                        <label for="updateIntervalSelect" class="s" title="С какой периодичностью панель обновляет данные мониторинга, потоков и трафика">Обновление</label>
                        <select id="updateIntervalSelect" class="sm" onchange="changeUpdateInterval()">
                            <option value="1000">1 сек</option>
                            <option value="3000" selected>3 сек</option>
                            <option value="5000">5 сек</option>
                            <option value="10000">10 сек</option>
                            <option value="15000">15 сек</option>
                            <option value="30000">30 сек</option>
                            <option value="60000">60 сек</option>
                            <option value="90000">90 сек</option>
                            <option value="120000">120 сек</option>
                        </select>
                    </div>
                </div>
                <!-- card p3-own-cert: only while the owner's new certificate is not taken -->
                <div class="note" id="certNotice" hidden><svg class="ic" aria-hidden="true"><use href="#i-alert"></use></svg><span class="grow"><span class="t b">Новый сертификат не принят</span><span class="s" id="certNoticeWhy"></span></span></div>
                <section class="dashboard">
                    <div class="card stat-card">
                        <div class="stat-header"><svg class="ic" aria-hidden="true"><use href="#i-server"></use></svg><span class="stat-label">Сервер</span></div>
                        <div class="stat-value" id="status_val">...</div>
                        <div class="stat-sub" id="status_uptime">Загрузка...</div>
                    </div>
                    <div class="card stat-card">
                        <div class="stat-header"><svg class="ic" aria-hidden="true"><use href="#i-activity"></use></svg><span class="stat-label">Потоки</span></div>
                        <div class="stat-value" id="active_val">0</div>
                        <div class="stat-sub">активных по всем ключам</div>
                    </div>
                    <div class="card stat-card cpu-card">
                        <div class="stat-header"><svg class="ic" aria-hidden="true"><use href="#i-cpu"></use></svg><span class="stat-label">CPU</span></div>
                        <div class="stat-value" id="cpu_val">0% / 100%</div>
                        <div class="progress-bar"><div class="progress-fill" id="cpu_bar" style="width: 0%"></div></div>
                        <div class="stat-sub">нагрузка сервера</div>
                    </div>
                    <div class="card stat-card memory-card">
                        <div class="stat-header"><svg class="ic" aria-hidden="true"><use href="#i-drive"></use></svg><span class="stat-label">ОЗУ</span></div>
                        <div class="stat-value" id="ram_val">0 MB</div>
                        <div class="stat-sub" id="ram_detail">Использование памяти</div>
                    </div>
                    <div class="card stat-card traffic-card">
                        <div class="stat-header"><svg class="ic" aria-hidden="true"><use href="#i-updown"></use></svg><span class="stat-label">Трафик</span></div>
                        <div class="stat-value"><span id="traffic_up">↑ 0 B</span> · <span id="traffic_down">↓ 0 B</span></div>
                        <div class="stat-sub" id="traffic_ingress">RX 0 · TX 0</div>
                    </div>
                </section>
            </div>
        </div>

        <div id="clients-section" style="display: none;">
            <div class="page">
                <div class="wh">
                    <h1>Клиенты</h1>
                    <span class="s" id="clientsCount"></span>
                </div>
                <div class="wbar">
                    <div class="search">
                        <svg class="ic" aria-hidden="true"><use href="#i-search"></use></svg>
                        <input type="text" id="mainSearchInput" placeholder="Поиск клиентов и групп" aria-label="Поиск клиентов и групп" oninput="handleMainSearch(this.value)">
                        <button class="ib sm" id="mainSearchClearBtn" onclick="clearMainSearch()" style="display: none;" title="Очистить" aria-label="Очистить"><svg class="ic" aria-hidden="true"><use href="#i-x"></use></svg></button>
                    </div>
                    <button class="btn" onclick="openLinksAndTokensDlg()"><svg class="ic" aria-hidden="true"><use href="#i-link"></use></svg>Настройка ссылок</button>
                    <button class="btn" onclick="openRoutingRulesDlg()"><svg class="ic" aria-hidden="true"><use href="#i-list"></use></svg>Маршруты</button>
                    <button class="btn" onclick="openNewGroupDlg()"><svg class="ic" aria-hidden="true"><use href="#i-users"></use></svg>Создать группу</button>
                    <button class="btn btn-primary" onclick="openNewClientDlg()"><svg class="ic" aria-hidden="true"><use href="#i-plus"></use></svg>Создать доступ</button>
                </div>
                <div class="seg" id="clientsFilter" role="group" aria-label="Показать">
                    <button type="button" data-filter="" onclick="filterClients(this.dataset.filter)"></button>
                    <button type="button" data-filter="on" onclick="filterClients(this.dataset.filter)"></button>
                    <button type="button" data-filter="expired" onclick="filterClients(this.dataset.filter)"></button>
                </div>
                <div class="note" id="clientsExpiredNote" hidden><svg class="ic" aria-hidden="true"><use href="#i-clock"></use></svg><span class="grow"><span class="t b" id="clientsExpiredCount"></span><span class="s">Они не подключаются, пока вы их не продлите. Если скрыть, напомним, когда срок истечёт у кого-то ещё.</span></span><button class="btn btn-sm" type="button" onclick="hideExpired()">Скрыть</button></div>
                <div id="clientsCards" class="client-cards-grid"></div>
            </div>
        </div>

        <div id="messages-section" style="display: none;">
            <div class="page">
                <div class="wh">
                    <h1>Сообщения</h1>
                </div>
                <div class="notice-grid">
                    <div class="card">
                        <h3>Новое сообщение</h3>
            <div class="input-group">
                <label for="noticeText">Текст</label>
                <textarea id="noticeText" class="plain" rows="4" maxlength="1000" placeholder="Что сказать клиентам" oninput="noticeTextChanged('notice')"></textarea>
                <span class="hint cnt" id="noticeTextCount">0 / 1000</span>
                <span class="hint">Только текст; ссылки в приложении не нажимаются.</span>
                <span class="hint">Покажут только новые версии приложения: в старых сообщение не будет доставлено.</span>
            </div>
            <span class="sec">Кому</span>
            <div class="seg" data-for="noticeTo" role="group" aria-label="Кому">
                <button type="button" data-value="all">Всем</button>
                <button type="button" data-value="group">Группе</button>
                <button type="button" data-value="passwords">Выбранным</button>
            </div>
            <select id="noticeTo" onchange="noticeToChanged('notice')" hidden>
                <option value="all">Всем</option>
                <option value="group">Группе</option>
                <option value="passwords">Выбранным</option>
            </select>
            <div class="input-group" id="noticeGroupBox" style="display: none;">
                <select id="noticeGroup" aria-label="Группа" onchange="noticeGroupHint('notice')"></select>
                <span class="hint" id="noticeGroupHint"></span>
            </div>
            <div class="notice-pick" id="noticePickBox" style="display: none;">
                <div class="search">
                    <svg class="ic" aria-hidden="true"><use href="#i-search"></use></svg>
                    <input type="text" id="noticePickSearch" placeholder="Найти клиента" aria-label="Найти клиента" oninput="renderNoticePick('notice')">
                </div>
                <div class="cells scroll" id="noticePickList"></div>
                <span class="hint" id="noticePickCount">Выбрано: 0</span>
            </div>
                        <div class="grid2">
                            <div class="input-group">
                                <label for="noticeDays">Показывать</label>
                                <select id="noticeDays">
                                    <option value="1">1 день</option>
                                    <option value="3">3 дня</option>
                                    <option value="7" selected>7 дней</option>
                                    <option value="14">14 дней</option>
                                    <option value="30">30 дней</option>
                                    <option value="90">90 дней</option>
                                </select>
                                <span class="hint">не дольше 90 дней</span>
                            </div>
                        </div>
                        <span class="hint cnt" id="noticeFullLine" style="display: none;">Активных уже 20 — удалите одно, чтобы отправить новое.</span>
                        <div class="dlg-actions">
                            <button class="btn btn-primary btn-wide" id="noticeSendBtn" onclick="sendNotice()"><svg class="ic" aria-hidden="true"><use href="#i-send"></use></svg>Отправить</button>
                        </div>
                    </div>
                    <div class="notice-list">
                        <span class="sec" id="noticeCount">Активные сообщения · 0 из 20</span>
                        <div id="noticeCards" class="notice-list"></div>
                    </div>
                </div>
            </div>
        </div>

        <div id="logs-section" style="display: none;">
            <div class="page">
                <div class="wh">
                    <h1>Логи</h1>
                    <div class="wh-side">
                        <label for="loggingActiveToggle" class="s">Логирование</label>
                        <label class="switch">
                            <input type="checkbox" id="loggingActiveToggle" onchange="toggleLoggingActive()">
                            <span class="slider"></span>
                        </label>
                    </div>
                </div>
                <div class="wbar">
                    <span class="s mono ell log-path" id="logFilePath" title="Путь: /etc/csqtt/csqtt.log">Путь: /etc/csqtt/csqtt.log</span>
                    <span class="btns">
                        <a class="btn btn-sm" id="downloadLogBtn" href="/api/logs/download" download><svg class="ic" aria-hidden="true"><use href="#i-download"></use></svg>Скачать</a>
                        <button class="btn btn-sm danger" onclick="clearLogs()" title="Очистить логи"><svg class="ic" aria-hidden="true"><use href="#i-trash"></use></svg>Очистить</button>
                    </span>
                </div>
                <div id="logConsole"></div>
            </div>
        </div>

        <div id="settings-section" style="display: none;">
            <div class="page">
                <div class="wh">
                    <h1>Настройки</h1>
                    <button class="btn btn-sm" onclick="logout()"><svg class="ic" aria-hidden="true"><use href="#i-power"></use></svg>Выйти</button>
                </div>
                <div class="settings-grid">
                    <div class="card setting-card">
                        <h3>Главный пароль</h3>
                        <div class="input-group">
                            <label for="mainpass">Пароль владельца</label>
                            <div class="field-row">
                                <input id="mainpass" type="password" autocomplete="new-password" spellcheck="false">
                                <button class="ib sm" type="button" onclick="togglePasswordReveal('mainpass', this)" title="Показать пароль" aria-label="Показать пароль"><svg class="ic" aria-hidden="true"><use href="#i-eye"></use></svg></button>
                            </div>
                        </div>
                        <div class="dlg-actions">
                            <button id="saveMainPasswordBtn" class="btn btn-tonal btn-wide" onclick="saveMainPassword()" disabled>Сохранить</button>
                        </div>
                    </div>
                    <div class="card setting-card">
                        <h3>DNS для клиентов</h3>
                        <div class="input-group">
                            <label for="dns_provider">Адреса</label>
                            <div id="dns_selection" class="dns-selection">
                            <select id="dns_provider">
                                <option value="custom">Ручной DNS</option>
                                <option value="yandex" selected>Yandex DNS</option>
                                <option value="cloudflare">Cloudflare DNS</option>
                                <option value="google">Google DNS</option>
                                <option value="adguard">AdGuard DNS</option>
                                <option value="xbox">Xbox DNS</option>
                                <option value="comms">Comms DNS</option>
                                <option value="geohide">Geohide DNS</option>
                                <option value="quad9">Quad9 DNS</option>
                                <option value="opendns">OpenDNS</option>
                                <option value="rostelecom">Rostelecom DNS</option>
                                <option value="nextdns">NextDNS</option>
                                <option value="bizone">BI.ZONE DNS</option>
                                <option value="nsdi">НСДИ DNS</option>
                            </select>
                            <input id="dns_manual" class="dns-manual-input" type="text" inputmode="decimal" autocomplete="off" spellcheck="false" placeholder="ipv4,ipv4" aria-label="Ручной DNS">
                            </div>
                        </div>
                        <div class="dlg-actions">
                            <button id="saveDnsBtn" class="btn btn-tonal btn-wide" onclick="saveDnsSettings()" disabled>Применить</button>
                        </div>
                    </div>
                    <div class="card setting-card switch-card" id="deviceAccessCard">
                        <h3>Доступ устройств</h3>
                        <div class="input-group">
                            <label for="server_device_limit">Подключений одновременно</label>
                            <div class="row-save">
                                <input type="number" id="server_device_limit" min="1" max="100" step="1" inputmode="numeric" required oninput="serverDeviceLimitChanged()">
                                <button id="saveDeviceLimitBtn" class="btn btn-tonal" onclick="saveServerDeviceLimit()" disabled>Сохранить</button>
                            </div>
                            <span class="hint">устройств на один ключ, <span class="nb">1–100</span> · для ключей, у которых нет своего числа или числа группы</span>
                        </div>
                        <div class="hr"></div>
                        <div class="toggle-row">
                            <label for="strictAppsToggle">Только новые приложения</label>
                            <label class="switch">
                                <input type="checkbox" id="strictAppsToggle" disabled onchange="toggleOwnerSwitch('strict')">
                                <span class="slider"></span>
                            </label>
                        </div>
                        <span class="s">Сервер примет только приложения, которые соблюдают лимиты, обязательные правила и настройки клиентов. Старые приложения не подключатся.</span>
                        <div class="cells">
                            <div class="cell dense"><svg class="ic" aria-hidden="true"><use id="strictAppsIcon" href="#i-check"></use></svg><span class="grow"><span class="t" id="strictAppsLine"></span></span><button class="ib sm" type="button" title="Подробнее" aria-label="Подробнее" onclick="openOwnerSwitchDlg('strict')"><svg class="ic" aria-hidden="true"><use href="#i-help"></use></svg></button></div>
                        </div>
                        <div class="hr"></div>
                        <div class="toggle-row">
                            <label for="bindDevicesToggle">Привязка к устройству</label>
                            <label class="switch">
                                <input type="checkbox" id="bindDevicesToggle" disabled onchange="toggleOwnerSwitch('bind')">
                                <span class="slider"></span>
                            </label>
                        </div>
                        <span class="s">Ключ работает только на тех устройствах, где его включили первыми. Мест столько, сколько подключений одновременно; чтобы перейти на другое устройство, старое нужно отвязать. Старые приложения не подключатся.</span>
                        <span class="hint" id="bindOwnCounts"></span>
                        <div class="cells">
                            <div class="cell dense"><svg class="ic" aria-hidden="true"><use id="bindDevicesIcon" href="#i-check"></use></svg><span class="grow"><span class="t" id="bindDevicesLine"></span></span><button class="ib sm" type="button" title="Подробнее" aria-label="Подробнее" onclick="openOwnerSwitchDlg('bind')"><svg class="ic" aria-hidden="true"><use href="#i-help"></use></svg></button></div>
                        </div>
                        <span class="hint" id="ownerSwitchSince" hidden></span>
                    </div>
                    <div class="card setting-card" id="clientSetCard">
                        <h3>Настройки клиентов</h3>
                        <span class="s">Что задано здесь, пользователь изменить не может. Действует со следующего подключения.</span>
                        <div class="input-group">
                            <label for="setCalls">Звонки</label>
                            <select id="setCalls" onchange="clientSetChanged()">
                                <option value="">Выбирает пользователь</option>
                                <option value="server" id="setCallsServer">Как на сервере</option>
                            </select>
                        </div>
                        <div class="input-group">
                            <label for="setProv">Провайдер</label>
                            <select id="setProv" onchange="clientSetChanged()">
                                <option value="">Выбирает пользователь</option>
                                <option value="server" id="setProvServer">Как на сервере</option>
                            </select>
                        </div>
                        <div class="input-group">
                            <label for="setStreams">Потоки</label>
                            <div class="row-save">
                                <select id="setStreams" onchange="clientSetChanged()">
                                    <option value="">Выбирает пользователь</option>
                                    <option value="0">Динамически</option>
                                    <option value="count">Точное число</option>
                                </select>
                                <input type="number" id="setStreamsCount" min="3" max="100" step="1" inputmode="numeric" required aria-label="Число потоков" oninput="clientSetChanged()" style="display: none;">
                            </div>
                            <span class="hint" id="setStreamsHint" style="display: none;">на каждое подключение, 3–100 · не больше ограничения ключа</span>
                        </div>
                        <div class="input-group">
                            <label for="setDns">DNS</label>
                            <select id="setDns" onchange="clientSetChanged()">
                                <option value="">Выбирает пользователь</option>
                                <option value="server" id="setDnsServer">Как на сервере</option>
                            </select>
                        </div>
                        <div class="input-group">
                            <label for="setLan">Локальная сеть напрямую</label>
                            <select id="setLan" onchange="clientSetChanged()">
                                <option value="">Выбирает пользователь</option>
                                <option value="on">Включена</option>
                                <option value="off">Выключена</option>
                            </select>
                        </div>
                        <span class="hint" id="clientSetOldApps">Старые приложения этого не соблюдают. Чтобы сервер их не пускал, включите «Только новые приложения».</span>
                        <div class="dlg-actions">
                            <button id="saveClientSetBtn" class="btn btn-tonal btn-wide" onclick="saveClientSet()" disabled>Сохранить</button>
                        </div>
                    </div>
                    <div class="card setting-card">
                        <h3>Автоперезапуск сервера</h3>
                        <div class="input-group">
                            <label for="auto_restart_interval">Интервал</label>
                            <select id="auto_restart_interval">
                                <option value="0" selected>Отключено</option>
                                <option value="12">12 часов</option>
                                <option value="24">24 часа</option>
                                <option value="48">48 часов</option>
                                <option value="72">72 часа</option>
                            </select>
                        </div>
                        <div class="dlg-actions">
                            <button class="btn btn-sm" onclick="document.getElementById('rebootDlg').showModal()"><svg class="ic" aria-hidden="true"><use href="#i-refresh"></use></svg>Перезапустить сейчас</button>
                            <button id="saveAutoRestartIntervalBtn" class="btn btn-tonal btn-wide" onclick="saveAutoRestartInterval()" disabled>Сохранить</button>
                        </div>
                    </div>
                    <div class="card setting-card" id="backupCard">
                        <h3>Резервная копия</h3>
                        <span class="s">Файл, из которого этот сервер можно собрать заново: клиенты, группы, правила и настройки.</span>
                        <div class="note calm" id="backupRestored" hidden></div>
                        <div class="btns">
                            <button class="btn btn-tonal grow" onclick="openBackupDlg()"><svg class="ic" aria-hidden="true"><use href="#i-download"></use></svg>Сохранить копию</button>
                            <button class="btn grow" onclick="openRestoreDlg()"><svg class="ic" aria-hidden="true"><use href="#i-upload"></use></svg>Восстановить из копии</button>
                        </div>
                        <button class="btn btn-ghost btn-sm" style="align-self: flex-start" onclick="document.getElementById('restoreHelpDlg').showModal()"><svg class="ic" aria-hidden="true"><use href="#i-help"></use></svg>Как восстановить</button>
                    </div>
                    <div class="card setting-card switch-card" id="iceLockCard">
                        <h3>Защита от сканеров</h3>
                        <div class="toggle-row">
                            <label for="iceLockToggle">Только приложения с проверкой</label>
                            <label class="switch">
                                <input type="checkbox" id="iceLockToggle" onchange="toggleIceSwitch('dtls')">
                                <span class="slider"></span>
                            </label>
                        </div>
                        <span class="s">Проверка по DTLS: по DTLS сервер ответит только приложениям с проверкой. Сканеры и старые приложения не получат ответа.</span>
                        <div class="cells">
                            <div class="cell dense"><svg class="ic" aria-hidden="true"><use id="iceLockIcon" href="#i-alert"></use></svg><span class="grow"><span class="t" id="iceLockLine"></span></span><button class="ib sm" type="button" title="Подробнее" aria-label="Подробнее" onclick="openIceLockDlg('dtls')"><svg class="ic" aria-hidden="true"><use href="#i-help"></use></svg></button></div>
                        </div>
                        <div class="hr"></div>
                        <div class="toggle-row">
                            <label for="dtlsOnlyToggle">Без WRAP</label>
                            <label class="switch">
                                <input type="checkbox" id="dtlsOnlyToggle" onchange="toggleIceSwitch('wrap')">
                                <span class="slider"></span>
                            </label>
                        </div>
                        <span class="s">Только DTLS: подключения по WRAP-SRTP сервер не примет. По WRAP подключаются старые приложения и профили, где он выбран.</span>
                        <div class="cells">
                            <div class="cell dense"><svg class="ic" aria-hidden="true"><use id="dtlsOnlyIcon" href="#i-alert"></use></svg><span class="grow"><span class="t" id="dtlsOnlyLine"></span></span><button class="ib sm" type="button" title="Подробнее" aria-label="Подробнее" onclick="openIceLockDlg('wrap')"><svg class="ic" aria-hidden="true"><use href="#i-help"></use></svg></button></div>
                        </div>
                        <span class="hint" id="iceLockSince" hidden></span>
                    </div>
                    <div class="card setting-card local-proxy-panel">
                        <div class="ch">
                            <h3>Локальный прокси SOCKS5 UDP</h3>
                            <span class="btns">
                                <button class="ib sm" type="button" aria-label="Что такое локальный SOCKS5 UDP" title="Что такое локальный SOCKS5 UDP" onclick="document.getElementById('localProxyInfoDlg').showModal()"><svg class="ic" aria-hidden="true"><use href="#i-help"></use></svg></button>
                                <button class="ib sm" type="button" aria-label="Добавить профиль" title="Добавить профиль" onclick="openProfileDlg()"><svg class="ic" aria-hidden="true"><use href="#i-plus"></use></svg></button>
                            </span>
                        </div>
                        <span class="s">Трафик клиентов уходит через SOCKS5 на этом сервере, например в 3x-ui.</span>
                        <div id="proxyProfilesList" class="cells proxy-profiles"></div>
                    </div>
                    <!-- card p3-server-panel-fixes (the operator, 2026-12-13: «Make the panel's О панели same as app's О приложении (but
                         in panels look and feel of course)»): the app's sections and words (AboutScreens.kt, strings about_*,
                         Constants.Links); the version is this server's; «Собрать отчёт» is the phone's and stays there -->
                    <div class="card about-card">
                        <h3>О панели</h3>
                        <div class="about-head">
                            <span class="about-mark" aria-hidden="true"><svg viewBox="12 6 154 166"><path fill="currentColor" fill-rule="evenodd" d="M79,11 L66,15 L48,25 L40,32 L27,49 L21,62 L17,78 L17,98 L19,108 L22,117 L33,136 L40,144 L56,156 L66,161 L84,166 L108,166 L118,164 L127,161 L143,152 L157,139 L160,135 L160,133 L137,116 L135,116 L123,128 L113,133 L106,135 L100,135 L99,136 L87,135 L73,130 L67,126 L57,116 L51,105 L48,93 L48,83 L51,71 L58,59 L67,50 L83,42 L105,41 L115,44 L129,53 L136,61 L160,44 L160,42 L155,35 L144,25 L135,19 L124,14 L108,10 Z M219,13 L208,18 L201,23 L191,35 L186,49 L186,66 L188,73 L193,82 L200,89 L208,94 L219,98 L248,103 L264,108 L270,113 L272,117 L272,125 L267,132 L260,136 L255,137 L234,137 L220,133 L212,129 L199,119 L181,141 L199,155 L212,161 L222,164 L232,165 L233,166 L257,166 L276,161 L285,156 L292,150 L298,142 L302,132 L303,112 L297,97 L287,87 L276,81 L258,76 L234,72 L224,68 L218,63 L216,58 L217,50 L222,44 L228,41 L237,39 L248,39 L258,41 L268,45 L279,53 L281,53 L299,32 L285,21 L270,14 L259,11 L233,10 Z M354,25 L344,34 L333,49 L328,60 L324,74 L324,79 L323,80 L324,103 L329,119 L336,132 L349,147 L360,155 L372,161 L391,166 L414,166 L430,162 L442,156 L460,174 L478,156 L462,140 L469,131 L474,122 L479,109 L481,99 L481,77 L479,68 L474,54 L466,41 L453,27 L441,19 L430,14 L414,10 L385,11 L372,15 Z M389,42 L411,41 L427,47 L442,61 L449,76 L450,96 L447,106 L444,112 L439,118 L421,100 L404,116 L405,119 L418,132 L416,134 L399,136 L385,133 L377,129 L363,116 L355,99 L354,83 L357,71 L361,63 L373,50 L379,46 Z M496,13 L496,44 L536,44 L537,45 L537,163 L568,163 L568,45 L569,44 L609,44 L610,43 L610,13 Z M628,13 L627,14 L627,37 L628,38 L627,43 L628,44 L666,44 L667,45 L667,163 L698,163 L699,162 L699,45 L700,44 L738,44 L738,13 Z"></path></svg></span>
                            <span class="grow"><span class="t">CSQTT "##,
    env!("CARGO_PKG_VERSION"),
    r##"</span><span class="s">сборка SanityProtocol</span><span class="s">на основе csqtt от amurcanov</span></span>
                        </div>
                        <span class="sec">Над проектом работали</span>
                        <div class="cells">
                            <a class="cell" href="https://github.com/amurcanov" target="_blank" rel="noopener noreferrer">
                                <span class="about-ini" aria-hidden="true">A</span><span class="grow"><span class="t">amurcanov</span><span class="s">создатель оригинала CSQTT</span></span><svg class="ic" aria-hidden="true"><use href="#i-external"></use></svg>
                            </a>
                            <a class="cell" href="https://github.com/SanityProtocol" target="_blank" rel="noopener noreferrer">
                                <span class="about-ini" aria-hidden="true">SP</span><span class="grow"><span class="t">SanityProtocol</span><span class="s">эта сборка: приложение, сервер, установка</span></span><svg class="ic" aria-hidden="true"><use href="#i-external"></use></svg>
                            </a>
                        </div>
                        <span class="sec">Ссылки</span>
                        <div class="cells">
                            <a class="cell" href="https://github.com/SanityProtocol/csqtt" target="_blank" rel="noopener noreferrer">
                                <svg class="ic" aria-hidden="true"><use href="#i-code"></use></svg><span class="grow"><span class="t">Исходный код на GitHub</span></span><svg class="ic" aria-hidden="true"><use href="#i-external"></use></svg>
                            </a>
                            <a class="cell" href="https://t.me/swgPanel" target="_blank" rel="noopener noreferrer">
                                <svg class="ic" aria-hidden="true"><use href="#i-send"></use></svg><span class="grow"><span class="t">Telegram-канал</span><span class="s">t.me/swgPanel</span></span><svg class="ic" aria-hidden="true"><use href="#i-external"></use></svg>
                            </a>
                            <a class="cell" href="https://github.com/SanityProtocol/csqtt/issues" target="_blank" rel="noopener noreferrer">
                                <svg class="ic" aria-hidden="true"><use href="#i-search"></use></svg><span class="grow"><span class="t">Открыть существующие задачи</span></span><svg class="ic" aria-hidden="true"><use href="#i-external"></use></svg>
                            </a>
                            <a class="cell" href="https://github.com/SanityProtocol/csqtt/issues/new" target="_blank" rel="noopener noreferrer">
                                <svg class="ic" aria-hidden="true"><use href="#i-alert"></use></svg><span class="grow"><span class="t">Сообщить об ошибке или сбое</span></span><svg class="ic" aria-hidden="true"><use href="#i-external"></use></svg>
                            </a>
                        </div>
                        <span class="sec">Лицензия</span>
                        <div class="cells">
                            <button class="cell" type="button" onclick="openLicenceDlg()">
                                <svg class="ic" aria-hidden="true"><use href="#i-shield"></use></svg><span class="grow"><span class="t">PolyForm Noncommercial 1.0.0</span><span class="s">© amurcanov · условия использования</span></span><svg class="ic" aria-hidden="true"><use href="#i-chevron-right"></use></svg>
                            </button>
                            <button class="cell" type="button" onclick="openThirdPartyDlg()">
                                <svg class="ic" aria-hidden="true"><use href="#i-list"></use></svg><span class="grow"><span class="t">Сторонние компоненты</span><span class="s">библиотеки, из которых собран сервер, и их лицензии</span></span><svg class="ic" aria-hidden="true"><use href="#i-chevron-right"></use></svg>
                            </button>
                        </div>
                    </div>
                </div>
            </div>
        </div>
    </main>

    <dialog id="confirmDlg" class="w440">
        <h2 id="confirmTitle">Подтверждение</h2>
        <p id="confirmMessage"></p>
        <div class="dlg-actions">
            <button class="btn btn-ghost" onclick="document.getElementById('confirmDlg').close()">Отмена</button>
            <button class="btn btn-primary" id="confirmActionBtn">Подтвердить</button>
        </div>
    </dialog>

    <dialog id="iceLockDlg" class="w440">
        <h2 id="iceLockDlgTitle">Кто не подключается по DTLS</h2>
        <div id="iceLockDlgBody"></div>
        <div class="dlg-actions">
            <button class="btn btn-ghost" onclick="document.getElementById('iceLockDlg').close()">Закрыть</button>
        </div>
    </dialog>

    <dialog id="iceLockConfirmDlg" class="w440">
        <h2 id="iceLockConfirmTitle">Включить «Только приложения с проверкой»?</h2>
        <p id="iceLockConfirmText"></p>
        <div class="cells scroll" id="iceLockConfirmKeys"></div>
        <div class="dlg-actions">
            <button class="btn btn-ghost" onclick="document.getElementById('iceLockConfirmDlg').close()">Отмена</button>
            <button class="btn btn-primary" id="iceLockConfirmBtn">Включить</button>
        </div>
    </dialog>

    <dialog id="localProxyInfoDlg">
        <h2>SOCKS5 UDP</h2>
        <ul class="proxy-info-list">
            <li><strong>Зачем нужно?</strong> Маршрутизировать трафик из CSQTT в Xray, 3x-ui и другие панели. Это нужно, чтобы маршрутизировать трафик через geoip/geodat и работать с любыми возможностями ваших панелей.</li>
            <li><strong>Как работает?</strong> CSQTT передаёт TCP и UDP клиентов в SOCKS5 по адресу и порту профиля. Если прокси недоступен — как выбрано в профиле: трафик клиентов блокируется (так по умолчанию) или идёт напрямую с сервера.</li>
            <li><strong>Как настроить?</strong> В соответствующем ядре или веб-панели заранее создайте инбаунд SOCKS5-прокси (в некоторых панелях он может называться mixed) с предпочитаемым портом и включите UDP в настройках прокси. Затем добавьте здесь профиль с тем же адресом и портом (и логином с паролем, если они заданы).</li>
        </ul>
        <div class="dlg-actions">
            <button class="btn btn-wide" onclick="document.getElementById('localProxyInfoDlg').close()">Понятно</button>
        </div>
    </dialog>

    <!-- card p3-swg-server (the operator, 2026-12-16: users must know how to get the server's sign-ins): the paths the app and a
         browser give — the app's own buttons by name; a browser's cookies as the app's sign-in reads them (VK: what the
         browser sends to login.vk.ru, VkWebToken.COOKIE_ORIGIN; Dion: the two cookies dion_server's give takes) -->
    <dialog id="vkAccountInfoDlg">
        <h2>Аккаунт VK для сервера</h2>
        <ul class="proxy-info-list">
            <li><strong>Через вход VK — проще всего.</strong> Откройте <a href="https://oauth.vk.ru/authorize?client_id=7793118&amp;scope=1073737727&amp;redirect_uri=https%3A%2F%2Foauth.vk.ru%2Fblank.html&amp;display=page&amp;response_type=token&amp;revoke=1&amp;v=5.199" target="_blank" rel="noopener noreferrer">вход VK</a>, войдите аккаунтом для сервера и разрешите доступ (если в браузере открыт ваш личный VK — откройте ссылку в другом браузере). Откроется страница oauth.vk.ru/blank.html с просьбой не копировать адрес. Скопируйте весь адрес из адресной строки — он начинается с https://oauth.vk.ru/blank.html#access_token= — и вставьте его в поле «Аккаунт VK сервера». Если в адресе вместо access_token стоит silent_token, откройте вход VK ещё раз в том же браузере.</li>
            <li><strong>С телефона.</strong> В приложении CSQTT войдите в VK, затем на вкладке «Сервер» у этого сервера: «Аккаунт VK сервера» → «Перенести аккаунт с телефона».</li>
            <li><strong>Другой способ: cookie из браузера.</strong> Откройте vk.com в обычном окне браузера и войдите. Откройте инструменты разработчика (F12) → «Сеть», в фильтре наберите login.vk.ru и обновите страницу. Выберите любой запрос к login.vk.ru и скопируйте из заголовков запроса значение Cookie — его и вставьте. Не выходите из VK в этом браузере: выход обрывает и вход сервера.</li>
            <li><strong>Какой аккаунт?</strong> Лучше отдельный, не ваш личный: сервер входит им в звонки, когда VK закрывает вход гостям. Адрес после входа — полный доступ к аккаунту: никому его не передавайте. Подойдёт и токен vk1.a.…, если он у вас уже есть.</li>
        </ul>
        <div class="dlg-actions">
            <button class="btn btn-wide" onclick="document.getElementById('vkAccountInfoDlg').close()">Понятно</button>
        </div>
    </dialog>

    <dialog id="dionAccountInfoDlg">
        <h2>Вход в Dion для сервера</h2>
        <ul class="proxy-info-list">
            <li><strong>С телефона — проще всего.</strong> В приложении CSQTT на вкладке «Сервер» у этого сервера: «Аккаунт Dion сервера» → «Войти в Dion». Вход уходит на сервер и на телефоне не остаётся.</li>
            <li><strong>Из браузера на компьютере.</strong> Откройте dion.vc в приватном окне и войдите. Откройте инструменты разработчика (F12) → «Приложение» → Cookies, скопируйте vc-authentication-token (у старых входов — vc-access-token) и vc-refresh-token и вставьте их одной строкой: «vc-authentication-token=…; vc-refresh-token=…». Закройте окно, не нажимая «Выйти».</li>
            <li><strong>Один вход — один сервер.</strong> Тот же вход в браузере или на другом сервере обрывает этот. Комнату Dion сервер создаёт сам.</li>
        </ul>
        <div class="dlg-actions">
            <button class="btn btn-wide" onclick="document.getElementById('dionAccountInfoDlg').close()">Понятно</button>
        </div>
    </dialog>

    <dialog id="profileDlg" class="sheet">
        <div class="dlg-header">
            <h2 id="profileDlgTitle">Новый профиль</h2>
            <button class="close-btn" onclick="document.getElementById('profileDlg').close()" aria-label="Закрыть"><svg class="ic" aria-hidden="true"><use href="#i-x"></use></svg></button>
        </div>
        <div class="input-group"><label for="profileDlgName">Имя</label><input id="profileDlgName" maxlength="64" placeholder="3x-ui VLESS" autofocus></div>
        <div class="g21">
            <div class="input-group"><label for="profileDlgHost">Адрес SOCKS5</label><input id="profileDlgHost" value="127.0.0.1" placeholder="127.0.0.1" inputmode="decimal" autocomplete="off" spellcheck="false"></div>
            <div class="input-group"><label for="profileDlgPort">Порт</label><input type="number" id="profileDlgPort" min="1" max="65535" value="45000" inputmode="numeric"></div>
        </div>
        <div class="grid2">
            <div class="input-group"><label for="profileDlgUser">Логин</label><input id="profileDlgUser" maxlength="255" autocomplete="off" placeholder="необязательно"></div>
            <div class="input-group"><label for="profileDlgPass">Пароль</label><input type="password" id="profileDlgPass" maxlength="255" autocomplete="new-password" placeholder="необязательно"></div>
        </div>
        <div class="input-group"><label for="profileDlgFailClosed">Если SOCKS5 недоступен</label><select id="profileDlgFailClosed"><option value="1">Блокировать трафик клиентов</option><option value="0">Пускать напрямую с сервера</option></select></div>
        <div class="hr"></div>
        <div class="dlg-actions">
            <button class="btn btn-ghost" onclick="document.getElementById('profileDlg').close()">Отмена</button>
            <button class="btn btn-primary btn-wide" id="profileDlgSave" onclick="saveProfileDlg()">Создать</button>
        </div>
    </dialog>

    <dialog id="newDlg" class="sheet">
        <div class="dlg-header">
            <h2>Создание доступа</h2>
            <button class="close-btn" onclick="document.getElementById('newDlg').close()" aria-label="Закрыть"><svg class="ic" aria-hidden="true"><use href="#i-x"></use></svg></button>
        </div>
        <div id="newDlgGroupNotice" style="display: none;">
            <div class="ctx"><svg class="ic" aria-hidden="true"><use href="#i-users"></use></svg><span class="grow"><b>Группа «<span id="newDlgGroupName"></span>»</b><span class="s">ключ войдёт в группу</span></span></div>
        </div>
        <input type="hidden" id="newDlgGroupId" value="">
        <div class="input-group">
            <label for="cname">Имя клиента</label>
            <input id="cname" maxlength="128" placeholder="Например: Маша" autofocus>
        </div>
        <div class="input-group">
            <label for="days">Срок действия, дней</label>
            <input type="number" id="days" value="30" min="0" max="365">
            <span class="hint">0 — бессрочно · до 365</span>
        </div>
        <div class="grid2">
            <div class="input-group">
                <label for="new_workers">Потоки</label>
                <input type="number" id="new_workers" class="workers-input" min="3" max="100" step="1" inputmode="numeric" placeholder="без ограничения" oninput="limitValue(this.id)">
                <span class="hint">предел на каждое подключение</span>
            </div>
            <div class="input-group">
                <label for="new_device_limit">Подключений одновременно</label>
                <input type="number" id="new_device_limit" min="1" max="100" step="1" inputmode="numeric" placeholder="как у сервера: 3" oninput="limitValue(this.id)">
                <span class="hint">устройств на этот ключ, <span class="nb">1–100</span></span>
            </div>
        </div>
        <div class="hr"></div>
        <div class="dlg-actions">
            <button class="btn btn-ghost" onclick="document.getElementById('newDlg').close()">Отмена</button>
            <button class="btn btn-primary btn-wide" onclick="createClient()" id="createBtn">Создать</button>
        </div>
    </dialog>

    <dialog id="editDlg" class="sheet">
        <div class="dlg-header">
            <h2 id="editDlgTitle">Доступ</h2>
            <button class="close-btn" onclick="document.getElementById('editDlg').close()" aria-label="Закрыть"><svg class="ic" aria-hidden="true"><use href="#i-x"></use></svg></button>
        </div>
        <div class="note" id="edit_expired" hidden><svg class="ic" aria-hidden="true"><use href="#i-clock"></use></svg><span class="grow"><span class="t b" id="edit_expired_title"></span><span class="s">Ключ не подключается. Он останется здесь, пока вы его не продлите или не удалите.</span>
            <span class="btns">
                <button class="btn btn-sm" type="button" onclick="extendKey(7)">+7 дней</button>
                <button class="btn btn-sm" type="button" onclick="extendKey(30)">+30 дней</button>
                <button class="btn btn-sm" type="button" onclick="extendKey(90)">+90 дней</button>
                <button class="btn btn-sm" type="button" onclick="extendKey(0)">Бессрочно</button>
            </span></span></div>
        <p id="edit_owner_note" style="display: none;">Главный пароль сервера. Он не удаляется и не выключается; меняется в «Настройках».</p>
        <div class="input-group" id="edit_name_group">
            <label for="edit_name">Имя клиента</label>
            <input id="edit_name" maxlength="128">
        </div>
        <div class="input-group" id="edit_group_group">
            <label for="edit_group">Группа</label>
            <select id="edit_group" onchange="nameEmptyLimits('edit', this.value); sayBind('edit', this.value); sayRule('edit', this.value)">
                <option value="">Без группы</option>
            </select>
        </div>
        <div class="input-group">
            <label for="edit_pass">Пароль (ключ)</label>
            <div class="field-row">
                <input id="edit_pass" class="mono" readonly>
                <button class="ib sm" type="button" onclick="copyPasswordText()" title="Копировать" aria-label="Копировать"><svg class="ic" aria-hidden="true"><use href="#i-copy"></use></svg></button>
                <button class="ib sm" type="button" onclick="openQrModalForActiveClient()" title="QR-код" aria-label="QR-код"><svg class="ic" aria-hidden="true"><use href="#i-qr"></use></svg></button>
            </div>
        </div>
        <div class="input-group" id="edit_days_group">
            <label for="edit_days">Срок действия, дней</label>
            <input type="number" id="edit_days" min="0" max="365">
            <span class="hint" id="edit_days_hint">0 — бессрочно · до 365</span>
        </div>
        <div class="grid2" id="edit_limits">
            <div class="input-group">
                <label for="edit_workers">Потоки</label>
                <input type="number" id="edit_workers" class="workers-input" min="3" max="100" step="1" inputmode="numeric" placeholder="без ограничения" oninput="limitValue(this.id)">
                <span class="hint">предел на каждое подключение</span>
            </div>
            <div class="input-group" id="edit_device_limit_group">
                <label for="edit_device_limit">Подключений одновременно</label>
                <input type="number" id="edit_device_limit" min="1" max="100" step="1" inputmode="numeric" placeholder="как у сервера: 3" oninput="limitValue(this.id)">
                <span class="hint">устройств на этот ключ, <span class="nb">1–100</span></span>
            </div>
        </div>
        <div class="input-group" id="edit_bind_group">
            <label for="edit_bind">Привязка к устройству</label>
            <div class="seg" data-for="edit_bind" role="group" aria-label="Привязка к устройству">
                <button type="button" data-value="">По умолчанию</button>
                <button type="button" data-value="on">Включена</button>
                <button type="button" data-value="off">Выключена</button>
            </div>
            <select id="edit_bind" onchange="sayBind('edit', document.getElementById('edit_group').value)" hidden>
                <option value="">По умолчанию</option>
                <option value="on">Включена</option>
                <option value="off">Выключена</option>
            </select>
            <span class="hint" id="edit_bind_hint"></span>
        </div>
        <div id="edit_bound" class="bound" style="display: none;">
            <div class="sec"><span id="edit_bound_title"></span><button type="button" class="btn btn-sm" id="edit_unbind_all" onclick="askUnbindAll()" hidden>Отвязать все</button></div>
            <div class="cells" id="edit_bound_list"></div>
            <span class="hint">Переустановленное приложение считается новым устройством.</span>
        </div>
        <div class="input-group" id="edit_rule_group">
            <label for="edit_rule">Маршрутизация приложений</label>
            <select id="edit_rule" onchange="sayRule('edit', document.getElementById('edit_group').value)"></select>
            <span class="hint" id="edit_rule_hint"></span>
        </div>
        <span class="sec">Если ключ или ссылка попали к чужим</span>
        <div class="cells">
            <div class="cell" id="edit_new_password"><span class="grow"><span class="t">Новый пароль</span><span class="s">старые ссылка и подписка перестанут работать, устройства отключатся</span></span><button class="btn btn-sm" type="button" onclick="askNewPassword()" aria-label="Сменить пароль">Сменить</button></div>
            <div class="cell"><span class="grow"><span class="t">Новая ссылка подписки</span><span class="s">старая подписка перестанет обновляться, VPN не отключится</span></span><button class="btn btn-sm" type="button" onclick="askNewSubLink()" aria-label="Сменить ссылку подписки">Сменить</button></div>
        </div>
        <div class="facts">
            <div id="edit_owner_devices" style="display: none;"><svg class="ic" aria-hidden="true"><use href="#i-info"></use></svg><span>Подключений одновременно: без ограничения</span></div>
            <div><svg class="ic" aria-hidden="true"><use href="#i-info"></use></svg><span>IP <span id="edit_ip_info">—</span> · трафик <span id="edit_traffic_info">↑ 0 B / ↓ 0 B</span></span></div>
        </div>
        <div class="btns">
            <button class="btn btn-sm" type="button" onclick="copyClientSubLink(activeClient && activeClient.sub_uuid, this)" title="Скопировать ссылку подписки"><svg class="ic" aria-hidden="true"><use href="#i-copy"></use></svg>Ссылка подписки</button>
        </div>
        <div class="hr"></div>
        <div class="dlg-actions split">
            <button class="btn btn-ghost danger" id="edit_deleteBtn" onclick="executeDelete()">Удалить</button>
            <span>
                <button class="btn btn-ghost" id="edit_closeBtn" style="display: none;" onclick="document.getElementById('editDlg').close()">Закрыть</button>
                <button class="btn btn-tonal" id="edit_statusBtn" onclick="executeToggle()">Выключить</button>
                <button class="btn btn-primary btn-wide" onclick="saveClientChanges()" id="edit_saveBtn">Сохранить</button>
            </span>
        </div>
    </dialog>

    <dialog id="noticeEditDlg" class="sheet">
        <div class="dlg-header">
            <h2>Сообщение</h2>
            <button class="close-btn" onclick="document.getElementById('noticeEditDlg').close()" aria-label="Закрыть"><svg class="ic" aria-hidden="true"><use href="#i-x"></use></svg></button>
        </div>
        <div class="input-group">
            <label for="noticeEditText">Текст</label>
            <textarea id="noticeEditText" class="plain" rows="4" maxlength="1000" placeholder="Что сказать клиентам" oninput="noticeTextChanged('noticeEdit')"></textarea>
            <span class="hint cnt" id="noticeEditTextCount">0 / 1000</span>
            <span class="hint">Только текст; ссылки в приложении не нажимаются.</span>
            <span class="hint">Покажут только новые версии приложения: в старых сообщение не будет доставлено.</span>
        </div>
        <span class="sec">Кому</span>
        <div class="seg" data-for="noticeEditTo" role="group" aria-label="Кому">
            <button type="button" data-value="all">Всем</button>
            <button type="button" data-value="group">Группе</button>
            <button type="button" data-value="passwords">Выбранным</button>
        </div>
        <select id="noticeEditTo" onchange="noticeToChanged('noticeEdit')" hidden>
            <option value="all">Всем</option>
            <option value="group">Группе</option>
            <option value="passwords">Выбранным</option>
        </select>
        <div class="input-group" id="noticeEditGroupBox" style="display: none;">
            <select id="noticeEditGroup" aria-label="Группа" onchange="noticeGroupHint('noticeEdit')"></select>
            <span class="hint" id="noticeEditGroupHint"></span>
        </div>
        <div class="notice-pick" id="noticeEditPickBox" style="display: none;">
            <div class="search">
                <svg class="ic" aria-hidden="true"><use href="#i-search"></use></svg>
                <input type="text" id="noticeEditPickSearch" placeholder="Найти клиента" aria-label="Найти клиента" oninput="renderNoticePick('noticeEdit')">
            </div>
            <div class="cells scroll" id="noticeEditPickList"></div>
            <span class="hint" id="noticeEditPickCount">Выбрано: 0</span>
        </div>
        <div class="grid2">
            <div class="input-group">
                <label for="noticeEditDays">Показывать</label>
                <select id="noticeEditDays">
                    <option value="" id="noticeEditKeep">как сейчас</option>
                    <option value="1">1 день</option>
                    <option value="3">3 дня</option>
                    <option value="7">7 дней</option>
                    <option value="14">14 дней</option>
                    <option value="30">30 дней</option>
                    <option value="90">90 дней</option>
                </select>
            </div>
        </div>
        <div class="facts">
            <div><svg class="ic" aria-hidden="true"><use href="#i-info"></use></svg><span id="noticeEditFacts"></span></div>
        </div>
        <div class="hr"></div>
        <div class="dlg-actions split">
            <button class="btn btn-ghost danger" onclick="deleteEditedNotice()">Удалить</button>
            <span>
                <button class="btn btn-ghost" onclick="document.getElementById('noticeEditDlg').close()">Отмена</button>
                <button class="btn btn-primary btn-wide" id="noticeEditSaveBtn" onclick="saveNoticeEdit()">Сохранить</button>
            </span>
        </div>
    </dialog>

    <dialog id="newGroupDlg" class="w440">
        <div class="dlg-header">
            <h2>Создание группы</h2>
            <button class="close-btn" onclick="document.getElementById('newGroupDlg').close()" aria-label="Закрыть"><svg class="ic" aria-hidden="true"><use href="#i-x"></use></svg></button>
        </div>
        <div class="input-group">
            <label for="groupNameInput">Имя группы</label>
            <input id="groupNameInput" maxlength="128" placeholder="Например: Семья">
        </div>
        <div class="hr"></div>
        <div class="dlg-actions">
            <button class="btn btn-ghost" onclick="document.getElementById('newGroupDlg').close()">Отмена</button>
            <button class="btn btn-primary btn-wide" onclick="createGroup()" id="createGroupBtn">Создать</button>
        </div>
    </dialog>

    <dialog id="groupDlg" class="sheet">
        <div class="dlg-header">
            <div class="dlg-title">
                <h2 id="groupDlgTitle" class="ell">Группа</h2>
                <input id="groupDlgTitleInput" style="display: none;" maxlength="128" aria-label="Имя группы">
                <button class="ib sm" id="groupDlgEditBtn" onclick="toggleGroupInlineEdit()" title="Переименовать" aria-label="Переименовать"><svg class="ic" aria-hidden="true"><use href="#i-pencil"></use></svg></button>
            </div>
            <button class="close-btn" onclick="document.getElementById('groupDlg').close()" aria-label="Закрыть"><svg class="ic" aria-hidden="true"><use href="#i-x"></use></svg></button>
        </div>
        <div class="btns">
            <button class="btn btn-primary grow" onclick="createClientInCurrentGroup()"><svg class="ic" aria-hidden="true"><use href="#i-plus"></use></svg>Создать доступ</button>
            <span class="btns grow" style="flex-wrap: nowrap;"><button id="groupAdminLinkBtn" class="btn grow" onclick="createOrCopyGroupAdminLink()">Создать админа</button>
            <button id="groupAdminRenewBtn" class="ib" type="button" style="display: none;" onclick="regenerateGroupAdminLink()" title="Новая ссылка админа" aria-label="Новая ссылка админа"><svg class="ic" aria-hidden="true"><use href="#i-refresh"></use></svg></button>
            <button id="groupAdminDeleteBtn" class="ib danger" style="display: none;" onclick="deleteGroupAdminLink()" title="Удалить ссылку админа" aria-label="Удалить ссылку админа"><svg class="ic" aria-hidden="true"><use href="#i-trash"></use></svg></button></span>
        </div>
        <span class="sec">Для всех ключей группы</span>
        <div class="grid2">
            <div class="input-group">
                <label for="group_workers">Потоки</label>
                <input type="number" id="group_workers" class="workers-input" min="3" max="100" step="1" inputmode="numeric" placeholder="без ограничения" oninput="limitValue(this.id)">
                <span class="hint">предел на каждое подключение</span>
            </div>
            <div class="input-group">
                <label for="group_device_limit">Подключений одновременно</label>
                <input type="number" id="group_device_limit" min="1" max="100" step="1" inputmode="numeric" placeholder="как у сервера: 3" oninput="limitValue(this.id)">
                <span class="hint">устройств на каждый ключ, <span class="nb">1–100</span></span>
            </div>
        </div>
        <div class="input-group" id="group_bind_group">
            <label for="group_bind">Привязка к устройству</label>
            <div class="seg" data-for="group_bind" role="group" aria-label="Привязка к устройству">
                <button type="button" data-value="">По умолчанию</button>
                <button type="button" data-value="on">Включена</button>
                <button type="button" data-value="off">Выключена</button>
            </div>
            <select id="group_bind" onchange="sayBind('group')" hidden>
                <option value="">По умолчанию</option>
                <option value="on">Включена</option>
                <option value="off">Выключена</option>
            </select>
            <span class="hint" id="group_bind_hint"></span>
        </div>
        <div class="input-group" id="group_rule_group">
            <label for="group_rule">Маршрутизация приложений</label>
            <select id="group_rule" onchange="sayRule('group')"></select>
            <span class="hint" id="group_rule_hint"></span>
        </div>
        <span class="hint">Ключ со своим значением сохраняет его.</span>
        <div class="input-group" id="group_new_sub" style="gap: 12px;" hidden>
            <span class="sec">Если ссылка попала к чужим</span>
            <div class="cells">
                <div class="cell"><span class="grow"><span class="t">Новая ссылка подписки</span><span class="s">старая подписка перестанет обновляться, VPN не отключится</span></span><button class="btn btn-sm" type="button" onclick="askNewGroupSubLink()" aria-label="Сменить ссылку подписки группы">Сменить</button></div>
            </div>
        </div>
        <span class="sec" id="groupMembersTitle">Участники</span>
        <div class="search">
            <svg class="ic" aria-hidden="true"><use href="#i-search"></use></svg>
            <input type="text" id="groupSearchInput" placeholder="Поиск в группе" aria-label="Поиск в группе" oninput="handleGroupSearch(this.value)">
            <button class="ib sm" id="groupSearchClearBtn" onclick="clearGroupSearch()" style="display: none;" title="Очистить" aria-label="Очистить"><svg class="ic" aria-hidden="true"><use href="#i-x"></use></svg></button>
        </div>
        <div id="groupClientsCards" class="cells scroll"></div>
        <div class="hr"></div>
        <div class="dlg-actions split">
            <button id="groupDeleteBtn" class="btn btn-ghost danger" onclick="deleteCurrentGroup()">Удалить группу</button>
            <button class="btn btn-primary btn-wide" id="groupSaveBtn" onclick="saveGroupSettings()">Сохранить</button>
        </div>
    </dialog>

    <dialog id="routingRulesDlg" class="w720">
        <div class="dlg-header">
            <h2>Маршруты для клиентов</h2>
            <button class="close-btn" onclick="document.getElementById('routingRulesDlg').close()" aria-label="Закрыть"><svg class="ic" aria-hidden="true"><use href="#i-x"></use></svg></button>
        </div>
        <p>Правило приходит на телефон с сервера и действует вместо его своих списков, пока в приложении выбрано «Правила сервера». Обязательное действует всегда.</p>
        <div class="input-group">
            <label for="ruleForAll">Для всех ключей</label>
            <select id="ruleForAll" onchange="saveRuleForAll(this.value)"></select>
            <span class="hint">Действует для ключей, у которых нет своего правила или правила группы. Владельца не касается. Со следующего подключения.</span>
        </div>
        <span class="sec">Правила</span>
        <div id="routingRulesList" class="cells"></div>
        <div class="dlg-actions">
            <button class="btn btn-primary" onclick="openEditRoutingRuleDlg(null)"><svg class="ic" aria-hidden="true"><use href="#i-plus"></use></svg>Создать правило</button>
        </div>
    </dialog>

    <dialog id="editRoutingRuleDlg" class="sheet">
        <div class="dlg-header">
            <h2 id="editRoutingRuleTitle">Правило маршрутизации</h2>
            <button class="close-btn" onclick="document.getElementById('editRoutingRuleDlg').close()" aria-label="Закрыть"><svg class="ic" aria-hidden="true"><use href="#i-x"></use></svg></button>
        </div>
        <input type="hidden" id="ruleId">
        <div class="input-group">
            <label for="ruleName">Имя правила</label>
            <input id="ruleName" maxlength="128" placeholder="Например: Обход блокировок">
        </div>
        <span class="sec">Приложения · через туннель</span>
        <div class="seg" data-for="ruleMode" role="group" aria-label="Приложения через туннель">
            <button type="button" data-value="blacklist">Всё, кроме списка</button>
            <button type="button" data-value="whitelist">Только список</button>
        </div>
        <select id="ruleMode" onchange="onRuleModeChange()" hidden>
            <option value="blacklist">Всё, кроме списка</option>
            <option value="whitelist">Только список</option>
        </select>
        <span id="ruleModeWhitelistHint" class="hint" style="display: none; color: var(--warn);"></span>
        <div class="input-group">
            <label for="rulePackages">Список пакетов</label>
            <textarea id="rulePackages" oninput="onRuleModeChange()" rows="3" placeholder="com.instagram.android&#10;org.telegram.messenger"></textarea>
        </div>
        <div class="toggle-row" id="ruleTemplateAppsRow">
            <span class="grow"><label for="ruleTemplateApps" class="t">Готовый список приложений РФ</label><span class="s">банки, карты, магазины, госуслуги: 61 приложение идёт напрямую</span></span>
            <button type="button" class="ib sm" onclick="openTemplateListDlg('apps')" title="Посмотреть список приложений РФ" aria-label="Посмотреть список приложений РФ"><svg class="ic" aria-hidden="true"><use href="#i-help"></use></svg></button>
            <label class="switch">
                <input type="checkbox" id="ruleTemplateApps">
                <span class="slider"></span>
            </label>
        </div>
        <span class="sec">Домены · через туннель</span>
        <div class="seg" data-for="ruleDomainsMode" role="group" aria-label="Домены через туннель">
            <button type="button" data-value="blacklist">Всё, кроме списка</button>
            <button type="button" data-value="whitelist">Только список</button>
        </div>
        <select id="ruleDomainsMode" onchange="onRuleDomainsModeChange()" hidden>
            <option value="blacklist">Всё, кроме списка</option>
            <option value="whitelist">Только список</option>
        </select>
        <div class="input-group">
            <label for="ruleDomains">Список доменов</label>
            <textarea id="ruleDomains" rows="3" placeholder="gosuslugi.ru&#10;*.ru&#10;vk.com"></textarea>
        </div>
        <div class="toggle-row" id="ruleTemplateDomainsRow">
            <span class="grow"><label for="ruleTemplateDomains" class="t">Готовый список RU доменов</label><span class="s">домены списка идут напрямую</span></span>
            <button type="button" class="ib sm" onclick="openTemplateListDlg('domains')" title="Посмотреть список RU доменов" aria-label="Посмотреть список RU доменов"><svg class="ic" aria-hidden="true"><use href="#i-help"></use></svg></button>
            <label class="switch">
                <input type="checkbox" id="ruleTemplateDomains">
                <span class="slider"></span>
            </label>
        </div>
        <span class="sec">Адреса · через туннель</span>
        <div class="seg" data-for="ruleIpMode" role="group" aria-label="Адреса через туннель">
            <button type="button" data-value="blacklist">Всё, кроме списка</button>
            <button type="button" data-value="whitelist">Только список</button>
        </div>
        <select id="ruleIpMode" hidden>
            <option value="blacklist">Всё, кроме списка</option>
            <option value="whitelist">Только список</option>
        </select>
        <div class="input-group">
            <label for="ruleIps">Список адресов</label>
            <textarea id="ruleIps" rows="3" placeholder="1.2.3.4/32&#10;1.2.3.4&#10;1.2.3.4-1.2.3.255"></textarea>
        </div>
        <div class="toggle-row" id="ruleForcedRow">
            <span class="grow"><label for="ruleForced" class="t">Обязательное правило</label><span class="s">Действует, что бы пользователь ни выбрал: он может только добавить своё в эти списки. Старые приложения берут правило как обычное.</span></span>
            <label class="switch">
                <input type="checkbox" id="ruleForced">
                <span class="slider"></span>
            </label>
        </div>
        <div class="sec">
            <span>Применить к</span>
            <span class="btns">
                <button type="button" class="btn btn-ghost btn-sm" onclick="selectAllRuleTargets(true)">Выбрать все</button>
                <button type="button" class="btn btn-ghost btn-sm" onclick="selectAllRuleTargets(false)">Снять все</button>
            </span>
        </div>
        <div id="ruleTargetsContainer" class="cells scroll rule-targets-container" style="user-select: none; -webkit-user-select: none; touch-action: pan-y;"></div>
        <div class="hr"></div>
        <div class="dlg-actions split">
            <button class="btn btn-ghost danger" id="ruleDeleteBtn" style="display: none;" onclick="deleteCurrentRoutingRule()">Удалить</button>
            <span>
                <button class="btn btn-ghost" onclick="document.getElementById('editRoutingRuleDlg').close()">Отмена</button>
                <button class="btn btn-primary btn-wide" onclick="saveRoutingRule()" id="ruleSaveBtn">Сохранить</button>
            </span>
        </div>
    </dialog>

    <dialog id="templateDomainsDlg">
        <div class="dlg-header">
            <h2 id="templateDomainsTitle">Список RU доменов</h2>
            <button class="close-btn" onclick="document.getElementById('templateDomainsDlg').close()" aria-label="Закрыть"><svg class="ic" aria-hidden="true"><use href="#i-x"></use></svg></button>
        </div>
        <p><span id="templateDomainsCount">Домены списка идут</span> напрямую, когда список включён в правиле.</p>
        <div class="search">
            <svg class="ic" aria-hidden="true"><use href="#i-search"></use></svg>
            <input id="templateDomainsFilter" placeholder="Поиск в списке" aria-label="Поиск в списке" oninput="filterTemplateList(this.value)">
        </div>
        <div id="templateDomainsList" class="cells scroll mono"></div>
        <div class="dlg-actions">
            <button class="btn btn-wide" onclick="document.getElementById('templateDomainsDlg').close()">Понятно</button>
        </div>
    </dialog>

    <dialog id="linksAndTokensDlg" class="w820">
        <div class="dlg-header">
            <h2>Настройка ссылок</h2>
            <button class="close-btn" onclick="document.getElementById('linksAndTokensDlg').close()" aria-label="Закрыть"><svg class="ic" aria-hidden="true"><use href="#i-x"></use></svg></button>
        </div>
        <div class="settings-grid">
            <div class="card">
                <h3>Звонки</h3>
                <span class="s">Как приложение по ссылкам этого сервера входит в звонки. «Свой звонок»: каждый телефон создаёт свой звонок, ссылки не нужны. «По ссылкам»: входит в звонки по ссылкам VK и VK Teams и в комнату Dion — их даёт сервер. «С сервера»: звонки раздаёт сервер — клиентам входить в VK или Dion не нужно.</span>
                <div class="input-group">
                    <label for="vkCallsSelect">Звонки</label>
                    <select id="vkCallsSelect" onchange="saveVkCalls()">
                        <option value="own">Свой звонок</option>
                        <option value="hashes">По ссылкам</option>
                        <option value="server" id="vkCallsServerOption">С сервера</option>
                    </select>
                    <span class="hint" id="vkCallsServerNote" style="display: none; color: var(--warn);">«С сервера» недоступен: VK не пускает гостей, а рабочих аккаунтов VK и Dion у сервера нет.</span>
                </div>
                <div class="input-group" id="provGroup" style="display: none;">
                    <label for="provSelect">Провайдер</label>
                    <select id="provSelect" onchange="saveProv()">
                        <option value="vk">VK</option>
                        <option value="dion">Dion</option>
                    </select>
                    <span class="hint" id="provReserve">Запасной: Dion — нужен аккаунт Dion сервера</span>
                    <span class="hint">Чьи серверы несут трафик: VK или Dion. Когда основной не пускает, берётся запасной.</span>
                    <span class="hint" id="provNow" style="display: none;"></span>
                </div>
                <div class="input-group" id="netDnsGroup" style="display: none;">
                    <div class="toggle-row">
                        <label for="netDnsToggle">Запасной путь через DNS</label>
                        <label class="switch">
                            <input type="checkbox" id="netDnsToggle" disabled onchange="saveNetDns()">
                            <span class="slider"></span>
                        </label>
                    </div>
                    <span class="s">Если сеть не пускает приложение к серверу, оно попросит звонок через DNS этой сети. Адрес сервера при этом виден тем, кто ведёт этот DNS.</span>
                    <div class="cells" style="margin-top: 8px;">
                        <div class="cell dense"><svg class="ic" aria-hidden="true"><use id="netDnsIcon" href="#i-check"></use></svg><span class="grow"><span class="t" id="netDnsLine"></span></span></div>
                    </div>
                </div>
            </div>
            <div class="card">
                <h3>Название подключения</h3>
                <span class="s">Так приложение назовёт подключение, добавленное по ссылке, QR-коду или подписке.</span>
                <div class="input-group">
                    <label for="linkTitleSelect">Название</label>
                    <select id="linkTitleSelect" onchange="linkTitleChanged()">
                        <option value="client">Имя клиента</option>
                        <option value="own">Своё…</option>
                    </select>
                    <span class="hint">Приложения, которые не умеют читать название, называют подключение сами.</span>
                </div>
                <div class="input-group" id="linkTitleOwn" style="display: none;">
                    <label for="linkTitleInput">Своё название</label>
                    <input id="linkTitleInput" maxlength="200" placeholder="Пусто — без названия" autocomplete="off" spellcheck="false" oninput="linkTitleChanged()">
                    <div class="btns link-title-tokens">
                        <button type="button" class="btn btn-sm" onclick="insertLinkTitleToken('{client}')"><svg class="ic" aria-hidden="true"><use href="#i-plus"></use></svg>Клиент <span class="mono tok">{client}</span></button>
                        <button type="button" class="btn btn-sm" onclick="insertLinkTitleToken('{group}')"><svg class="ic" aria-hidden="true"><use href="#i-plus"></use></svg>Группа <span class="mono tok">{group}</span></button>
                        <button type="button" class="btn btn-sm" onclick="insertLinkTitleToken('{server}')"><svg class="ic" aria-hidden="true"><use href="#i-plus"></use></svg>Сервер <span class="mono tok">{server}</span></button>
                    </div>
                    <span class="hint">Длиннее 40 символов обрезается.</span>
                </div>
                <span class="hint" id="linkTitlePreview"></span>
                <div class="btns">
                    <button class="btn btn-tonal btn-sm" id="linkTitleSaveBtn" onclick="saveLinkTitle()" disabled>Сохранить</button>
                </div>
            </div>
            <div class="card">
                <div class="ch">
                    <h3>Аккаунт Dion сервера</h3>
                    <span class="btns"><button class="ib sm" type="button" aria-label="Как получить вход в Dion" title="Как получить вход в Dion" onclick="document.getElementById('dionAccountInfoDlg').showModal()"><svg class="ic" aria-hidden="true"><use href="#i-help"></use></svg></button></span>
                </div>
                <span class="s" id="dionAccountState">Нет. Dion сервер не использует.</span>
                <div class="input-group" id="dionAccountGive">
                    <label for="dionAccountInput">Cookie входа в Dion</label>
                    <input id="dionAccountInput" placeholder="vc-authentication-token=…; vc-refresh-token=…" autocomplete="off" spellcheck="false">
                </div>
                <div class="btns">
                    <button class="btn btn-tonal btn-sm" id="dionAccountSaveBtn" onclick="saveDionAccount()">Сохранить</button>
                    <button class="btn btn-sm" id="dionAccountRemoveBtn" style="display: none;" onclick="removeDionAccount()">Убрать</button>
                </div>
                <span class="s" id="dionAccountNote"></span>
            </div>
            <div class="card">
                <h3>Ссылки VK Teams и комната Dion</h3>
                <div id="teamsLinksBody"><span class="s">Идут на телефоны, только пока «Звонки» — «По ссылкам».</span></div>
            </div>
            <div class="card">
                <div class="ch">
                    <h3>Аккаунт VK сервера</h3>
                    <span class="btns"><button class="ib sm" type="button" aria-label="Как получить аккаунт VK" title="Как получить аккаунт VK" onclick="document.getElementById('vkAccountInfoDlg').showModal()"><svg class="ic" aria-hidden="true"><use href="#i-help"></use></svg></button></span>
                </div>
                <span class="s" id="vkAccountState">Нет. Сервер входит в звонки гостем. Аккаунт нужен, чтобы создавать и проверять ссылки VK, и как запасной, если VK не пустит гостя.</span>
                <!-- card p3-vk-url (the operator, 2026-12-16: «paste the entire URL», as csq-socks; layout B): the VK sign-in csq-socks
                     uses, clickable, opened apart from the panel (target=_blank, rel=noopener noreferrer — beside the panel's own
                     Referrer-Policy: no-referrer); the whole address it ends on goes as «cookies» and the server takes the token out
                     (vk_server pasted_token) -->
                <div class="input-group" id="vkAccountGive">
                    <ol class="steps">
                        <li>Откройте <a href="https://oauth.vk.ru/authorize?client_id=7793118&amp;scope=1073737727&amp;redirect_uri=https%3A%2F%2Foauth.vk.ru%2Fblank.html&amp;display=page&amp;response_type=token&amp;revoke=1&amp;v=5.199" target="_blank" rel="noopener noreferrer">вход VK ↗</a>, войдите аккаунтом для сервера и разрешите доступ.</li>
                        <li>Откроется страница VK с просьбой не копировать адрес. Скопируйте весь адрес из адресной строки и вставьте сюда:</li>
                    </ol>
                    <input id="vkAccountInput" aria-label="Адрес после входа в VK, токен или cookie" placeholder="https://oauth.vk.ru/blank.html#access_token=…" autocomplete="off" spellcheck="false">
                    <span class="hint">Адрес должен начинаться с https://oauth.vk.ru/blank.html#access_token=. Если в нём silent_token, откройте вход VK ещё раз в том же браузере. Подойдут и токен vk1.a.…, и cookie — другие способы под «?».</span>
                </div>
                <div class="btns">
                    <button class="btn btn-tonal btn-sm" id="vkAccountSaveBtn" onclick="saveVkAccount()">Сохранить</button>
                    <button class="btn btn-sm" id="vkAccountRemoveBtn" style="display: none;" onclick="removeVkAccount()">Убрать</button>
                </div>
                <span class="s" id="vkAccountNote">Запасной путь для «С сервера»: сервер войдёт через этот аккаунт, если VK закроет вход гостям. Им же сервер создаёт и проверяет ссылки VK. Хранится на сервере зашифрованным, в резервную копию попадает только с паролем.</span>
            </div>
            <div class="card">
                <h3>Ссылки VK</h3>
                <span class="s">Ссылки на звонки VK для «По ссылкам»: в них телефон входит через аккаунт VK — запасной путь, если VK не пустит гостя.</span>
                <div class="btns">
                    <button class="btn btn-sm" onclick="applyHubVkTokenDirect()">Ссылки сервера</button>
                    <button class="btn btn-sm" onclick="promptBatchAction('clear-token')">Без ссылок сервера</button>
                </div>
                <div class="input-group">
                    <label for="hubVkHashesInput">Ссылки VK сервера (через запятую)</label>
                    <input id="hubVkHashesInput" placeholder="hash1,hash2,...,hash6" oninput="renderVkLinkMake()" onchange="autoSaveHubVkHashes()" onblur="autoSaveHubVkHashes()">
                </div>
                <!-- card p3-vk-link: the server's VK account makes one and checks them; renderVkLinkMake. The buttons are never drawn
                     anew: the field saves itself as one is pressed, and the press would be lost -->
                <div id="vkLinkMake" style="display: flex; flex-direction: column; gap: 8px;">
                    <div class="btns">
                        <button class="btn btn-tonal btn-sm" type="button" id="vkLinkBtn" disabled onclick="makeCallLink('vk')"><svg class="ic" aria-hidden="true"><use href="#i-plus"></use></svg><span>Ссылка VK</span></button>
                        <button class="btn btn-sm" type="button" id="vkCheckBtn" disabled onclick="checkVkLinks()">Проверить</button>
                    </div>
                    <div id="vkLinkSaid" style="display: flex; flex-direction: column; gap: 8px;"></div>
                </div>
                <div class="btns">
                    <button class="btn btn-tonal btn-sm" onclick="applyHubVkHashesDirect()">Записать выбранным</button>
                    <button class="btn btn-sm" onclick="promptBatchAction('clear-hashes')">Очистить у выбранных</button>
                </div>
            </div>
            <div class="card">
                <h3>Потоки для выбранных</h3>
                <div class="input-group">
                    <label for="hubWorkersInput">Потоки</label>
                    <input type="number" id="hubWorkersInput" class="workers-input" min="3" max="100" step="1" inputmode="numeric" placeholder="без своего ограничения" oninput="limitValue(this.id)">
                    <span class="hint">предел на каждое подключение, 3–100</span>
                </div>
                <div class="btns">
                    <button class="btn btn-tonal btn-sm" onclick="applyHubWorkersDirect()">Установить</button>
                    <button class="btn btn-sm" onclick="promptBatchAction('clear-workers')">Сбросить</button>
                </div>
            </div>
            <div class="card">
                <h3>Подключения для выбранных</h3>
                <div class="input-group">
                    <label for="hubDeviceLimitInput">Подключений одновременно</label>
                    <input type="number" id="hubDeviceLimitInput" min="1" max="100" step="1" inputmode="numeric" placeholder="без своего числа" oninput="limitValue(this.id)">
                    <span class="hint">устройств на каждый ключ · 1–100</span>
                </div>
                <div class="btns">
                    <button class="btn btn-tonal btn-sm" onclick="applyHubDeviceLimitDirect()">Установить</button>
                    <button class="btn btn-sm" onclick="promptBatchAction('clear-devices')">Сбросить</button>
                </div>
            </div>
        </div>
        <div class="wbar">
            <label class="btns" for="hubSelectAll">
                <input type="checkbox" id="hubSelectAll" onchange="toggleSelectAllHubClients(this.checked)">
                <span class="t">Выбрать всех</span>
                <span class="s" id="hubSelectedCount">· выбрано 0</span>
            </label>
            <div class="search">
                <svg class="ic" aria-hidden="true"><use href="#i-search"></use></svg>
                <input type="text" id="hubSearchInput" placeholder="Клиент (группа)" aria-label="Клиент или группа" oninput="handleHubSearch(this.value)">
                <button class="ib sm" id="hubSearchClearBtn" onclick="clearHubSearch()" style="display: none;" title="Очистить" aria-label="Очистить"><svg class="ic" aria-hidden="true"><use href="#i-x"></use></svg></button>
            </div>
        </div>
        <div id="hubClientsList" class="cells"></div>
    </dialog>

    <dialog id="qrDlg" class="w440">
        <div class="dlg-header">
            <h2 id="qrDlgTitle">QR-код клиента</h2>
            <button class="close-btn" onclick="document.getElementById('qrDlg').close()" aria-label="Закрыть"><svg class="ic" aria-hidden="true"><use href="#i-x"></use></svg></button>
        </div>
        <div id="qrCodeContainer"></div>
        <div class="input-group">
            <label for="qrDlgLink" id="qrDlgLinkLabel">Ссылка</label>
            <div class="field-row">
                <input id="qrDlgLink" class="mono" readonly onclick="this.select()">
                <button class="ib sm" id="qrDlgCopyBtn" onclick="copyQrDlgLink(this)" title="Копировать ссылку" aria-label="Копировать ссылку"><svg class="ic" aria-hidden="true"><use href="#i-copy"></use></svg></button>
            </div>
        </div>
        <div class="input-group" id="qrDlgPlainGroup" style="display: none;">
            <label for="qrDlgLinkPlain">Для других приложений</label>
            <div class="field-row">
                <input id="qrDlgLinkPlain" class="mono" readonly onclick="this.select()">
                <button class="ib sm" onclick="copyQrDlgLink(this, 'qrDlgLinkPlain')" title="Копировать ссылку" aria-label="Копировать ссылку для других приложений"><svg class="ic" aria-hidden="true"><use href="#i-copy"></use></svg></button>
            </div>
            <span class="hint">Без звонков сервера: их знает только приложение CSQTT.</span>
        </div>
        <div class="dlg-actions">
            <button class="btn btn-wide" onclick="document.getElementById('qrDlg').close()">Закрыть</button>
        </div>
    </dialog>

    <!-- Confirmation Dialog for Batch Operations -->
    <dialog id="batchConfirmDlg" class="w440">
        <h2 id="batchConfirmTitle">Подтверждение</h2>
        <p id="batchConfirmMessage"></p>
        <div class="dlg-actions">
            <button class="btn btn-ghost" onclick="document.getElementById('batchConfirmDlg').close()">Отмена</button>
            <button class="btn btn-primary btn-wide" id="batchConfirmSubmitBtn">Применить</button>
        </div>
    </dialog>

    <!-- card p3-backup: «Резервная копия» — the file is made, the file is looked at and put back, and how to -->
    <dialog id="backupDlg" onclose="document.getElementById('backupPass').value = ''">
        <div class="dlg-header"><h2>Сохранить копию</h2><button class="close-btn" onclick="document.getElementById('backupDlg').close()" aria-label="Закрыть"><svg class="ic" aria-hidden="true"><use href="#i-x"></use></svg></button></div>
        <p id="backupOf" hidden></p>
        <div class="kv"><span>В копии</span><span id="backupIn"></span><span>Не войдёт</span><span id="backupOut"></span></div>
        <div class="cells">
            <label class="cell pick"><input type="radio" name="backupLock" value="on" checked onchange="renderBackupDlg()"><span class="grow"><span class="t">С паролем</span><span class="s">Без пароля копию не откроет никто, и вы тоже. Забытый пароль восстановить нельзя.</span></span></label>
            <label class="cell pick"><input type="radio" name="backupLock" value="off" onchange="renderBackupDlg()"><span class="grow"><span class="t">Без пароля</span><span class="s">Кто получит файл, получит доступ всех клиентов из него.</span></span></label>
        </div>
        <!-- a form of its own, with a name of its own: a browser's password manager takes the nearest text field of the page for
             the login otherwise, and keeps the file's password under it -->
        <form class="input-group" id="backupPassGroup" onsubmit="event.preventDefault()">
            <input type="text" name="username" autocomplete="username" value="Файл копии csqttPanel" readonly hidden>
            <label for="backupPass">Пароль копии</label>
            <div class="field-row">
                <input id="backupPass" type="password" autocomplete="new-password" spellcheck="false" maxlength="128" oninput="renderBackupDlg()" onkeydown="if (event.key === 'Enter' &amp;&amp; !document.getElementById('backupSaveBtn').disabled) saveBackup()">
                <button class="ib sm" type="button" onclick="togglePasswordReveal('backupPass', this)" title="Показать пароль" aria-label="Показать пароль"><svg class="ic" aria-hidden="true"><use href="#i-eye"></use></svg></button>
            </div>
            <span class="hint">Не меньше 8 символов. Запишите его отдельно от файла.</span>
        </form>
        <div class="note calm" id="backupIp" hidden><svg class="ic" aria-hidden="true"><use href="#i-alert"></use></svg><span class="s"></span></div>
        <span class="s err" id="backupError" role="alert" hidden></span>
        <div class="dlg-actions">
            <button class="btn btn-ghost" onclick="document.getElementById('backupDlg').close()">Отмена</button>
            <button class="btn btn-primary btn-wide" id="backupSaveBtn" onclick="saveBackup()"><svg class="ic" aria-hidden="true"><use href="#i-download"></use></svg><span>Скачать</span></button>
        </div>
    </dialog>
    <dialog id="restoreDlg" onclose="forgetRestore()">
        <div class="dlg-header"><h2 id="restoreTitle" tabindex="-1">Восстановить из копии</h2><button class="close-btn" onclick="document.getElementById('restoreDlg').close()" aria-label="Закрыть"><svg class="ic" aria-hidden="true"><use href="#i-x"></use></svg></button></div>
        <div id="restoreBody" class="restore-body"></div>
        <input type="file" id="restoreFile" accept=".json,application/json" hidden onchange="takeRestoreFile(this)">
    </dialog>
    <dialog id="restoreHelpDlg">
        <div class="dlg-header"><h2>Как восстановить</h2><button class="close-btn" onclick="document.getElementById('restoreHelpDlg').close()" aria-label="Закрыть"><svg class="ic" aria-hidden="true"><use href="#i-x"></use></svg></button></div>
        <p>Проверьте копию заранее: выберите файл и посмотрите список. До кнопки «Восстановить» ничего не меняется.</p>
        <div><span class="t b">Я что-то сломал</span><ol class="steps"><li>«Восстановить из копии», последняя хорошая копия.</li><li>Посмотрите список и нажмите «Восстановить».</li><li>Передумали: «Вернуть как было».</li></ol></div>
        <div><span class="t b">Сервера больше нет, у нового тот же адрес</span><ol class="steps"><li>Создайте сервер в приложении CSQTT с теми же портами и, если был, с тем же доменом. Какие они были, покажет список изменений.</li><li>Войдите в панель, «Восстановить из копии».</li></ol><span class="s">Прежние ссылки заработают. Если копия без пароля, приложение может попросить клиентов проверить сертификат подписки.</span></div>
        <div><span class="t b">У нового сервера другой адрес</span><ol class="steps"><li>Есть домен: сначала направьте его на новый сервер.</li><li>Создайте сервер и восстановите копию, как выше.</li><li>Домена не было: раздайте клиентам новые ссылки.</li></ol></div>
    </dialog>

    <!-- API Documentation Modal -->
    <dialog id="apiDocsDlg" class="w940">
        <div class="dlg-header">
            <div style="display: flex; align-items: center; gap: 10px;">
                <div style="width: 36px; height: 36px; border-radius: 10px; background: var(--icon-bg); color: var(--primary); display: grid; place-items: center;">
                    <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                        <polyline points="16 18 22 12 16 6"></polyline>
                        <polyline points="8 6 2 12 8 18"></polyline>
                    </svg>
                </div>
                <div>
                    <h2 style="font-size: 20px; font-weight: 700; margin: 0;">Документация REST API</h2>
                    <p style="font-size: 12px; color: var(--text-muted); margin: 0;">Интеграция с Telegram-ботами, панелями управления и биллингом</p>
                </div>
            </div>
            <button class="close-btn" onclick="document.getElementById('apiDocsDlg').close()">
                <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><line x1="18" y1="6" x2="6" y2="18"></line><line x1="6" y1="6" x2="18" y2="18"></line></svg>
            </button>
        </div>

        <div style="display: grid; grid-template-columns: repeat(auto-fit, minmax(280px, 1fr)); gap: 12px; margin-bottom: 16px;">
            <div style="background: var(--surface-hover); border: 1px solid var(--border); border-radius: 12px; padding: 12px 14px;">
                <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 6px;">
                    <div style="display: flex; align-items: center; gap: 6px; font-weight: 700; font-size: 13px; color: var(--text-main);">
                        <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="var(--primary)" stroke-width="2"><circle cx="12" cy="12" r="10"></circle><line x1="2" y1="12" x2="22" y2="12"></line><path d="M12 2a15.3 15.3 0 0 1 4 10 15.3 15.3 0 0 1-4 10 15.3 15.3 0 0 1-4-10 15.3 15.3 0 0 1 4-10z"></path></svg>
                        Базовый адрес API (Base URL)
                    </div>
                    <button class="btn btn-ghost" onclick="copyText(document.getElementById('apiBaseUrlDisplay').textContent, this)" style="padding: 2px 8px; font-size: 11px; height: 22px; min-height: auto;">Копировать</button>
                </div>
                <div style="font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12px; color: var(--primary); background: var(--bg-color); padding: 6px 10px; border-radius: 6px; border: 1px solid var(--border); word-break: break-all;" id="apiBaseUrlDisplay"></div>
            </div>
            <div style="background: var(--surface-hover); border: 1px solid var(--border); border-radius: 12px; padding: 12px 14px;">
                <div style="display: flex; align-items: center; gap: 6px; font-weight: 700; font-size: 13px; margin-bottom: 6px; color: var(--text-main);">
                    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="var(--primary)" stroke-width="2"><rect x="3" y="11" width="18" height="11" rx="2" ry="2"></rect><path d="M7 11V7a5 5 0 0 1 10 0v4"></path></svg>
                    Авторизация запросов (Headers)
                </div>
                <div style="display: flex; flex-direction: column; gap: 4px; font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 11px;">
                    <div style="background: var(--bg-color); padding: 5px 8px; border-radius: 6px; border: 1px solid var(--border); display: flex; justify-content: space-between; align-items: center;">
                        <code>X-API-Key: &lt;пароль_панели&gt;</code>
                        <span style="color: var(--text-muted); font-size: 10px;">Рекомендуемый</span>
                    </div>
                    <div style="background: var(--bg-color); padding: 5px 8px; border-radius: 6px; border: 1px solid var(--border); display: flex; justify-content: space-between; align-items: center;">
                        <code>Authorization: Bearer &lt;пароль&gt;</code>
                        <span style="color: var(--text-muted); font-size: 10px;">Стандарт Bearer</span>
                    </div>
                </div>
            </div>
        </div>

        <!-- Navigation Tabs -->
        <div class="api-tabs-nav">
            <button id="btnApiTabClients" class="api-tab-btn active" onclick="switchApiDocsTab('clients')">
                👥 Клиенты
            </button>
            <button id="btnApiTabGroups" class="api-tab-btn" onclick="switchApiDocsTab('groups')">
                📁 Группы
            </button>
            <button id="btnApiTabSubs" class="api-tab-btn" onclick="switchApiDocsTab('subs')">
                🔗 Подписки
            </button>
            <button id="btnApiTabRouting" class="api-tab-btn" onclick="switchApiDocsTab('routing')">
                🔀 Маршрутизация & Прокси
            </button>
            <button id="btnApiTabSystem" class="api-tab-btn" onclick="switchApiDocsTab('system')">
                ⚙️ Система & Бэкап
            </button>
        </div>

        <!-- TAB 1: Clients -->
        <div id="apiPaneClients" style="display: flex; flex-direction: column; gap: 12px; margin-bottom: 20px;">
            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-path">/api/clients</span>
                    <span class="api-desc">Создание нового клиента (ключа)</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted); margin-bottom: 8px;">
                        Создает ключ доступа. Если <code>password</code> не указан, сервер сгенерирует надежный криптостойкий пароль. В ответе возвращаются готовая ссылка <code>link</code> (<code>csqtt://...</code>) и срок <code>expires</code>.
                    </p>
                    <div class="api-code-label">Тело запроса (JSON):</div>
                    <pre class="api-code-block"><code>{
  "name": "Пользователь @username",
  "days": 30,                     // 0 = бессрочно, 1..3650 = дней
  "password": "custom_pass",       // опционально (1–128 байт)
  "peer_port": 46000,             // опционально (UDP порт)
  "group_id": "group_id_here",     // опционально (привязка к группе)
  "vk_token": false,               // опционально: true — ключ получает ссылки VK сервера
  "bind_devices": true,            // опционально: своя привязка к устройству; false — выключена, null — по умолчанию
  "hash": "hash1,hash2"            // опционально (ссылки VK)
}</code></pre>
                    <div class="api-code-label" style="margin-top: 8px;">Пример curl:</div>
                    <pre class="api-code-block"><code>curl -X POST https://example.com/api/clients \
  -H "X-API-Key: YOUR_PASSWORD" \
  -H "Content-Type: application/json" \
  -d '{"name":"TelegramUser","days":30}'</code></pre>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method get">GET</span>
                    <span class="api-path">/api/clients</span>
                    <span class="api-desc">Список всех клиентов (с фильтрацией)</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted); margin-bottom: 6px;">
                        Возвращает массив клиентов: расход трафика, статус активности, срок, <code>ip</code>, <code>sub_uuid</code> и <code>link</code>. У главного пароля владельца <code>is_owner</code> равно <code>true</code>. <code>device_limit</code> — действующее число подключений одновременно, <code>device_limit_own</code> — своё число ключа (<code>null</code> — от группы или сервера; при сохранении <code>device_limit</code>: <code>0</code> убирает своё). <code>bind_devices</code> — действует ли привязка к устройству, <code>bind_devices_own</code> — своя настройка ключа (<code>null</code> — от группы или сервера; при сохранении <code>bind_devices</code>: <code>true</code>, <code>false</code> или <code>null</code>, без поля — без изменений). <code>routing_rule_id</code> — своё правило ключа: пусто — от группы или для всех, <code>none</code> — без маршрутизации приложений. <code>no_id_at</code> — когда ключ последний раз приходил старым приложением, которое привязать нельзя. Ключ с истёкшим сроком остаётся в списке: <code>active</code> и <code>is_deactivated</code> у него <code>false</code>. <code>devices_on</code> — сколько его устройств подключено сейчас.
                    </p>
                    <p style="font-size: 11px; color: var(--primary);">
                        Фильтры (Query): <code>?group_id={id|root}</code>, <code>?active=true|false</code>, <code>?search=текст</code>.
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method get">GET</span>
                    <span class="api-path">/api/clients/{password}</span>
                    <span class="api-desc">Информация по одному клиенту</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        Возвращает объект клиента по его паролю (трафик, активные сессии, IP-адреса, скорость, срок, ссылка подписки и <code>link</code>).
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-path">/api/clients/{password}</span>
                    <span class="api-desc">Обновление параметров клиента</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted); margin-bottom: 8px;">
                        Изменение имени, срока, UDP-порта, группы или VK параметров. Без <code>days</code> срок остаётся прежним:
                    </p>
                    <pre class="api-code-block"><code>{ "name": "Новое Имя", "days": 60, "peer_port": 46000, "group_id": "" }</code></pre>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-path">/api/clients/{password}/extend</span>
                    <span class="api-desc">Продление срока действия ключа</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted); margin-bottom: 8px;">
                        Продлевает ключ на указанное число дней. Если ключ истёк — отсчет от текущего момента; если активен — дни прибавляются к дате окончания; <code>0</code> — бессрочно:
                    </p>
                    <pre class="api-code-block"><code>{ "days": 30 }</code></pre>
                    <div class="api-code-label" style="margin-top: 8px;">Ответ: <code>{ "ok": true, "expires": 1791600000 }</code></div>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-path">/api/clients/{password}/toggle</span>
                    <span class="api-desc">Блокировка / разблокировка</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        Переключает статус клиента. При деактивации активные туннели ключа мгновенно сбрасываются. Ответ: <code>{ "ok": true, "active": false }</code>.
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-path">/api/clients/{password}/unbind</span>
                    <span class="api-desc">Сброс привязки клиента</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        Сбрасывает эпоху пароля и активные сессии клиента, позволяя подключиться заново. С телом <code>{ "device": "…", "bound_at": … }</code> (из <code>bound_devices</code> ключа, пока для него включена привязка к устройству) отвязывает одно устройство: оно отключается и 10 минут не принимается. Ответ: <code>{ "ok": true, "unbound": true }</code>. С телом <code>{ "all": true }</code> отвязывает так же все устройства, привязанные к ключу в этот момент; <code>unbound</code> в ответе — сколько их было.
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-path">/api/clients/{password}/reset-traffic</span>
                    <span class="api-desc">Сброс расхода трафика в 0</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        Сбрасывает счетчики отправленного и принятого трафика в базе данных и у активных сессий в ноль.
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-path">/api/clients/{password}/new-password</span>
                    <span class="api-desc">Новый пароль ключа</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted); margin-bottom: 8px;">
                        Старый пароль, ссылка и ссылка подписки перестают работать сразу, привязанные устройства забываются. Имя, срок, группа, ограничения и трафик остаются.
                    </p>
                    <pre class="api-code-block"><code>Ответ: { "ok": true, "password": "...", "sub_uuid": "e2a3b4c5-..." }</code></pre>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-path">/api/clients/{password}/sub-link/regenerate</span>
                    <span class="api-desc">Перегенерация ссылки подписки</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted); margin-bottom: 8px;">
                        Генерирует новый постоянный <code>sub_uuid</code> для клиента или Главного пароля, мгновенно аннулируя старый адрес подписки.
                    </p>
                    <pre class="api-code-block"><code>Ответ: { "ok": true, "sub_uuid": "e2a3b4c5-..." }</code></pre>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method put">PUT</span>
                    <span class="api-path">/api/clients/{password}/vk</span>
                    <span class="api-desc">Ссылки VK ключа и выдача ссылок сервера</span>
                </div>
                <div class="api-card-body">
                    <pre class="api-code-block"><code>{ "vk_token": true, "vk_hashes": "hash1,hash2" }</code></pre>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method delete">DELETE</span>
                    <span class="api-path">/api/clients/{password}</span>
                    <span class="api-desc">Удаление клиента</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        Полностью удаляет ключ с сервера и немедленно разрывает активные соединения.
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method get">GET</span>
                    <span class="api-path">/api/links</span>
                    <span class="api-desc">Массив всех готовых ссылок csqtt://</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        Возвращает компактный массив объектов всех клиентов и мастер-пароля с готовыми ссылками <code>csqtt://...</code> и <code>sub_link</code> для ботов.
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-path">/api/links/batch-vk</span>
                    <span class="api-desc">Пакетная настройка ссылок VK</span>
                </div>
                <div class="api-card-body">
                    <pre class="api-code-block"><code>{ "vk_token": "", "vk_hashes": "hash1,hash2", "apply_to_all_clients": true }  // vk_token: только пустая строка — выключает выдачу ссылок сервера</code></pre>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-path">/api/clients/batch-toggle</span>
                    <span class="api-desc">Массовое переключение активности</span>
                </div>
                <div class="api-card-body">
                    <pre class="api-code-block"><code>{ "passwords": ["p1", "p2"], "active": true }</code></pre>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-path">/api/clients/batch-extend</span>
                    <span class="api-desc">Массовое продление срока ключей</span>
                </div>
                <div class="api-card-body">
                    <pre class="api-code-block"><code>{ "passwords": ["p1", "p2"], "days": 30 }</code></pre>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-path">/api/clients/batch-reset-traffic</span>
                    <span class="api-desc">Массовый сброс расхода трафика</span>
                </div>
                <div class="api-card-body">
                    <pre class="api-code-block"><code>{ "passwords": ["p1", "p2"] }</code></pre>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-path">/api/clients/batch-delete</span>
                    <span class="api-desc">Массовое удаление клиентов</span>
                </div>
                <div class="api-card-body">
                    <pre class="api-code-block"><code>{ "passwords": ["p1", "p2"] }</code></pre>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-path">/api/clients/batch-group</span>
                    <span class="api-desc">Массовое перемещение между группами</span>
                </div>
                <div class="api-card-body">
                    <pre class="api-code-block"><code>{ "passwords": ["p1", "p2"], "group_id": "target_group_id_or_empty" }</code></pre>
                </div>
            </div>
        </div>

        <!-- TAB 2: Groups -->
        <div id="apiPaneGroups" style="display: none; flex-direction: column; gap: 12px; margin-bottom: 20px;">
            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method get">GET</span>
                    <span class="api-path">/api/groups</span>
                    <span class="api-desc">Список групп</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        Возвращает все группы: <code>id</code>, <code>name</code>, привязанное правило <code>routing_rule_id</code> (пусто — правило для всех, <code>none</code> — без маршрутизации приложений), потоки для ключей группы <code>workers</code> (<code>null</code> — без ограничения), подключения <code>device_limit</code> (<code>null</code> — как у сервера), привязка к устройству <code>bind_devices</code> (<code>null</code> — как у сервера), постоянный <code>sub_uuid</code> групповой подписки, статус админ-панели и <code>admin_uuid</code>.
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-path">/api/groups</span>
                    <span class="api-desc">Создание группы</span>
                </div>
                <div class="api-card-body">
                    <pre class="api-code-block"><code>{ "name": "VIP Клиенты", "routing_rule_id": "" }</code></pre>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method put">PUT</span>
                    <span class="api-path">/api/groups/{id}</span>
                    <span class="api-desc">Редактирование группы</span>
                </div>
                <div class="api-card-body">
                    <pre class="api-code-block"><code>{ "name": "Новое Имя Группы", "routing_rule_id": "rule_id_here", "workers": 10 }</code></pre>
                    <p style="font-size: 12px; color: var(--text-muted); margin-top: 6px;">Все поля необязательны. <code>workers</code>: <code>0</code> — без ограничения, <code>3</code>–<code>100</code> — потоки для ключей группы, у которых нет своего значения. <code>device_limit</code>: <code>0</code> — как у сервера, <code>1</code>–<code>100</code> — сколько подключений одновременно у ключей группы, у которых нет своего значения. <code>bind_devices</code>: <code>true</code>, <code>false</code> или <code>null</code> (как у сервера) — привязка к устройству для ключей группы, у которых нет своей настройки; где она выключается, сервер забывает привязанные устройства.</p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method delete">DELETE</span>
                    <span class="api-path">/api/groups/{id}</span>
                    <span class="api-desc">Каскадное удаление группы</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--danger); font-weight: 500;">
                        Внимание: удаляет группу и безвозвратно удаляет всех входящих в неё клиентов.
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-method delete" style="margin-left: -4px;">DELETE</span>
                    <span class="api-path">/api/groups/{id}/admin-link</span>
                    <span class="api-desc">Управление админ-панелью группы</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        <code>POST</code> генерирует секретную ссылку <code>/{admin_uuid}/admin</code> для делегированного управления клиентами группы без доступа к настройкам сервера. <code>DELETE</code> отключает ссылку.
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-path">/api/groups/{id}/admin-link/regenerate</span>
                    <span class="api-desc">Перегенерация секрета админ-панели</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        Выпускает новый <code>admin_uuid</code> группы. Предыдущая ссылка мгновенно аннулируется.
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-path">/api/groups/{id}/sub-link/regenerate</span>
                    <span class="api-desc">Перегенерация ссылки групповой подписки</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        Выпускает новый уникальный <code>sub_uuid</code> для групповой подписки <code>/{group_sub_uuid}/sub-group</code>. Ответ: <code>{ "ok": true, "sub_uuid": "..." }</code>.
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method get">GET</span>
                    <span class="api-path">/api/groups/{id}/clients</span>
                    <span class="api-desc">Список клиентов выбранной группы</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        Возвращает JSON-массив всех клиентов, входящих в группу с указанным <code>id</code>.
                    </p>
                </div>
            </div>
        </div>

        <!-- TAB 3: Subscriptions -->
        <div id="apiPaneSubs" style="display: none; flex-direction: column; gap: 12px; margin-bottom: 20px;">
            <div style="background: var(--accent-soft); border: 1px solid var(--line); border-radius: 10px; padding: 10px 14px; font-size: 12px; color: var(--text-muted); line-height: 1.5;">
                <strong style="color: #60a5fa;">Изоляция доступа:</strong> эндпоинты подписок и управления группами открываются напрямую от корня со своим персональным секретным UUID (без префикса главной админки). Это предотвращает утечку пути главной панели администратора.
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method get">GET</span>
                    <span class="api-path">/{sub_uuid}/sub</span>
                    <span class="api-desc">Веб-страница персональной подписки (HTML)</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        Публичная веб-страница подписки клиента или Главного пароля (без необходимости авторизации). Содержит живой векторный QR-код, прямую ссылку <code>csqtt://connect?...</code>, кнопку «Подключить в приложении CSQTT» (с нативным уведомлением в приложении), контрастную кнопку копирования и инструкции.
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method get">GET</span>
                    <span class="api-path">/{sub_uuid}/json</span>
                    <span class="api-desc">Конфигурация подписки клиента (JSON)</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted); margin-bottom: 8px;">
                        Чистый эндпоинт для автоматического обновления конфигурации клиентом или ботом (также доступны алиасы <code>/{sub_uuid}/sub.json</code> и <code>/api/sub/{sub_uuid}</code>):
                    </p>
                    <pre class="api-code-block"><code>{
  "v": 2,
  "name": "Пользователь",
  "host": "vpn.example.com",
  "peer": 46000,
  "password": "p_abc123...",
  "vk_token": "...",
  "hash": "...",
  "link": "csqtt://connect?v=2&host=vpn.example.com&peer=46000&password=..."
}</code></pre>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method get">GET</span>
                    <span class="api-path">/{group_sub_uuid}/sub-group</span>
                    <span class="api-desc">Групповая страница подписок (HTML)</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        Публичная адаптивная страница для группы. Выводит всех активных клиентов группы в виде аккуратной сетки с QR-кодами, ссылками, кнопками копирования и быстрого подключения в CSQTT.
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method get">GET</span>
                    <span class="api-path">/{group_sub_uuid}/json</span>
                    <span class="api-desc">Конфигурации клиентов группы (JSON)</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        Возвращает JSON-массив с параметрами подключения всех активных клиентов группы (также доступны алиасы <code>/{group_sub_uuid}/sub-group.json</code> и <code>/api/sub-group/{group_sub_uuid}</code>): <code>[{ "name": "...", "link": "csqtt://...", ... }]</code>.
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method get">GET</span>
                    <span class="api-path">/{admin_uuid}/admin</span>
                    <span class="api-desc">Панель управления группы (HTML & API)</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        Автономная панель для модератора группы. Управление клиентами и настройками группы изолировано под префиксом <code>/{admin_uuid}/api/...</code> (получение данных группы: <code>GET /{admin_uuid}/api/data</code>, создание клиента: <code>POST /{admin_uuid}/api/clients</code>).
                    </p>
                </div>
            </div>
        </div>

        <!-- TAB 4: Routing & Proxy -->
        <div id="apiPaneRouting" style="display: none; flex-direction: column; gap: 12px; margin-bottom: 20px;">
            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method get">GET</span>
                    <span class="api-method post" style="margin-left: -4px;">POST</span>
                    <span class="api-path">/api/routing-rules</span>
                    <span class="api-desc">Правила выборочной маршрутизации</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted); margin-bottom: 8px;">
                        <code>GET</code> возвращает список правил. <code>POST</code> создаёт правило. Режим каждого списка: <code>"blacklist"</code> — всё через VPN, кроме перечисленного; <code>"whitelist"</code> — через VPN только перечисленное. Пустые строки и повторы отбрасываются; недопустимое имя пакета или список длиннее 4096 записей — ошибка 400 с названием записи. Запрос с правилом — не больше 4 МБ:
                    </p>
                    <pre class="api-code-block"><code>{
  "name": "Обход блокировок",
  "mode": "blacklist",               // приложения (или "is_whitelist": false)
  "packages": ["org.telegram.messenger"],
  "template_apps": true,             // готовый список приложений РФ (только для "blacklist")
  "domains_mode": "blacklist",       // домены (или "domains_is_whitelist")
  "direct_domains": ["gosuslugi.ru", "*.ru"],   // или "domains"
  "template_domains": true,          // готовый список RU доменов (только для "blacklist")
  "ip_mode": "blacklist",            // адреса (или "ip_is_whitelist")
  "ips": ["1.2.3.4/32", "1.2.3.4-1.2.3.255"],
  "forced": false,                   // задано сервером: в приложениях, которые соблюдают ограничения, действует, что бы ни выбрал пользователь; пустым быть не может
  "assigned_groups": ["group_id"],   // или "target_group_ids"
  "assigned_clients": ["password"]   // или "target_client_passwords"
}</code></pre>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method put">PUT</span>
                    <span class="api-method delete" style="margin-left: -4px;">DELETE</span>
                    <span class="api-path">/api/routing-rules/{id}</span>
                    <span class="api-desc">Редактирование и удаление правила</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        <code>PUT</code> заменяет правило целиком (те же поля, что у <code>POST</code>; группы и клиенты, не названные в запросе, от правила отвязываются; <code>forced</code> и <code>template_apps</code>, не названные в запросе, остаются прежними), <code>DELETE</code> удаляет правило.
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method get">GET</span>
                    <span class="api-path">/api/template-domains и /api/template-apps</span>
                    <span class="api-desc">Готовые списки</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        Возвращают готовые списки RU доменов и приложений РФ (текст, по одной записи в строке), которые включают <code>"template_domains"</code> и <code>"template_apps"</code>.
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method get">GET</span>
                    <span class="api-method post" style="margin-left: -4px;">POST</span>
                    <span class="api-path">/api/local-proxy</span>
                    <span class="api-desc">SOCKS5-прокси</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted); margin-bottom: 8px;">
                        Добавление внешних upstream прокси-серверов для маршрутизации трафика:
                    </p>
                    <pre class="api-code-block"><code>{
  "name": "Германия SOCKS5",
  "host": "198.51.100.1",
  "port": 1080,
  "username": "user",
  "password": "pass",
  "fail_closed": true   // false — пускать напрямую, когда прокси недоступен
}</code></pre>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method put">PUT</span>
                    <span class="api-method delete" style="margin-left: -4px;">DELETE</span>
                    <span class="api-path">/api/local-proxy/profiles/{id}</span>
                    <span class="api-desc">Управление профилем прокси</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        Редактирование хоста/порта/пароля или удаление профиля прокси.
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-path">/api/local-proxy/activate/{id}</span>
                    <span class="api-desc">Активация системного прокси</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        Назначает выбранный прокси глобальным шлюзом по умолчанию (или <code>POST /api/local-proxy/deactivate</code> для отключения).
                    </p>
                </div>
            </div>
        </div>

        <!-- TAB 5: System & Settings -->
        <div id="apiPaneSystem" style="display: none; flex-direction: column; gap: 12px; margin-bottom: 20px;">
            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method get">GET</span>
                    <span class="api-path">/api/stats</span>
                    <span class="api-desc">Мониторинг нагрузки и ресурсов</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        Возвращает нагрузку CPU (%), использование RAM (байт), число активных туннелей и скорость сети.
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method get">GET</span>
                    <span class="api-path">/api/diagnostics/dpi</span>
                    <span class="api-desc">DPI диагностика и телеметрия пакетов</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        Возвращает статус кольцевого буфера DPI, количество зафиксированных аномальных пакетов и последние семплы фреймов для отладки цензуры.
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-path">/api/memory/trim</span>
                    <span class="api-desc">Принудительное освобождение RAM (Trim)</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        Вызывает сброс неиспользуемой памяти в ядро операционной системы для минимизации RSS.
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method get">GET</span>
                    <span class="api-method post" style="margin-left: -4px;">POST</span>
                    <span class="api-path">/api/settings</span>
                    <span class="api-desc">Глобальные настройки сервера</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        Получение и сохранение настроек: главный пароль, DNS, интервал автоперезапуска, ссылки VK сервера (<code>vk_hashes</code>), звонки (<code>vk_calls</code>: own, hashes, server), провайдер (<code>prov</code>: vk, dion), защита от сканеров (<code>ice_lock</code> — «Только приложения с проверкой», <code>dtls_only</code> — «Без WRAP»), запасной путь через DNS (<code>net_dns</code>), подключений одновременно у ключей без своего значения (<code>device_limit</code>: 1–100), только новые приложения, которые соблюдают ограничения (<code>strict_apps</code>), привязка к устройству для ключей и групп без своей настройки (<code>bind_devices</code>), настройки клиентов, заданные сервером (<code>client_set</code>: <code>{ "calls": true, "prov": true, "streams": 0, "dns": true, "lan": false }</code>, только заданные), название подключения (<code>link_title</code>: шаблон с <code>{client}</code>, <code>{group}</code>, <code>{server}</code>; <code>{client}</code> — имя клиента, по умолчанию; пустой — без названия), правило для ключей без своего и без правила группы (<code>routing_rule_id</code>, пусто — нет). GET также отдаёт ссылки VK Teams и комнату Dion сервера. <code>POST /api/settings/link-title-preview</code> с <code>{"link_title": …}</code> возвращает пример названия, не сохраняя шаблон. <code>POST /api/settings/net-dns-look</code> проверяет запасной путь через DNS; что нашлось, через несколько секунд отдаёт GET.
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-path">/api/settings/dns</span>
                    <span class="api-desc">Быстрая смена DNS</span>
                </div>
                <div class="api-card-body">
                    <pre class="api-code-block"><code>{ "dns_provider": "cloudflare", "dns_primary": "1.1.1.1", "dns_secondary": "1.0.0.1" }</code></pre>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-path">/api/settings/restart-interval</span>
                    <span class="api-desc">Интервал автоперезапуска (в часах)</span>
                </div>
                <div class="api-card-body">
                    <pre class="api-code-block"><code>{ "interval_hours": 12 }</code></pre>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-path">/api/settings/master-password</span>
                    <span class="api-desc">Смена главного пароля сервера</span>
                </div>
                <div class="api-card-body">
                    <pre class="api-code-block"><code>{ "password": "новый_пароль" }</code></pre>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method get">GET</span>
                    <span class="api-method post" style="margin-left: -4px;">POST</span>
                    <span class="api-path">/api/export и /api/import</span>
                    <span class="api-desc">Выгрузка и неразрушающее слияние</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        <code>GET /api/export</code> выгружает JSON базы. <code>POST /api/import</code> производит умное слияние: клиенты и настройки добавляются к существующим без перезаписи и потери трафика. Копия — не больше 8 МБ в обе стороны. Полная копия, из которой сервер восстанавливается целиком: <code>POST /api/backup</code> с <code>{"password": "…"}</code>, она же в «Настройках». Входы VK и Dion и сертификат панели войдут в неё, только если в <code>X-API-Key</code> пароль от панели, а не главный; с <code>{}</code> файл без пароля и без них.
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method get">GET</span>
                    <span class="api-method post" style="margin-left: -4px;">POST</span>
                    <span class="api-path">/api/logs</span>
                    <span class="api-desc">Журнал логов сервера</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        <code>GET /api/logs</code> возвращает строки логов. <code>POST /api/logs/toggle</code> включает/выключает запись, <code>POST /api/logs/clear</code> очищает буфер, а <code>GET /api/logs/download</code> отдает текстовый файл.
                    </p>
                </div>
            </div>

            <div class="api-card">
                <div class="api-card-header">
                    <span class="api-method post">POST</span>
                    <span class="api-path">/api/reboot</span>
                    <span class="api-desc">Перезапуск сервера CSQTT</span>
                </div>
                <div class="api-card-body">
                    <p style="font-size: 12px; color: var(--text-muted);">
                        Инициирует контролируемый мягкий перезапуск процесса CSQTT на сервере.
                    </p>
                </div>
            </div>
        </div>

        <div class="dlg-actions">
            <button class="btn btn-primary" onclick="document.getElementById('apiDocsDlg').close()">Закрыть</button>
        </div>
    </dialog>

    <dialog id="rebootDlg" class="w440">
        <h2>Перезапуск сервера</h2>
        <p>Вы уверены, что хотите перезапустить CSQTT? Активные соединения будут прерваны на несколько секунд.</p>
        <div class="dlg-actions">
            <button class="btn btn-ghost" onclick="document.getElementById('rebootDlg').close()">Отмена</button>
            <button class="btn btn-primary" onclick="executeReboot()">Перезапустить</button>
        </div>
    </dialog>

    <!-- card p3-server-panel-fixes: «Лицензия» — this build's own LICENSE and NOTICE (fork main has no NOTICE, and a link to
         a branch would not be this build's); as script text, never parsed as HTML (LICENSE holds «<https://…>») -->
    <dialog id="licenceDlg" class="w440">
        <h2>Лицензия</h2>
        <div id="licenceBody" class="licence"></div>
        <div class="dlg-actions">
            <button class="btn btn-ghost" onclick="document.getElementById('licenceDlg').close()">Закрыть</button>
        </div>
    </dialog>
    <!-- card p3-third-party: «Сторонние компоненты» — the server's components from THIRD-PARTY.txt, fetched from api/third-party
         when it opens; as the app's «Лицензии» (the operator, 2026-12-16: «C»): one list by name with a search, a row opens
         its copyright lines and its licence's text -->
    <dialog id="thirdPartyDlg" class="w720">
        <h2>Сторонние компоненты</h2>
        <p class="s" id="thirdPartyLead" style="margin-top: -8px">Из чего собран сервер, у каждого компонента — его лицензия.</p>
        <div class="search">
            <svg class="ic" aria-hidden="true"><use href="#i-search"></use></svg>
            <input type="text" id="thirdPartySearch" placeholder="Название или лицензия" aria-label="Название или лицензия" oninput="filterThirdParty(this.value)">
        </div>
        <div id="thirdPartyBody" class="licence"></div>
        <div class="dlg-actions">
            <button class="btn btn-ghost" onclick="document.getElementById('thirdPartyDlg').close()">Закрыть</button>
        </div>
    </dialog>
    <script type="text/plain" id="licenceNotice">"##,
    include_str!("../NOTICE"),
    r##"</script>
    <script type="text/plain" id="licenceLicense">"##,
    include_str!("../LICENSE"),
    r##"</script>

    <div class="toast-container" id="toastContainer"></div>

    <script>
        const basePath = window.location.pathname.replace(/\/$/, '');
        if ('serviceWorker' in navigator && window.isSecureContext) {
            window.addEventListener('load', () => {
                navigator.serviceWorker.register((basePath || '') + '/sw.js', { scope: (basePath || '') + '/' }).catch(() => {});
            });
        }
        async function copyText(text, btn) {
            if (await copyToClipboard(text)) {
                if (btn) {
                    const orig = btn.textContent;
                    btn.textContent = "Скопировано!";
                    setTimeout(() => { btn.textContent = orig; }, 2000);
                }
                showToast("Адрес скопирован в буфер");
            } else {
                showToast("Не удалось скопировать", "error");
            }
        }
        function toggleTheme() {
            const isDark = document.body.parentElement.getAttribute('data-theme') === 'dark';
            document.body.parentElement.setAttribute('data-theme', isDark ? 'light' : 'dark');
            localStorage.setItem('panel-theme', isDark ? 'light' : 'dark');
            document.getElementById('themeIcon').innerHTML = isDark
                ? '<path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z"></path>'
                : '<circle cx="12" cy="12" r="5"></circle><line x1="12" y1="1" x2="12" y2="3"></line><line x1="12" y1="21" x2="12" y2="23"></line><line x1="4.22" y1="4.22" x2="5.64" y2="5.64"></line><line x1="18.36" y1="18.36" x2="19.78" y2="19.78"></line><line x1="1" y1="12" x2="3" y2="12"></line><line x1="21" y1="12" x2="23" y2="12"></line><line x1="4.22" y1="19.78" x2="5.64" y2="18.36"></line><line x1="18.36" y1="5.64" x2="19.78" y2="4.22"></line>';
        }
        // the theme under its own name, which the login page reads alone: once copied from «csqtt-theme», the name an
        // older build kept it under
        if (localStorage.getItem('panel-theme') === null && localStorage.getItem('csqtt-theme') !== null) {
            localStorage.setItem('panel-theme', localStorage.getItem('csqtt-theme'));
        }
        if (localStorage.getItem('panel-theme') === 'dark') { toggleTheme(); }

        const esc = s => String(s ?? "").replace(/[&<>"']/g, c => ({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&#39;"}[c]));

        async function copyToClipboard(text) {
            if (navigator.clipboard && navigator.clipboard.writeText) {
                try {
                    await navigator.clipboard.writeText(text);
                    return true;
                } catch (e) {}
            }
            try {
                const ta = document.createElement('textarea');
                ta.value = text;
                ta.style.position = 'absolute';
                ta.style.left = '-9999px';
                ta.style.top = '0';
                ta.setAttribute('readonly', '');
                document.body.appendChild(ta);
                ta.select();
                ta.setSelectionRange(0, 99999);
                const success = document.execCommand('copy');
                document.body.removeChild(ta);
                return success;
            } catch (e) {
                return false;
            }
        }

        const ic = name => `<svg class="ic" aria-hidden="true"><use href="#i-${name}"></use></svg>`;
        // 1 ключ, 2 ключа, 5 ключей
        function countText(n, one, few, many) {
            const d = n % 10, h = n % 100;
            return n + ' ' + (d === 1 && h !== 11 ? one : d >= 2 && d <= 4 && (h < 12 || h > 14) ? few : many);
        }
        // «Потоки» (card p3-server-panel-fixes; the operator, 2026-12-13: «Those must be numeric field, not dropdown. 0 or
        // empty means unlimited»): empty or 0 is 0 — no limit, or the group's for a key in one — as the server reads it;
        // 1, 2, over 100, a fraction or no number is refused at the field, its hint red, and nothing is sent (null)
        // «Подключений одновременно» (card p3-controls-panel) goes the same way, from 1: empty is the group's or the server's
        function limitValue(id) {
            const input = document.getElementById(id);
            if (!input) return 0;
            const text = input.value.trim();
            const n = text === '' ? 0 : Number(text);
            const min = Number(input.min);
            // a required field has no «empty»: the server's connections number, a fixed count of streams
            const ok = !input.validity.badInput && Number.isInteger(n) && (n === 0 ? !input.required : n >= min && n <= 100);
            input.classList.toggle('bad', !ok);
            const hint = input.closest('.input-group').querySelector('.hint');
            if (hint) {
                hint.dataset.said ??= hint.innerHTML;
                // what an empty field means here: no limit, or the group's (its placeholder says which; the review's B-F1)
                hint.innerHTML = ok ? hint.dataset.said : `${min}–100` + (input.required ? '' : `, пусто — ${esc(input.placeholder)}`);
                hint.classList.toggle('bad', !ok);
            }
            return ok ? n : null;
        }
        // a stored 0 shows as the empty field
        function setLimit(id, value) {
            const input = document.getElementById(id);
            if (!input) return;
            input.value = value ? String(value) : '';
            limitValue(id);
        }
        // a key of a group with no limit of its own takes the group's: the empty field says which it is
        function nameEmptyLimits(dialog, groupId) {
            const group = groupId ? (window.groupsData || []).find(g => g.id === groupId) : null;
            document.getElementById(dialog + '_workers').placeholder = groupId ? 'как у группы' : 'без ограничения';
            document.getElementById(dialog + '_device_limit').placeholder = group && group.device_limit
                ? `как у группы: ${group.device_limit}` : `как у сервера: ${savedDeviceLimit}`;
            // a red hint says the new meaning at once (the verify's V2)
            limitValue(dialog + '_workers');
            limitValue(dialog + '_device_limit');
        }
        // «Привязка к устройству» (card p3-bind-per-key): a key's own choice, else its group's, else the server's switch; '' is none
        const BIND_VALUES = { '': null, on: true, off: false };
        const ownBind = (dialog) => BIND_VALUES[document.getElementById(dialog + '_bind').value];
        const groupOf = (groupId) => (groupId && (window.groupsData || []).find(g => g.id === groupId)) || null;
        const bindDefault = (groupId) => groupOf(groupId)?.bind_devices ?? Boolean(ownerSwitches.bind?.on);
        function setBind(dialog, own, groupId) {
            document.getElementById(dialog + '_bind').value = own == null ? '' : own ? 'on' : 'off';
            syncSegs();
            sayBind(dialog, groupId);
        }
        // what the default is now and who set it, or that it does not count
        function sayBind(dialog, groupId) {
            const group = groupOf(groupId), byGroup = group && group.bind_devices != null;
            // (until the server's switch is read nothing is said of it)
            document.getElementById(dialog + '_bind_hint').textContent = ownBind(dialog) !== null
                ? `Только для ${dialog === 'group' ? 'ключей этой группы' : 'этого ключа'}. Настройка по умолчанию не действует.`
                : !byGroup && !ownerSwitches.bind ? '' : `Сейчас по умолчанию ${bindDefault(groupId) ? 'включена' : 'выключена'}: так задано ${byGroup ? `в группе «${group.name}»` : 'в настройках сервера'}.`;
        }
        // «Маршрутизация приложений» (card p3-panel-controls-2): a key's own rule, else its group's, else the one for everyone; '' is none
        // of its own, 'none' no rule at all
        let serverRules = null;
        function readServerRules(settings) {
            serverRules = { all: settings.routing_rule_id || '', names: new Map((settings.routing_rules || []).map(r => [r.id, r.name || 'Без имени'])) };
        }
        const ruleOptions = (first, rules) => [['', first], ...rules].map(([id, name]) => `<option value="${esc(id)}">${esc(name)}</option>`).join('');
        // the rule each window was opened with: an untouched one is not sent, it may have changed since
        const shownRule = {};
        function setRule(dialog, own, groupId) {
            const select = document.getElementById(dialog + '_rule');
            // (until the server's rules are read there is nothing to choose, and a save leaves the rule alone)
            select.disabled = !serverRules;
            select.innerHTML = ruleOptions('По умолчанию', serverRules ? [['none', 'Без маршрутизации приложений'], ...serverRules.names] : []);
            select.value = own || '';
            if (select.selectedIndex < 0) select.value = '';
            shownRule[dialog] = select.value;
            sayRule(dialog, groupId);
        }
        const typedRule = (dialog) => ownRule(dialog) === shownRule[dialog] ? undefined : ownRule(dialog);
        const ownRule = (dialog) => serverRules ? document.getElementById(dialog + '_rule').value : undefined;
        // the rule in force and who set it, or whom this one is for
        function sayRule(dialog, groupId) {
            const own = ownRule(dialog), hint = document.getElementById(dialog + '_rule_hint'), key = dialog === 'edit';
            if (own === undefined) { hint.textContent = ''; return; }
            const group = groupOf(groupId), known = (id) => id === 'none' || serverRules.names.has(id);
            const byGroup = group && known(group.routing_rule_id), id = byGroup ? group.routing_rule_id : serverRules.all;
            hint.textContent = (own === 'none'
                ? (key ? 'Только для этого ключа: сервер не задаёт правила, что бы ни было выбрано для группы и для всех.' : 'Только для ключей этой группы: сервер не задаёт правила, что бы ни было выбрано для всех.')
                : own ? (key ? 'Только для этого ключа. Правила группы и для всех не действуют.' : 'Только для ключей этой группы. Правило для всех не действует.')
                : id === 'none' ? `Сейчас по умолчанию без маршрутизации приложений: так задано в группе «${group.name}».`
                : known(id) ? `Сейчас по умолчанию «${serverRules.names.get(id)}»: так задано ${byGroup ? `в группе «${group.name}»` : 'для всех ключей'}.`
                : 'Сейчас по умолчанию правила нет.') + ' Со следующего подключения.';
        }
        function renderRuleForAll() {
            const select = document.getElementById('ruleForAll');
            select.disabled = !serverRules;
            select.innerHTML = ruleOptions('Нет правила', serverRules ? [...serverRules.names] : []);
            select.value = serverRules ? serverRules.all : '';
        }
        async function saveRuleForAll(id) {
            const select = document.getElementById('ruleForAll');
            select.disabled = true;
            let error = 'Сервер не ответил. Правило для всех не изменилось.';
            try {
                const r = await api("/api/settings", { method: "POST", body: JSON.stringify({ routing_rule_id: id }) });
                error = r.ok ? '' : await r.text();
            } catch (e) {}
            if (error) showToast(error, 'error');
            else { serverRules.all = id; showToast('Сохранено'); }
            renderRuleForAll();
            renderRoutingRulesList();
        }

        // before a save after which the binding of these clients is `on` (`one`: of the key being edited): what the owner would not
        // expect is asked first
        function askBind(clients, on, one, save) {
            const bound = on ? [] : clients.filter(c => (c.bound_devices || []).length);
            const fresh = on ? clients.filter(c => !c.bind_devices) : [], since = ownerSwitches.bind?.since, young = fresh.length && youngCount(since);
            const old = on ? clients.filter(c => !c.bind_devices && c.no_id_at && Date.now() / 1000 - c.no_id_at < 7 * 86400) : [];
            const names = (list) => list.slice(0, 10).map(c => c.name || 'Клиент').join(', ') + (list.length > 10 ? ` и ещё ${list.length - 10}` : '');
            if (bound.length) {
                showConfirm('Выключить привязку?', (one
                    ? 'Сервер забудет привязанные устройства этого ключа: он заработает на любых.'
                    : `Сервер забудет привязанные устройства: ${names(bound)}. Ключи заработают на любых.`)
                    + ' Если включить её снова, места займут те, кто подключится первым.',
                    'Выключить', 'btn-danger', save);
            } else if (old.length || young) {
                showConfirm('Включить привязку?', !old.length ? (one
                    ? `Счёт идёт только с ${dayMonth(since)}: если этот ключ не подключался с тех пор, сервер не знает, какое у него приложение.`
                    : youngText(since)) + ' Старое приложение не сообщает, что это за устройство, и не подключится, пока его не обновят.'
                    : one
                    ? 'Этот ключ подключался за последние 7 дней старым приложением. Оно не сообщает, что это за устройство, и не подключится, пока его не обновят.'
                    : `За последние 7 дней старым приложением подключались: ${names(old)}. Оно не сообщает, что это за устройство, и не подключится, пока его не обновят.` + (young ? ' ' + youngText(since) : ''),
                    'Включить', 'btn-primary', save);
            } else {
                return save();
            }
        }
        function togglePasswordReveal(id, btn) {
            const input = document.getElementById(id);
            const show = input.type === 'password';
            input.type = show ? 'text' : 'password';
            const label = show ? 'Скрыть пароль' : 'Показать пароль';
            btn.title = label;
            btn.setAttribute('aria-label', label);
            btn.innerHTML = ic(show ? 'eye-off' : 'eye');
        }
        // a two-way choice drawn over its select: the select stays the value the rest of the script reads and sets
        function syncSegs() {
            document.querySelectorAll('.seg[data-for]').forEach(seg => {
                const value = document.getElementById(seg.dataset.for).value;
                seg.querySelectorAll('button').forEach(b => {
                    const on = b.dataset.value === value;
                    b.classList.toggle('on', on);
                    b.setAttribute('aria-pressed', on ? 'true' : 'false');
                });
            });
        }
        document.querySelectorAll('.seg[data-for] button').forEach(b => b.addEventListener('click', () => {
            const select = document.getElementById(b.parentElement.dataset.for);
            select.value = b.dataset.value;
            select.dispatchEvent(new Event('change'));
            syncSegs();
        }));

        let apiNetworkToastShown = false;
        // a rule and a copy of the store have limits of their own (card p3-panel-rule-size); a body over its limit is not sent:
        // the server would answer in the middle of it, and the browser would show a broken connection
        const RULE_BODY_LIMIT = 4194304;
        const longSignal = (ms = 120000) => typeof AbortSignal !== 'undefined' && AbortSignal.timeout ? AbortSignal.timeout(ms) : undefined;

        async function api(u, o = {}) {
            try {
                let url = (basePath || '') + u;
                const opts = { credentials: "include", ...o, headers: { "content-type": "application/json", ...(o.headers || {}) } };
                if (!opts.signal && typeof AbortSignal !== 'undefined' && typeof AbortSignal.timeout === 'function') {
                    opts.signal = AbortSignal.timeout(8000);
                }
                let res = await fetch(url, opts);
                if (res.status === 401) { location.reload(); }
                apiNetworkToastShown = false;
                return res;
            } catch (e) {
                if (e && (e.name === 'AbortError' || e.name === 'TimeoutError')) {
                    throw e;
                }
                if (!apiNetworkToastShown) {
                    apiNetworkToastShown = true;
                    showToast("Ошибка сети", "error");
                }
                throw e;
            }
        }

        const size = n => {
            if (n < 1024) return n + " B";
            if (n < 1048576) return (n / 1024).toFixed(1) + " KB";
            if (n < 1073741824) return (n / 1048576).toFixed(1) + " MB";
            return (n / 1073741824).toFixed(2) + " GB";
        };

        const compactCounter = input => {
            const count = Number(input);
            if (!Number.isFinite(count) || count <= 0) return "0";
            const units = ["", "K", "M", "G", "T", "P", "E"];
            let value = count;
            let unit = 0;
            while (value >= 1000 && unit < units.length - 1) {
                value /= 1000;
                unit += 1;
            }
            if (value >= 999.5 && unit < units.length - 1) {
                value /= 1000;
                unit += 1;
            }
            const digits = value >= 100 ? 0 : value >= 10 ? 1 : 2;
            return value.toFixed(digits).replace(/\.0+$/, "") + units[unit];
        };

        const uptime = s => {
            const d = Math.floor(s / 86400), h = Math.floor(s % 86400 / 3600), m = Math.floor(s % 3600 / 60);
            return d > 0 ? d + "д " + h + "ч" : h > 0 ? h + "ч " + m + "м" : m + "м";
        };

        function showToast(text, type = 'success') {
            const container = document.getElementById('toastContainer');
            if (container) {
                const openDialog = (document.elementFromPoint(1, 1) || document.body).closest('dialog[open]')
                    || Array.from(document.querySelectorAll('dialog[open]')).pop();
                if (openDialog) {
                    openDialog.appendChild(container);
                } else if (container.parentElement !== document.body) {
                    document.body.appendChild(container);
                }
            }
            const toast = document.createElement('div');
            toast.className = 'toast ' + (type === 'error' ? 'toast-error' : 'toast-success');
            const icon = document.createElement('div');
            icon.className = 'toast-icon';
            icon.textContent = type === 'error' ? '✗' : '✓';
            const message = document.createElement('span');
            message.textContent = String(text);
            toast.append(icon, message);
            if (container) container.appendChild(toast);
            setTimeout(() => { toast.classList.add('hide'); setTimeout(() => toast.remove(), 300); }, 3000);
        }

        function showConfirm(title, message, btnText, btnClass, callback, cancelCallback) {
            const dlg = document.getElementById('confirmDlg');
            const titleEl = document.getElementById('confirmTitle');
            const msgEl = document.getElementById('confirmMessage');
            const btn = document.getElementById('confirmActionBtn');
            const cancelBtn = dlg.querySelector('button.btn-ghost');
            let actionTriggered = false;

            if (titleEl) titleEl.textContent = title || 'Подтверждение';
            if (msgEl) msgEl.textContent = message || '';
            if (btn) {
                btn.textContent = btnText || 'Подтвердить';
                btn.className = `btn ${btnClass || 'btn-primary'}`;
                btn.onclick = () => {
                    actionTriggered = true;
                    dlg.close();
                    if (callback) callback();
                };
            }
            if (cancelBtn) {
                cancelBtn.onclick = () => {
                    dlg.close();
                };
            }
            if (dlg) {
                dlg.onclose = () => {
                    if (!actionTriggered && cancelCallback) {
                        cancelCallback();
                    }
                };
                dlg.showModal();
            }
        }

        let statsInFlight = false;
        async function loadStats() {
            if (statsInFlight) return;
            statsInFlight = true;
            try {
                let r = await api("/api/stats"); if(!r.ok) return; let x = await r.json();
                if (x.peer_port) window.serverDefaultPeerPort = Number(x.peer_port);
                if (x.public_ip) window.serverPublicIp = x.public_ip;
                document.getElementById('status_val').textContent = x.status === "Active" ? "Работает" : x.status;
                document.getElementById('status_uptime').textContent = "Аптайм: " + uptime(x.uptime);
                document.getElementById('active_val').textContent = x.active;
                const cpuTotal = Number(x.cpu_total) || 0;
                const cpuCapacity = Math.max(100, Number(x.cpu_capacity) || 100);
                const cpuNormalized = Math.min(100, Math.max(0, Number(x.cpu_normalized) || 0));
                document.getElementById('cpu_val').textContent = cpuTotal + '% / ' + cpuCapacity + '%';
                document.getElementById('cpu_bar').style.width = cpuNormalized + '%';
                const ramValue = document.getElementById('ram_val');
                const ramDetail = document.getElementById('ram_detail');
                ramValue.textContent = x.ram_used || String(x.ram || '').split(' / ')[0] || '0 MB';
                ramDetail.textContent = `из ${x.ram_total || '0 MB'} · пик ${x.ram_peak || ramValue.textContent}`;
                ramValue.title = [
                    `RSS: ${x.ram_used || '0 MB'}`,
                    `Анонимная: ${x.ram_anonymous || '0 MB'}`,
                    `Файлы: ${x.ram_file || '0 MB'}`,
                    `Shared: ${x.ram_shared || '0 MB'}`,
                    `Swap: ${x.ram_swap || '0 MB'}`,
                    `Пик: ${x.ram_peak || '0 MB'}`,
                    `PSS: ${x.ram_pss || 'н/д'} · private: ${x.ram_private || 'н/д'} · shared: ${x.ram_shared_rollup || 'н/д'}`,
                    `smaps PSS anon/file/shmem: ${x.ram_anon_rollup || 'н/д'} / ${x.ram_file_rollup || 'н/д'} / ${x.ram_shmem_rollup || 'н/д'} · Anonymous RSS-like: ${x.ram_anonymous_rollup || 'н/д'}`,
                    `Аллокатор: ${x.allocator || 'system'}`,
                    `Сессии: ${Number(x.hot_sessions) || 0}/${Number(x.hot_session_capacity) || 0}`,
                    `TPROXY TCP/UDP: ${Number(x.local_proxy_tcp_sessions) || 0}/${Number(x.local_proxy_udp_flows) || 0}`,
                    `Эпохи движка: ${Number(x.mem_engine_epochs) || 0}`,
                    `Ключи: ${Number(x.mem_derived_keys) || 0} · web-сессии: ${Number(x.mem_web_sessions) || 0}/${Number(x.mem_web_session_capacity) || 0} · login-limit: ${Number(x.mem_login_limits) || 0}`,
                    `stream repair/inventory: ${Number(x.mem_stream_repairs) || 0}/${Number(x.mem_stream_inventory) || 0} · DPI: ${Number(x.mem_dpi_ring) || 0} · логи: ${Number(x.mem_log_ring) || 0} (${Number(x.mem_log_bytes) || 0} B)`,
                    `Циклов memory trim: ${Number(x.memory_trim_count) || 0}${Number(x.memory_trim_last_unix) ? ` · последнее: ${new Date(Number(x.memory_trim_last_unix) * 1000).toLocaleTimeString()}` : ''}`
                ].join('\n');
                document.getElementById('traffic_up').textContent = "↑ " + size(x.up);
                document.getElementById('traffic_down').textContent = "↓ " + size(x.down);
                document.getElementById('traffic_ingress').textContent = `RX ${compactCounter(x.udp_rx_packets)} · TX ${compactCounter(x.udp_tx_packets)}`;

                updateLocalProxyRuntime(
                    Boolean(x.local_proxy_enabled),
                    Boolean(x.local_proxy_active),
                    x.local_proxy_port_listening,
                    Number(x.local_proxy_tcp_sessions) || 0,
                    Number(x.local_proxy_udp_flows) || 0,
                    x.local_proxy_health_error || null
                );
            } catch (e) {
            } finally {
                statsInFlight = false;
            }
        }

        let savedMainPassword = '';
        let savedDnsProvider = 'yandex';
        let savedManualDns = '';
        let savedAutoRestartInterval = 0;
        let sharedVkHashes = '';

        function setRestartRequired(required) {
            document.getElementById('restartRequiredBanner')?.classList.toggle('visible', Boolean(required));
        }

        function syncDnsControls() {
            const provider = document.getElementById('dns_provider')?.value;
            document.getElementById('dns_selection')?.classList.toggle('is-custom', provider === 'custom');
        }

        function updateSettingsDirtyState() {
            const mainPassword = document.getElementById('mainpass')?.value ?? '';
            const dnsProvider = document.getElementById('dns_provider')?.value ?? '';
            const manualDns = document.getElementById('dns_manual')?.value ?? '';
            const autoRestartInterval = Number(document.getElementById('auto_restart_interval')?.value ?? 0);
            const mainButton = document.getElementById('saveMainPasswordBtn');
            const dnsButton = document.getElementById('saveDnsBtn');
            const autoRestartButton = document.getElementById('saveAutoRestartIntervalBtn');
            if (mainButton && !mainButton.classList.contains('saving')) {
                mainButton.disabled = mainPassword === savedMainPassword;
            }
            if (dnsButton && !dnsButton.classList.contains('saving')) {
                dnsButton.disabled = dnsProvider === savedDnsProvider
                    && (dnsProvider !== 'custom' || manualDns === savedManualDns);
            }
            if (autoRestartButton && !autoRestartButton.classList.contains('saving')) {
                autoRestartButton.disabled = autoRestartInterval === savedAutoRestartInterval;
            }
        }

        // card p3-own-cert: why the certificate from the owner's own files was not taken; the one before it serves on
        function renderCertNotice(said) {
            document.getElementById('certNotice').hidden = !said;
            if (!said) return;
            const day = said.until && new Date(said.until * 1000).toLocaleDateString('ru-RU', { day: 'numeric', month: 'long', year: 'numeric' }).replace(/\s*г\.$/, '');
            const old = !day ? 'Панель работает на прежнем.' : said.until * 1000 > Date.now() ? `Панель работает на прежнем, до ${day}.` : `Прежний кончился ${day}.`;
            document.getElementById('certNoticeWhy').textContent = said.words + '. ' + old;
        }

        async function loadSettings() {
            let r = await api("/api/settings"); if(!r.ok) return; let x = await r.json();
            savedMainPassword = x.main_password || '';
            savedDnsProvider = x.dns_provider || 'custom';
            savedManualDns = [x.dns_primary, x.dns_secondary].filter(Boolean).join(',');
            savedAutoRestartInterval = [0, 12, 24, 48, 72].includes(Number(x.auto_restart_interval_hours))
                ? Number(x.auto_restart_interval_hours)
                : 0;
            sharedVkHashes = x.vk_hashes || '';
            savedVkCalls = ['hashes', 'server'].includes(x.vk_calls) ? x.vk_calls : 'own';
            renderCalls(x);
            renderCertNotice(x.cert_notice);
            renderIceLock(x.ice_lock);
            renderOwnerControls(x);
            renderLinkTitle(x);
            const vkCallsSelect = document.getElementById('vkCallsSelect');
            if (vkCallsSelect) vkCallsSelect.value = savedVkCalls;
            document.getElementById('mainpass').value = savedMainPassword;
            document.getElementById('dns_provider').value = savedDnsProvider;
            document.getElementById('dns_manual').value = savedManualDns;
            document.getElementById('auto_restart_interval').value = String(savedAutoRestartInterval);
            syncDnsControls();
            setRestartRequired(x.restart_required);
            updateSettingsDirtyState();
            loadLocalProxy();
        }

        let localProxyData = { active_profile_id: '', profiles: [], route_active: false, port_listening: true, health_error: null, tcp_sessions: 0, udp_flows: 0 };
        let profileDlgEditId = null;
        let profileDlgSaving = false;

        function renderProxyProfiles() {
            const container = document.getElementById('proxyProfilesList');
            if (!container) return;
            const { profiles, active_profile_id, route_active, port_listening, health_error, tcp_sessions, udp_flows } = localProxyData;
            if (!profiles.length) {
                container.innerHTML = '<div class="proxy-empty">Профилей нет. Добавьте первый кнопкой «+».</div>';
                return;
            }
            container.innerHTML = profiles.map(p => {
                const isActive = p.id === active_profile_id;
                let badge = '';
                if (isActive) {
                    if (route_active) {
                        badge = `<span class="proxy-state" style="color: var(--ok);">Активен</span>`;
                    } else if (port_listening === false) {
                        badge = `<span class="proxy-state" style="color: var(--danger);">Порт не слушается</span>`;
                    } else if (health_error) {
                        badge = `<span class="proxy-state" style="color: var(--danger);" title="${esc(health_error)}">Не отвечает</span>`;
                    } else {
                        badge = `<span class="proxy-state" style="color: var(--warn);">Подключение...</span>`;
                    }
                }
                const where = p.host && p.host !== '127.0.0.1' ? `${esc(p.host)}:${p.port}` : `${p.port}`;
                let meta = p.username ? `${where} · ${esc(p.username)}` : where;
                meta += ` · при недоступности: ${p.fail_closed === false ? 'напрямую с сервера' : 'блокировать трафик'}`;
                if (isActive) {
                    if (route_active) {
                        meta += ` · ${tcp_sessions} TCP · ${udp_flows} UDP`;
                    } else if (health_error) {
                        meta += ` · Ошибка: ${esc(health_error)}`;
                    }
                }
                const toggleBtn = isActive
                    ? `<button class="ib sm" title="Деактивировать" aria-label="Деактивировать" onclick="deactivateProxy()">${ic('stop')}</button>`
                    : `<button class="ib sm" title="Активировать" aria-label="Активировать" onclick="activateProxy('${esc(p.id)}')">${ic('play')}</button>`;
                return `<div class="proxy-profile-card${isActive ? ' is-active' : ''}" data-id="${esc(p.id)}">
                    <div class="proxy-profile-body">
                        <div class="proxy-profile-name">${esc(p.name)}${badge}</div>
                        <div class="proxy-profile-meta">${meta}</div>
                    </div>
                    <div class="proxy-profile-actions">
                        ${toggleBtn}
                        <button class="ib sm" title="Редактировать" aria-label="Редактировать" onclick="openProfileDlg('${esc(p.id)}')">${ic('pencil')}</button>
                        <button class="ib sm danger" title="Удалить" aria-label="Удалить" onclick="deleteProxy('${esc(p.id)}','${esc(p.name)}')">${ic('trash')}</button>
                    </div>
                </div>`;
            }).join('');
        }

        function updateLocalProxyRuntime(enabled, active, portListening, tcpSessions, udpFlows, healthError) {
            const routeActive = Boolean(enabled) && Boolean(active);
            const listening = portListening !== false;
            const tcp = Number(tcpSessions) || 0;
            const udp = Number(udpFlows) || 0;
            const err = healthError || null;
            if (
                localProxyData.route_active === routeActive &&
                localProxyData.port_listening === listening &&
                localProxyData.health_error === err &&
                localProxyData.tcp_sessions === tcp &&
                localProxyData.udp_flows === udp
            ) return;
            localProxyData.route_active = routeActive;
            localProxyData.port_listening = listening;
            localProxyData.health_error = err;
            localProxyData.tcp_sessions = tcp;
            localProxyData.udp_flows = udp;
            if (document.getElementById('settings-section').style.display !== 'none') {
                renderProxyProfiles();
            }
        }

        async function loadLocalProxy() {
            const r = await api('/api/local-proxy');
            if (!r.ok) return;
            localProxyData = await r.json();
            renderProxyProfiles();
        }

        function openProfileDlg(editId) {
            profileDlgEditId = editId || null;
            const dlg = document.getElementById('profileDlg');
            const title = document.getElementById('profileDlgTitle');
            const saveBtn = document.getElementById('profileDlgSave');
            if (editId) {
                const p = localProxyData.profiles.find(x => x.id === editId);
                if (!p) return;
                title.textContent = 'Редактировать профиль';
                saveBtn.textContent = 'Сохранить';
                document.getElementById('profileDlgName').value = p.name;
                document.getElementById('profileDlgHost').value = p.host || '127.0.0.1';
                document.getElementById('profileDlgPort').value = p.port;
                document.getElementById('profileDlgUser').value = p.username || '';
                document.getElementById('profileDlgPass').value = p.password || '';
                document.getElementById('profileDlgFailClosed').value = p.fail_closed === false ? '0' : '1';
            } else {
                title.textContent = 'Новый профиль';
                saveBtn.textContent = 'Создать';
                document.getElementById('profileDlgName').value = '';
                document.getElementById('profileDlgHost').value = '127.0.0.1';
                document.getElementById('profileDlgPort').value = '45000';
                document.getElementById('profileDlgUser').value = '';
                document.getElementById('profileDlgPass').value = '';
                document.getElementById('profileDlgFailClosed').value = '1';
            }
            dlg.showModal();
        }

        async function saveProfileDlg() {
            if (profileDlgSaving) return;
            const name = document.getElementById('profileDlgName').value.trim();
            const port = parseInt(document.getElementById('profileDlgPort').value, 10);
            const username = document.getElementById('profileDlgUser').value;
            const password = document.getElementById('profileDlgPass').value;
            if (!port || port < 1 || port > 65535) {
                showToast('Укажите порт от 1 до 65535', 'error'); return;
            }
            if (password && !username) {
                showToast('Для пароля SOCKS5 укажите логин', 'error'); return;
            }
            const host = document.getElementById('profileDlgHost').value.trim() || '127.0.0.1';
            if (!/^\d{1,3}(\.\d{1,3}){3}$/.test(host)) {
                showToast('Адрес SOCKS5 — IPv4, например 127.0.0.1', 'error'); return;
            }
            const fail_closed = document.getElementById('profileDlgFailClosed').value !== '0';
            const body = JSON.stringify({ name, host, port, username, password, fail_closed });
            const btn = document.getElementById('profileDlgSave');
            profileDlgSaving = true;
            btn.disabled = true;
            btn.textContent = 'Сохранение...';
            try {
                let r;
                if (profileDlgEditId) {
                    r = await api(`/api/local-proxy/profiles/${profileDlgEditId}`, { method: 'PUT', body });
                } else {
                    r = await api('/api/local-proxy', { method: 'POST', body });
                }
                if (!r.ok) {
                    showToast((await r.text()) || 'Ошибка', 'error'); return;
                }
                const data = await r.json().catch(() => ({}));
                document.getElementById('profileDlg').close();
                showToast(profileDlgEditId ? 'Профиль обновлён' : 'Профиль создан', 'success');
                if (data.port_listening === false) {
                    showToast('Указанный вами порт никем не слушается', 'error');
                }
                await loadLocalProxy();
            } finally {
                profileDlgSaving = false;
                btn.disabled = false;
                btn.textContent = profileDlgEditId ? 'Сохранить' : 'Создать';
            }
        }

        async function activateProxy(id) {
            const r = await api(`/api/local-proxy/activate/${id}`, { method: 'POST', body: '{}' });
            if (!r.ok) { showToast((await r.text()) || 'Ошибка активации', 'error'); return; }
            showToast('Профиль активирован', 'success');
            await loadLocalProxy();
        }

        async function deactivateProxy() {
            const r = await api('/api/local-proxy/deactivate', { method: 'POST', body: '{}' });
            if (!r.ok) { showToast((await r.text()) || 'Ошибка', 'error'); return; }
            showToast('Маршрут SOCKS5 отключён', 'success');
            await loadLocalProxy();
        }

        async function deleteProxy(id, name) {
            showConfirm(`Удалить профиль «${name}»?`, `Удаление профиля необратимо.`, 'Удалить', 'btn-danger', async () => {
                const r = await api(`/api/local-proxy/profiles/${id}`, { method: 'DELETE', body: '{}' });
                if (!r.ok) { showToast((await r.text()) || 'Ошибка', 'error'); return; }
                showToast('Профиль удалён', 'success');
                await loadLocalProxy();
            });
        }

        window.clientsData = [];
        window.groupsData = [];
        window.routingRulesData = [];
        window.currentViewingGroupId = null;

        function generateUniqueClientName(existingNames) {
            const set = new Set((existingNames || []).map(n => String(n || '').trim().toLowerCase()));
            for (let i = 0; i < 1000; i++) {
                const candidate = 'Клиент' + Math.floor(100 + Math.random() * 900);
                if (!set.has(candidate.toLowerCase())) {
                    return candidate;
                }
            }
            return 'Клиент' + Math.floor(100 + Math.random() * 900);
        }

        const shortDate = seconds => new Date(seconds * 1000)
            .toLocaleDateString('ru-RU', { day: 'numeric', month: 'short', year: 'numeric' }).replace(/\.| г\./g, '');
        const termOver = (x) => Boolean(x.expires) && x.expires * 1000 <= Date.now();
        // what a key is, in one word: the owner's, working, switched off, or past its term
        function clientState(x) {
            if (x.is_owner) return ['acc', 'владелец'];
            if (x.active) return ['ok', 'активен'];
            if (termOver(x)) return ['warn', 'срок истёк'];
            return ['', 'выключен'];
        }
        function stateChip(x) {
            const [kind, text] = clientState(x);
            return `<span class="chip ${kind}">${kind === 'ok' ? '<span class="dot"></span>' : ''}${text}</span>`;
        }
        function termText(x) {
            if (!x.expires) return 'бессрочно';
            return (termOver(x) ? 'истёк ' : 'до ') + shortDate(x.expires);
        }

        function renderClientCard(x) {
            return `
            <div class="client-card${x.is_owner ? ' owner' : ''}" onclick="openEditClientDlgByPassword('${esc(x.password)}')">
                <div class="client-card-header">
                    <span class="client-card-title">${esc(x.name || 'Клиент')}</span>
                    ${stateChip(x)}
                </div>
                <div class="kv">
                    <span>Потоки</span><span><b>${x.active_sessions || 0}</b> / ${x.workers ? x.workers : '∞'}</span>
                    <span>Устройства</span><span>${x.device_limit == null ? 'без ограничения' : 'до ' + x.device_limit}</span>
                    <span>IP</span><span class="mono">${esc(x.ip || '—')}</span>
                    <span>Срок</span><span>${termText(x)}</span>
                    <span>Трафик</span><span class="mono">↑ ${size(x.up)} · ↓ ${size(x.down)}</span>
                </div>
                <div class="btns">
                    <button class="btn btn-sm" onclick="event.stopPropagation(); openQrModalForClient('${esc(x.password)}')">${ic('qr')}QR-код</button>
                    ${x.sub_uuid ? `<button class="btn btn-sm" onclick="event.stopPropagation(); copyClientSubLink('${x.sub_uuid}', this)" title="Скопировать ссылку подписки">${ic('copy')}Ссылка подписки</button>` : ''}
                </div>
            </div>
            `;
        }

        // a key inside its group's dialog: one row
        function renderMemberRow(x) {
            const line = x.active
                ? `${esc(x.ip || '—')} · потоки ${x.active_sessions || 0} · ${termText(x)}`
                : `${clientState(x)[1]} · ${termText(x)}`;
            return `<button type="button" class="cell" onclick="openEditClientDlgByPassword('${esc(x.password)}')">
                <span class="grow"><span class="t">${esc(x.name || 'Клиент')}</span><span class="s">${line}</span></span>
                ${stateChip(x)}
            </button>`;
        }

        function renderGroupCard(g, st) {
            const stats = st || { count: 0, up: 0, down: 0, active_sessions: 0 };
            return `
            <div class="client-card group-card" onclick="openGroupDlg('${esc(g.id)}')">
                <div class="client-card-header">
                    <span class="client-card-title">${esc(g.name || 'Без названия')}</span>
                    <span class="chip acc">группа</span>
                </div>
                <div class="kv">
                    <span>Участники</span><span><b>${stats.count}</b>${stats.expired ? ` · срок истёк у ${stats.expired}` : ''}</span>
                    <span>Потоки</span><span><b>${stats.active_sessions}</b></span>
                    <span>Трафик</span><span class="mono">↑ ${size(stats.up)} · ↓ ${size(stats.down)}</span>
                </div>
                <div class="btns">
                    ${g.admin_uuid ? `<button class="btn btn-sm" onclick="event.stopPropagation(); copyGroupAdminLink('${esc(g.admin_uuid)}')" title="Скопировать ссылку админа">${ic('link')}Ссылка админа</button>` : ''}
                    ${g.sub_uuid ? `<button class="btn btn-sm" onclick="event.stopPropagation(); copyGroupSubLink('${g.sub_uuid}', this)" title="Скопировать ссылку подписки">${ic('copy')}Ссылка подписки</button>` : ''}
                </div>
            </div>
            `;
        }

        async function copyGroupAdminLink(adminUuid) {
            if (await copyToClipboard(window.location.origin + '/' + adminUuid + '/admin')) {
                showToast("Ссылка админа скопирована");
            } else {
                showToast("Не удалось скопировать", "error");
            }
        }

        function calcMatchScore(text, query) {
            if (!text || !query) return 0;
            const t = String(text).trim().toLowerCase();
            const q = String(query).trim().toLowerCase();
            if (!t || !q) return 0;
            if (t === q) return 1000;
            if (t.startsWith(q)) return 500 + Math.max(0, 100 - t.length);
            const words = t.split(/[\s,._\-#№]+|(?<=[^\d\s])(?=\d)|(?<=\d)(?=[^\d\s])/);
            for (const w of words) {
                if (w === q) return 450 + Math.max(0, 100 - w.length);
                if (w.startsWith(q)) return 400 + Math.max(0, 100 - w.length);
            }
            const idx = t.indexOf(q);
            if (idx !== -1) return 200 + Math.max(0, 100 - idx);
            return 0;
        }

        function handleMainSearch(val) {
            const clearBtn = document.getElementById('mainSearchClearBtn');
            if (clearBtn) clearBtn.style.display = val.trim() ? 'block' : 'none';
            renderMainClientsCards();
        }

        function clearMainSearch() {
            const input = document.getElementById('mainSearchInput');
            if (input) {
                input.value = '';
                const clearBtn = document.getElementById('mainSearchClearBtn');
                if (clearBtn) clearBtn.style.display = 'none';
                renderMainClientsCards();
                input.focus();
            }
        }

        // «Все» is the page as it always was; «Подключены» and «Срок истёк» list the keys themselves, those of a group too
        const CLIENT_FILTERS = {
            on: { has: (x) => x.active_sessions > 0, none: 'Сейчас никто не подключён.' },
            expired: { has: termOver, none: 'Ключей с истёкшим сроком нет.' }
        };
        let clientsFilter = '';
        function filterClients(which) {
            clientsFilter = which;
            renderMainClientsCards();
        }
        // a key that is on now: one row
        function renderOnlineRow(x) {
            const group = groupOf(x.group_id), n = x.devices_on || 0;
            const devices = x.device_limit == null ? countText(n, 'устройство', 'устройства', 'устройств') : `${n} из ${countText(x.device_limit, 'устройства', 'устройств', 'устройств')}`;
            return `<button type="button" class="cell" onclick="openEditClientDlgByPassword('${esc(x.password)}')">
                <span class="grow"><span class="t">${esc(x.name || 'Клиент')}</span><span class="s">${group ? esc(group.name) + ' · ' : ''}${devices} · потоки ${x.active_sessions} · <span class="nb">↑ ${size(x.up)} · ↓ ${size(x.down)}</span></span></span>
                ${ic('chevron-right')}
            </button>`;
        }
        // returns whether the list below is this one's
        function renderFilteredClients(container, query) {
            const all = window.clientsData || [], over = all.filter(termOver), fresh = over.filter((x) => x.expires > expiredSeen);
            const counts = { '': ['Все', all.length], on: ['Подключены', all.filter(CLIENT_FILTERS.on.has).length], expired: ['Срок истёк', over.length] };
            document.querySelectorAll('#clientsFilter button').forEach(b => {
                const [name, n] = counts[b.dataset.filter], on = b.dataset.filter === clientsFilter;
                b.textContent = `${name} · ${n}`;
                b.classList.toggle('on', on);
                b.classList.toggle('warn', b.dataset.filter === 'expired' && fresh.length > 0);
                b.setAttribute('aria-pressed', on);
            });
            expiredShown = Math.max(0, ...fresh.map((x) => x.expires));
            document.getElementById('clientsExpiredNote').hidden = clientsFilter !== 'expired' || !fresh.length;
            document.getElementById('clientsExpiredCount').textContent = 'Срок истёк у ' + countText(fresh.length, 'ключа', 'ключей', 'ключей');
            container.classList.toggle('list', clientsFilter === 'on');
            if (!clientsFilter) return false;
            const { has, none } = CLIENT_FILTERS[clientsFilter];
            const found = all.filter(has).filter(x => !query || calcMatchScore(x.name, query) > 0)
                .sort((a, b) => (a.name || '').localeCompare(b.name || '', 'ru'));
            container.innerHTML = !found.length
                ? `<div class="empty-state" style="grid-column: 1/-1;">${query ? `По запросу «<b>${esc(query)}</b>» ничего не найдено.` : none}</div>`
                : clientsFilter === 'on' ? `<div class="cells">${found.map(renderOnlineRow).join('')}</div>` : found.map(renderClientCard).join('');
            return true;
        }
        // those whose term ended by then are no news any more: the note goes, nobody is deleted, the list stays as it is
        let expiredSeen = 0, expiredShown = 0;     // hidden up to this end; the latest end the note counts as it was drawn
        async function hideExpired() {
            const until = expiredShown;
            const r = await api("/api/clients/expired-seen", { method: "POST", body: JSON.stringify({ until }) }).catch(() => null);
            if (!r || !r.ok) { showToast('Не удалось скрыть', 'error'); return; }
            expiredSeen = until;
            renderMainClientsCards();
        }

        function renderMainClientsCards() {
            const container = document.getElementById('clientsCards');
            if (!container) return;

            const countEl = document.getElementById('clientsCount');
            if (countEl) {
                const keys = (window.clientsData || []).length, groups = (window.groupsData || []).length;
                countEl.textContent = countText(keys, 'ключ', 'ключа', 'ключей')
                    + (groups ? ' · ' + countText(groups, 'группа', 'группы', 'групп') : '');
            }

            const groupStats = {};
            for (const g of (window.groupsData || [])) {
                groupStats[g.id] = { count: 0, expired: 0, up: 0, down: 0, active_sessions: 0, clients: [] };
            }
            const standaloneClients = [];
            for (const c of (window.clientsData || [])) {
                if (c.group_id && groupStats[c.group_id]) {
                    groupStats[c.group_id].count++;
                    if (termOver(c)) groupStats[c.group_id].expired++;
                    groupStats[c.group_id].up += (c.up || 0);
                    groupStats[c.group_id].down += (c.down || 0);
                    groupStats[c.group_id].active_sessions += (c.active_sessions || 0);
                    groupStats[c.group_id].clients.push(c);
                } else {
                    standaloneClients.push(c);
                }
            }

            const query = (document.getElementById('mainSearchInput')?.value || '').trim();
            if (renderFilteredClients(container, query)) return;

            if (!query) {
                const groupsHtml = (window.groupsData || []).map(g => renderGroupCard(g, groupStats[g.id])).join('');
                const ownerHtml = standaloneClients.filter(x => x.is_owner).map(x => renderClientCard(x)).join('');
                const standaloneHtml = standaloneClients.filter(x => !x.is_owner).map(x => renderClientCard(x)).join('');
                container.innerHTML = ownerHtml + groupsHtml + standaloneHtml;
                if (!ownerHtml && !groupsHtml && !standaloneHtml) {
                    container.innerHTML = `<div class="empty-state" style="grid-column: 1/-1;">Нет созданных доступов.</div>`;
                }
                return;
            }

            const results = [];

            for (const g of (window.groupsData || [])) {
                let bestScore = calcMatchScore(g.name, query);
                const st = groupStats[g.id] || { count: 0, clients: [] };
                for (const c of st.clients) {
                    const sc = calcMatchScore(c.name, query);
                    if (sc > bestScore) bestScore = sc;
                }
                if (bestScore > 0) {
                    results.push({
                        type: 'group',
                        score: bestScore,
                        html: renderGroupCard(g, st)
                    });
                }
            }

            for (const c of standaloneClients) {
                const sc = calcMatchScore(c.name, query);
                if (sc > 0) {
                    results.push({
                        type: 'client',
                        score: sc,
                        html: renderClientCard(c)
                    });
                }
            }

            if (results.length === 0) {
                container.innerHTML = `<div class="empty-state" style="grid-column: 1/-1; padding: 32px 16px;">По запросу «<b>${esc(query)}</b>» ничего не найдено.</div>`;
                return;
            }

            results.sort((a, b) => b.score - a.score);
            container.innerHTML = results.map(r => r.html).join('');
        }

        let clientsInFlight = false;
        async function loadClients() {
            if (clientsInFlight) return;
            clientsInFlight = true;
            const seenBefore = expiredSeen;
            try {
                // the server's «Привязка к устройству» and its rule are what a key and a group have by default: read with them, and only they, so that
                // nothing typed in «Настройки» is lost
                const [rC, rG, rS] = await Promise.all([api("/api/clients"), api("/api/groups"), api("/api/settings")]);
                if (!rC.ok) return;
                if (rS.ok) {
                    const settings = await rS.json();
                    renderBindSwitch(settings.bind_devices);
                    readServerRules(settings);
                    if (expiredSeen === seenBefore) expiredSeen = settings.expired_seen; // else hidden while this was read
                }
                const a = await rC.json() || [];
                window.clientsData = a;
                if (a.length > 0 && a[0].peer_port) {
                    window.serverDefaultPeerPort = a[0].peer_port;
                }
                if (rG && rG.ok) {
                    window.groupsData = await rG.json() || [];
                }

                renderMainClientsCards();

                if (window.currentViewingGroupId) {
                    refreshCurrentGroupDlgView();
                }
            } catch (e) {
            } finally {
                clientsInFlight = false;
            }
        }

        function openEditClientDlgByIndex(idx) {
            if (window.clientsData && window.clientsData[idx]) {
                openEditClientDlg(window.clientsData[idx]);
            }
        }

        function openEditClientDlgByPassword(password) {
            const c = (window.clientsData || []).find(x => x.password === password);
            if (c) openEditClientDlg(c);
        }

        function openNewGroupDlg() {
            document.getElementById('groupNameInput').value = 'Группа' + Math.floor(100 + Math.random() * 900);
            document.getElementById('newGroupDlg').showModal();
        }

        async function createGroup() {
            const name = document.getElementById('groupNameInput').value.trim();
            if (!name) { showToast("Укажите имя группы", "error"); return; }
            const btn = document.getElementById('createGroupBtn');
            btn.disabled = true;
            try {
                let r = await api("/api/groups", {
                    method: "POST",
                    body: JSON.stringify({ name: name })
                });
                if (r.ok) {
                    showToast("Группа создана");
                    document.getElementById('newGroupDlg').close();
                    loadClients();
                } else {
                    showToast(await r.text(), "error");
                }
            } finally {
                btn.disabled = false;
            }
        }

        let isGroupInlineEditing = false;
        function exitGroupInlineEdit() {
            isGroupInlineEditing = false;
            const titleEl = document.getElementById('groupDlgTitle');
            const inputEl = document.getElementById('groupDlgTitleInput');
            const btnEl = document.getElementById('groupDlgEditBtn');
            if (titleEl) titleEl.style.display = '';
            if (inputEl) inputEl.style.display = 'none';
            if (btnEl) {
                btnEl.title = "Переименовать";
                btnEl.style.color = "var(--text-muted)";
                btnEl.innerHTML = ic('pencil');
            }
        }

        async function toggleGroupInlineEdit() {
            const titleEl = document.getElementById('groupDlgTitle');
            const inputEl = document.getElementById('groupDlgTitleInput');
            const btnEl = document.getElementById('groupDlgEditBtn');
            if (!titleEl || !inputEl || !btnEl) return;

            if (!isGroupInlineEditing) {
                isGroupInlineEditing = true;
                inputEl.value = titleEl.textContent.trim();
                titleEl.style.display = 'none';
                inputEl.style.display = 'inline-block';
                inputEl.focus();
                inputEl.select();
                btnEl.title = "Сохранить";
                btnEl.style.color = "var(--primary)";
                btnEl.innerHTML = ic('check');
            } else {
                const newName = inputEl.value.trim();
                if (!newName) {
                    showToast("Имя группы не может быть пустым", "error");
                    return;
                }
                const groupId = window.currentViewingGroupId;
                if (!groupId) return;
                btnEl.disabled = true;
                try {
                    let r = await api("/api/groups/" + encodeURIComponent(groupId), {
                        method: "PUT",
                        body: JSON.stringify({ name: newName })
                    });
                    if (r.ok) {
                        showToast("Группа переименована");
                        titleEl.textContent = newName;
                        exitGroupInlineEdit();
                        await loadClients();
                        if (window.currentViewingGroupId) refreshCurrentGroupDlgView();
                    } else {
                        showToast(await r.text(), "error");
                    }
                } finally {
                    btnEl.disabled = false;
                }
            }
        }

        function handleGroupSearch(val) {
            const clearBtn = document.getElementById('groupSearchClearBtn');
            if (clearBtn) clearBtn.style.display = val.trim() ? 'block' : 'none';
            refreshCurrentGroupDlgView();
        }

        function clearGroupSearch() {
            const input = document.getElementById('groupSearchInput');
            if (input) {
                input.value = '';
                const clearBtn = document.getElementById('groupSearchClearBtn');
                if (clearBtn) clearBtn.style.display = 'none';
                refreshCurrentGroupDlgView();
                input.focus();
            }
        }

        function refreshCurrentGroupDlgView() {
            if (!window.currentViewingGroupId) return;
            const group = (window.groupsData || []).find(g => g.id === window.currentViewingGroupId);
            if (!group) return;
            if (!isGroupInlineEditing) {
                document.getElementById('groupDlgTitle').textContent = group.name || 'Группа';
            }
            const adminBtn = document.getElementById('groupAdminLinkBtn');
            const deleteAdminBtn = document.getElementById('groupAdminDeleteBtn');
            document.getElementById('group_new_sub').hidden = !group.sub_uuid;
            document.getElementById('groupAdminRenewBtn').style.display = group.admin_uuid ? 'inline-flex' : 'none';
            if (adminBtn) {
                if (group.admin_uuid) {
                    adminBtn.textContent = 'Ссылка админа';
                    if (deleteAdminBtn) deleteAdminBtn.style.display = 'inline-flex';
                } else {
                    adminBtn.textContent = 'Создать админа';
                    if (deleteAdminBtn) deleteAdminBtn.style.display = 'none';
                }
            }

            const groupClients = (window.clientsData || []).filter(c => c.group_id === window.currentViewingGroupId);
            let sumUp = 0, sumDown = 0, sumSessions = 0;
            for (const c of groupClients) {
                sumUp += (c.up || 0);
                sumDown += (c.down || 0);
                sumSessions += (c.active_sessions || 0);
            }
            const statsEl = document.getElementById('groupDlgStatsSummary');
            if (statsEl) {
                statsEl.textContent = `Участники: ${groupClients.length} · Трафик: ↑ ${size(sumUp)} / ↓ ${size(sumDown)} · Потоки: ${sumSessions}`;
            }

            const membersTitle = document.getElementById('groupMembersTitle');
            if (membersTitle) membersTitle.textContent = 'Участники · ' + groupClients.length;

            const container = document.getElementById('groupClientsCards');
            if (!container) return;

            if (groupClients.length === 0) {
                container.innerHTML = `<div class="empty-state" >В группе пока нет клиентов. Нажмите «Создать доступ», чтобы добавить.</div>`;
                return;
            }

            const query = (document.getElementById('groupSearchInput')?.value || '').trim();
            if (!query) {
                container.innerHTML = groupClients.map(c => renderMemberRow(c)).join('');
                return;
            }

            const matched = [];
            for (const c of groupClients) {
                const sc = calcMatchScore(c.name, query);
                if (sc > 0) {
                    matched.push({ score: sc, html: renderMemberRow(c) });
                }
            }

            if (matched.length === 0) {
                container.innerHTML = `<div class="empty-state" >По запросу «<b>${esc(query)}</b>» в группе ничего не найдено.</div>`;
                return;
            }

            matched.sort((a, b) => b.score - a.score);
            container.innerHTML = matched.map(m => m.html).join('');
        }

        function openGroupDlg(groupId) {
            window.currentViewingGroupId = groupId;
            exitGroupInlineEdit();
            const gSearch = document.getElementById('groupSearchInput');
            if (gSearch) gSearch.value = '';
            const gClear = document.getElementById('groupSearchClearBtn');
            if (gClear) gClear.style.display = 'none';
            refreshCurrentGroupDlgView();
            const openedGroup = (window.groupsData || []).find(g => g.id === groupId);
            setLimit('group_workers', openedGroup && openedGroup.workers);
            document.getElementById('group_device_limit').placeholder = `как у сервера: ${savedDeviceLimit}`;
            setLimit('group_device_limit', openedGroup && openedGroup.device_limit);
            setBind('group', openedGroup && openedGroup.bind_devices);
            setRule('group', openedGroup && openedGroup.routing_rule_id);
            const inputEl = document.getElementById('groupDlgTitleInput');
            if (inputEl) {
                inputEl.onkeydown = (e) => {
                    if (e.key === 'Enter') toggleGroupInlineEdit();
                    else if (e.key === 'Escape') exitGroupInlineEdit();
                };
            }
            document.getElementById('groupDlg').showModal();
        }

        async function saveGroupSettings() {
            const groupId = window.currentViewingGroupId;
            if (!groupId) return;
            const workers = limitValue('group_workers'), device_limit = limitValue('group_device_limit');
            if (workers === null || device_limit === null) return;
            const body = { workers, device_limit, bind_devices: ownBind('group'), routing_rule_id: typedRule('group') };
            // a name being typed in the title is saved with the rest, not dropped
            if (isGroupInlineEditing) {
                body.name = document.getElementById('groupDlgTitleInput').value.trim();
                if (!body.name) {
                    showToast("Имя группы не может быть пустым", "error");
                    return;
                }
            }
            // the keys with a choice of their own keep it
            const follow = (window.clientsData || []).filter(c => c.group_id === groupId && c.bind_devices_own == null);
            await askBind(follow, body.bind_devices ?? bindDefault(), false, () => sendGroupSettings(groupId, body));
        }

        async function sendGroupSettings(groupId, body) {
            const btn = document.getElementById('groupSaveBtn');
            btn.disabled = true;
            try {
                let r = await api("/api/groups/" + encodeURIComponent(groupId), {
                    method: "PUT",
                    body: JSON.stringify(body)
                });
                if (r.ok) {
                    // shown at once; the list is read again below (a read already under way still brings the old values
                    // back until the next one)
                    const group = (window.groupsData || []).find(g => g.id === groupId);
                    if (group) {
                        group.workers = body.workers || null;
                        group.device_limit = body.device_limit || null;
                        group.bind_devices = body.bind_devices;
                        group.routing_rule_id = body.routing_rule_id ?? group.routing_rule_id;
                        if (body.name) group.name = body.name;
                    }
                    showToast("Изменения сохранены");
                    document.getElementById('groupDlg').close();
                    renderMainClientsCards();
                    loadClients();
                } else {
                    showToast(await r.text(), "error");
                }
            } finally {
                btn.disabled = false;
            }
        }

        function createClientInCurrentGroup() {
            const group = (window.groupsData || []).find(g => g.id === window.currentViewingGroupId);
            openNewClientDlg(window.currentViewingGroupId, group ? group.name : '');
        }

        async function copyClientSubLink(subUuid, btn) {
            if (!subUuid) {
                showToast("У клиента нет ссылки подписки", "error");
                return;
            }
            const url = window.location.origin + '/' + subUuid + '/sub';
            if (await copyToClipboard(url)) {
                if (btn) {
                    btn.style.color = 'var(--accent-text)';
                    btn.style.borderColor = 'var(--accent-text)';
                    setTimeout(() => { btn.style.color = ''; btn.style.borderColor = ''; }, 1500);
                }
                showToast("Ссылка подписки скопирована");
            } else {
                showToast("Не удалось скопировать", "error");
            }
        }

        async function copyGroupSubLink(subUuid, btn) {
            if (!subUuid) {
                showToast("У группы нет ссылки подписки", "error");
                return;
            }
            const url = window.location.origin + '/' + subUuid + '/sub-group';
            if (await copyToClipboard(url)) {
                if (btn) {
                    btn.style.color = 'var(--accent-text)';
                    btn.style.borderColor = 'var(--accent-text)';
                    setTimeout(() => { btn.style.color = ''; btn.style.borderColor = ''; }, 1500);
                }
                showToast("Ссылка подписки группы скопирована");
            } else {
                showToast("Не удалось скопировать", "error");
            }
        }

        async function createOrCopyGroupAdminLink() {
            if (!window.currentViewingGroupId) return;
            const group = (window.groupsData || []).find(g => g.id === window.currentViewingGroupId);
            if (!group) return;
            if (group.admin_uuid) {
                const url = window.location.origin + '/' + group.admin_uuid + '/admin';
                await copyToClipboard(url);
                showToast("Ссылка админа скопирована");
                return;
            }
            try {
                let r = await api("/api/groups/" + encodeURIComponent(window.currentViewingGroupId) + "/admin-link", {
                    method: "POST"
                });
                if (r.ok) {
                    let res = await r.json();
                    group.admin_uuid = res.admin_uuid;
                    refreshCurrentGroupDlgView();
                    const url = window.location.origin + '/' + res.admin_uuid + '/admin';
                    await copyToClipboard(url);
                    showToast("Админ создан! Ссылка скопирована");
                } else {
                    showToast("Ошибка создания ссылки админа", "error");
                }
            } catch (e) {
                showToast("Ошибка сети", "error");
            }
        }

        async function regenerateGroupAdminLink() {
            if (!window.currentViewingGroupId) return;
            const group = (window.groupsData || []).find(g => g.id === window.currentViewingGroupId);
            if (!group) return;
            showConfirm(`Сменить ссылку админа группы «${group.name || 'Группа'}»?`,
                'Старая ссылка админа перестанет работать сразу. Отправьте администратору группы новую. Ключи группы не изменятся.',
                'Сменить ссылку', 'btn-primary', () => renewGroupAdminLink(group));
        }
        async function renewGroupAdminLink(group) {
            try {
                let r = await api("/api/groups/" + encodeURIComponent(group.id) + "/admin-link/regenerate", {
                    method: "POST"
                });
                if (r.ok) {
                    let res = await r.json();
                    group.admin_uuid = res.admin_uuid;
                    refreshCurrentGroupDlgView();
                    const url = window.location.origin + '/' + res.admin_uuid + '/admin';
                    await copyToClipboard(url);
                    showToast("Новая ссылка админа создана и скопирована");
                } else {
                    showToast("Ошибка пересоздания ссылки", "error");
                }
            } catch (e) {
                showToast("Ошибка сети", "error");
            }
        }

        async function deleteGroupAdminLink() {
            if (!window.currentViewingGroupId) return;
            const group = (window.groupsData || []).find(g => g.id === window.currentViewingGroupId);
            if (!group) return;
            if (!confirm("Удалить ссылку админа группы? Ссылка перестанет работать.")) return;
            try {
                let r = await api("/api/groups/" + encodeURIComponent(window.currentViewingGroupId) + "/admin-link", {
                    method: "DELETE"
                });
                if (r.ok) {
                    group.admin_uuid = "";
                    refreshCurrentGroupDlgView();
                    showToast("Ссылка админа группы удалена");
                } else {
                    showToast("Ошибка удаления ссылки", "error");
                }
            } catch (e) {
                showToast("Ошибка сети", "error");
            }
        }

        async function deleteCurrentGroup() {
            if (!window.currentViewingGroupId) return;
            if (!confirm("Удалить группу? Все ключи внутри этой группы также будут безвозвратно удалены.")) return;
            let r = await api("/api/groups/" + encodeURIComponent(window.currentViewingGroupId), {
                method: "DELETE"
            });
            if (r.ok) {
                showToast("Группа и все её ключи удалены");
                document.getElementById('groupDlg').close();
                window.currentViewingGroupId = null;
                loadClients();
            } else {
                showToast(await r.text(), "error");
            }
        }

        async function openRoutingRulesDlg() {
            document.getElementById('routingRulesDlg').showModal();
            await loadRoutingRules();
        }

        async function loadRoutingRules() {
            // no old row can be opened, and saved back, while the new list is on its way
            document.getElementById('routingRulesList').innerHTML = `<div class="empty-state">Загружаем правила…</div>`;
            let rules = null;
            renderRuleForAll();
            try {
                const [r, s] = await Promise.all([api("/api/routing-rules", { signal: longSignal() }), api("/api/settings")]);
                if (s.ok) readServerRules(await s.json());
                if (r.ok) rules = await r.json() || [];
            } catch (e) {}
            renderRuleForAll();
            if (!rules) {
                document.getElementById('routingRulesList').innerHTML = `<div class="empty-state">Не удалось загрузить правила. Закройте окно и откройте его снова.</div>`;
                return;
            }
            window.routingRulesData = rules;
            renderRoutingRulesList();
        }

        function renderRoutingRulesList() {
            const container = document.getElementById('routingRulesList');
            if (!window.routingRulesData || window.routingRulesData.length === 0) {
                container.innerHTML = `<div class="empty-state">Правил пока нет.</div>`;
                return;
            }
            // «всё, кроме 2» or «только 3»; a list with nothing in it changes nothing
            const listText = (mode, n) => n ? (mode === 'whitelist' ? 'только ' : 'всё, кроме ') + n : '—';
            container.innerHTML = window.routingRulesData.map(rule => {
                const forAll = serverRules && serverRules.all === rule.id;
                const names = (rule.target_group_ids || []).map(id => ((window.groupsData || []).find(g => g.id === id) || {}).name)
                    .concat((rule.target_client_passwords || []).map(p => ((window.clientsData || []).find(c => c.password === p) || {}).name))
                    .filter(Boolean);
                const chips = names.length
                    ? names.slice(0, 3).map(n => `<span class="chip sm name"><span>${esc(n)}</span></span>`).join('')
                        + (names.length > 3 ? `<span class="chip sm">+${names.length - 3}</span>` : '')
                    : forAll ? '' : '<span class="chip sm">никому</span>';
                const apps = [(rule.packages || []).length ? listText(rule.mode, rule.packages.length) : '',
                    rule.template_apps ? (rule.packages || []).length ? 'список РФ' : 'всё, кроме списка РФ' : ''].filter(Boolean).join(' + ') || '—';
                const domains = [(rule.domains || []).length ? listText(rule.domains_mode, rule.domains.length) : '',
                    rule.template_domains ? 'список RU' : ''].filter(Boolean).join(' + ') || '—';
                return `
                <button type="button" class="cell wrap-tags" onclick="openEditRoutingRuleDlg('${esc(rule.id)}')">
                    <span class="grow">
                        <span class="t b">${esc(rule.name || 'Без имени')}</span>
                        <span class="s">Приложения: ${apps} · Домены: ${domains} · Адреса: ${listText(rule.ip_mode, (rule.ips || []).length)}</span>
                    </span>
                    <span class="tags">${forAll ? '<span class="chip sm ok">для всех</span>' : ''}${rule.forced ? '<span class="chip sm acc">обязательное</span>' : ''}${chips}</span>
                    ${ic('chevron-right')}
                </button>
                `;
            }).join('');
        }

        function onRuleDomainsModeChange() {
            const mode = document.getElementById('ruleDomainsMode').value;
            const row = document.getElementById('ruleTemplateDomainsRow');
            if (row) {
                row.style.display = (mode === 'whitelist') ? 'none' : 'flex';
            }
        }

        function selectAllRuleTargets(selectAll) {
            const cbs = document.querySelectorAll('#ruleTargetsContainer input[type="checkbox"]');
            cbs.forEach(cb => cb.checked = selectAll);
        }

        function toggleRuleTargetItem(e, item) {
            if (e.target.tagName === 'INPUT') return;
            const cb = item.querySelector('input[type="checkbox"]');
            if (cb) {
                cb.checked = !cb.checked;
            }
        }

        let isDragSelecting = false;
        let dragSelectState = false;
        let dragStartItem = null;

        function bindTargetDragSelection(container) {
            if (container._dragBound) return;
            container._dragBound = true;

            container.addEventListener('mousedown', (e) => {
                const item = e.target.closest('.rule-target-item');
                if (!item) return;
                const cb = item.querySelector('input[type="checkbox"]');
                if (!cb) return;
                isDragSelecting = true;
                dragStartItem = item;
                dragSelectState = !cb.checked;
            });

            container.addEventListener('mouseover', (e) => {
                if (!isDragSelecting) return;
                const item = e.target.closest('.rule-target-item');
                if (!item || item === dragStartItem) return;
                const cb = item.querySelector('input[type="checkbox"]');
                if (cb && cb.checked !== dragSelectState) {
                    cb.checked = dragSelectState;
                }
            });

            container.addEventListener('touchstart', (e) => {
                const item = e.target.closest('.rule-target-item');
                if (!item) return;
                const cb = item.querySelector('input[type="checkbox"]');
                if (!cb) return;
                isDragSelecting = true;
                dragStartItem = item;
                dragSelectState = !cb.checked;
            }, { passive: true });

            container.addEventListener('touchmove', (e) => {
                if (!isDragSelecting) return;
                const touch = e.touches[0];
                if (!touch) return;
                const targetEl = document.elementFromPoint(touch.clientX, touch.clientY);
                const item = targetEl ? targetEl.closest('.rule-target-item') : null;
                if (!item || item === dragStartItem) return;
                const cb = item.querySelector('input[type="checkbox"]');
                if (cb && cb.checked !== dragSelectState) {
                    cb.checked = dragSelectState;
                }
            }, { passive: true });
        }

        window.addEventListener('mouseup', () => { isDragSelecting = false; dragStartItem = null; });
        window.addEventListener('touchend', () => { isDragSelecting = false; dragStartItem = null; });

        let ruleEditor = 0;
        function openEditRoutingRuleDlg(ruleId) {
            ruleEditor += 1;
            const rule = ruleId ? (window.routingRulesData || []).find(r => r.id === ruleId) : null;
            document.getElementById('ruleId').value = rule ? rule.id : '';
            document.getElementById('editRoutingRuleTitle').textContent = rule ? 'Редактирование правила' : 'Создание правила';

            const randomNum = Math.floor(100 + Math.random() * 900);
            const defaultName = rule ? (rule.name || '') : `Правило${randomNum}`;
            document.getElementById('ruleName').value = defaultName;
            document.getElementById('ruleMode').value = rule ? (rule.mode || 'blacklist') : 'blacklist';
            document.getElementById('rulePackages').value = rule && rule.packages ? rule.packages.join('\n') : '';
            onRuleModeChange();
            document.getElementById('ruleTemplateApps').checked = Boolean(rule && rule.template_apps);
            document.getElementById('ruleDomainsMode').value = rule ? (rule.domains_mode || (rule.domains_is_whitelist ? 'whitelist' : 'blacklist')) : 'blacklist';
            onRuleDomainsModeChange();
            document.getElementById('ruleDomains').value = rule && (rule.domains || rule.direct_domains) ? (rule.domains || rule.direct_domains).join('\n') : '';
            document.getElementById('ruleTemplateDomains').checked = rule ? Boolean(rule.template_domains) : false;
            document.getElementById('ruleIpMode').value = rule ? (rule.ip_mode || (rule.ip_is_whitelist ? 'whitelist' : 'blacklist')) : 'blacklist';
            document.getElementById('ruleIps').value = rule && rule.ips ? rule.ips.join('\n') : '';
            document.getElementById('ruleForced').checked = Boolean(rule && rule.forced);
            document.getElementById('ruleDeleteBtn').style.display = rule ? 'inline-block' : 'none';

            const targetsCont = document.getElementById('ruleTargetsContainer');
            let targetsHtml = '';

            const groups = window.groupsData || [];
            if (groups.length > 0) {
                targetsHtml += '<div class="cell-title">Группы</div>';
                targetsHtml += groups.map(g => {
                    const checked = rule && rule.target_group_ids && rule.target_group_ids.includes(g.id);
                    return `
                    <div class="cell pick rule-target-item" onclick="toggleRuleTargetItem(event, this)">
                        <input type="checkbox" class="rule-target-group-cb" value="${esc(g.id)}" ${checked ? 'checked' : ''}>
                        <span class="grow t">${esc(g.name || 'Без названия')}</span>
                        <span class="chip sm acc">группа</span>
                    </div>
                    `;
                }).join('');
            }

            // a key of a group is here while it has this rule of its own: left out, a save would take the rule from it
            const given = new Set(rule && rule.target_client_passwords || []);
            const clients = (window.clientsData || []).filter(c => !c.group_id || given.has(c.password));
            if (clients.length > 0) {
                targetsHtml += '<div class="cell-title">Отдельные клиенты</div>';
                targetsHtml += clients.map(c => {
                    const checked = rule && rule.target_client_passwords && rule.target_client_passwords.includes(c.password);
                    return `
                    <div class="cell pick rule-target-item" onclick="toggleRuleTargetItem(event, this)">
                        <input type="checkbox" class="rule-target-client-cb" value="${esc(c.password)}" ${checked ? 'checked' : ''}>
                        <span class="grow t">${esc(c.name || 'Клиент')}</span>
                        ${groupOf(c.group_id) ? `<span class="chip sm name"><span>${esc(groupOf(c.group_id).name)}</span></span>` : ''}
                    </div>
                    `;
                }).join('');
            }

            targetsCont.innerHTML = targetsHtml || '<div class="empty-state">Нет доступных групп или клиентов</div>';
            bindTargetDragSelection(targetsCont);
            syncSegs();
            document.getElementById('editRoutingRuleDlg').showModal();
        }

        function onRuleModeChange() {
            const white = document.getElementById('ruleMode').value === 'whitelist';
            document.getElementById('ruleTemplateAppsRow').style.display = white ? 'none' : 'flex';
            const hint = document.getElementById('ruleModeWhitelistHint');
            // the client reads an empty whitelist as "every app" (a device-wide domain/address rule)
            const empty = !document.getElementById('rulePackages').value.trim();
            hint.textContent = empty
                ? 'Список пуст: через туннель идут все приложения, а списки доменов и адресов ниже действуют для всех.'
                : 'Остальные приложения идут мимо туннеля. Списки доменов и адресов ниже действуют только для перечисленных приложений.';
            hint.style.display = white ? 'block' : 'none';
        }

        async function saveRoutingRule() {
            const id = document.getElementById('ruleId').value;
            let name = document.getElementById('ruleName').value.trim();
            if (!name) name = "Правило";
            const mode = document.getElementById('ruleMode').value;

            const packages = document.getElementById('rulePackages').value
                .split(/[\n,]/)
                .map(s => s.trim())
                .filter(Boolean);

            const rawDomains = document.getElementById('ruleDomains').value
                .split(/[\n,]/);
            const domains = [];
            const seen = new Set();
            let hadGarbage = false;
            for (let raw of rawDomains) {
                let s = raw.trim();
                if (!s) continue;
                // `!domain`: always through the tunnel, ahead of every direct rule (client 2.6, M-31)
                const forced = s.startsWith('!');
                if (forced) s = s.slice(1).trim();
                s = s.replace(/^[a-zA-Z]+:\/\//, '');
                s = s.split(/[/?#]/)[0];
                s = s.replace(/:\d+$/, '');
                s = s.replace(/^["'\[\(]+|["'\]\)]+$/g, '');
                s = s.replace(/\.+$/, '').trim();
                if (!s) { hadGarbage = true; continue; }
                const isWildcardDomain = /^(\*\.)?([a-zA-Z0-9\u0400-\u04FF]([a-zA-Z0-9\u0400-\u04FF\-]{0,61}[a-zA-Z0-9\u0400-\u04FF])?\.)+[a-zA-Z\u0400-\u04FF]{2,}$/i.test(s);
                const isIpv4 = /^(\d{1,3}\.){3}\d{1,3}$/.test(s);
                const isIpv6 = /^([0-9a-fA-F]{0,4}:){2,7}[0-9a-fA-F]{0,4}$/.test(s);
                const isSimple = /^[a-zA-Z0-9\u0400-\u04FF\-_\.]+$/.test(s) && (s.includes('.') || s === 'localhost');
                if (isWildcardDomain || isIpv4 || isIpv6 || isSimple) {
                    const norm = (forced ? '!' : '') + s.toLowerCase();
                    if (!seen.has(norm)) {
                        seen.add(norm);
                        domains.push(norm);
                    }
                } else {
                    hadGarbage = true;
                }
            }
            document.getElementById('ruleDomains').value = domains.join('\n');
            if (hadGarbage) {
                const domainsEl = document.getElementById('ruleDomains');
                if (domainsEl) {
                    domainsEl.style.borderColor = 'var(--danger)';
                    setTimeout(() => { if (domainsEl) domainsEl.style.borderColor = ''; }, 2000);
                }
            }

            const domains_mode = document.getElementById('ruleDomainsMode').value;
            const template_domains = (domains_mode === 'whitelist') ? false : document.getElementById('ruleTemplateDomains').checked;
            const ip_mode = document.getElementById('ruleIpMode').value;
            const rawIps = document.getElementById('ruleIps').value.split(/[\n,]/);
            const ips = [];
            const seenIps = new Set();
            for (let raw of rawIps) {
                let s = raw.trim();
                if (!s) continue;
                const isCidr = /^(\d{1,3}\.){3}\d{1,3}\/(3[0-2]|[12]?\d)$/.test(s);
                const isSingle = /^(\d{1,3}\.){3}\d{1,3}$/.test(s);
                const isRange = /^(\d{1,3}\.){3}\d{1,3}\s*-\s*(\d{1,3}\.){3}\d{1,3}$/.test(s);
                if (isCidr || isSingle || isRange) {
                    const norm = s.replace(/\s+/g, '');
                    if (!seenIps.has(norm)) {
                        seenIps.add(norm);
                        ips.push(norm);
                    }
                }
            }
            document.getElementById('ruleIps').value = ips.join('\n');

            const target_group_ids = Array.from(document.querySelectorAll('.rule-target-group-cb:checked')).map(cb => cb.value);
            const target_client_passwords = Array.from(document.querySelectorAll('.rule-target-client-cb:checked')).map(cb => cb.value);

            const btn = document.getElementById('ruleSaveBtn');
            btn.disabled = true;
            btn.textContent = 'Сохраняем…';
            const editor = ruleEditor;
            try {
                const payload = {
                    name,
                    mode,
                    is_whitelist: mode === 'whitelist',
                    packages,
                    template_apps: mode !== 'whitelist' && document.getElementById('ruleTemplateApps').checked,
                    domains_mode,
                    domains_is_whitelist: domains_mode === 'whitelist',
                    direct_domains: domains,
                    template_domains,
                    ip_mode,
                    ip_is_whitelist: ip_mode === 'whitelist',
                    ips,
                    forced: document.getElementById('ruleForced').checked,
                    assigned_groups: target_group_ids,
                    assigned_clients: target_client_passwords
                };
                const body = JSON.stringify(payload);
                if (new Blob([body]).size > RULE_BODY_LIMIT) {
                    showToast("Правило слишком большое: все его списки вместе занимают больше 4 МБ. Сократите списки.", "error");
                    return;
                }
                let r;
                if (id) {
                    r = await api("/api/routing-rules/" + encodeURIComponent(id), { method: "PUT", body, signal: longSignal() });
                } else {
                    r = await api("/api/routing-rules", { method: "POST", body, signal: longSignal() });
                }
                if (r.ok) {
                    showToast("Правило сохранено");
                    // another rule may have been opened while this one was on its way
                    if (editor === ruleEditor) document.getElementById('editRoutingRuleDlg').close();
                    loadRoutingRules();
                    loadClients();
                } else {
                    showToast(await r.text(), "error");
                }
            } catch (e) {
                showToast("Сервер не ответил. Закройте список правил, откройте его снова и проверьте, сохранилось ли правило.", "error");
            } finally {
                btn.disabled = false;
                btn.textContent = 'Сохранить';
            }
        }

        function updateApiDocsPaths() {
            const basePath = window.location.pathname.replace(/\/$/, '');
            const baseUrl = window.location.origin + (basePath || '');
            const baseEl = document.getElementById('apiBaseUrlDisplay');
            if (baseEl) baseEl.textContent = baseUrl;
            document.querySelectorAll('#apiDocsDlg .api-path').forEach(el => {
                if (!el.dataset.orig) el.dataset.orig = el.textContent.trim();
                const orig = el.dataset.orig;
                el.textContent = orig.split(' и ').map(p => {
                    const cleanP = p.trim();
                    if (cleanP.startsWith('/{') || cleanP.startsWith('/api/sub') || cleanP.startsWith('/api/group-admin')) {
                        return cleanP;
                    }
                    return (basePath || '') + cleanP;
                }).join(' и ');
            });
            document.querySelectorAll('#apiDocsDlg code').forEach(el => {
                if (!el.dataset.orig) el.dataset.orig = el.textContent;
                let text = el.dataset.orig;
                if (text.includes('/api/') && !text.includes('/api/sub') && !text.includes('/api/group-admin')) {
                    text = text.replaceAll('/api/', (basePath || '') + '/api/');
                }
                el.textContent = text;
            });
        }

        function openApiDocsDlg() {
            switchApiDocsTab('clients');
            updateApiDocsPaths();
            document.getElementById('apiDocsDlg').showModal();
        }

        function switchApiDocsTab(tab) {
            const tabs = ['clients', 'groups', 'subs', 'routing', 'system'];
            tabs.forEach(t => {
                const btn = document.getElementById('btnApiTab' + t.charAt(0).toUpperCase() + t.slice(1));
                const pane = document.getElementById('apiPane' + t.charAt(0).toUpperCase() + t.slice(1));
                if (btn) {
                    if (t === tab) {
                        btn.classList.add('active');
                    } else {
                        btn.classList.remove('active');
                    }
                }
                if (pane) {
                    pane.style.display = (t === tab) ? 'flex' : 'none';
                }
            });
        }

        // card p3-backup: «Резервная копия». The file and both passwords live in these variables only and are dropped with the window
        const BACKUP_FILE_LIMIT = 11534336;
        const copyDay = new Intl.DateTimeFormat('ru-RU', { day: 'numeric', month: 'long' });
        const copyTime = at => new Date(at * 1000).toLocaleTimeString('ru-RU', { hour: '2-digit', minute: '2-digit' });
        const copyDate = (at, year) => copyDay.format(new Date(at * 1000)) + (year ? ' ' + new Date(at * 1000).getFullYear() : '') + ', ' + copyTime(at);
        const clientsCount = n => n + ' ' + plural(n, 'клиент', 'клиента', 'клиентов');
        const groupsCount = n => n + ' ' + plural(n, 'группа', 'группы', 'групп');
        let backupInfo = null, backupOf = null;
        let restore = {};
        async function loadBackup() {
            const r = await api('/api/backup', { signal: longSignal() });
            if (!r.ok) return false;
            backupInfo = await r.json();
            const note = document.getElementById('backupRestored'), last = backupInfo.restored;
            const undo = last && backupInfo.kept.some(copy => copy.name === 'before-restore');
            note.hidden = !undo;
            if (undo) note.innerHTML = ic('undo') + '<span class="grow"><span class="t b">Восстановлено из копии от ' + copyDate(last.from) + '</span>'
                + '<span class="s">Что было до этого, лежит на сервере до следующего восстановления, вместе с паролями клиентов.</span></span>'
                + '<button class="btn btn-sm" onclick="undoRestore()">Вернуть как было</button>';
            return true;
        }

        async function openBackupDlg(kept) {
            if (!await loadBackup().catch(() => false)) { showToast('Сервер не ответил', 'error'); return; }
            backupOf = kept ? backupInfo.kept.find(copy => copy.name === kept) : backupInfo.now;
            if (!backupOf) return;
            document.getElementById('restoreDlg').close();
            const of = document.getElementById('backupOf');
            of.hidden = !kept;
            of.textContent = kept ? 'Копия с этого сервера от ' + copyDate(backupOf.at, true) + '.' : '';
            document.getElementById('backupPass').value = '';
            document.querySelector('input[name=backupLock][value=on]').checked = true;
            document.getElementById('backupError').hidden = true;
            renderBackupDlg();
            document.getElementById('backupDlg').showModal();
        }

        function renderBackupDlg() {
            const locked = document.querySelector('input[name=backupLock]:checked').value === 'on', b = backupOf;
            document.querySelectorAll('input[name=backupLock]').forEach(one => one.closest('.cell').classList.toggle('on', one.checked));
            const secrets = [b.vk && b.dion ? 'входы VK и Dion' : b.vk ? 'вход VK' : b.dion ? 'вход Dion' : '', b.cert ? 'сертификат панели' : ''].filter(Boolean);
            const inside = [clientsCount(b.clients), b.groups ? groupsCount(b.groups) : '', b.rules ? b.rules + ' ' + plural(b.rules, 'правило', 'правила', 'правил') : '',
                b.notices ? 'сообщения' : '', 'настройки сервера'].filter(Boolean);
            document.getElementById('backupIn').textContent = inside.concat(locked ? secrets : []).join(', ');
            document.getElementById('backupOut').textContent = (locked ? [] : secrets).concat(b.cert_issued ? ['сертификат панели (новый сервер получит свой)'] : [], ['логи', 'вход в эту панель']).join(', ');
            document.getElementById('backupPassGroup').hidden = !locked;
            const ip = document.getElementById('backupIp');
            ip.hidden = !b.host_is_ip;
            ip.querySelector('.s').textContent = 'Ссылки клиентов ведут на IP-адрес ' + b.host + '. При переезде на другой адрес всем понадобятся новые. Если ссылки ведут на домен, не понадобятся.';
            document.getElementById('backupSaveBtn').disabled = locked && [...document.getElementById('backupPass').value].length < 8;
        }

        async function saveBackup() {
            const button = document.getElementById('backupSaveBtn'), error = document.getElementById('backupError');
            const locked = document.querySelector('input[name=backupLock]:checked').value === 'on';
            const body = { kept: backupOf.name || null, password: locked ? document.getElementById('backupPass').value : null };
            error.hidden = true;
            button.disabled = true;
            button.lastElementChild.textContent = 'Готовим…';
            try {
                const r = await api('/api/backup', { method: 'POST', body: JSON.stringify(body), signal: longSignal() });
                if (!r.ok) throw new Error(await r.text());
                const url = URL.createObjectURL(await r.blob()), a = document.createElement('a'), at = new Date(body.kept ? backupOf.at * 1000 : Date.now());
                a.href = url;
                a.download = 'csqttPanel-backup-' + [at.getFullYear(), at.getMonth() + 1, at.getDate()].map(n => String(n).padStart(2, '0')).join('-') + '.json';
                document.body.appendChild(a);
                a.click();
                a.remove();
                setTimeout(() => URL.revokeObjectURL(url), 60000);
                document.getElementById('backupDlg').close();
                showToast('Храните копию не на этом сервере');
            } catch (e) {
                error.textContent = ['TimeoutError', 'AbortError', 'TypeError'].includes(e.name) ? 'Сервер не ответил. Попробуйте ещё раз.' : e.message;
                error.hidden = false;
            }
            button.lastElementChild.textContent = 'Скачать';
            renderBackupDlg();
        }

        function forgetRestore() {
            restore = {};
            document.getElementById('restoreBody').innerHTML = '';
        }

        function showRestore(title, html) {
            document.getElementById('restoreTitle').textContent = title;
            document.getElementById('restoreBody').innerHTML = html;
            document.getElementById('restoreDlg').scrollTop = 0;
            document.getElementById('restoreTitle').focus();
        }
        const restoreNote = (kind, title, text) => '<div class="note ' + kind + '">' + ic('alert') + '<span class="grow"><span class="t b">' + esc(title) + '</span>'
            + (text ? '<span class="s">' + esc(text) + '</span>' : '') + '</span></div>';
        // a refusal's first sentence is its title
        function restoreRefusal(text) {
            const end = text.indexOf('. ');
            return end < 0 ? restoreNote('bad', text) : restoreNote('bad', text.slice(0, end), text.slice(end + 2));
        }

        async function openRestoreDlg() {
            forgetRestore();
            const loaded = await loadBackup().catch(() => false);
            pickRestore(loaded ? '' : restoreRefusal('Копии на этом сервере не показаны. Сервер не ответил, обновите страницу.'));
            document.getElementById('restoreDlg').showModal();
        }

        function pickRestore(refusal) {
            const midnight = new Date().setHours(0, 0, 0, 0) / 1000;
            const day = at => at >= midnight ? 'Сегодня' : at >= midnight - 86400 ? 'Вчера' : copyDay.format(new Date(at * 1000));
            const kept = (backupInfo ? backupInfo.kept : []).map(copy => {
                const before = copy.name === 'before-restore';
                return '<div class="cell">' + ic(before ? 'undo' : 'clock') + '<span class="grow"><span class="t">' + (before ? 'До восстановления' : day(copy.at)) + '</span><span class="s">' + (before ? copyDate(copy.at) : copyTime(copy.at)) + ', ' + clientsCount(copy.clients) + '</span></span>'
                    + '<span class="copy-btns"><button class="ib sm" title="Скачать" aria-label="Скачать" onclick="openBackupDlg(\'' + copy.name + '\')">' + ic('download') + '</button>'
                    + '<button class="btn btn-sm" onclick="checkRestore({ kept: \'' + copy.name + '\' })">Восстановить</button></span></div>';
            }).join('');
            showRestore('Восстановить из копии', (refusal || '<p>Сначала покажем, что изменится. До кнопки «Восстановить» сервер работает как работал.</p>')
                + '<button class="btn btn-tonal" onclick="document.getElementById(\'restoreFile\').click()">' + ic('file') + (refusal ? 'Выбрать другой файл' : 'Выбрать файл') + '</button>'
                + (kept ? '<span class="sec">Копии на этом сервере</span><div class="cells">' + kept + '</div>' : ''));
        }

        function takeRestoreFile(input) {
            const file = input.files[0];
            input.value = '';
            if (!file) return;
            if (file.size > BACKUP_FILE_LIMIT) { restore = {}; pickRestore(restoreRefusal('Файл больше 8 МБ: это не копия этой панели. Ничего не изменилось.')); return; }
            checkRestore({ file });
        }

        // one line of what is asked, then the file as it is
        function restoreRequest(more) {
            const head = JSON.stringify({ password: restore.password || null, kept: restore.kept || null, ...more });
            return { method: 'POST', body: new Blob([head, '\n', restore.file || '']), signal: longSignal() };
        }

        async function checkRestore(from) {
            restore = { ...from };
            const asked = restore;
            showRestore('Восстановить из копии', '<p>Проверяем копию…</p>');
            try {
                const r = await api('/api/restore/check', restoreRequest());
                const said = r.ok ? await r.json() : await r.text();
                if (restore !== asked) return;
                if (r.ok && said.locked) lockedRestore('');
                else if (r.ok) { restore.said = said; listRestore(''); }
                else if (restore.password) lockedRestore(said);
                else pickRestore(restoreRefusal(said));
            } catch (e) {
                if (restore === asked) pickRestore(restoreRefusal('Файл не проверен. Сервер не ответил, попробуйте ещё раз. Ничего не изменилось.'));
            }
        }

        function lockedRestore(refusal) {
            showRestore('Восстановить из копии', (refusal ? restoreRefusal(refusal) : '<p>Копия с паролем. Введите тот, что задали, когда её сохраняли.</p>')
                + '<form class="restore-body" onsubmit="event.preventDefault(); checkRestore({ file: restore.file, password: this.elements.p.value })">'
                + '<input type="text" name="username" autocomplete="username" value="Файл копии csqttPanel" readonly hidden>'
                + '<div class="input-group"><label for="restorePass">Пароль копии</label><div class="field-row"><input id="restorePass" name="p" type="password" autocomplete="current-password" spellcheck="false" required>'
                + '<button class="ib sm" type="button" onclick="togglePasswordReveal(\'restorePass\', this)" title="Показать пароль" aria-label="Показать пароль">' + ic('eye') + '</button></div></div>'
                + '<div class="dlg-actions"><button class="btn btn-ghost" type="button" onclick="pickRestore(\'\')">Назад</button><button class="btn btn-primary btn-wide">Открыть</button></div></form>');
            document.getElementById('restorePass').focus();
        }

        // ten names, the rest behind «и ещё N»
        function restoreNames(names, between) {
            const shown = names.slice(0, 10).map(esc).join(between);
            return names.length <= 10 ? shown : shown + '<span hidden>' + between + names.slice(10).map(esc).join(between) + '</span> '
                + '<button class="more" type="button" onclick="this.previousElementSibling.hidden = false; this.remove()">и ещё ' + (names.length - 10) + '</button>';
        }

        function listRestore(notice) {
            const said = restore.said, c = said.changes;
            const part = (kind, title, names, between) => names.length ? '<div class="chg ' + kind + '"><div class="chg-h">' + title + '</div><div class="chg-n">' + restoreNames(names, between) + '</div></div>' : '';
            const parts = part('gone', 'Пропадут доступы: ' + c.gone.length, c.gone, ', ') + part('come', 'Вернутся: ' + c.back.length, c.back, ', ')
                + part('', 'Изменятся: ' + c.changed.length, c.changed, '. ') + part('', 'Настройки', c.settings, '. ');
            const add = '<button class="btn btn-ghost" type="button" onclick="addRestore()">Добавить к имеющимся</button>';
            const cancel = '<button class="btn btn-ghost" type="button" onclick="document.getElementById(\'restoreDlg\').close()">Отмена</button>';
            let html = notice + '<p>Копия от ' + copyDate(said.made_at, true) + (said.made_by ? ', сделана в версии ' + esc(said.made_by) : '') + (said.clients ? ': ' + clientsCount(said.clients) : '')
                + (said.groups ? ', ' + groupsCount(said.groups) : '') + '.</p>';
            if (!said.restore) {
                html += '<p>В этой копии нет клиентов, только настройки. Её можно добавить к имеющимся.</p><div class="dlg-actions">' + cancel + add + '</div>';
            } else if (said.nothing) {
                html += '<p>Всё уже так, как в копии.</p><div class="dlg-actions">' + cancel + '</div>';
            } else {
                html += c.notes.map(note => restoreNote('', note.title, note.text)).join('') + '<div class="chgs">' + parts + '</div>'
                    + '<span class="s">' + (c.same ? 'Без изменений: ' + c.same + '. ' : '') + 'Счётчики трафика станут такими, как в копии.</span>'
                    + (said.missing.length ? '<span class="s">Копия старая. В ней нет: ' + esc(said.missing.join(', ')) + '. Это останется как сейчас.</span>' : '')
                    + '<div class="hr"></div><span class="s">Сервер перезапустится: все отключатся и подключатся сами. Вход в панель останется прежним. Что есть сейчас, сохранится: можно будет вернуть как было.</span>'
                    + '<form class="restore-body" onsubmit="event.preventDefault(); applyRestore(this)"><div class="input-group"><label for="restorePanelPass">Пароль от этой панели</label>'
                    + '<input id="restorePanelPass" name="p" type="password" autocomplete="current-password" required><span class="s err" id="restoreError" role="alert" hidden></span></div>'
                    + '<div class="dlg-actions split">' + (restore.kept ? '' : add) + '<span>' + cancel
                    + '<button class="btn ' + (c.gone.length ? 'btn-danger' : 'btn-primary') + ' btn-wide" id="restoreGo">Восстановить</button></span></div></form>';
            }
            showRestore('Что изменится', html);
        }

        async function applyRestore(form) {
            const asked = restore, error = document.getElementById('restoreError'), go = document.getElementById('restoreGo');
            const refuse = text => { error.textContent = text; error.hidden = false; go.disabled = false; go.textContent = 'Восстановить'; };
            error.hidden = true;
            go.disabled = true;
            go.textContent = 'Восстанавливаем…';
            try {
                const r = await api('/api/restore/apply', restoreRequest({ seen: restore.said.seen, panel_password: form.elements.p.value }));
                const json = (r.headers.get('content-type') || '').includes('json'), said = json ? await r.json() : await r.text();
                if (restore !== asked) return;
                if (r.ok) restoreDone(said);
                else if (json) { restore.said = said; listRestore(restoreNote('', 'Пока вы смотрели, на сервере что-то изменилось', 'Вот новый список.')); }
                else refuse(said);
            } catch (e) {
                if (restore === asked) refuse('Сервер не ответил. Обновите страницу и посмотрите, что в карточке «Резервная копия».');
            }
        }

        function restoreDone(said) {
            if (!said.restarts) {
                showRestore('Восстановлено', restoreNote('', 'Перезапустите сервер, чтобы закончить', 'Сам он перезапуститься не смог. Клиенты уже из копии, а часть настроек пока прежняя.')
                    + '<div class="dlg-actions"><button class="btn btn-primary btn-wide" onclick="document.getElementById(\'restoreDlg\').close()">Понятно</button></div>');
                return;
            }
            apiNetworkToastShown = true;
            if (said.cert) {
                // the browser refuses the other certificate until the owner opens the page anew: asking from here would never end
                showRestore('Восстановлено', '<p>Сервер перезапускается. Сертификат панели теперь тот, что в копии: через минуту обновите страницу, браузер спросит о нём ещё раз. Потом снова войдите в панель.</p>');
                return;
            }
            showRestore('Восстановлено', '<p>Сервер перезапускается. Страница обновится сама, останется снова войти в панель. Если не обновилась, обновите её через минуту.</p>');
            const again = () => api('/api/settings').then(() => location.reload(), () => { apiNetworkToastShown = true; setTimeout(again, 2000); });
            setTimeout(again, 5000);
        }

        function undoRestore() {
            forgetRestore();
            document.getElementById('restoreDlg').showModal();
            checkRestore({ kept: 'before-restore' });
        }

        function addRestore() {
            const only = !restore.said.restore;
            showRestore('Добавить к имеющимся', '<p>Клиенты, группы и правила, которых здесь нет, добавятся. Те, что уже есть, не изменятся.</p>'
                + '<form class="restore-body" onsubmit="event.preventDefault(); sendAdd(this)"><div class="cells">'
                + '<label class="cell pick"><input type="checkbox" name="clients"' + (only ? ' disabled' : ' checked') + '><span class="grow"><span class="t">Клиенты, группы и правила</span></span></label>'
                + '<label class="cell pick"><input type="checkbox" name="settings"' + (only ? ' checked' : '') + '><span class="grow"><span class="t">Настройки</span><span class="s">Главный пароль, DNS, звонки, автоперезапуск, название и число подключений, ограничения клиентов станут как в копии. Остальное не изменится.</span></span></label></div>'
                + '<span class="s err" id="restoreError" role="alert" hidden></span>'
                + '<div class="dlg-actions"><button class="btn btn-ghost" type="button" onclick="listRestore(\'\')">Назад</button><button class="btn btn-primary btn-wide" id="restoreGo">Добавить</button></div></form>');
        }

        async function sendAdd(form) {
            const asked = restore, error = document.getElementById('restoreError'), go = document.getElementById('restoreGo');
            const refuse = text => { error.textContent = text; error.hidden = false; go.disabled = false; go.textContent = 'Добавить'; };
            const more = { clients: form.elements.clients.checked, settings: form.elements.settings.checked };
            if (!more.clients && !more.settings) return refuse('Отметьте, что добавить.');
            error.hidden = true;
            go.disabled = true;
            go.textContent = 'Добавляем…';
            try {
                const r = await api('/api/restore/add', restoreRequest(more));
                const said = r.ok ? await r.json() : await r.text();
                if (restore !== asked) return;
                if (!r.ok) return refuse(said);
                document.getElementById('restoreDlg').close();
                showToast(more.clients ? 'Добавлено клиентов: ' + said.added_clients : 'Настройки взяты из копии');
                loadClients();
                loadSettings();
            } catch (e) {
                if (restore === asked) refuse('Сервер не ответил. Обновите страницу и проверьте, добавились ли клиенты.');
            }
        }

        // the two ready lists of a rule, in one window
        const TEMPLATE_LISTS = {
            domains: { read: () => api('/api/template-domains'), title: 'Список RU доменов', count: (n) => countText(n, 'домен идёт', 'домена идут', 'доменов идут') },
            apps: { read: () => api('/api/template-apps'), title: 'Список приложений РФ', count: (n) => countText(n, 'приложение идёт', 'приложения идут', 'приложений идут') }
        };
        let templateList = null;
        async function openTemplateListDlg(which) {
            const list = templateList = TEMPLATE_LISTS[which], listEl = document.getElementById('templateDomainsList');
            document.getElementById('templateDomainsTitle').textContent = list.title;
            document.getElementById('templateDomainsFilter').value = '';
            document.getElementById('templateDomainsCount').textContent = 'Записи списка идут';
            document.getElementById('templateDomainsDlg').showModal();
            if (!list.names) {
                listEl.innerHTML = '<div class="empty-state">Загрузка...</div>';
                try {
                    const r = await list.read();
                    if (r.ok) list.names = (await r.text()).split('\n').map(s => s.trim()).filter(s => s && !s.startsWith('#'));
                } catch (e) {}
                if (templateList !== list) return;
                if (!list.names) { listEl.innerHTML = '<div class="empty-state">Не удалось загрузить список. Откройте его ещё раз.</div>'; return; }
            }
            document.getElementById('templateDomainsCount').textContent = list.count(list.names.length);
            filterTemplateList(document.getElementById('templateDomainsFilter').value);
        }
        function filterTemplateList(query) {
            if (!templateList.names) return;
            const q = query.trim().toLowerCase(), found = templateList.names.filter(name => name.toLowerCase().includes(q));
            document.getElementById('templateDomainsList').innerHTML = found.map(name => `<div class="cell dense">${esc(name)}</div>`).join('')
                || '<div class="empty-state">Ничего не найдено</div>';
        }

        async function deleteRoutingRule(ruleId) {
            if (!confirm("Удалить правило маршрутизации?")) return;
            let r = await api("/api/routing-rules/" + encodeURIComponent(ruleId), { method: "DELETE" });
            if (r.ok) {
                showToast("Правило удалено");
                await loadRoutingRules();
                loadClients();
            } else {
                showToast(await r.text(), "error");
            }
        }

        async function deleteCurrentRoutingRule() {
            const id = document.getElementById('ruleId').value;
            if (id) {
                document.getElementById('editRoutingRuleDlg').close();
                await deleteRoutingRule(id);
            }
        }

        function openNewClientDlg(groupId = null, groupName = null) {
            const targetGid = groupId || '';
            const scopeClients = (window.clientsData || []).filter(c => (c.group_id || '') === targetGid);
            document.getElementById('cname').value = generateUniqueClientName(scopeClients.map(c => c.name));
            document.getElementById('days').value = '30';
            setLimit('new_workers', 0);
            setLimit('new_device_limit', 0);
            nameEmptyLimits('new', groupId);
            const groupNotice = document.getElementById('newDlgGroupNotice');
            const groupNameSpan = document.getElementById('newDlgGroupName');
            const groupIdInput = document.getElementById('newDlgGroupId');
            if (groupId) {
                groupNotice.style.display = 'block';
                groupNameSpan.textContent = groupName || groupId;
                groupIdInput.value = groupId;
            } else {
                groupNotice.style.display = 'none';
                groupNameSpan.textContent = '';
                groupIdInput.value = '';
            }
            document.getElementById('newDlg').showModal();
        }

        async function createClient() {
            const btn = document.getElementById('createBtn');
            btn.textContent = 'Создание...'; btn.disabled = true;

            try {
                const targetGid = document.getElementById('newDlgGroupId').value || "";
                let name = document.getElementById('cname').value.trim();
                if (!name) {
                    const scopeClients = (window.clientsData || []).filter(c => (c.group_id || '') === targetGid);
                    name = generateUniqueClientName(scopeClients.map(c => c.name));
                }
                const workersVal = limitValue('new_workers'), deviceLimit = limitValue('new_device_limit');
                if (workersVal === null || deviceLimit === null) return;
                let r = await api("/api/clients", {
                    method: "POST",
                    body: JSON.stringify({
                        name: name,
                        group_id: targetGid,
                        days: +document.getElementById('days').value,
                        hash: "",
                        workers: workersVal,
                        device_limit: deviceLimit
                    })
                });

                if(!r.ok) { showToast(await r.text(), "error"); } else {
                    document.getElementById('newDlg').close();
                    showToast("Ключ успешно создан");
                    loadClients();
                }
            } finally { btn.textContent = 'Создать'; btn.disabled = false; }
        }

        let activeClient = null;

        // the term in the key's window, and what follows from it
        let shownDays = '';
        function showTerm(c) {
            // 0 is «бессрочно»; whose term is over has an empty field, and an untouched one changes nothing
            const over = termOver(c), left = c.expires ? Math.ceil((c.expires * 1000 - Date.now()) / 86400000) : 0;
            shownDays = over ? '' : String(left);
            document.getElementById('edit_days').value = shownDays;
            document.getElementById('edit_days').placeholder = over ? 'срок истёк' : '';
            document.getElementById('edit_days_hint').textContent = (c.expires ? termText(c) + ' · ' : '') + '0 — бессрочно · до 365';
            document.getElementById('edit_expired').hidden = !over;
            if (over) document.getElementById('edit_expired_title').textContent = 'Срок истёк ' + dayMonth(c.expires);
            document.getElementById('edit_statusBtn').textContent = c.is_deactivated ? 'Включить' : 'Выключить';
            document.getElementById('edit_statusBtn').style.display = c.is_owner || (over && !c.is_deactivated) ? 'none' : '';
        }
        // at once; what is typed in the window stays. 0: no end
        async function extendKey(days) {
            const client = activeClient;
            const r = await api("/api/clients/" + encodeURIComponent(client.password) + "/extend", { method: "POST", body: JSON.stringify({ days }) });
            if (!r.ok) { showToast('Не удалось продлить', 'error'); return; }
            client.expires = (await r.json()).expires;
            client.active = !client.is_deactivated;
            showToast(days ? `Срок продлён на ${countText(days, 'день', 'дня', 'дней')}` : 'Ключ теперь бессрочный');
            if (activeClient === client) showTerm(client);
            loadClients();
        }

        function askNewPassword() {
            const client = activeClient, group = groupOf(client.group_id);
            showConfirm(`Сменить пароль ключа «${client.name || 'Клиент'}»?`,
                'Старый пароль, ссылка и ссылка подписки перестанут работать сразу, подключённые устройства отключатся. Привязанные устройства сервер забудет. '
                + 'Имя, срок, группа, ограничения и трафик останутся. Отправьте клиенту новую ссылку. Если вы сами подключены через этот ключ, ваш VPN отключится.'
                + (group && group.sub_uuid ? ` Ссылка подписки группы «${group.name || 'Группа'}» покажет новый ключ; сменить её можно в окне группы.` : ''),
                'Сменить пароль', 'btn-danger', async () => {
                    let renewed;
                    try {
                        const r = await api("/api/clients/" + encodeURIComponent(client.password) + "/new-password", { method: "POST" });
                        if (r.status === 404 || r.status === 409) { showToast('Не удалось сменить пароль', 'error'); return; }
                        renewed = r.ok && (await r.json()).password;
                    } catch (e) {}
                    if (!renewed) {
                        // the VPN this page is open through may have been this key's, or the disk was slow: the old password is over
                        showToast('Сервер не подтвердил новый пароль. Обновите страницу: старая ссылка могла перестать работать.', 'error');
                        if (activeClient === client) document.getElementById('editDlg').close();
                        loadClients().catch(() => {});
                        return;
                    }
                    if (!await listWith(x => x.password === renewed)) { document.getElementById('editDlg').close(); return; }
                    // the window goes on with the key as it is now: what was typed in it is not lost, the old link is
                    renewActive(client, renewed);
                    showToast('Пароль изменён');
                });
        }
        function askNewSubLink() {
            const client = activeClient;
            showConfirm(client.is_owner ? 'Сменить вашу ссылку подписки?' : `Сменить ссылку подписки ключа «${client.name || 'Клиент'}»?`,
                'Старая ссылка подписки перестанет открываться и обновляться. Пароль не изменится, VPN не отключится.'
                + (client.is_owner ? '' : ' Отправьте клиенту новую ссылку подписки.'),
                'Сменить ссылку', 'btn-primary', async () => {
                    const r = await api("/api/clients/" + encodeURIComponent(client.password) + "/sub-link/regenerate", { method: "POST" });
                    if (!r.ok) { showToast('Не удалось сменить ссылку', 'error'); return; }
                    client.sub_uuid = (await r.json()).sub_uuid;
                    showToast('Ссылка подписки изменена');
                    loadClients();
                });
        }
        function askNewGroupSubLink() {
            const group = groupOf(window.currentViewingGroupId);
            if (!group) return;
            showConfirm(`Сменить ссылку подписки группы «${group.name || 'Группа'}»?`,
                'Старая ссылка подписки перестанет открываться и обновляться: новая понадобится всем в группе. Пароли не изменятся, VPN не отключится.',
                'Сменить ссылку', 'btn-primary', async () => {
                    const r = await api("/api/groups/" + encodeURIComponent(group.id) + "/sub-link/regenerate", { method: "POST" });
                    if (!r.ok) { showToast('Не удалось сменить ссылку', 'error'); return; }
                    group.sub_uuid = (await r.json()).sub_uuid;
                    showToast('Ссылка подписки группы изменена');
                    loadClients();
                });
        }
        // the list as the server has it after a change: one read already under way may bring the old one first
        async function listWith(found) {
            for (let i = 0; i < 10; i++) {
                await loadClients();
                if ((window.clientsData || []).some(found)) return true;
                await new Promise(done => setTimeout(done, 300));
            }
            return false;
        }
        function renewActive(client, password) {
            if (activeClient !== client) return;
            activeClient = (window.clientsData || []).find(x => x.password === password);
            document.getElementById('edit_pass').value = password;
            renderBound();
        }

        function openEditClientDlg(c) {
            activeClient = c;
            // the owner's main key: the server neither renames, deletes nor switches it off (404), and it has no term
            const owner = Boolean(c.is_owner);
            const show = (id, on, display) => { document.getElementById(id).style.display = on ? (display || '') : 'none'; };

            document.getElementById('editDlgTitle').textContent = owner ? 'Владелец сервера' : `Доступ «${c.name || 'Клиент'}»`;
            show('edit_owner_note', owner);
            show('edit_name_group', !owner);
            show('edit_group_group', !owner);
            show('edit_days_group', !owner);
            show('edit_new_password', !owner);
            show('edit_device_limit_group', !owner);
            show('edit_bind_group', !owner);
            show('edit_owner_devices', owner, 'flex');
            document.getElementById('edit_limits').classList.toggle('one', owner);

            document.getElementById('edit_name').value = c.name || '';
            const groupSelect = document.getElementById('edit_group');
            if (groupSelect) {
                groupSelect.innerHTML = '<option value="">Без группы</option>' + (window.groupsData || []).map(g =>
                    `<option value="${esc(g.id)}">${esc(g.name || 'Без названия')}</option>`
                ).join('');
                groupSelect.value = c.group_id || "";
            }
            document.getElementById('edit_pass').value = c.password || '';

            showTerm(c);

            setLimit('edit_workers', c.workers);
            // the key's own number, not the one in force: saved back, that would become its own
            setLimit('edit_device_limit', c.device_limit_own);
            nameEmptyLimits('edit', c.group_id);
            setBind('edit', c.bind_devices_own, c.group_id);
            setRule('edit', c.routing_rule_id, c.group_id);
            show('edit_rule_group', !owner);
            renderBound();

            document.getElementById('edit_ip_info').textContent = c.ip || '—';
            document.getElementById('edit_traffic_info').textContent = `↑ ${size(c.up)} / ↓ ${size(c.down)}`;

            show('edit_deleteBtn', !owner);
            show('edit_closeBtn', owner);

            document.getElementById('editDlg').showModal();
        }

        async function copyPasswordText() {
            let val = document.getElementById('edit_pass').value;
            if (await copyToClipboard(val)) {
                showToast("Пароль скопирован");
            } else {
                showToast("Не удалось скопировать", "error");
            }
        }

        async function executeToggle() {
            if (!activeClient) return;
            let r = await api("/api/clients/" + encodeURIComponent(activeClient.password) + "/toggle", {method: "POST"});
            if (r.ok) {
                showToast("Статус изменен");
                document.getElementById('editDlg').close();
                loadClients();
            }
        }

        // «Привязка к устройству»: the devices that hold this key's places; the server sends them only while the key is bound
        function renderBound() {
            const bound = activeClient.bound_devices;
            document.getElementById('edit_bound').style.display = bound ? '' : 'none';
            if (!bound) return;
            document.getElementById('edit_bound_title').textContent = `Привязанные устройства · ${bound.length} из ${activeClient.device_limit}`;
            document.getElementById('edit_unbind_all').hidden = bound.length < 2;
            document.getElementById('edit_bound_list').innerHTML = bound.length ? bound.map((b, i) => `
                <div class="cell">${ic('phone')}
                    <span class="grow"><span class="t">Устройство ${esc(b.device.slice(0, 8))}</span><span class="s">привязано ${dayMonth(b.bound_at)} · подключалось ${iceDaysAgo(b.last_at)}</span></span>
                    <button type="button" class="btn btn-sm" onclick="askUnbind(${i})">Отвязать</button>
                </div>`).join('') : '<div class="cell dense"><span class="grow s">Пока ни одного. Место займёт первое устройство, которое подключится.</span></div>';
        }

        function askUnbind(index) {
            const client = activeClient, bound = client.bound_devices[index];
            showConfirm('Отвязать устройство?',
                `Устройство ${bound.device.slice(0, 8)} отключится и 10 минут не сможет подключиться с этим ключом. За это время подключите новое устройство или выключите VPN на старом: иначе старое снова займёт место. Если вы сами подключены с этого устройства, ваш VPN отключится.`,
                'Отвязать', 'btn-danger', () => unbindDevice(client, bound));
        }

        async function unbindDevice(client, bound) {
            let done;
            try {
                const r = await api("/api/clients/" + encodeURIComponent(client.password) + "/unbind", {
                    method: "POST", body: JSON.stringify({ device: bound.device, bound_at: bound.bound_at })
                });
                // the old call, which unbinds nothing, answers 200 too: only this word says it was done
                done = r.ok ? (await r.json()).unbound : undefined;
            } catch (e) {
                // the VPN this page is open through may have been this device's: its answer never comes
                showToast('Сервер не ответил. Обновите страницу и проверьте, осталось ли устройство.', 'error');
                if (activeClient === client) document.getElementById('editDlg').close();
                loadClients().catch(() => {});
                return;
            }
            if (done === undefined) { showToast('Не удалось отвязать', 'error'); return; }
            showToast(done ? 'Устройство отвязано' : 'Это устройство уже отвязано');
            client.bound_devices = client.bound_devices.filter(b => b !== bound);
            if (activeClient === client) renderBound(); // what is typed in the dialog stays
            loadClients();
        }

        function askUnbindAll() {
            const client = activeClient;
            showConfirm('Отвязать все устройства?',
                `Все привязанные устройства (${client.bound_devices.length}) отключатся и 10 минут не смогут подключиться с этим ключом. За это время подключите новые устройства или выключите VPN на старых: иначе старые снова займут места. Если вы сами подключены через этот ключ, ваш VPN отключится.`,
                'Отвязать все', 'btn-danger', () => unbindAll(client));
        }

        async function unbindAll(client) {
            let done;
            try {
                const r = await api("/api/clients/" + encodeURIComponent(client.password) + "/unbind", {
                    method: "POST", body: JSON.stringify({ all: true })
                });
                // how many went is the server's word: the list here may be older
                done = r.ok ? (await r.json()).unbound : undefined;
            } catch (e) {
                // the VPN this page is open through may have been one of them: its answer never comes, and the list here is old
                showToast('Сервер не ответил. Обновите страницу и проверьте, остались ли устройства.', 'error');
                if (activeClient === client) document.getElementById('editDlg').close();
                loadClients().catch(() => {});
                return;
            }
            if (done === undefined) { showToast('Не удалось отвязать', 'error'); return; }
            showToast(done ? `Отвязано устройств: ${done}` : 'Все устройства уже отвязаны');
            client.bound_devices = [];
            if (activeClient === client) renderBound(); // what is typed in the dialog stays
            loadClients();
        }

        function executeDelete() {
            if (!activeClient) return;
            const client = activeClient;
            showConfirm(`Удалить клиента «${client.name || 'Клиент'}»?`,
                'Его ключ и ссылка перестанут работать, вернуть их нельзя. Если вы сами подключены через этот ключ, ваш VPN отключится.',
                'Удалить', 'btn-danger', () => deleteClient(client));
        }

        async function deleteClient(client) {
            try {
                const r = await api("/api/clients/" + encodeURIComponent(client.password), {method: "DELETE"});
                if (!r.ok && r.status !== 404) { showToast('Не удалось удалить', 'error'); return; }
                showToast('Клиент удалён');
            } catch (e) {
                // the VPN this page is open through may have been this client's: its answer never comes
                showToast('Сервер не ответил. Обновите страницу и проверьте, остался ли клиент.', 'error');
            }
            // another client's card may be open by now
            if (activeClient === client) document.getElementById('editDlg').close();
            loadClients().catch(() => {});
        }

        const termTyped = () => {
            const typed = document.getElementById('edit_days').value.trim();
            return typed === '' || typed === shownDays ? undefined : +typed;
        };
        async function saveClientChanges() {
            if (!activeClient) return;
            const client = activeClient;
            const workers = limitValue('edit_workers');
            // the owner's main key has no device limit
            const deviceLimit = client.is_owner ? 0 : limitValue('edit_device_limit');
            if (workers === null || deviceLimit === null) return;
            const targetGid = document.getElementById('edit_group') ? document.getElementById('edit_group').value : "";
            let name = document.getElementById('edit_name').value.trim();
            if (!name) {
                const scopeClients = (window.clientsData || []).filter(c => (c.group_id || '') === targetGid && c.password !== client.password);
                name = generateUniqueClientName(scopeClients.map(c => c.name));
            }
            const body = {
                name: name,
                group_id: targetGid,
                days: termTyped(),
                hash: client.vk_hashes || client.vk_hash || "",
                vk_token: Boolean(client.vk_token),
                peer_port: client.peer_port || window.serverDefaultPeerPort || 46000,
                local_port: client.local_port || 0,
                workers,
                device_limit: deviceLimit
            };
            if (client.is_owner) return sendClientChanges(client, body);
            body.bind_devices = ownBind('edit');
            body.routing_rule_id = typedRule('edit');
            await askBind([client], body.bind_devices ?? bindDefault(targetGid), true, () => sendClientChanges(client, body));
        }

        async function sendClientChanges(client, body) {
            const btn = document.getElementById('edit_saveBtn');
            btn.textContent = 'Сохранение...'; btn.disabled = true;

            try {
                let r = await api("/api/clients/" + encodeURIComponent(client.password), {
                    method: "POST",
                    body: JSON.stringify(body)
                });

                if(!r.ok) { showToast(await r.text(), "error"); } else {
                    showToast("Изменения сохранены");
                    document.getElementById('editDlg').close();
                    loadClients();
                }
            } finally { btn.textContent = 'Сохранить'; btn.disabled = false; }
        }

        let currentHubFilterQuery = '';
        const hubSelectedPasswords = new Set();

        function handleHubSearch(val) {
            currentHubFilterQuery = (val || '').trim();
            const clearBtn = document.getElementById('hubSearchClearBtn');
            if (clearBtn) clearBtn.style.display = currentHubFilterQuery ? 'inline-flex' : 'none';
            renderHubClientsList();
        }

        function clearHubSearch() {
            const input = document.getElementById('hubSearchInput');
            if (input) input.value = '';
            const clearBtn = document.getElementById('hubSearchClearBtn');
            if (clearBtn) clearBtn.style.display = 'none';
            currentHubFilterQuery = '';
            renderHubClientsList();
        }

        function openLinksAndTokensDlg() {
            hubSelectedPasswords.clear();
            currentHubFilterQuery = '';
            const searchInput = document.getElementById('hubSearchInput');
            if (searchInput) searchInput.value = '';
            const clearBtn = document.getElementById('hubSearchClearBtn');
            if (clearBtn) clearBtn.style.display = 'none';

            const hashesInput = document.getElementById('hubVkHashesInput');
            if (hashesInput) hashesInput.value = sharedVkHashes || '';
            renderVkLinkMake();
            setLimit('hubWorkersInput', 0);
            setLimit('hubDeviceLimitInput', 0);
            const selectAll = document.getElementById('hubSelectAll');
            if (selectAll) selectAll.checked = false;
            renderHubClientsList();
            updateHubSelectedCount();
            // an edit not saved is dropped as the other fields' are; the example is read again — names may have changed
            renderLinkTitle(null);
            document.getElementById('linksAndTokensDlg').showModal();
            refreshTeamsLinks().catch(() => {}).then(lookNetDns);
        }

        // «Название подключения» (card p3-link-titles, S11): the template — `{client}` is «Имя клиента», any other the owner's
        // own words with {client}, {group}, {server}; the server makes every title (and the example) by one rule, so nothing
        // of it is repeated here
        let savedLinkTitle = '{client}';
        let linkTitlePreviewTimer = null;
        let linkTitlePreviewSeq = 0;
        function wantedLinkTitle() {
            return document.getElementById('linkTitleSelect')?.value === 'own' ? document.getElementById('linkTitleInput').value : '{client}';
        }
        function renderLinkTitle(x) {
            if (x) savedLinkTitle = typeof x.link_title === 'string' ? x.link_title : '{client}';
            const select = document.getElementById('linkTitleSelect');
            const input = document.getElementById('linkTitleInput');
            if (!select || !input) return;
            select.value = savedLinkTitle === '{client}' ? 'client' : 'own';
            input.value = savedLinkTitle;
            linkTitleChanged();
        }
        function linkTitleChanged() {
            const own = document.getElementById('linkTitleSelect')?.value === 'own';
            document.getElementById('linkTitleOwn').style.display = own ? '' : 'none';
            const button = document.getElementById('linkTitleSaveBtn');
            if (button) button.disabled = wantedLinkTitle() === savedLinkTitle;
            clearTimeout(linkTitlePreviewTimer);
            linkTitlePreviewTimer = setTimeout(previewLinkTitle, 250);
        }
        async function previewLinkTitle() {
            const seq = ++linkTitlePreviewSeq;
            const r = await api('/api/settings/link-title-preview', { method: 'POST', body: JSON.stringify({ link_title: wantedLinkTitle() }) }).catch(() => null);
            if (seq !== linkTitlePreviewSeq) return;
            const line = document.getElementById('linkTitlePreview');
            if (!line) return;
            if (!r || !r.ok) {
                line.textContent = (r && r.status === 400 && await r.text()) || 'Пример не получен';
                line.classList.add('bad');
                return;
            }
            const title = (await r.json()).title || '';
            line.classList.remove('bad');
            line.textContent = title ? `Пример: «${title}»` : 'Пример: без названия — приложение назовёт подключение как раньше';
        }
        function insertLinkTitleToken(token) {
            const input = document.getElementById('linkTitleInput');
            const start = input.selectionStart ?? input.value.length;
            const end = input.selectionEnd ?? start;
            input.value = input.value.slice(0, start) + token + input.value.slice(end);
            input.focus();
            input.setSelectionRange(start + token.length, start + token.length);
            linkTitleChanged();
        }
        async function saveLinkTitle() {
            const wanted = wantedLinkTitle();
            const button = document.getElementById('linkTitleSaveBtn');
            if (button) button.disabled = true;
            // a network error or a timeout is a failed save too: «Сохранить» comes back, the owner is told
            const r = await api('/api/settings', { method: 'POST', body: JSON.stringify({ link_title: wanted }) }).catch(() => null);
            if (r && r.ok) {
                savedLinkTitle = wanted;
                renderLinkTitle(null);
                showToast('Название подключения сохранено');
                // the links on the cards and in their QR codes carry the title from now on
                await loadClients();
            } else {
                if (button) button.disabled = false;
                showToast((r && r.status === 400 && await r.text()) || 'Не удалось сохранить название подключения', 'error');
            }
        }

        let savedVkCalls = 'own';
        // «Звонки VK» of the server: written into every link it makes from now on
        async function saveVkCalls() {
            const select = document.getElementById('vkCallsSelect');
            const value = select && ['hashes', 'server'].includes(select.value) ? select.value : 'own';
            if (value === savedVkCalls) return;
            const r = await api('/api/settings', {
                method: 'POST',
                body: JSON.stringify({ vk_calls: value })
            });
            if (r.ok) {
                savedVkCalls = value;
                showToast({ hashes: 'Звонки: по ссылкам', server: 'Звонки: с сервера' }[value] || 'Звонки: свой звонок');
                nameServerValues();
                if (lastCalls) renderProv(lastCalls);
                await loadClients();
                // the server makes its VK Teams links at once under «По ссылкам» (two guests, a few seconds): the card
                // reads them again by itself, nothing else of the page
                refreshTeamsLinks();
                if (value === 'hashes') setTimeout(refreshTeamsLinks, 10000);
                if (value === 'server') lookNetDns();
            } else {
                if (select) select.value = savedVkCalls;
                const why = r.status === 409 ? await r.text() : '';
                showToast(why || 'Не удалось сохранить «Звонки»', 'error');
            }
        }

        // «Ссылки VK Teams и комната Dion» (card p3-teams-links, plan CALL-PROVIDERS §13 S4, D26; card p3-links-server): the
        // server makes and checks them while «Звонки» is «По ссылкам» (D20, D21); each with «Копировать» and when it was last
        // joined; none: why. The owner makes one more VK Teams link or a new room by a press, and takes a VK Teams link out
        const MOST_TEAMS_LINKS = 6; // teams_links.rs MOST
        let linkMaking = ''; // the kind being made: the buttons wait
        let linkWhy = '';    // why the last press made nothing: until the links change or an account is given
        const checkedAgo = (at) => {
            if (!at) return 'ещё не проверена';
            const minutes = Math.max(0, Math.round((Date.now() / 1000 - at) / 60));
            return minutes < 1 ? 'проверена только что' : minutes < 60 ? `проверена ${minutes} мин назад` : `проверена ${Math.round(minutes / 60)} ч назад`;
        };
        function renderTeamsLinks() {
            const body = document.getElementById('teamsLinksBody');
            if (!body || !lastCalls) return;
            const { teams_links: links, teams_soon: soon, vk_account: vkAccount, dion_room: dionRoom, dion_account: dionAccount } = lastCalls;
            if (savedVkCalls !== 'hashes') {
                body.innerHTML = '<span class="s">Идут на телефоны, только пока «Звонки» — «По ссылкам».</span>';
                return;
            }
            const teams = Array.isArray(links) ? links : [];
            // card p3-dion: the server's Dion room goes to phones beside its Teams links, under «По ссылкам» alone
            const room = dionRoom && dionRoom.url ? dionRoom : null;
            const list = room ? teams.concat(room) : teams;
            const row = (link, i) => `<div style="display: flex; align-items: center; gap: 8px; margin-top: 8px;">`
                + `<span class="mono" style="flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap;">${esc(link.url)}</span>`
                + `<button class="ib sm" type="button" onclick="copyTeamsLink(${i})" title="Копировать" aria-label="Копировать"><svg class="ic" aria-hidden="true"><use href="#i-copy"></use></svg></button>`
                + (link === room ? '' : `<button class="btn btn-sm" type="button" onclick="removeTeamsLink(${i})">Убрать</button>`)
                + `</div><span class="s">${checkedAgo(link.checked)}</span>`;
            const none = vkAccount && vkAccount.guests === 'closed' && !soon
                ? '<span class="s" style="color: var(--warn);">Пока нет: VK не пускает гостей. Сервер попробует снова через час.</span>'
                : '<span class="s">Пока нет: сервер создаёт их.</span>';
            const full = teams.length >= MOST_TEAMS_LINKS;
            const plus = '<svg class="ic" aria-hidden="true"><use href="#i-plus"></use></svg>';
            const button = (kind, look, text, off) => `<button class="btn ${look} btn-sm" type="button" onclick="makeCallLink('${kind}')"${off || linkMaking ? ' disabled' : ''}>`
                + (linkMaking === kind ? 'Создаём…' : text) + '</button>';
            const note = (text, color) => `<span class="s" style="display: block; margin-top: 8px;${color ? ` color: var(--${color});` : ''}">${esc(text)}</span>`;
            body.innerHTML = (list.length
                ? '<span class="s">В них телефоны входят гостем, без аккаунта. Сервер держит две ссылки VK Teams и заменяет неработающие.</span>'
                    + list.map(row).join('')
                : none)
                + '<div class="btns" style="margin-top: 8px;">'
                + button('teams', 'btn-tonal', plus + 'Ссылка VK Teams', full)
                + button('dion', '', room ? 'Новая комната Dion' : plus + 'Комната Dion', !dionWorksNow)
                + '</div>'
                + (linkWhy ? note(linkWhy, 'danger') : '')
                + (full ? note('Больше шести ссылок VK Teams телефон не берёт. Чтобы создать новую, уберите одну.') : '')
                + (dionWorksNow ? '' : note(dionAccount && dionAccount.state === 'broken'
                    ? 'Вход в Dion закончился: для новой комнаты задайте аккаунт Dion сервера заново.'
                    : 'Для комнаты Dion нужен аккаунт Dion сервера.'));
            teamsLinksShown = list.map((link) => link.url);
        }
        // «Ссылки VK» (card p3-vk-link): one more VK link, made by the server's VK account and put into the field above it, and what VK
        // says of those in the field, asked with the same account
        const linksOf = (text) => String(text || '').split(',').map((s) => s.trim()).filter(Boolean);
        let vkLinkWhy = '';  // as linkWhy, for this card
        function renderVkLinkMake() {
            const make = document.getElementById('vkLinkBtn');
            const check = document.getElementById('vkCheckBtn');
            const box = document.getElementById('vkLinkSaid');
            const input = document.getElementById('hubVkHashesInput');
            if (!make || !check || !box || !input || !lastCalls) return;
            const works = !!lastCalls.vk_account && lastCalls.vk_account.state === 'ok';
            const typed = linksOf(input.value).length;
            const full = typed >= 6; // teams_links.rs MOST
            const making = linkMaking === 'vk';
            const checking = linkMaking === 'vk-check';
            const links = linksOf(lastCalls.own_vk_hashes);
            const said = lastCalls.vk_links_checked || {};
            // what is typed while the link is made would be saved over it
            input.disabled = making || checking;
            make.disabled = !works || full || !!linkMaking;
            make.querySelector('svg').style.display = making ? 'none' : '';
            make.querySelector('span').textContent = making ? 'Создаём…' : 'Ссылка VK';
            // a client's links, shown for want of the server's, are not saved as the server's by a check
            const clients = !links.length && input.value.trim() === sharedVkHashes;
            check.disabled = !works || !typed || clients || !!linkMaking;
            check.textContent = checking ? 'Проверяем…' : 'Проверить';
            const note = (text, danger) => `<span class="s"${danger ? ' style="color: var(--danger);"' : ''}>${esc(text)}</span>`;
            // each link by its beginning, as the field shows it, once VK has said something of one of them
            box.innerHTML = (links.some((link) => said[link]) ? links.map((link) => `<div style="display: flex; align-items: baseline; gap: 8px;">`
                    + `<span class="mono" style="flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap;">${esc(link)}</span>`
                    + (said[link] ? `<span class="s"${said[link][0] ? '' : ' style="color: var(--danger);"'}>${said[link][0] ? 'работает' : 'не работает'}, ${checkedAgo(said[link][1])}</span>`
                        : '<span class="s">ещё не проверена</span>') + '</div>').join('') : '')
                + (vkLinkWhy ? note(vkLinkWhy, true) : '')
                + (!works ? note('Чтобы создать или проверить ссылку VK, задайте «Аккаунт VK сервера» выше.')
                    : full ? note('Больше шести ссылок VK телефон не берёт. Чтобы создать новую, уберите одну.')
                    : note('Звонок создаст аккаунт VK сервера. VK может ограничить аккаунт: лучше отдельный, не личный.'));
        }
        // the VK links as the server holds them now, into their field: never over what is typed there and not saved
        function takeVkLinks(text) {
            const input = document.getElementById('hubVkHashesInput');
            if (!text || text === sharedVkHashes) return;
            if (input && input.value.trim() === sharedVkHashes) input.value = text;
            sharedVkHashes = text;
            vkLinkWhy = '';
            renderHubClientsList();
        }
        // one press, one link; nothing here is sent again by itself. The server goes on when the page stops waiting
        async function makeCallLink(kind) {
            if (linkMaking) return;
            const room = lastCalls && lastCalls.dion_room;
            const vk = kind === 'vk';
            const why = (text) => { if (vk) vkLinkWhy = text; else linkWhy = text; };
            linkMaking = kind;
            why('');
            renderTeamsLinks();
            renderVkLinkMake();
            try {
                // the field as typed is saved first: the new link goes after what it holds
                if (vk && !(await autoSaveHubVkHashes(true))) {
                    linkMaking = '';
                    why('Ссылка не создана: в поле выше — не ссылки VK. Исправьте его и попробуйте ещё раз.');
                    renderTeamsLinks();
                    renderVkLinkMake();
                    return;
                }
                const wanted = kind === 'dion' ? { kind, instead_of: (room && room.url) || '' } : { kind };
                const r = await api('/api/call-links', { method: 'POST', body: JSON.stringify(wanted), signal: longSignal(60000) });
                const said = r.ok ? '' : (await r.text()) || 'Ссылка не создана.';
                why(said);
                // the reason stays over this read, whatever else it brings: linkMaking is still set
                await refreshTeamsLinks().catch(() => {});
                why(said);
            } catch (e) {
                why('Сервер не ответил. Если ссылка создана, она появится здесь.');
                for (const later of [0, 10000, 40000]) setTimeout(refreshTeamsLinks, later);
            }
            linkMaking = '';
            renderTeamsLinks();
            renderVkLinkMake();
        }
        // «Проверить»: the field as typed is saved first, so what is seen is what is asked about
        async function checkVkLinks() {
            if (linkMaking) return;
            linkMaking = 'vk-check';
            vkLinkWhy = '';
            renderTeamsLinks();
            renderVkLinkMake();
            let said = '';
            try {
                if (await autoSaveHubVkHashes()) {
                    const r = await api('/api/call-links/check', { method: 'POST', signal: longSignal(180000) });
                    said = r.ok ? '' : (await r.text()) || 'Ссылки не проверены.';
                    await refreshTeamsLinks().catch(() => {});
                } else said = 'Не проверено: в поле выше — не ссылки VK. Исправьте его и попробуйте ещё раз.';
            } catch (e) {
                said = 'Сервер не ответил. Попробуйте ещё раз.';
            }
            linkMaking = '';
            vkLinkWhy = said;
            renderTeamsLinks();
            renderVkLinkMake();
        }
        async function removeTeamsLink(i) {
            const url = teamsLinksShown[i];
            if (!url) return;
            const r = await api('/api/call-links', { method: 'DELETE', body: JSON.stringify({ url }) });
            showToast(r.ok ? 'Ссылка убрана' : (await r.text()) || 'Не удалось убрать ссылку', r.ok ? undefined : 'error');
            await refreshTeamsLinks();
            // below two the server makes another at once: two guests, a few seconds
            if (r.ok) for (const later of [5000, 20000]) setTimeout(refreshTeamsLinks, later);
        }
        let teamsLinksShown = [];
        function copyTeamsLink(i) {
            const url = teamsLinksShown[i];
            if (!url) return;
            navigator.clipboard.writeText(url).then(() => showToast('Ссылка скопирована'), () => showToast('Не удалось скопировать', 'error'));
        }
        async function refreshTeamsLinks() {
            const r = await api('/api/settings');
            if (!r.ok) return;
            const x = await r.json();
            takeVkLinks(x.own_vk_hashes || '');
            renderCalls(x);
        }

        // card p3-dion: the cards of «Звонки» drawn from one /api/settings answer — the Dion account first (whether it
        // works is part of «С сервера»'s offer), then VK's, the provider field and the server's links
        let lastCalls = null;
        let savedProv = 'vk';
        let dionWorksNow = false;
        const linksIn = (x) => (x.teams_links || []).concat(x.dion_room || []).map((link) => link.url).join();
        function renderCalls(x) {
            if (lastCalls && !linkMaking && linksIn(x) !== linksIn(lastCalls)) linkWhy = '';
            lastCalls = x;
            savedProv = x.prov === 'dion' ? 'dion' : 'vk';
            renderDionAccount(x.dion_account, x.dion_room);
            renderVkAccount(x.vk_account);
            renderProv(x);
            renderNetDns(x);
            renderTeamsLinks();
        }

        // «Запасной путь через DNS» (card p3-dns-question): shown while «Звонки» is «С сервера»; what the server's own check found
        // is under it. It looks when this dialog opens or the way changes, never by itself: its question carries its address
        let netDnsTurn = 0;
        async function lookNetDns() {
            const turn = ++netDnsTurn;
            // the port may have to be taken first: a minute after the server's start, or after another program let it go
            for (let n = 0; n < 36; n++) {
                if (savedVkCalls !== 'server') return;
                const now = lastCalls?.net_dns;
                if (now && !now.on) return;
                if (n === 0 || !now?.found) await api('/api/settings/net-dns-look', { method: 'POST' }).catch(() => {});
                else if (n > 3) return;
                await new Promise((later) => setTimeout(later, 5000));
                if (turn !== netDnsTurn || !document.getElementById('linksAndTokensDlg').open) return;
                await refreshTeamsLinks().catch(() => {});
            }
        }
        function renderNetDns(x) {
            const group = document.getElementById('netDnsGroup');
            if (!group || !x.net_dns) return;
            group.style.display = savedVkCalls === 'server' ? '' : 'none';
            const { on, found } = x.net_dns, toggle = document.getElementById('netDnsToggle');
            toggle.checked = on;
            toggle.disabled = false;
            const words = !on ? 'Выключен. Приложения узнают об этом при подключении.' : found ? found.words : 'Проверяется…';
            iceLine('netDnsIcon', 'netDnsLine', on && found && found.works ? 'check' : on && found ? 'alert' : 'info', words);
        }
        async function saveNetDns() {
            const toggle = document.getElementById('netDnsToggle'), on = toggle.checked;
            const r = await api('/api/settings', { method: 'POST', body: JSON.stringify({ net_dns: on }) }).catch(() => null);
            if (!r || !r.ok) {
                toggle.checked = !on;
                showToast('Не удалось сохранить «Запасной путь через DNS»', 'error');
                refreshTeamsLinks().catch(() => {});
                return;
            }
            showToast(on ? 'Запасной путь через DNS включён' : 'Запасной путь через DNS выключен');
            await refreshTeamsLinks().catch(() => {});
            lookNetDns();
        }

        // «Провайдер» (card p3-dion, D35–D37): VK or Dion, the other the reserve — under every way (card p3-dion-account,
        // D43: under «Свой звонок» a phone signed in to Dion in the app makes its own call there); the reserve said under it,
        // and under «С сервера» who makes the logins now
        function renderProv(x) {
            const group = document.getElementById('provGroup');
            if (!group) return;
            group.style.display = '';
            const select = document.getElementById('provSelect');
            if (select) select.value = savedProv;
            const reserve = document.getElementById('provReserve');
            if (reserve) {
                if (savedVkCalls === 'own') {
                    // a phone's own call: the phone's own Dion account makes its room — the server's plays no part (D43)
                    reserve.textContent = savedProv === 'dion'
                        ? 'Свой звонок в Dion — у тех, кто вошёл в Dion в приложении; у остальных VK'
                        : 'Запасной: Dion — у тех, кто вошёл в Dion в приложении';
                    reserve.style.color = '';
                } else if (savedProv === 'dion') {
                    reserve.textContent = dionWorksNow ? 'Запасной: VK' : 'Нет аккаунта Dion сервера — работает запасной VK';
                    reserve.style.color = dionWorksNow ? '' : 'var(--warn)';
                } else {
                    reserve.textContent = dionWorksNow ? 'Запасной: Dion' : 'Запасной: Dion — нужен аккаунт Dion сервера';
                    reserve.style.color = '';
                }
            }
            const now = document.getElementById('provNow');
            if (!now) return;
            const names = { 'vk-guest': 'VK — гости VK Teams', 'vk-account': 'VK — аккаунт VK сервера', dion: 'Dion' };
            const name = savedVkCalls === 'server' && x ? names[x.minting] : null;
            now.style.display = name ? '' : 'none';
            if (!name) return;
            const reserveInUse = (x.minting === 'dion') !== (savedProv === 'dion');
            let why = '';
            if (reserveInUse) {
                why = x.minting === 'dion'
                    ? (x.vk_account && x.vk_account.guests === 'closed' ? ' — VK не пускает гостей' : ' — VK не дал логинов')
                    : (x.dion_account && x.dion_account.guests === 'closed' ? ' — Dion не пускает гостей' : ' — Dion не дал логинов');
            }
            now.innerHTML = 'Сейчас логины даёт: <b>' + esc(name + why) + '</b>';
            now.style.color = reserveInUse ? 'var(--warn)' : '';
        }

        async function saveProv() {
            const select = document.getElementById('provSelect');
            const value = select && select.value === 'dion' ? 'dion' : 'vk';
            if (value === savedProv) return;
            const r = await api('/api/settings', { method: 'POST', body: JSON.stringify({ prov: value }) });
            if (r.ok) {
                savedProv = value;
                nameServerValues();
                showToast(value === 'dion' ? 'Провайдер: Dion' : 'Провайдер: VK');
                await loadClients();
                refreshTeamsLinks();
            } else {
                if (select) select.value = savedProv;
                showToast('Не удалось сохранить «Провайдер»', 'error');
            }
        }

        // «Аккаунт Dion сервера» (card p3-dion, D29): its state, the paste of its two cookies, «Убрать». The account only
        // makes the server's one permanent room; the server's guests join it
        function renderDionAccount(st, room) {
            const state = (st && st.state) || 'none';
            dionWorksNow = state === 'ok';
            const line = document.getElementById('dionAccountState');
            if (line) {
                // «Убрать» leaves the room (dion_server.rs `remove`): it still serves until it is gone
                let text = room ? 'Нет. Комната Dion сервера пока работает, новую сервер не создаст.' : 'Нет. Dion сервер не использует.';
                let color = '';
                if (state === 'broken') {
                    text = 'Вход Dion закончился — войдите заново. Один вход — один сервер: тот же вход на другом сервере или в браузере обрывает этот.';
                    color = 'var(--danger)';
                } else if (state === 'ok' && st.guests === 'closed') {
                    text = 'Dion не пускает гостей · сервер попробует снова через час';
                    color = 'var(--warn)';
                } else if (state === 'ok') {
                    const checked = room && room.checked;
                    const minutes = checked ? Math.max(0, Math.round((Date.now() / 1000 - checked) / 60)) : null;
                    text = 'Работает · ' + (!room ? 'комната создаётся'
                        : minutes === null ? 'комната ещё не проверена'
                        : minutes < 1 ? 'комната проверена только что'
                        : minutes < 60 ? `комната проверена ${minutes} мин назад`
                        : `комната проверена ${Math.round(minutes / 60)} ч назад`);
                }
                if (st && st.unwritten) {
                    text += ' · новый вход не записан на диск: он в памяти, запись снова через час';
                    color = 'var(--warn)';
                }
                line.textContent = text;
                line.style.color = color;
            }
            const give = document.getElementById('dionAccountGive');
            if (give) give.style.display = state === 'ok' ? 'none' : '';
            const save = document.getElementById('dionAccountSaveBtn');
            if (save) save.style.display = state === 'ok' ? 'none' : '';
            const remove = document.getElementById('dionAccountRemoveBtn');
            if (remove) remove.style.display = state === 'none' ? 'none' : '';
            const note = document.getElementById('dionAccountNote');
            if (note) note.textContent = state === 'ok'
                ? 'Комната на сервере Dion — одна, постоянная: в неё входят гости сервера. Сервер проверяет её раз в час. Хранится на сервере зашифрованным, в резервную копию попадает только с паролем.'
                // card p3-swg-server (the operator, 2026-12-16: the two account cards one shape): how to get a sign-in is the
                // (?)'s; the card says what it is for, where it is kept, and the one-sign-in rule
                : 'Нужен, чтобы сервер создал свою комнату Dion и раздавал звонки Dion. Хранится на сервере зашифрованным, в резервную копию попадает только с паролем. Один вход — один сервер.';
        }

        async function saveDionAccount() {
            const input = document.getElementById('dionAccountInput');
            const raw = input ? input.value.trim() : '';
            if (!raw) return;
            const button = document.getElementById('dionAccountSaveBtn');
            if (button) button.disabled = true;
            const r = await api('/api/dion-account', { method: 'POST', body: JSON.stringify({ cookies: raw }) });
            if (button) button.disabled = false;
            if (r.ok) {
                if (input) input.value = '';
                linkWhy = '';
                showToast('Аккаунт Dion сервера задан');
                await refreshTeamsLinks();
                // the server makes its room at once (a few seconds): the cards read it again by themselves
                setTimeout(refreshTeamsLinks, 8000);
            } else {
                showToast((await r.text()) || 'Dion не принял вход', 'error');
            }
        }

        async function removeDionAccount() {
            if (!confirm('Убрать аккаунт Dion с сервера? Комната сервера останется, но новую сервер сделать не сможет. Выданные логины работают до своего срока.')) return;
            const r = await api('/api/dion-account', { method: 'DELETE' });
            if (r.ok) {
                await loadSettings();
                showToast('Аккаунт Dion сервера убран');
            } else {
                showToast('Не удалось убрать аккаунт Dion сервера', 'error');
            }
        }

        // «Аккаунт VK сервера» (card p3-vk-server-calls, D2, D8; card p3-teams-guests: optional — the server enters as VK
        // Teams guests, the account is the reserve when VK closes guest entry): its state, the paste of a token or cookie,
        // «Убрать»; «С сервера» is offered while guests or the account give logins
        function renderVkAccount(st) {
            // card p3-vk-link: the account given or removed, or not taken by VK, switches the button of «Ссылки VK»
            if (lastCalls) lastCalls.vk_account = st;
            renderVkLinkMake();
            const state = (st && st.state) || 'none';
            const guests = (st && st.guests) || 'ok';
            const issued = (st && st.issued) || 0;
            // only «С сервера» uses the server's account (card p3-teams-links, the verify's V2): under the other ways it stays
            // the reserve whatever VK does with guests
            const used = state === 'ok' && guests === 'closed' && savedVkCalls === 'server' && savedProv !== 'dion';
            const line = document.getElementById('vkAccountState');
            if (line) {
                if (used) {
                    line.textContent = 'id ' + (st.user_id || '—') + ' · используется: VK не пускает гостей · выдано ' + issued + ' ' + loginsWord(issued) + vkCaptchaText(st.captcha);
                    line.style.color = 'var(--warn)';
                } else if (state === 'ok') {
                    line.textContent = 'id ' + (st.user_id || '—') + ' · запасной · выдано ' + issued + ' ' + loginsWord(issued) + vkCaptchaText(st.captcha);
                    line.style.color = st.captcha ? 'var(--warn)' : '';
                } else if (state === 'broken') {
                    line.textContent = vkRefusedText(st.refused);
                    line.style.color = 'var(--danger)';
                } else {
                    line.textContent = 'Нет. Сервер входит в звонки гостем. Аккаунт нужен, чтобы создавать и проверять ссылки VK, и как запасной, если VK не пустит гостя.';
                    line.style.color = '';
                }
            }
            const give = document.getElementById('vkAccountGive');
            if (give) give.style.display = state === 'ok' ? 'none' : '';
            const save = document.getElementById('vkAccountSaveBtn');
            if (save) save.style.display = state === 'ok' ? 'none' : '';
            const remove = document.getElementById('vkAccountRemoveBtn');
            if (remove) remove.style.display = state === 'none' ? 'none' : '';
            const note = document.getElementById('vkAccountNote');
            if (note) note.textContent = state !== 'ok'
                ? 'Запасной путь для «С сервера»: сервер войдёт через этот аккаунт, если VK закроет вход гостям. Им же сервер создаёт и проверяет ссылки VK. Хранится на сервере зашифрованным, в резервную копию попадает только с паролем.'
                : used
                    ? 'Сервер вернётся к гостям сам, как только VK снова их пустит. Им же сервер создаёт и проверяет ссылки VK. Хранится на сервере зашифрованным, в резервную копию попадает только с паролем.'
                    : 'Для «С сервера»: сервер войдёт через этот аккаунт, только если VK закроет вход гостям. Им же сервер создаёт и проверяет ссылки VK. Хранится на сервере зашифрованным, в резервную копию попадает только с паролем.';
            // card p3-dion: either provider is the other's reserve, so a working Dion account offers it too
            const offered = guests === 'ok' || state === 'ok' || dionWorksNow;
            const option = document.getElementById('vkCallsServerOption');
            if (option) option.disabled = !offered;
            const off = document.getElementById('vkCallsServerNote');
            if (off) off.style.display = offered ? 'none' : '';
        }

        // card p3-vk-url: why VK refused the account, from its status' `refused` (the server keeps VK's code and words: «API 18:
        // User was deleted or banned»; a pasted token VK called stale: «токен устарел»). swgPanel says the same (js/csqtt-guard.js).
        function vkRefusedText(why) {
            const code = (/API (\d+)/.exec(why || '') || [])[1];
            if (code === '18') return 'Не работает: VK пишет, что аккаунт удалён или заблокирован (API 18). Войдите другим аккаунтом.';
            if (code === '5' || code === '1116' || why === 'токен устарел') return 'Не работает: VK больше не принимает этот вход — из аккаунта вышли на всех устройствах, сменили пароль или убрали доступ. Войдите заново.';
            if (code === '17') return 'Не работает: VK просит подтвердить аккаунт (API 17) — войдите им на vk.com и сделайте, что он просит, затем войдите заново.';
            return 'Не работает: войдите заново' + (why ? ' (' + why + ')' : '');
        }

        // card p3-vk-url: when VK last asked the account for a captcha (its status' `captcha`, Unix s) — the server has no one to
        // solve it and waits; the time keeps the line true after the wait has ended
        function vkCaptchaText(at) {
            if (!at) return '';
            const when = new Date(at * 1000);
            const time = when.toLocaleTimeString('ru-RU', { hour: '2-digit', minute: '2-digit' });
            // another day's captcha says its date, so the line stays true on a reserve account VK has let guests back to
            const day = when.toDateString() === new Date().toDateString() ? '' : when.toLocaleDateString('ru-RU', { day: 'numeric', month: 'long' }) + ' ';
            return ' · VK попросил капчу ' + day + 'в ' + time + ' — сервер подождёт и попробует снова; если повторяется, войдите этим аккаунтом на vk.com';
        }

        function loginsWord(n) {
            const d10 = n % 10, d100 = n % 100;
            if (d10 === 1 && d100 !== 11) return 'логин';
            if (d10 >= 2 && d10 <= 4 && (d100 < 12 || d100 > 14)) return 'логина';
            return 'логинов';
        }

        async function saveVkAccount() {
            const input = document.getElementById('vkAccountInput');
            const raw = input ? input.value.trim() : '';
            if (!raw) return;
            const body = /^vk1\.a\./.test(raw) ? { token: raw, via: 'paste' } : { cookies: raw, via: 'paste' };
            const button = document.getElementById('vkAccountSaveBtn');
            if (button) button.disabled = true;
            const r = await api('/api/vk-account', { method: 'POST', body: JSON.stringify(body) });
            if (button) button.disabled = false;
            if (r.ok) {
                if (input) input.value = '';
                vkLinkWhy = '';
                renderVkAccount(await r.json());
                showToast('Аккаунт VK сервера задан');
            } else {
                showToast((await r.text()) || 'VK не принял аккаунт', 'error');
            }
        }

        async function removeVkAccount() {
            if (!confirm('Убрать аккаунт VK с сервера? Если VK закроет вход гостям, звонки «С сервера» раздаст только Dion — без него сервер перестанет их раздавать. Выданные логины работают до своего срока.')) return;
            const r = await api('/api/vk-account', { method: 'DELETE' });
            if (r.ok) {
                renderVkAccount(await r.json());
                await loadSettings();
                showToast('Аккаунт VK сервера убран');
            } else {
                showToast('Не удалось убрать аккаунт VK сервера', 'error');
            }
        }

        // `own`: a client's links shown for want of the server's are saved as the server's too («Ссылка VK» puts its link after them)
        async function autoSaveHubVkHashes(own = false) {
            const input = document.getElementById('hubVkHashesInput');
            const raw = input ? input.value.trim() : '';
            if (raw === (own && lastCalls ? lastCalls.own_vk_hashes || '' : sharedVkHashes)) return true;
            const r = await api('/api/settings', {
                method: 'POST',
                body: JSON.stringify({ vk_hashes: raw })
            });
            if (r.ok) {
                sharedVkHashes = raw;
                if (lastCalls) lastCalls.own_vk_hashes = raw;
                renderHubClientsList();
                renderVkLinkMake();
                return true;
            }
            return false;
        }

        async function applyHubVkTokenDirect() {
            // the server keeps no VK token (M-169): token mode hands out the owner's hashes, which the action checks
            promptBatchAction('token');
        }

        async function applyHubVkHashesDirect() {
            const input = document.getElementById('hubVkHashesInput');
            const raw = input ? input.value.trim() : '';
            const hashes = raw.split(',').map(s => s.trim()).filter(Boolean);
            if (!hashes.length || hashes.length > 6 || hashes.some(h => h.length < 16 || /\s/.test(h))) {
                showToast("Укажите от 1 до 6 корректных ссылок VK через запятую (каждая от 16 символов без пробелов)", "error");
                return;
            }
            await autoSaveHubVkHashes();
            promptBatchAction('hashes');
        }

        async function applyHubWorkersDirect() {
            if (limitValue('hubWorkersInput') === null) return;
            promptBatchAction('workers');
        }

        async function applyHubDeviceLimitDirect() {
            if (limitValue('hubDeviceLimitInput') === null) return;
            promptBatchAction('devices');
        }

        function renderHubClientsList(preservedChecked = null) {
            const container = document.getElementById('hubClientsList');
            if (!container) return;
            if (preservedChecked !== null) {
                hubSelectedPasswords.clear();
                preservedChecked.forEach(p => hubSelectedPasswords.add(p));
            }
            const allClients = window.clientsData || [];
            if (!allClients.length) {
                container.innerHTML = '<div style="color: var(--text-muted); text-align: center; padding: 24px;">Нет созданных клиентов</div>';
                updateHubSelectedCount();
                return;
            }

            const groupMap = new Map();
            (window.groupsData || []).forEach(g => {
                if (g && g.id) groupMap.set(g.id, g.name || '');
            });

            let displayClients = [];
            const q = currentHubFilterQuery;

            if (!q) {
                displayClients = allClients.map(c => ({
                    client: c,
                    groupName: c.group_id ? (groupMap.get(c.group_id) || '') : '',
                    score: 0
                }));
            } else {
                const bracketMatch = q.match(/^(.*?)\((.*?)\)(.*)$/);
                let mode = 'name_only';
                let namePart = '';
                let groupPart = '';

                if (bracketMatch) {
                    const outside = (bracketMatch[1] + ' ' + bracketMatch[3]).trim();
                    const inside = bracketMatch[2].trim();
                    if (!outside) {
                        mode = 'group_only';
                        groupPart = inside;
                    } else {
                        mode = 'name_and_group';
                        namePart = outside;
                        groupPart = inside;
                    }
                } else {
                    const openIdx = q.lastIndexOf('(');
                    if (openIdx !== -1) {
                        const outside = q.slice(0, openIdx).trim();
                        const inside = q.slice(openIdx + 1).trim();
                        if (!outside) {
                            mode = 'group_only';
                            groupPart = inside;
                        } else {
                            mode = 'name_and_group';
                            namePart = outside;
                            groupPart = inside;
                        }
                    } else {
                        mode = 'name_only';
                        namePart = q;
                    }
                }

                const scored = [];
                for (const c of allClients) {
                    const gName = c.group_id ? (groupMap.get(c.group_id) || '') : '';
                    const cName = c.name || 'Клиент';
                    let score = 0;

                    if (mode === 'name_only') {
                        score = calcMatchScore(cName, namePart);
                    } else if (mode === 'group_only') {
                        if (c.group_id && gName) {
                            if (!groupPart) {
                                score = 100;
                            } else {
                                score = calcMatchScore(gName, groupPart);
                            }
                        }
                    } else if (mode === 'name_and_group') {
                        const nScore = namePart ? calcMatchScore(cName, namePart) : 0;
                        const gScore = (groupPart && gName) ? calcMatchScore(gName, groupPart) : 0;
                        if (nScore > 0 && gScore > 0) {
                            score = 2000 + nScore + gScore;
                        } else if (nScore > 0) {
                            score = nScore;
                        } else if (gScore > 0) {
                            score = gScore;
                        }
                    }

                    if (score > 0) {
                        scored.push({ client: c, groupName: gName, score });
                    }
                }

                scored.sort((a, b) => b.score - a.score);
                displayClients = scored;
            }

            if (!displayClients.length) {
                container.innerHTML = `<div style="color: var(--text-muted); text-align: center; padding: 24px;">По запросу «<b>${esc(q)}</b>» ничего не найдено</div>`;
                updateHubSelectedCount();
                return;
            }

            container.innerHTML = displayClients.map(item => {
                const c = item.client;
                const groupName = item.groupName;
                const link = c.link || '';
                const hashes = String(c.vk_hashes || c.vk_hash || '').trim();
                let chips = `<span class="chip sm">${c.vk_token ? 'ссылки сервера' : hashes ? 'свои ссылки' : 'без ссылок'}</span>`;
                if (c.workers && c.workers >= 3) {
                    chips += `<span class="chip sm">потоки ${c.workers}</span>`;
                }
                if (c.device_limit_own) {
                    chips += `<span class="chip sm">подключений ${c.device_limit_own}</span>`;
                }
                const isChecked = hubSelectedPasswords.has(c.password);

                return `
                <div class="cell wrap-tags hub-row">
                    <input type="checkbox" class="hub-client-cb" value="${esc(c.password)}" ${isChecked ? 'checked' : ''} onchange="handleHubClientCbChange(this)" aria-label="${esc(c.name || 'Клиент')}">
                    <span class="grow">
                        <span class="t">${esc(c.name || 'Клиент')}${groupName ? ` <span class="s inline">· ${esc(groupName)}</span>` : ''}</span>
                        <span class="s mono ell">${esc(link)}</span>
                    </span>
                    <span class="tags">${chips}</span>
                    <button class="ib sm" onclick="copyHubClientLink('${esc(c.password)}', this)" title="Копировать ссылку" aria-label="Копировать ссылку">${ic('copy')}</button>
                    <button class="ib sm" onclick="openQrModalForClient('${esc(c.password)}')" title="QR-код" aria-label="QR-код">${ic('qr')}</button>
                </div>
                `;
            }).join('');

            updateHubSelectedCount();
        }

        function handleHubClientCbChange(cb) {
            if (cb.checked) {
                hubSelectedPasswords.add(cb.value);
            } else {
                hubSelectedPasswords.delete(cb.value);
            }
            updateHubSelectedCount();
        }

        function toggleSelectAllHubClients(checked) {
            const cbs = document.querySelectorAll('.hub-client-cb');
            cbs.forEach(cb => {
                cb.checked = checked;
                if (checked) {
                    hubSelectedPasswords.add(cb.value);
                } else {
                    hubSelectedPasswords.delete(cb.value);
                }
            });
            updateHubSelectedCount();
        }

        function updateHubSelectedCount() {
            const visibleCbs = document.querySelectorAll('.hub-client-cb');
            const checkedCount = hubSelectedPasswords.size;
            const countEl = document.getElementById('hubSelectedCount');
            if (countEl) countEl.textContent = `· выбрано ${checkedCount}`;
            const selectAll = document.getElementById('hubSelectAll');
            if (selectAll) {
                selectAll.checked = (visibleCbs.length > 0 && Array.from(visibleCbs).every(cb => cb.checked));
            }
        }

        async function copyHubClientLink(password, btn = null) {
            const client = (window.clientsData || []).find(c => c.password === password);
            if (!client) return;
            const link = client.link || '';
            if (!link) { showToast('Ссылка клиента недоступна', true); return; }
            if (await copyToClipboard(link)) {
                showToast("Ссылка скопирована");
                if (btn) {
                    const orig = btn.innerHTML;
                    btn.innerHTML = `<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" style="color: var(--ok);" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round"><polyline points="20 6 9 17 4 12"></polyline></svg>`;
                    setTimeout(() => { btn.innerHTML = orig; }, 1500);
                }
            } else {
                showToast("Не удалось скопировать", "error");
            }
        }

        let currentBatchAction = null;

        function promptBatchAction(action) {
            if (!hubSelectedPasswords.size) {
                const checkedCbs = Array.from(document.querySelectorAll('.hub-client-cb:checked'));
                checkedCbs.forEach(cb => hubSelectedPasswords.add(cb.value));
            }
            if (!hubSelectedPasswords.size) {
                showToast("Выберите хотя бы одного клиента", "error");
                return;
            }
            const count = hubSelectedPasswords.size;
            const titleEl = document.getElementById('batchConfirmTitle');
            const msgEl = document.getElementById('batchConfirmMessage');
            const submitBtn = document.getElementById('batchConfirmSubmitBtn');

            if (action === 'token') {
                const ownerHashes = (document.getElementById('hubVkHashesInput')?.value || sharedVkHashes || '').trim();
                if (!ownerHashes) {
                    showToast("Сначала укажите ссылки VK сервера", "error");
                    return;
                }
                titleEl.textContent = "Выдать ссылки сервера";
                msgEl.textContent = `Выбранные клиенты (${count} шт.) получат ссылки VK сервера? Их собственные ссылки VK будут очищены.`;
                submitBtn.textContent = "Выдать";
                submitBtn.className = "btn btn-primary";
            } else if (action === 'clear-token') {
                titleEl.textContent = "Не выдавать ссылки сервера";
                msgEl.textContent = `Выбранные клиенты (${count} шт.) перестанут получать ссылки VK сервера?`;
                submitBtn.textContent = "Выключить";
                submitBtn.className = "btn btn-danger";
            } else if (action === 'hashes') {
                const raw = (document.getElementById('hubVkHashesInput')?.value || sharedVkHashes || '').trim();
                const hashes = raw.split(',').map(s => s.trim()).filter(Boolean);
                if (!hashes.length || hashes.length > 6 || hashes.some(h => h.length < 16 || /\s/.test(h))) {
                    showToast("Укажите от 1 до 6 корректных ссылок VK через запятую (каждая от 16 символов без пробелов)", "error");
                    return;
                }
                titleEl.textContent = "Применить ссылки VK";
                msgEl.textContent = `Установить указанные ссылки VK для выбранных клиентов (${count} шт.)? Ссылки сервера им выдаваться не будут.`;
                submitBtn.textContent = "Применить ссылки";
                submitBtn.className = "btn btn-primary";
            } else if (action === 'clear-hashes') {
                titleEl.textContent = "Очистить ссылки VK";
                msgEl.textContent = `Очистить ссылки VK для выбранных клиентов (${count} шт.)?`;
                submitBtn.textContent = "Очистить ссылки";
                submitBtn.className = "btn btn-danger";
            } else if (action === 'workers') {
                const w = limitValue('hubWorkersInput');
                if (w === null) return;
                titleEl.textContent = "Установить число потоков";
                msgEl.textContent = w === 0
                    ? `Убрать собственное ограничение потоков у выбранных клиентов (${count} шт.)? У ключей в группе действует ограничение группы.`
                    : `Установить потоки (${w}) для выбранных клиентов (${count} шт.)?`;
                submitBtn.textContent = "Установить число потоков";
                submitBtn.className = "btn btn-primary";
            } else if (action === 'clear-workers') {
                titleEl.textContent = "Сбросить число потоков";
                msgEl.textContent = `Убрать собственное ограничение потоков у выбранных клиентов (${count} шт.)? У ключей в группе действует ограничение группы.`;
                submitBtn.textContent = "Сбросить число потоков";
                submitBtn.className = "btn btn-danger";
            } else if (action === 'devices' || action === 'clear-devices') {
                const n = action === 'devices' ? limitValue('hubDeviceLimitInput') : 0;
                if (n === null) return;
                titleEl.textContent = n ? "Установить число подключений" : "Сбросить число подключений";
                msgEl.textContent = n
                    ? `Установить подключений одновременно: ${n} для выбранных клиентов (${count} шт.)?`
                    : `Убрать собственное число подключений у выбранных клиентов (${count} шт.)? Будет действовать число группы или сервера.`;
                submitBtn.textContent = n ? "Установить" : "Сбросить";
                submitBtn.className = n ? "btn btn-primary" : "btn btn-danger";
            }
            currentBatchAction = action;
            submitBtn.onclick = executeBatchAction;
            document.getElementById('batchConfirmDlg').showModal();
        }

        async function executeBatchAction() {
            const action = currentBatchAction;
            if (!action) return;
            const checkedPasses = Array.from(hubSelectedPasswords);
            const clients = (window.clientsData || []).filter(c => checkedPasses.includes(c.password));

            const submitBtn = document.getElementById('batchConfirmSubmitBtn');
            submitBtn.disabled = true;
            submitBtn.textContent = "Применение...";

            let hashesVal = null;
            let tokenVal = null;
            let workersVal = null;
            let devicesVal = null;

            if (action === 'token') {
                tokenVal = true;
                hashesVal = '';
            } else if (action === 'clear-token') {
                tokenVal = false;
            } else if (action === 'hashes') {
                const raw = (document.getElementById('hubVkHashesInput')?.value || sharedVkHashes || '').trim();
                hashesVal = raw.split(',').map(s => s.trim()).filter(Boolean).join(',');
                tokenVal = false;
            } else if (action === 'clear-hashes') {
                hashesVal = '';
            } else if (action === 'workers') {
                workersVal = limitValue('hubWorkersInput') ?? 0;
            } else if (action === 'clear-workers') {
                workersVal = 0;
                setLimit('hubWorkersInput', 0);
            } else if (action === 'devices') {
                devicesVal = limitValue('hubDeviceLimitInput') ?? 0;
            } else if (action === 'clear-devices') {
                devicesVal = 0;
                setLimit('hubDeviceLimitInput', 0);
            }

            try {
                let successCount = 0;
                for (const c of clients) {
                    // no «days»: the term stays as it is, one that is over too
                    const payload = {
                        name: c.name || '',
                        group_id: c.group_id || '',
                        hash: (hashesVal !== null) ? hashesVal : (c.vk_hashes || c.vk_hash || ''),
                        vk_token: (tokenVal !== null) ? tokenVal : Boolean(c.vk_token),
                        peer_port: c.peer_port || window.serverDefaultPeerPort || 46000,
                        local_port: c.local_port || 0,
                        workers: (workersVal !== null) ? workersVal : (c.workers || 0),
                        ...(devicesVal !== null ? { device_limit: devicesVal } : {})
                    };
                    const r = await api("/api/clients/" + encodeURIComponent(c.password), {
                        method: "POST",
                        body: JSON.stringify(payload)
                    });
                    if (r.ok) {
                        successCount++;
                    }
                }
                document.getElementById('batchConfirmDlg').close();
                showToast(`Обновлено клиентов: ${successCount} из ${clients.length}`);
                await loadClients();
                renderHubClientsList();
                updateHubSelectedCount();
            } finally {
                submitBtn.disabled = false;
                submitBtn.className = "btn btn-primary";
                submitBtn.textContent = "Подтвердить";
                currentBatchAction = null;
            }
        }
        let logsLoadedOnce = false;
        let logsInFlight = false;
        async function loadLogs() {
            if (logsInFlight) return;
            const consoleElem = document.getElementById('logConsole');

            const selection = window.getSelection();
            const isSelecting = selection && selection.toString().length > 0 && consoleElem.contains(selection.anchorNode);

            if (isSelecting) {
                return;
            }

            logsInFlight = true;
            try {
                let r = await api("/api/logs"); if(!r.ok) return; let x = await r.json();
                document.getElementById('logFilePath').textContent = "Путь: " + x.path;
                document.getElementById('loggingActiveToggle').checked = x.active;

                const threshold = 30;
                const scrollBottom = consoleElem.scrollHeight - consoleElem.clientHeight;
                const isScrolledToBottom = (scrollBottom - consoleElem.scrollTop) <= threshold;

                const linesHtml = x.lines.map(line => {
                    let escLine = esc(line);
                    const match = escLine.match(/^\[([^\]]+)\]\s+\[([^\]]+)\]\s+(.*)$/);
                    if (match) {
                        const [, timestamp, level, message] = match;
                        const lvlClass = level.trim() === 'ERROR' ? 'log-err' : 'log-info';
                        return `<div class="log-line"><span class="log-time">[${timestamp}]</span><span class="log-lvl ${lvlClass}">${level}</span><span>${message}</span></div>`;
                    }
                    return `<div class="log-line"><span>${escLine}</span></div>`;
                }).join('');

                consoleElem.innerHTML = linesHtml;

                if (isScrolledToBottom || !logsLoadedOnce) {
                    consoleElem.scrollTop = consoleElem.scrollHeight;
                    logsLoadedOnce = true;
                }
            } catch (e) {
            } finally {
                logsInFlight = false;
            }
        }

        // card p3-server-panel-fixes: «Лицензия» — the texts as the app's «Лицензии» shows its files (reflowLicence in
        // AboutScreens.kt): a paragraph's 80-column breaks joined, an item, a label line, a copyright or an address kept
        // on a line of its own
        function reflowLicence(text) {
            const item = /^(\(?[0-9a-zA-Z]{1,3}[.)]\s|[-*\u2022]\s|-{3,}$|[A-Z][A-Za-z ]{0,24}:\s|Copyright|https?:\/\/)/;
            return text.replace(/\r\n/g, '\n').split(/\n\s*\n/).map((paragraph) => paragraph.split('\n').map((line) => line.trim())
                .filter(Boolean).reduce((out, line) => (out ? out + (item.test(line) ? '\n' : ' ') : '') + line.replace(/ {2,}/g, ' '), ''))
                .filter(Boolean).join('\n\n');
        }
        function openLicenceDlg() {
            const part = (title, text) => `<span class="sec">${title}</span><pre>${esc(reflowLicence(text))}</pre>`;
            const text = (id) => document.getElementById(id).textContent;
            // NOTICE's title line («CSQTT, SanityProtocol's build») in the panel's words (the operator, 2026-12-15)
            const notice = 'сборка SanityProtocol\n\n' + text('licenceNotice').replace(/^[^\n]*\n/, '');
            document.getElementById('licenceBody').innerHTML = part('CSQTT', notice) + part('PolyForm Noncommercial 1.0.0', text('licenceLicense'));
            const dlg = document.getElementById('licenceDlg');
            dlg.showModal();
            dlg.scrollTop = 0; // its first focusable is «Закрыть», at the end
        }

        // card p3-third-party: THIRD-PARTY.txt as ci/third-party.py writes it — «# licence · n», «- name version · from ·
        // where», a line indented by 4 is the content of what is above it, «= title» a text (the licence's own, a component's
        // own wording, a NOTICE) — read as the app reads it (ThirdParty.kt): one entry a component, its licences merged; the
        // server's alone, by name
        const THIRD_PARTY_OWN = ['(its own wording, below)', '(its licence files, below)'];
        const THIRD_PARTY_NOTICE = '(its NOTICE, below)';
        // a file of several licences names them («Licences: A, B»): the row shows them and the search finds them by them
        const THIRD_PARTY_CARRIES = 'Licences: ';
        function thirdPartyComponents(text) {
            const groups = [];
            let group = null, into = null;
            for (const line of text.replace(/\r\n/g, '\n').split('\n')) {
                if (line.startsWith('# ')) {
                    group = { title: line.slice(2).replace(/ · \d+$/, ''), entries: [], texts: {} };
                    groups.push(group);
                    into = null;
                } else if (!group) {
                    continue;
                } else if (line.startsWith('- ')) {
                    const [name, from, where] = line.slice(2).split(' · ');
                    const entry = { name, from, where: (where || '').split(', '), lines: [] };
                    group.entries.push(entry);
                    into = entry.lines;
                } else if (line.startsWith('= ')) {
                    into = group.texts[line.slice(2)] = [];
                } else if (into && (line.startsWith('    ') || line === '')) {
                    into.push(line.slice(4));
                }
            }
            const byKey = new Map();
            for (const g of groups) {
                for (const e of g.entries) {
                    const lines = e.lines.filter(Boolean);
                    const own = lines.some((l) => THIRD_PARTY_OWN.includes(l)) ? g.texts[e.name] : null;
                    const key = e.name + '|' + e.from;
                    const c = byKey.get(key) || { name: e.name, from: e.from, where: e.where, licences: [], notes: [], notices: [] };
                    const carries = lines.find((l) => l.startsWith(THIRD_PARTY_CARRIES));
                    c.licences.push({
                        title: g.title,
                        lines: lines.filter((l) => !THIRD_PARTY_OWN.includes(l) && l !== THIRD_PARTY_NOTICE && !l.startsWith('Note: ')
                            && !l.startsWith(THIRD_PARTY_CARRIES)),
                        text: (own || g.texts[g.title] || []).join('\n').trim(),
                        includes: carries ? carries.slice(THIRD_PARTY_CARRIES.length).split(', ') : [],
                    });
                    for (const l of lines) if (l.startsWith('Note: ') && !c.notes.includes(l.slice(6))) c.notes.push(l.slice(6));
                    const notice = lines.includes(THIRD_PARTY_NOTICE) && g.texts['NOTICE of ' + e.name];
                    if (notice && !c.notices.includes(notice.join('\n').trim())) c.notices.push(notice.join('\n').trim());
                    byKey.set(key, c);
                }
            }
            return [...byKey.values()].filter((c) => c.where.includes('server'))
                .sort((a, b) => a.name.toLowerCase().localeCompare(b.name.toLowerCase()) || a.from.localeCompare(b.from));
        }
        const thirdPartyTitle = (t) => t === 'Several licences in one file' ? 'Несколько лицензий в одном файле' : t;
        const thirdPartyNames = (c) => [...new Set(c.licences.flatMap((l) => l.includes.length ? l.includes : [thirdPartyTitle(l.title)]))];
        let thirdParty = null;
        // a row's copyright lines and texts are drawn when it is first opened: 240 licence texts at once would be most of a
        // megabyte of page
        function thirdPartyDetail(c) {
            const pre = (text) => '<pre>' + esc(reflowLicence(text)) + '</pre>';
            const lines = [...new Set(c.licences.flatMap((l) => l.lines))].map((l) => '<span class="s tp-l">' + esc(l) + '</span>').join('')
                + c.notes.map((n) => '<span class="s">' + esc(n) + '</span>').join('');
            const texts = c.licences.map((l) => '<span class="sec">' + esc(c.licences.length > 1 ? thirdPartyTitle(l.title) : 'Текст лицензии') + '</span>' + pre(l.text)).join('')
                + c.notices.map((n) => '<span class="sec">NOTICE</span>' + pre(n)).join('');
            return '<div class="tp-d">' + lines + texts + '</div>';
        }
        function renderThirdParty() {
            const body = document.getElementById('thirdPartyBody');
            body.innerHTML = thirdParty.map((c, i) => '<details class="tp-c" data-i="' + i + '"><summary><span class="grow"><span class="t">'
                + esc(c.name) + '</span><span class="s">' + esc(thirdPartyNames(c).join(' + ') + ' · ' + c.from)
                + '</span></span><svg class="ic" aria-hidden="true"><use href="#i-chevron-right"></use></svg></summary></details>').join('')
                + '<p class="s" id="thirdPartyNone" style="display: none">Ничего не найдено</p>';
            body.querySelectorAll('details.tp-c').forEach((d) => d.addEventListener('toggle', () => {
                if (d.open && !d.dataset.drawn) {
                    d.insertAdjacentHTML('beforeend', thirdPartyDetail(thirdParty[Number(d.dataset.i)]));
                    d.dataset.drawn = '1';
                }
            }));
            document.getElementById('thirdPartyLead').textContent = 'Из чего собран сервер, у каждого компонента — его лицензия. Компонентов: ' + thirdParty.length + '.';
        }
        // as the app's search: a name or a licence's name that holds what is typed, any case
        function filterThirdParty(query) {
            if (!thirdParty) return;
            const q = query.trim().toLowerCase();
            let shown = 0;
            document.querySelectorAll('#thirdPartyBody details.tp-c').forEach((d) => {
                const c = thirdParty[Number(d.dataset.i)];
                const hit = !q || c.name.toLowerCase().includes(q)
                    || c.licences.some((l) => l.title.toLowerCase().includes(q) || l.includes.some((n) => n.toLowerCase().includes(q)));
                d.style.display = hit ? '' : 'none';
                if (hit) shown++;
            });
            document.getElementById('thirdPartyNone').style.display = shown > 0 ? 'none' : '';
        }
        async function openThirdPartyDlg() {
            const dlg = document.getElementById('thirdPartyDlg');
            const body = document.getElementById('thirdPartyBody');
            if (!thirdParty) {
                body.textContent = 'Загрузка…';
                try {
                    const res = await api('/api/third-party');
                    if (!res.ok) throw new Error(String(res.status));
                    thirdParty = thirdPartyComponents(await res.text());
                    renderThirdParty();
                    // what was typed while the list came, or before a failed load (the verify's finding 6)
                    filterThirdParty(document.getElementById('thirdPartySearch').value);
                } catch (e) {
                    thirdParty = null;
                    body.textContent = 'Не удалось загрузить список. Откройте ещё раз.';
                }
            }
            if (!dlg.open) dlg.showModal();
            dlg.scrollTop = 0;
        }

        // card p3-ice-in-channel (plan §3b.3) and p3-server-panel-fixes (the operator, 2026-12-15: «A, card 6's row words»):
        // «Защита от сканеров» — two switches, «Только приложения с проверкой» (the lock, on DTLS) and «Без WRAP» (WRAP refused), each with its
        // line and its (?) — the keys it cuts (or would), and the unknown addresses under the lock's; the keys again in the
        // question before either is switched on
        let iceLock = { on: true, dtls_only: true, keys: [], unknown: 0, since: 0 };
        let iceConfirmWhich = 'dtls';
        function plural(n, one, few, many) {
            const tens = n % 100, ones = n % 10;
            return tens >= 11 && tens <= 14 ? many : ones === 1 ? one : ones >= 2 && ones <= 4 ? few : many;
        }
        function iceDaysAgo(at) {
            const days = Math.floor((Date.now() / 1000 - at) / 86400);
            return days <= 0 ? 'сегодня' : days === 1 ? 'вчера' : `${days} ${plural(days, 'день', 'дня', 'дней')} назад`;
        }
        // the keys a switch cuts: 'dtls' — an app without checks, a phone's clock off; 'wrap' — a WRAP start
        function iceKeys(which) {
            return (iceLock.keys || []).filter((key) => which === 'dtls' ? key.old_app || key.clock_off : key.wrap);
        }
        // one row a key and reason, most recent first
        function iceLockRows(which) {
            const rows = [];
            for (const key of iceKeys(which)) {
                const name = key.name || 'Клиент';
                if (which === 'wrap') {
                    rows.push(key.old_app
                        ? { name, at: key.wrap, icon: 'user', reason: 'Старое приложение', fix: 'Старое приложение подключается по WRAP. Нужно обновить.' }
                        : { name, at: key.wrap, icon: 'link', reason: 'Выбран WRAP-SRTP', fix: 'В профиле выбран WRAP-SRTP. Нужно выбрать DTLS-SRTP.' });
                    continue;
                }
                if (key.old_app) rows.push({ name, at: key.old_app, icon: 'user', reason: 'Старое приложение', fix: 'Старое приложение. Нужно обновить.' });
                if (key.clock_off) rows.push({ name, at: key.clock_off, icon: 'clock', reason: 'Часы на телефоне сбиты', fix: 'Часы на телефоне сбиты. Нужно включить автоматическое время.' });
            }
            return rows.sort((a, b) => b.at - a.at);
        }
        function iceRowCell(row, full) {
            return `<div class="cell dense"><svg class="ic" aria-hidden="true"><use href="#i-${row.icon}"></use></svg>`
                + `<span class="grow"><span class="t">${esc(row.name)}</span><span class="s">${full ? row.fix : row.reason}</span></span>`
                + `<span class="chip sm">${iceDaysAgo(row.at)}</span></div>`;
        }
        const iceSinceText = () => sinceText(iceLock.since);
        function sinceText(at) {
            if (!at || Date.now() / 1000 - at >= 7 * 86400) return '';
            return `Счёт идёт с ${dayMonth(at)}, меньше 7 дней.`;
        }
        function iceLine(iconId, lineId, icon, text) {
            document.getElementById(iconId)?.setAttribute('href', `#i-${icon}`);
            const line = document.getElementById(lineId);
            if (line) line.textContent = text;
        }
        function renderIceLock(view) {
            if (!view) return;
            iceLock = view;
            const lock = document.getElementById('iceLockToggle');
            if (lock) lock.checked = !!view.on;
            const dtlsOnly = document.getElementById('dtlsOnlyToggle');
            if (dtlsOnly) dtlsOnly.checked = !!view.dtls_only;
            const n = iceKeys('dtls').length, w = iceKeys('wrap').length;
            if (view.on) {
                iceLine('iceLockIcon', 'iceLockLine', 'alert', n
                    ? `${n} ${plural(n, 'ключ не подключается', 'ключа не подключаются', 'ключей не подключаются')} по DTLS`
                    : `Неизвестных отклонено: ${view.unknown}`);
            } else {
                iceLine('iceLockIcon', 'iceLockLine', n ? 'alert' : 'check', n
                    ? `${n} ${plural(n, 'ключ не сможет', 'ключа не смогут', 'ключей не смогут')} подключиться по DTLS`
                    : 'Старых приложений нет');
            }
            if (view.dtls_only) {
                iceLine('dtlsOnlyIcon', 'dtlsOnlyLine', w ? 'alert' : 'check', w
                    ? `${w} ${plural(w, 'ключ не подключается', 'ключа не подключаются', 'ключей не подключаются')} по WRAP`
                    : 'По WRAP никто не подключался');
            } else {
                iceLine('dtlsOnlyIcon', 'dtlsOnlyLine', w ? 'info' : 'check', w
                    ? `WRAP работает: по нему ${plural(w, 'подключается', 'подключаются', 'подключаются')} ${w} ${plural(w, 'ключ', 'ключа', 'ключей')}`
                    : 'WRAP работает, по нему никто не подключался');
            }
            const since = document.getElementById('iceLockSince');
            if (since) {
                since.textContent = iceSinceText();
                since.hidden = !since.textContent;
            }
        }
        function openIceLockDlg(which) {
            const dtls = which === 'dtls';
            const on = dtls ? iceLock.on : iceLock.dtls_only;
            const rows = iceLockRows(which);
            document.getElementById('iceLockDlgTitle').textContent = dtls
                ? (on ? 'Кто не подключается по DTLS' : 'Кто не сможет подключиться по DTLS')
                : (on ? 'Кто не подключается по WRAP' : 'Кто подключается по WRAP');
            const none = dtls
                ? ['Старых приложений нет', 'За последние 7 дней все ключи подключались новым приложением с верными часами.']
                : ['По WRAP никто не подключался', 'За последние 7 дней ни один ключ не подключался по WRAP.'];
            const keys = rows.length
                ? '<div class="cell-title">Ключи за последние 7 дней</div>' + rows.map((row) => iceRowCell(row, true)).join('')
                : `<div class="cell dense"><svg class="ic" aria-hidden="true"><use href="#i-check"></use></svg><span class="grow"><span class="t">${none[0]}</span><span class="s">${none[1]}</span></span></div>`;
            let more = '';
            if (dtls) {
                more = `<div class="cells" style="margin-top: 12px;"><div class="cell dense"><svg class="ic" aria-hidden="true"><use href="#i-alert"></use></svg><span class="grow">`
                    + `<span class="t">Неизвестные адреса: ${iceLock.unknown}</span><span class="s">`
                    + (on ? 'С запуска сервера. Защита им не ответила: это сканеры или старые приложения.'
                        : 'С запуска сервера. Не назвали ни одного ключа — скорее всего, сканеры.')
                    + '</span></span></div></div>';
            } else if (!on && rows.length) {
                more = '<span class="hint">Пока WRAP работает, эти ключи подключаются. С «Без WRAP» — нет.</span>';
            }
            const since = iceSinceText();
            document.getElementById('iceLockDlgBody').innerHTML = `<div class="cells">${keys}</div>${more}`
                + (since ? `<span class="hint">${since}</span>` : '');
            document.getElementById('iceLockDlg').showModal();
        }
        async function toggleIceSwitch(which) {
            const dtls = which === 'dtls';
            const toggle = document.getElementById(dtls ? 'iceLockToggle' : 'dtlsOnlyToggle');
            const on = toggle.checked;
            const rows = iceLockRows(which);
            const young = youngCount(iceLock.since);
            if (on && (rows.length || young)) {
                // the switch stays off until the owner says so in the question
                toggle.checked = false;
                const count = iceKeys(which).length;
                const they = count === 1 ? 'он не подключится' : 'они не подключатся';
                const came = plural(count, 'ключ подключался', 'ключа подключались', 'ключей подключались');
                document.getElementById('iceLockConfirmTitle').textContent = dtls ? 'Включить «Только приложения с проверкой»?' : 'Выключить WRAP?';
                document.getElementById('iceLockConfirmText').textContent = (!rows.length
                    ? youngText(iceLock.since) + (dtls
                        ? ' Ключи со старым приложением не подключатся по DTLS, пока его не обновят.'
                        : ' Ключи, которые подключаются по WRAP, не подключатся, пока в профиле не выберут DTLS-SRTP или не обновят приложение.')
                    : dtls
                    ? `${count} ${came} за последние 7 дней старым приложением или со сбитыми часами. С проверкой ${they} по DTLS, пока это не исправят.`
                    : `${count} ${came} за последние 7 дней по WRAP. Без WRAP ${they}, пока в профиле не выберут DTLS-SRTP или не обновят приложение.`)
                    + (rows.length && young ? ' ' + youngText(iceLock.since) : '')
                    + (dtls && !iceLock.dtls_only ? ' По WRAP подключатся, пока он работает.' : '')
                    + ' Уже подключённые останутся до переподключения.';
                document.getElementById('iceLockConfirmBtn').textContent = dtls ? 'Включить' : 'Выключить WRAP';
                document.getElementById('iceLockConfirmBtn').onclick = confirmIceLock;
                document.getElementById('iceLockConfirmKeys').innerHTML = rows.map((row) => iceRowCell(row, false)).join('')
                    || noneSince(iceLock.since, dtls ? 'старых приложений не было' : 'по WRAP никто не подключался');
                iceConfirmWhich = which;
                document.getElementById('iceLockConfirmDlg').showModal();
                return;
            }
            await saveIceSwitch(which, on);
        }
        async function confirmIceLock() {
            document.getElementById('iceLockConfirmDlg').close();
            await saveIceSwitch(iceConfirmWhich, true);
        }
        async function saveIceSwitch(which, on) {
            const dtls = which === 'dtls';
            const toggle = document.getElementById(dtls ? 'iceLockToggle' : 'dtlsOnlyToggle');
            toggle.disabled = true;
            const r = await api('/api/settings', { method: 'POST', body: JSON.stringify(dtls ? { ice_lock: on } : { dtls_only: on }) });
            toggle.disabled = false;
            if (!r.ok) {
                toggle.checked = !!(dtls ? iceLock.on : iceLock.dtls_only);
                showToast('Не удалось сохранить', 'error');
                return;
            }
            showToast(`${dtls ? '«Только приложения с проверкой»' : '«Без WRAP»'}: ${on ? 'включено' : 'выключено'}`);
            await loadSettings();
        }

        // «Доступ устройств» and «Настройки клиентов» (card p3-controls-panel; swg-panel docs/OWNER-CONTROLS-PLAN.md §2, §4–§6)
        const dayMonth = (seconds) => new Date(seconds * 1000).toLocaleDateString('ru-RU', { day: 'numeric', month: 'long' });
        let savedDeviceLimit = 3;
        let savedClientSet = {};
        const ownerSwitches = {};
        const OWNER_SWITCHES = {
            strict: {
                field: 'strict_apps', id: 'strictApps', on: 'Старые приложения больше не подключатся', off: 'Подключаются любые приложения',
                ask: 'Пускать только новые приложения?',
                then: 'Те, что подключены старым приложением, отключатся сразу.',
                note: 'Приложение само сообщает серверу, что соблюдает ограничения; проверить это сервер не может.'
            },
            bind: {
                field: 'bind_devices', id: 'bindDevices', on: 'Привязка к устройству включена', off: 'Привязка к устройству выключена',
                ask: 'Включить привязку к устройству?',
                then: 'Старое приложение не сообщает, что это за устройство, и привязать его нельзя.',
                note: 'Отвязать устройство можно в окне ключа.'
            }
        };
        function renderOwnerControls(x) {
            const limit = document.getElementById('server_device_limit');
            // a switch reads the settings again: what is typed and not saved yet stays
            const typed = limit.value !== '' && limit.value !== String(savedDeviceLimit);
            savedDeviceLimit = x.device_limit || 3;
            if (!typed) limit.value = String(savedDeviceLimit);
            serverDeviceLimitChanged();
            ownerSwitches.strict = x.strict_apps;
            renderOwnerSwitch('strict');
            renderBindSwitch(x.bind_devices);
            const since = document.getElementById('ownerSwitchSince');
            since.textContent = sinceText(ownerSwitches.strict.since);
            since.hidden = !since.textContent;
            const edited = !sameClientSet(typedClientSet(), savedClientSet);
            savedClientSet = x.client_set || {};
            if (!edited) showClientSet();
            nameServerValues();
            clientSetChanged();
        }
        function renderBindSwitch(view) {
            ownerSwitches.bind = view;
            renderOwnerSwitch('bind');
            const { own_groups: groups, own_keys: keys } = view;
            const own = [groups && `${groups} ${plural(groups, 'группы', 'групп', 'групп')}`, keys && `${keys} ${plural(keys, 'ключа', 'ключей', 'ключей')}`].filter(Boolean);
            document.getElementById('bindOwnCounts').textContent = 'Это настройка по умолчанию.' + (own.length ? ` Своя настройка: у ${own.join(' и ')}.` : ' Свою можно задать в окне группы или ключа.');
        }
        function renderOwnerSwitch(which) {
            const { on, keys } = ownerSwitches[which], id = OWNER_SWITCHES[which].id, n = keys.length;
            const toggle = document.getElementById(id + 'Toggle');
            toggle.checked = on;
            toggle.disabled = false; // until the settings are read it could not name who would be cut off
            // the last 7 days: a key whose app was updated since is still among them
            iceLine(id + 'Icon', id + 'Line', n ? 'alert' : 'check', !n ? noOldApps(which)
                : on ? `${n} ${plural(n, 'ключ приходил', 'ключа приходили', 'ключей приходили')} старым приложением`
                : `${n} ${plural(n, 'ключ подключался', 'ключа подключались', 'ключей подключались')} старым приложением`);
        }
        // some keys have their own binding: the list is only of those the server's switch decides, and says so
        const ownBindings = (which) => which === 'bind' && (ownerSwitches.bind.own_groups || ownerSwitches.bind.own_keys);
        const noOldApps = (which) => ownBindings(which) ? 'Среди ключей, которых это касается, старых приложений нет' : 'Старых приложений нет';
        const ownerSwitchRows = (which) => ownerSwitches[which].keys.map((key) => ({
            name: key.name || 'Клиент', at: key.at, icon: 'user', reason: 'Старое приложение', fix: 'Старое приложение. Нужно обновить.'
        }));
        function openOwnerSwitchDlg(which) {
            const { on, since } = ownerSwitches[which], rows = ownerSwitchRows(which), said = sinceText(since);
            document.getElementById('iceLockDlgTitle').textContent = on ? 'Кто приходил старым приложением' : 'Кто не сможет подключиться';
            document.getElementById('iceLockDlgBody').innerHTML = '<div class="cells">' + (rows.length
                ? '<div class="cell-title">Ключи за последние 7 дней</div>' + rows.map((row) => iceRowCell(row, true)).join('')
                : `<div class="cell dense">${ic('check')}<span class="grow"><span class="t">${noOldApps(which)}</span><span class="s">За последние 7 дней ${ownBindings(which) ? 'эти' : 'все'} ключи подключались новым приложением.</span></span></div>`)
                + `</div><span class="hint">${OWNER_SWITCHES[which].note}${said ? ' ' + said : ''}</span>`;
            document.getElementById('iceLockDlg').showModal();
        }
        // old apps are noted for less than 7 days: whoever has not come since is not among them, so the question is asked all the same
        const youngCount = (since) => since > 0 && Date.now() / 1000 - since < 7 * 86400;
        const noneSince = (since, none) => `<div class="cell dense">${ic('check')}<span class="grow"><span class="t">С ${dayMonth(since)} ${none}</span></span></div>`;
        const youngText = (since) => `Счёт идёт только с ${dayMonth(since)}: кто не подключался с тех пор, в списке нет.`;
        function toggleOwnerSwitch(which) {
            const own = OWNER_SWITCHES[which], toggle = document.getElementById(own.id + 'Toggle');
            const on = toggle.checked, rows = ownerSwitchRows(which), n = rows.length;
            const since = ownerSwitches[which].since, young = youngCount(since);
            if (on && (n || young)) {
                // the switch stays off until the owner says so in the question
                toggle.checked = false;
                document.getElementById('iceLockConfirmTitle').textContent = own.ask;
                document.getElementById('iceLockConfirmText').textContent = n
                    ? `${n} ${plural(n, 'ключ подключался', 'ключа подключались', 'ключей подключались')} за последние 7 дней старым приложением: ${n === 1 ? 'он не подключится' : 'они не подключатся'}, пока приложение не обновят. ${own.then}${young ? ' ' + youngText(since) : ''}`
                    : `${youngText(since)} Старые приложения не подключатся, пока их не обновят.`;
                const btn = document.getElementById('iceLockConfirmBtn');
                btn.textContent = 'Включить';
                btn.onclick = () => { document.getElementById('iceLockConfirmDlg').close(); saveOwnerSwitch(which, true); };
                document.getElementById('iceLockConfirmKeys').innerHTML = rows.map((row) => iceRowCell(row, false)).join('')
                    || noneSince(since, 'старых приложений не было');
                document.getElementById('iceLockConfirmDlg').showModal();
                return;
            }
            if (!on && which === 'bind') {
                toggle.checked = true;
                const { own_groups, own_keys } = ownerSwitches.bind;
                showConfirm('Выключить привязку?', (own_groups || own_keys
                    ? 'Сервер забудет привязки ключей, для которых своя настройка не задана ни у ключа, ни у его группы: они заработают на любых устройствах.'
                    : 'Сервер забудет все привязки: ключи заработают на любых устройствах.') + ' Если включить её снова, места займут те, кто подключится первым.',
                    'Выключить', 'btn-danger', () => saveOwnerSwitch(which, false));
                return;
            }
            saveOwnerSwitch(which, on);
        }
        async function saveOwnerSwitch(which, on) {
            const own = OWNER_SWITCHES[which], toggle = document.getElementById(own.id + 'Toggle');
            toggle.disabled = true;
            const r = await api('/api/settings', { method: 'POST', body: JSON.stringify({ [own.field]: on }) });
            toggle.disabled = false;
            if (!r.ok) {
                renderOwnerSwitch(which);
                showToast('Не удалось сохранить', 'error');
                return;
            }
            showToast(on ? own.on : own.off);
            await loadSettings();
        }
        function serverDeviceLimitChanged() {
            const n = limitValue('server_device_limit');
            document.getElementById('saveDeviceLimitBtn').disabled = n === null || n === savedDeviceLimit;
        }
        async function saveServerDeviceLimit() {
            const n = limitValue('server_device_limit');
            if (n === null) return;
            const r = await api('/api/settings', { method: 'POST', body: JSON.stringify({ device_limit: n }) });
            if (!r.ok) { showToast('Не удалось сохранить', 'error'); return; }
            savedDeviceLimit = n;
            serverDeviceLimitChanged();
            showToast(`Подключений одновременно: ${n}`);
            loadClients();
        }
        // field by field: the server gives them in an order of its own
        const sameClientSet = (a, b) => ['calls', 'prov', 'streams', 'dns', 'lan'].every((field) => a[field] === b[field]);
        // what is set, as the server takes it: a key only for what the owner fixed
        function typedClientSet() {
            const value = (id) => document.getElementById(id).value, set = {};
            if (value('setCalls')) set.calls = true;
            if (value('setProv')) set.prov = true;
            if (value('setStreams')) set.streams = value('setStreams') === 'count' ? Number(value('setStreamsCount')) : 0;
            if (value('setDns')) set.dns = true;
            if (value('setLan')) set.lan = value('setLan') === 'on';
            return set;
        }
        function showClientSet() {
            const set = savedClientSet, put = (id, value) => { document.getElementById(id).value = value; };
            put('setCalls', set.calls ? 'server' : '');
            put('setProv', set.prov ? 'server' : '');
            put('setStreams', set.streams === undefined ? '' : set.streams === 0 ? '0' : 'count');
            put('setStreamsCount', set.streams || '');
            put('setDns', set.dns ? 'server' : '');
            put('setLan', set.lan === undefined ? '' : set.lan ? 'on' : 'off');
        }
        // each «as on the server» names what the server has now
        function nameServerValues() {
            const name = (id, value) => { document.getElementById(id).textContent = `Как на сервере: ${value}`; };
            name('setCallsServer', { hashes: '«По ссылкам»', server: '«С сервера»' }[savedVkCalls] || '«Свой звонок»');
            name('setProvServer', savedProv === 'dion' ? 'Dion' : 'VK');
            const dns = document.querySelector(`#dns_provider option[value="${savedDnsProvider}"]`);
            name('setDnsServer', savedDnsProvider === 'custom' || !dns ? savedManualDns : dns.textContent);
        }
        function clientSetChanged() {
            const count = document.getElementById('setStreams').value === 'count';
            document.getElementById('setStreamsCount').style.display = count ? '' : 'none';
            document.getElementById('setStreamsHint').style.display = count ? '' : 'none';
            const ok = !count || limitValue('setStreamsCount') !== null;
            document.getElementById('saveClientSetBtn').disabled = !ok || sameClientSet(typedClientSet(), savedClientSet);
            document.getElementById('clientSetOldApps').style.display = ownerSwitches.strict?.on ? 'none' : '';
        }
        async function saveClientSet() {
            const set = typedClientSet();
            const r = await api('/api/settings', { method: 'POST', body: JSON.stringify({ client_set: set }) });
            if (!r.ok) { showToast('Не удалось сохранить', 'error'); return; }
            savedClientSet = set;
            clientSetChanged();
            showToast('Настройки клиентов сохранены');
        }

        async function toggleLoggingActive() {
            const active = document.getElementById('loggingActiveToggle').checked;
            let r = await api("/api/logs/toggle", {
                method: "POST",
                body: JSON.stringify({ active })
            });
            if (r.ok) {
                showToast(active ? "Логирование включено" : "Логирование выключено");
            }
        }

        async function clearLogs() {
            if (!confirm("Вы действительно хотите очистить всю историю логов?")) return;
            let r = await api("/api/logs/clear", {method: "POST"});
            if (r.ok) {
                document.getElementById('logConsole').textContent = '';
                showToast("История логов очищена");
            }
        }

        async function animateSavedButton(button, normalText) {
            button.classList.add('save-success');
            button.textContent = 'Успешно!';
            await new Promise(resolve => setTimeout(resolve, 700));
            button.classList.remove('save-success', 'saving');
            button.textContent = normalText;
            updateSettingsDirtyState();
        }

        async function saveMainPassword() {
            const button = document.getElementById('saveMainPasswordBtn');
            if (!button || button.disabled) return;
            button.classList.add('saving'); button.disabled = true;
            const value = document.getElementById('mainpass').value;
            const response = await api('/api/settings', {
                method: 'POST', body: JSON.stringify({ main_password: value })
            });
            if (!response.ok) {
                button.classList.remove('saving');
                showToast(await response.text(), 'error');
                updateSettingsDirtyState();
                return;
            }
            const result = await response.json();
            savedMainPassword = value;
            setRestartRequired(result.restart_required);
            await animateSavedButton(button, 'Сохранить');
        }

        async function saveDnsSettings() {
            const button = document.getElementById('saveDnsBtn');
            const provider = document.getElementById('dns_provider')?.value || '';
            if (!button || button.disabled) return;
            let payload;
            if (provider === 'custom') {
                const value = document.getElementById('dns_manual')?.value || '';
                const addresses = value.split(',');
                const valid = value === value.trim()
                    && !value.includes(' ')
                    && (addresses.length === 1 || addresses.length === 2)
                    && addresses.every(address => {
                        const octets = address.split('.');
                        return octets.length === 4
                            && octets.every(octet => /^[0-9]{1,3}$/.test(octet) && Number(octet) <= 255);
                    });
                if (!valid) {
                    showToast('Введите один или два IPv4-адреса через запятую без пробелов', 'error');
                    return;
                }
                payload = {
                    dns_provider: 'custom',
                    dns_primary: addresses[0],
                    dns_secondary: addresses[1] || ''
                };
            } else {
                payload = { dns_provider: provider };
            }
            button.classList.add('saving'); button.disabled = true;
            const response = await api('/api/settings', {
                method: 'POST', body: JSON.stringify(payload)
            });
            if (!response.ok) {
                button.classList.remove('saving');
                showToast(await response.text(), 'error');
                updateSettingsDirtyState();
                return;
            }
            const result = await response.json();
            savedDnsProvider = provider;
            savedManualDns = provider === 'custom'
                ? [payload.dns_primary, payload.dns_secondary].filter(Boolean).join(',')
                : savedManualDns;
            nameServerValues();
            setRestartRequired(result.restart_required);
            await animateSavedButton(button, 'Применить');
        }
        async function saveAutoRestartInterval() {
            const button = document.getElementById('saveAutoRestartIntervalBtn');
            if (!button || button.disabled) return;
            const hours = Number(document.getElementById('auto_restart_interval').value);
            if (![0, 12, 24, 48, 72].includes(hours)) {
                showToast('Выберите допустимый интервал перезапуска', 'error');
                return;
            }
            button.classList.add('saving'); button.disabled = true;
            const response = await api('/api/settings', {
                method: 'POST', body: JSON.stringify({ auto_restart_interval_hours: hours })
            });
            if (!response.ok) {
                button.classList.remove('saving');
                showToast(await response.text(), 'error');
                updateSettingsDirtyState();
                return;
            }
            savedAutoRestartInterval = hours;
            await animateSavedButton(button, 'Сохранить');
        }
        async function executeReboot() {
            document.getElementById('rebootDlg').close();
            const response = await api("/api/reboot", {method: "POST"});
            if (!response.ok) {
                showToast("Не удалось подготовить перезапуск", "error");
                return;
            }
            showToast("Сервер перезапускается...");
            setTimeout(() => location.reload(), 3000);
        }
        async function logout() { await api("/api/logout", {method: "POST"}); sessionStorage.clear(); location.reload(); }

        // ── S9 (card p3-b8-notices): «Сообщения», the owner's messages to the clients. The form and the edit sheet share
        // their helpers by an id prefix: 'notice' (the form) and 'noticeEdit' (the sheet). A message's text reaches the
        // page as text only (textContent), never as markup.
        const NOTICES_MAX = 20;
        let noticeItems = [];
        let noticeClients = [];
        let noticeGroups = [];
        let noticeEditing = null;
        const noticePicked = { notice: new Set(), noticeEdit: new Set() };
        const noticeShortDate = new Intl.DateTimeFormat('ru-RU', { day: 'numeric', month: 'short' });
        const noticeLongDate = new Intl.DateTimeFormat('ru-RU', { day: 'numeric', month: 'long' });

        function noticePlural(n, one, few, many) {
            const tens = n % 100, ones = n % 10;
            if (tens >= 11 && tens <= 14) return many;
            return ones === 1 ? one : ones >= 2 && ones <= 4 ? few : many;
        }

        async function loadNotices(listOnly) {
            try {
                const [n, c, g] = await Promise.all([
                    api('/api/notices'),
                    listOnly ? null : api('/api/clients'),
                    listOnly ? null : api('/api/groups'),
                ]);
                if (n.ok) noticeItems = (await n.json()).notices || [];
                if (g && g.ok) noticeGroups = (await g.json()).map(x => ({ id: x.id, name: x.name, count: x.member_count || 0 }));
                if (c && c.ok) {
                    noticeClients = (await c.json())
                        .map(x => ({ password: x.password, name: x.is_owner ? 'Владелец' : (x.name || 'Без имени'), group: x.group_id || '', owner: !!x.is_owner }))
                        .sort((a, b) => (b.owner - a.owner) || a.name.localeCompare(b.name, 'ru'));
                }
            } catch (e) {
                return;
            }
            renderNotices();
            if (!listOnly) {
                // a key deleted while the form was being written leaves the selection
                for (const pw of [...noticePicked.notice]) {
                    if (!noticeClients.some(c => c.password === pw)) noticePicked.notice.delete(pw);
                }
                fillNoticeGroups('notice');
                renderNoticePick('notice');
                noticeToChanged('notice');
                syncSegs();
            }
        }

        function noticeWho(to) {
            if (to.kind === 'group') return to.name ? 'Группе «' + to.name + '»' : 'Группе, которой больше нет';
            if (to.kind === 'passwords') {
                const names = to.names || [];
                return 'Выбранным: ' + (names.length <= 3 ? names.join(', ') : names.slice(0, 3).join(', ') + ' и ещё ' + (names.length - 3));
            }
            return 'Всем';
        }

        function noticeButton(label, icon, cls, onClick) {
            const button = document.createElement('button');
            button.type = 'button';
            button.className = cls;
            button.innerHTML = '<svg class="ic" aria-hidden="true"><use href="#i-' + icon + '"></use></svg>';
            button.append(label);
            button.addEventListener('click', onClick);
            return button;
        }

        function renderNotices() {
            const box = document.getElementById('noticeCards');
            document.getElementById('noticeCount').textContent = 'Активные сообщения · ' + noticeItems.length + ' из ' + NOTICES_MAX;
            const full = noticeItems.length >= NOTICES_MAX;
            document.getElementById('noticeSendBtn').disabled = full;
            document.getElementById('noticeFullLine').style.display = full ? '' : 'none';
            box.replaceChildren();
            if (!noticeItems.length) {
                const empty = document.createElement('div');
                empty.className = 'card';
                const title = document.createElement('h3');
                title.textContent = 'Пока нет сообщений';
                const line = document.createElement('span');
                line.className = 's';
                line.textContent = 'Отправленное появится здесь: кому, до какого дня и сколько клиентов его уже получили.';
                empty.append(title, line);
                box.append(empty);
                return;
            }
            for (const item of noticeItems) {
                const card = document.createElement('div');
                card.className = 'card';
                const text = document.createElement('span');
                text.className = 'notice-text';
                text.textContent = item.text;
                const meta = document.createElement('span');
                meta.className = 's';
                meta.append(noticeWho(item.to) + ' · до ' + noticeShortDate.format(new Date(item.expires_at * 1000)) + ' · доставлено ');
                const count = document.createElement('b');
                count.textContent = item.delivered + ' из ' + item.targeted;
                meta.append(count);
                const buttons = document.createElement('div');
                buttons.className = 'btns';
                buttons.append(
                    noticeButton('Изменить', 'pencil', 'btn btn-sm', () => openNoticeEdit(item.id)),
                    noticeButton('Удалить', 'trash', 'btn btn-sm danger', () => confirmDeleteNotice(item.id)),
                );
                card.append(text, meta, buttons);
                box.append(card);
            }
        }

        function noticeTextChanged(p) {
            const n = [...document.getElementById(p + 'Text').value].length;
            document.getElementById(p + 'TextCount').textContent = n + ' / 1000';
        }

        function noticeToChanged(p) {
            const to = document.getElementById(p + 'To').value;
            document.getElementById(p + 'GroupBox').style.display = to === 'group' ? '' : 'none';
            document.getElementById(p + 'PickBox').style.display = to === 'passwords' ? '' : 'none';
        }

        function fillNoticeGroups(p) {
            const select = document.getElementById(p + 'Group');
            const kept = select.value;
            select.replaceChildren(...noticeGroups.map(g => new Option(g.name, g.id)));
            if (noticeGroups.some(g => g.id === kept)) select.value = kept;
            noticeGroupHint(p);
        }

        function noticeGroupHint(p) {
            const group = noticeGroups.find(g => g.id === document.getElementById(p + 'Group').value);
            document.getElementById(p + 'GroupHint').textContent = group
                ? 'в группе ' + group.count + ' ' + noticePlural(group.count, 'клиент', 'клиента', 'клиентов')
                : 'Групп пока нет — их создают на вкладке «Клиенты».';
        }

        function renderNoticePick(p) {
            const picked = noticePicked[p];
            const query = document.getElementById(p + 'PickSearch').value.trim().toLowerCase();
            const groupName = id => (noticeGroups.find(g => g.id === id) || {}).name || '';
            const rows = noticeClients.filter(c => !query || c.name.toLowerCase().includes(query));
            const list = document.getElementById(p + 'PickList');
            list.replaceChildren(...rows.map(c => {
                const row = document.createElement('label');
                row.className = 'cell';
                const box = document.createElement('input');
                box.type = 'checkbox';
                box.checked = picked.has(c.password);
                box.addEventListener('change', () => {
                    if (box.checked) picked.add(c.password); else picked.delete(c.password);
                    noticePickCount(p);
                });
                const name = document.createElement('span');
                name.className = 'grow t';
                name.textContent = c.name;
                row.append(box, name);
                const group = groupName(c.group);
                if (group) {
                    const chip = document.createElement('span');
                    chip.className = 'chip sm';
                    chip.textContent = group;
                    row.append(chip);
                }
                return row;
            }));
            if (!rows.length) {
                const none = document.createElement('div');
                none.className = 'cell s';
                none.textContent = query ? 'Никого не нашли' : 'Клиентов пока нет';
                list.append(none);
            }
            noticePickCount(p);
        }

        function noticePickCount(p) {
            document.getElementById(p + 'PickCount').textContent = 'Выбрано: ' + noticePicked[p].size;
        }

        // the request the form or the sheet makes, or null with the reason said
        function noticeRequest(p) {
            const text = document.getElementById(p + 'Text').value;
            if (!text.trim()) {
                showToast('Напишите текст сообщения', 'error');
                return null;
            }
            const to = { kind: document.getElementById(p + 'To').value };
            if (to.kind === 'group') {
                to.group = document.getElementById(p + 'Group').value;
                if (!to.group) {
                    showToast('Выберите группу', 'error');
                    return null;
                }
            }
            if (to.kind === 'passwords') {
                to.passwords = [...noticePicked[p]];
                if (!to.passwords.length) {
                    showToast('Выберите хотя бы одного клиента', 'error');
                    return null;
                }
            }
            const days = document.getElementById(p + 'Days').value;
            return { text, to, days: days ? Number(days) : null };
        }

        async function sendNotice() {
            const body = noticeRequest('notice');
            if (!body) return;
            const button = document.getElementById('noticeSendBtn');
            button.disabled = true;
            try {
                const r = await api('/api/notices', { method: 'POST', body: JSON.stringify(body) });
                if (!r.ok) {
                    showToast((await r.text()) || 'Не удалось отправить', 'error');
                    return;
                }
                document.getElementById('noticeText').value = '';
                noticeTextChanged('notice');
                noticePicked.notice.clear();
                renderNoticePick('notice');
                showToast('Сообщение отправлено');
            } catch (e) {
                // api() said it
            } finally {
                button.disabled = false;
                await loadNotices(true);
            }
        }

        async function openNoticeEdit(id) {
            // the keys and the message as they are now: a key added on another device since the tab opened is in the list
            // (the verify's V2), and a message deleted there meanwhile opens nothing
            await loadNotices(false);
            const item = noticeItems.find(x => x.id === id);
            if (!item) {
                showToast('Сообщение уже удалено или истекло', 'error');
                return;
            }
            noticeEditing = id;
            document.getElementById('noticeEditText').value = item.text;
            noticeTextChanged('noticeEdit');
            document.getElementById('noticeEditTo').value = item.to.kind;
            // the server lists only the keys it still has: one deleted since is neither counted nor sent (F2, V2)
            noticePicked.noticeEdit = new Set(item.to.kind === 'passwords' ? item.to.passwords : []);
            fillNoticeGroups('noticeEdit');
            if (item.to.kind === 'group') {
                document.getElementById('noticeEditGroup').value = item.to.group;
                noticeGroupHint('noticeEdit');
            }
            document.getElementById('noticeEditPickSearch').value = '';
            renderNoticePick('noticeEdit');
            document.getElementById('noticeEditKeep').textContent = 'до ' + noticeLongDate.format(new Date(item.expires_at * 1000));
            document.getElementById('noticeEditDays').value = '';
            document.getElementById('noticeEditFacts').textContent = 'Доставлено ' + item.delivered + ' из ' + item.targeted
                + ' · после правки текст заменится у тех, кто его уже видел';
            noticeToChanged('noticeEdit');
            syncSegs();
            document.getElementById('noticeEditDlg').showModal();
        }

        async function saveNoticeEdit() {
            if (!noticeEditing) return;
            const body = noticeRequest('noticeEdit');
            if (!body) return;
            const button = document.getElementById('noticeEditSaveBtn');
            button.disabled = true;
            try {
                const r = await api('/api/notices/' + encodeURIComponent(noticeEditing), { method: 'PUT', body: JSON.stringify(body) });
                if (!r.ok) {
                    showToast((await r.text()) || 'Не удалось сохранить', 'error');
                    return;
                }
                document.getElementById('noticeEditDlg').close();
                showToast('Сообщение сохранено');
            } catch (e) {
                // api() said it
            } finally {
                button.disabled = false;
                await loadNotices(true);
            }
        }

        function confirmDeleteNotice(id) {
            showConfirm('Удалить сообщение?', 'Оно исчезнет у клиентов при их следующем подключении.', 'Удалить', 'btn-danger', async () => {
                try {
                    const r = await api('/api/notices/' + encodeURIComponent(id), { method: 'DELETE' });
                    if (!r.ok && r.status !== 404) {
                        showToast((await r.text()) || 'Не удалось удалить', 'error');
                        return;
                    }
                    if (noticeEditing === id) document.getElementById('noticeEditDlg').close();
                    showToast('Сообщение удалено');
                } catch (e) {
                    // api() said it
                } finally {
                    await loadNotices(true);
                }
            });
        }

        function deleteEditedNotice() {
            if (noticeEditing) confirmDeleteNotice(noticeEditing);
        }

        function switchTab(tabId) {
            document.querySelectorAll('.tab-btn').forEach(btn => {
                btn.classList.toggle('active', btn.getAttribute('data-tab') === tabId);
            });
            document.getElementById('monitoring-section').style.display = tabId === 'monitoring' ? 'block' : 'none';
            document.getElementById('clients-section').style.display = tabId === 'clients' ? 'block' : 'none';
            document.getElementById('messages-section').style.display = tabId === 'messages' ? 'block' : 'none';
            document.getElementById('logs-section').style.display = tabId === 'logs' ? 'block' : 'none';
            document.getElementById('settings-section').style.display = tabId === 'settings' ? 'block' : 'none';
            localStorage.setItem('csqtt-active-tab', tabId);
            if (tabId === 'clients') {
                loadClients();
            }
            if (tabId === 'messages') {
                loadNotices(false);
            }
            if (tabId === 'logs') {
                loadLogs();
            }
            if (tabId === 'settings') {
                loadBackup().catch(() => {});
            }
        }

        const savedTab = localStorage.getItem('csqtt-active-tab') || 'monitoring';
        switchTab(savedTab);

        let updateIntervalId = null;
        let logsIntervalId = null;
        let nextClientsRefreshAt = 0;
        let nextNoticesRefreshAt = 0;
        function startUpdateInterval(ms) {
            if (updateIntervalId) clearInterval(updateIntervalId);
            updateIntervalId = setInterval(() => {
                loadStats();
                if (document.getElementById('clients-section').style.display !== 'none' && Date.now() >= nextClientsRefreshAt) {
                    loadClients();
                    nextClientsRefreshAt = Date.now() + 30000;
                }
                // S9: «доставлено N из M» grows as phones connect — the list only, never the form being written
                if (document.getElementById('messages-section').style.display !== 'none' && Date.now() >= nextNoticesRefreshAt) {
                    loadNotices(true);
                    nextNoticesRefreshAt = Date.now() + 15000;
                }
            }, ms);
            if (!logsIntervalId) {
                logsIntervalId = setInterval(() => {
                    if (document.getElementById('logs-section').style.display !== 'none') {
                        loadLogs();
                    }
                }, 5000);
            }
        }

        function changeUpdateInterval() {
            const ms = parseInt(document.getElementById('updateIntervalSelect').value, 10);
            localStorage.setItem('csqtt-update-interval', ms);
            startUpdateInterval(ms);
        }

        document.getElementById('mainpass')?.addEventListener('input', updateSettingsDirtyState);
        const dnsProviderSelect = document.getElementById('dns_provider');
        dnsProviderSelect?.addEventListener('change', () => {
            syncDnsControls();
            updateSettingsDirtyState();
        });
        document.getElementById('dns_manual')?.addEventListener('input', updateSettingsDirtyState);
        document.getElementById('auto_restart_interval')?.addEventListener('change', updateSettingsDirtyState);
        const dlBtn = document.getElementById('downloadLogBtn');
        if (dlBtn) dlBtn.href = (basePath || '') + '/api/logs/download';
        updateApiDocsPaths();
        loadStats(); loadSettings(); if (savedTab === 'clients') { loadClients(); } if (savedTab === 'logs') { loadLogs(); }

        const savedInterval = parseInt(localStorage.getItem('csqtt-update-interval'), 10) || 3000;
        const selectElem = document.getElementById('updateIntervalSelect');
        if (selectElem) {
            selectElem.value = savedInterval;
        }
        startUpdateInterval(savedInterval);

        document.querySelectorAll('dialog').forEach(dlg => {
            dlg.addEventListener('mousedown', (e) => {
                dlg._mouseDownOnBackdrop = (e.target === dlg);
            });
            dlg.addEventListener('click', (e) => {
                if (e.target === dlg && dlg._mouseDownOnBackdrop) {
                    const rect = dlg.getBoundingClientRect();
                    const isInDialog = (
                        rect.top <= e.clientY && e.clientY <= rect.top + rect.height &&
                        rect.left <= e.clientX && e.clientX <= rect.left + rect.width
                    );
                    if (!isInDialog) {
                        dlg.close();
                    }
                }
                dlg._mouseDownOnBackdrop = false;
            });
            // a message outlives the dialog it was shown in: it goes to the dialog now on top, or to the page
            dlg.addEventListener('close', () => {
                const toastBox = document.getElementById('toastContainer');
                if (toastBox && (toastBox.parentElement === dlg || !document.querySelector('dialog[open]'))) {
                    ((document.elementFromPoint(1, 1) || document.body).closest('dialog[open]') || document.body).appendChild(toastBox);
                }
            });
        });

        document.getElementById('linksAndTokensDlg')?.addEventListener('close', () => {
            const cbs = document.querySelectorAll('.hub-client-cb');
            cbs.forEach(cb => cb.checked = false);
            const selectAll = document.getElementById('hubSelectAll');
            if (selectAll) selectAll.checked = false;
            updateHubSelectedCount();
        });

        document.getElementById('groupDlg')?.addEventListener('close', () => {
            if (typeof exitGroupInlineEdit === 'function') exitGroupInlineEdit();
        });

        window.qrSvgCache = {};
        function generateQrSvg(text) {
            if (window.qrSvgCache[text]) {
                return window.qrSvgCache[text];
            }
            try {
                const qr = qrcode(0, 'L');
                qr.addData(text);
                qr.make();
                const svg = qr.createSvgTag({ cellSize: 4, margin: 2, scalable: true });
                window.qrSvgCache[text] = svg;
                return svg;
            } catch (e) {
                return '<div style="color: var(--danger); padding: 16px;">Ошибка генерации QR</div>';
            }
        }

        function openQrModalForClient(password) {
            const client = (window.clientsData || []).find(c => c.password === password) || (typeof activeClient !== 'undefined' && activeClient && activeClient.password === password ? activeClient : null);
            if (!client) return;
            const link = client.link || '';
            if (!link) { showToast('Ссылка клиента недоступна', true); return; }
            const titleEl = document.getElementById('qrDlgTitle');
            if (titleEl) titleEl.textContent = 'QR-код · ' + (client.name || 'Клиент');
            const linkInput = document.getElementById('qrDlgLink');
            if (linkInput) linkInput.value = link;
            const container = document.getElementById('qrCodeContainer');
            if (container) container.innerHTML = generateQrSvg(link);
            showPlainLink(client.link_plain);
            document.getElementById('qrDlg').showModal();
        }

        // card p3-swg-server §4: the link for other apps under the client's own, only while the two differ; the first is
        // then «Ссылка для CSQTT»
        function showPlainLink(plain) {
            document.getElementById('qrDlgPlainGroup').style.display = plain ? '' : 'none';
            document.getElementById('qrDlgLinkPlain').value = plain || '';
            document.getElementById('qrDlgLinkLabel').textContent = plain ? 'Ссылка для CSQTT' : 'Ссылка';
        }

        function openQrModalForActiveClient() {
            if (typeof activeClient !== 'undefined' && activeClient) {
                openQrModalForClient(activeClient.password);
            }
        }

        async function copyQrDlgLink(btn, field) {
            const link = document.getElementById(field || 'qrDlgLink')?.value || '';
            if (await copyToClipboard(link)) {
                if (btn) {
                    btn.style.color = 'var(--ok)';
                    setTimeout(() => { btn.style.color = ''; }, 1500);
                }
                showToast("Ссылка скопирована");
            } else {
                showToast("Не удалось скопировать", "error");
            }
        }
    </script>
</body>
</html>

"##,
);

#[cfg(test)]
#[path = "keys_tests.rs"]
mod keys_tests;

#[cfg(test)]
pub(crate) mod tests {
    #[test]
    fn login_limit_behind_a_local_proxy_is_per_visitor() {
        use std::net::IpAddr;
        let local: IpAddr = "127.0.0.1".parse().unwrap();
        let public: IpAddr = "203.0.113.9".parse().unwrap();
        // CSQTT_TRUST_XFF=1: the proxy appends the visitor; what the visitor sent before it is not believed
        assert_eq!(super::login_source(local, Some("198.51.100.7"), true), "198.51.100.7");
        assert_eq!(super::login_source(local, Some("10.0.0.1, 198.51.100.7"), true), "198.51.100.7");
        assert_eq!(super::login_source("::1".parse().unwrap(), Some("2001:db8::5"), true), "2001:db8::5");
        // --web-bind :: sees a local IPv4 proxy as ::ffff:127.0.0.1
        assert_eq!(super::login_source("::ffff:127.0.0.1".parse().unwrap(), Some("198.51.100.7"), true), "198.51.100.7");
        // no header, or junk: the peer itself, as before
        assert_eq!(super::login_source(local, None, true), "127.0.0.1");
        assert_eq!(super::login_source(local, Some("unknown"), true), "127.0.0.1");
        // a peer that is not on this host is counted by its own address, whatever it claims
        assert_eq!(super::login_source(public, Some("198.51.100.7"), true), "203.0.113.9");
        // without the opt-in (a TLS passthrough adds no header, so a visitor could forge one): the peer, as before
        assert_eq!(super::login_source(local, Some("198.51.100.7"), false), "127.0.0.1");
    }

    use super::{
        DNS_PROVIDERS, GROUP_ADMIN_HTML, LOGIN_HTML, MAX_CLIENT_NAME_BYTES, PANEL_HTML, PWA_ICON_192_PNG,
        PWA_ICON_512_PNG, PWA_MANIFEST, PWA_SERVICE_WORKER, count_active_sessions,
        decrypt_csqtt_link, deploy_dns_profile_or_yandex, dns_provider_by_id, dns_provider_id,
        encrypt_csqtt_link, make_client_link, manual_dns, normalize_client_vk_hashes,
        make_entry_link, process_memory, process_memory_rollup, provider_dns, refuse_vk_token,
        validate_client_name, validate_proxy_profile_name, validate_workers,
    };

    #[test]
    fn a_client_link_names_the_configured_address_whatever_the_panel_was_opened_at() {
        // «Адрес подключения» (card p3-engine-addresses, the review's F1): a forwarder in front of the server, or an address
        // set apart from the panel's — the panel opened at its own address must not hand out links that go round it
        assert_eq!(super::client_host("fwd.example.net", "panel.example.net", "", "0.0.0.0"), "fwd.example.net");
        assert_eq!(super::client_host("203.0.113.7", "panel.example.net", "198.51.100.9", "0.0.0.0"), "203.0.113.7");
        assert_eq!(super::client_host("fwd.example.net", "127.0.0.1", "", "0.0.0.0"), "fwd.example.net");
        // none configured (a server started by hand, a stock env without the line): as stock — the request's Host unless it
        // is a local one, then the address detected at start, the listen address, the Host as it is
        assert_eq!(super::client_host("", "panel.example.net", "198.51.100.9", "0.0.0.0"), "panel.example.net");
        assert_eq!(super::client_host("", "localhost", "198.51.100.9", "0.0.0.0"), "198.51.100.9");
        assert_eq!(super::client_host("", "", "", "192.0.2.5"), "192.0.2.5");
        assert_eq!(super::client_host("", "localhost", "", "0.0.0.0"), "localhost");
        assert_eq!(super::client_host("", "", "", "0.0.0.0"), "0.0.0.0");
        // an address that names nothing is no configured address
        for nothing in ["0.0.0.0", "127.0.0.1"] {
            assert_eq!(super::client_host(nothing, "panel.example.net", "", "0.0.0.0"), "panel.example.net");
        }
    }

    #[test]
    fn dns_provider_catalog_is_complete_and_has_exact_yandex_default() {
        assert_eq!(DNS_PROVIDERS.len(), 13);
        let yandex = dns_provider_by_id("yandex").unwrap();
        assert_eq!(provider_dns(yandex), "77.88.8.8,77.88.8.1");
        assert_eq!(dns_provider_id("1.1.1.1,1.0.0.1"), Some("cloudflare"));
        assert_eq!(
            dns_provider_id("45.90.28.181,45.90.30.181"),
            Some("nextdns")
        );
        assert_eq!(dns_provider_id("195.208.6.1,195.208.7.1"), Some("bizone"));
        assert_eq!(dns_provider_id("195.208.4.1,195.208.5.1"), Some("nsdi"));
        assert_eq!(dns_provider_id("10.0.0.1"), None);
    }

    #[test]
    fn legacy_deploy_dns_migration_normalizes_known_partial_profiles_or_uses_yandex() {
        assert_eq!(
            deploy_dns_profile_or_yandex("111.88.96.55,203.0.113.7"),
            "111.88.96.54,111.88.96.55"
        );
        assert_eq!(
            deploy_dns_profile_or_yandex("111.88.96.51,203.0.113.7"),
            "111.88.96.54,111.88.96.55"
        );
        assert_eq!(
            deploy_dns_profile_or_yandex("95.182.120.241,203.0.113.7"),
            "193.233.112.67,193.233.112.88"
        );
        assert_eq!(
            deploy_dns_profile_or_yandex("8.8.8.8,1.1.1.1"),
            "8.8.8.8,8.8.4.4"
        );
        assert_eq!(
            deploy_dns_profile_or_yandex("203.0.113.7,198.51.100.9"),
            "77.88.8.8,77.88.8.1"
        );
    }

    #[test]
    fn manual_dns_accepts_one_or_two_ipv4_addresses() {
        assert_eq!(manual_dns(Some("1.1.1.1"), None).unwrap(), "1.1.1.1");
        assert_eq!(
            manual_dns(Some(" 1.1.1.1 "), Some(" 1.0.0.1 ")).unwrap(),
            "1.1.1.1,1.0.0.1"
        );
    }

    #[test]
    fn manual_dns_rejects_empty_primary_and_invalid_ipv4() {
        assert!(manual_dns(None, None).is_err());
        assert!(manual_dns(Some(""), None).is_err());
        assert!(manual_dns(Some("1.1.1.256"), None).is_err());
        assert!(manual_dns(Some("1.1.1.1"), Some("not-an-ip")).is_err());
    }

    #[test]
    fn panel_uses_the_complete_dns_provider_list_without_network_checks() {
        assert!(PANEL_HTML.contains("DNS для клиентов"));
        assert!(PANEL_HTML.contains("id=\"dns_provider\""));
        assert!(PANEL_HTML.contains("<option value=\"custom\">Ручной DNS</option>"));
        assert!(PANEL_HTML.contains("id=\"dns_manual\""));
        assert!(PANEL_HTML.contains("placeholder=\"ipv4,ipv4\""));
        assert!(PANEL_HTML.contains("Yandex DNS"));
        assert!(PANEL_HTML.contains("Rostelecom DNS"));
        assert!(PANEL_HTML.contains("NextDNS"));
        assert!(PANEL_HTML.contains("BI.ZONE DNS"));
        assert!(PANEL_HTML.contains("НСДИ DNS"));
        assert!(PANEL_HTML.contains("dns_provider: provider"));
        assert!(!PANEL_HTML.contains("/api/dns-providers"));
        assert!(!PANEL_HTML.contains("dns_provider_health"));
        assert!(!PANEL_HTML.contains("refreshDnsProviderPings"));
        assert!(PANEL_HTML.contains("dns_provider: 'custom'"));
        assert!(PANEL_HTML.contains("syncDnsControls"));
    }

    #[test]
    fn persisted_text_fields_have_byte_and_control_character_limits() {
        assert!(validate_client_name("normal client").is_ok());
        assert!(validate_client_name(&"x".repeat(MAX_CLIENT_NAME_BYTES)).is_ok());
        assert!(validate_client_name(&"x".repeat(MAX_CLIENT_NAME_BYTES + 1)).is_err());
        assert!(validate_client_name("bad\nname").is_err());
        assert!(validate_proxy_profile_name(&"x".repeat(64)).is_ok());
        assert!(validate_proxy_profile_name(&"x".repeat(65)).is_err());
    }

    #[test]
    fn client_vk_hashes_accept_empty_or_one_to_six_values() {
        assert_eq!(normalize_client_vk_hashes("").unwrap(), "");
        for count in 1..=6 {
            let hashes = (1..=count)
                .map(|index| format!("abcdefghijklmnop{index}"))
                .collect::<Vec<_>>()
                .join(",");
            assert_eq!(normalize_client_vk_hashes(&hashes).unwrap(), hashes);
        }
    }

    #[test]
    fn client_vk_hashes_reject_spaces_short_values_and_more_than_six() {
        assert!(normalize_client_vk_hashes("abcdefghijklmnop, abcdefghijklmnop").is_err());
        assert!(normalize_client_vk_hashes("short").is_err());
        let seven = (1..=7)
            .map(|index| format!("abcdefghijklmnop{index}"))
            .collect::<Vec<_>>()
            .join(",");
        assert!(normalize_client_vk_hashes(&seven).is_err());
    }

    #[test]
    fn mobile_panel_keeps_compact_labels_and_consistent_memory_value() {
        assert!(PANEL_HTML.contains("Использование памяти"));
        assert!(PANEL_HTML.contains("#ram_val { white-space: nowrap;"));
        assert!(PANEL_HTML.contains("id=\"ram_detail\""));
        assert!(PANEL_HTML.contains("x.ram_used"));
        assert!(PANEL_HTML.contains("text-size-adjust: none"));
        assert!(PANEL_HTML.contains(".toggle-row label"));
        assert!(PANEL_HTML.contains("white-space: nowrap"));
    }

    #[test]
    fn panel_displays_compact_udp_traffic_counters() {
        assert!(PANEL_HTML.contains("id=\"traffic_ingress\""));
        assert!(PANEL_HTML.contains("x.udp_rx_packets"));
        assert!(PANEL_HTML.contains("x.udp_tx_packets"));
        assert!(PANEL_HTML.contains("const compactCounter = input =>"));
        assert!(
            PANEL_HTML.contains("const units = [\"\", \"K\", \"M\", \"G\", \"T\", \"P\", \"E\"]")
        );
        assert!(PANEL_HTML.contains("#traffic_ingress { white-space: nowrap;"));
        assert!(PANEL_HTML.contains(
            "RX ${compactCounter(x.udp_rx_packets)} · TX ${compactCounter(x.udp_tx_packets)}"
        ));
        assert!(!PANEL_HTML.contains("UDP RX ${Number(x.udp_rx_packets) || 0}"));
    }

    #[test]
    fn pwa_uses_standalone_shell_without_caching_authenticated_panel_data() {
        assert!(PWA_MANIFEST.contains("\"display\": \"standalone\""));
        // relative to the manifest's own address: the panel's page, at the root or under its secret path; no `id`, so the
        // installed app's identity stays that address (card p3-panel-no-fingerprint)
        assert!(PWA_MANIFEST.contains("\"start_url\": \"./\"") && PWA_MANIFEST.contains("\"scope\": \"./\""));
        assert!(!PWA_MANIFEST.contains("\"id\"") && !PWA_MANIFEST.contains("\"/"));
        assert!(!PWA_MANIFEST.to_lowercase().contains("csqtt"), "the manifest names no product");
        assert!(PWA_MANIFEST.contains("\"sizes\": \"192x192\""));
        assert!(PWA_MANIFEST.contains("pwa-icon-192.png"));
        assert!(PWA_MANIFEST.contains("pwa-icon-512.png"));
        assert!(LOGIN_HTML.contains("manifest.webmanifest"));
        assert!(PANEL_HTML.contains("manifest.webmanifest"));
        assert!(LOGIN_HTML.contains("pwa-icon-192.png"));
        assert!(PANEL_HTML.contains("pwa-icon-192.png"));
        assert!(PWA_SERVICE_WORKER.contains("url.pathname.startsWith('/api/')"));
        assert!(PWA_SERVICE_WORKER.contains("SHELL_ASSETS"));
        assert!(!PWA_SERVICE_WORKER.contains("OFFLINE_PAGE"));
        assert!(!PWA_SERVICE_WORKER.contains("request.mode === 'navigate'"));
    }

    #[test]
    fn participant_cards_contain_ip_info() {
        assert!(PANEL_HTML.contains("<span>IP</span><span class=\"mono\">${esc(x.ip || '—')}</span>"));
    }

    #[test]
    fn pwa_raster_icon_fallbacks_are_valid_pngs() {
        const PNG_SIGNATURE: &[u8] = b"\x89PNG\r\n\x1a\n";
        assert!(PWA_ICON_192_PNG.starts_with(PNG_SIGNATURE));
        assert!(PWA_ICON_512_PNG.starts_with(PNG_SIGNATURE));
        assert!(PWA_ICON_512_PNG.len() > PWA_ICON_192_PNG.len());
    }

    #[test]
    fn process_memory_reads_linux_status_fields() {
        let memory = process_memory(
            "VmHWM:\t850000 kB\nVmRSS:\t400000 kB\nRssAnon:\t350000 kB\nRssFile:\t45000 kB\nRssShmem:\t5000 kB\nVmSwap:\t12000 kB\n",
        );
        assert_eq!(memory.rss, 400000);
        assert_eq!(memory.peak, 850000);
        assert_eq!(memory.anonymous, 350000);
        assert_eq!(memory.file, 45000);
        assert_eq!(memory.shared, 5000);
        assert_eq!(memory.swap, 12000);
    }

    #[test]
    fn process_memory_rollup_reads_attribution_fields() {
        let memory = process_memory_rollup(
            "Pss:\t700 kB\nPss_Anon:\t650 kB\nPss_File:\t40 kB\nPss_Shmem:\t10 kB\nAnonymous:\t680 kB\nShared_Clean:\t12 kB\nShared_Dirty:\t3 kB\nPrivate_Clean:\t20 kB\nPrivate_Dirty:\t640 kB\nSwapPss:\t7 kB\n",
        );
        assert_eq!(memory.pss, 700);
        assert_eq!(memory.pss_anon, 650);
        assert_eq!(memory.anonymous, 680);
        assert_eq!(memory.file, 40);
        assert_eq!(memory.shmem, 10);
        assert_eq!(memory.private, 660);
        assert_eq!(memory.shared, 15);
        assert_eq!(memory.swap_pss, 7);
    }

    #[test]
    fn csqtt_link_encryption_and_decryption() {
        let payload = "connect?v=2&host=1.2.3.4&peer=46000&password=testpass";
        let encrypted1 = encrypt_csqtt_link(payload);
        let encrypted2 = encrypt_csqtt_link(payload);
        assert!(encrypted1.starts_with("csqtt://"));
        assert_eq!(
            encrypted1, encrypted2,
            "link encryption must be deterministic for identical payload"
        );
        let decrypted = decrypt_csqtt_link(&encrypted1).expect("decryption should succeed");
        assert_eq!(decrypted, payload);
    }

    #[test]
    fn csqtt_link_legacy_plaintext_rejected() {
        use base64::Engine;
        let payload = "connect?v=2&host=1.2.3.4&peer=46000&password=legacy";
        let legacy_b64 =
            base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(payload.as_bytes());
        let legacy_link = format!("csqtt://{legacy_b64}");
        assert!(decrypt_csqtt_link(&legacy_link).is_none());
    }

    #[test]
    fn a_device_limit_is_one_to_a_hundred_and_none_keeps_the_stored_one() {
        assert_eq!(super::validate_device_limit(None), Ok(None));
        assert_eq!(super::validate_device_limit(Some(1)), Ok(Some(1)));
        assert_eq!(super::validate_device_limit(Some(100)), Ok(Some(100)));
        assert_eq!(super::validate_device_limit(Some(0)), Ok(None), "none of its own");
        assert!(super::validate_device_limit(Some(101)).is_err());
    }

    #[test]
    fn a_link_carries_the_servers_teams_links_under_a_key_of_their_own() {
        let teams = vec![crate::vk_teams::link_of("abcdefghijklmnopqrstuvwxyz012345")];
        let link = decrypt_csqtt_link(&make_client_link("1.2.3.4", 46000, "client-pass-0001", "vkhash0123456789", false, "", "hashes", &crate::teams_links::LinkCalls { teams: teams.clone(), ..Default::default() }, "")).unwrap();
        assert!(link.contains("&hashes=vkhash0123456789&"), "{link}");
        assert!(link.ends_with("&teams=https%3A%2F%2Fcalls.myteam.mail.ru%2Fjoin%2Fabcdefghijklmnopqrstuvwxyz012345"), "{link}");
        let hashes = link.split('&').find_map(|pair| pair.strip_prefix("hashes=")).unwrap();
        assert!(!hashes.contains("myteam"), "an app before card B takes `hashes=` for VK hashes");
        let none = decrypt_csqtt_link(&make_client_link("1.2.3.4", 46000, "client-pass-0001", "vkhash0123456789", false, "", "hashes", &crate::teams_links::LinkCalls::default(), "")).unwrap();
        assert!(!none.contains("teams="), "{none}");
        // card p3-dion: the room whole under `dion=`, Dion first as `prov=dion`, after the Teams links
        let calls = crate::teams_links::LinkCalls { teams: teams.clone(), dion: vec![crate::dion::link_of("kqz-mtr-wpa")], prov: "dion" };
        let dion = decrypt_csqtt_link(&make_client_link("1.2.3.4", 46000, "client-pass-0001", "vkhash0123456789", false, "", "hashes", &calls, "")).unwrap();
        assert!(dion.ends_with("&dion=https%3A%2F%2Fdion.vc%2Fevent%2Fkqz-mtr-wpa&prov=dion"), "{dion}");
        assert!(!none.contains("dion=") && !none.contains("prov="), "VK first with no room says nothing: {none}");
        // the owner's VK-links field refuses a Teams link, which would ride in `hashes=`
        assert!(normalize_client_vk_hashes("https://calls.myteam.mail.ru/join/abcdefghijklmnopqrstuvwxyz012345").is_err());
        assert!(normalize_client_vk_hashes("Calls.MyTeam.Mail.Ru/join/abcdefghijklmnop").is_err());
        assert_eq!(normalize_client_vk_hashes("vkhash0123456789").as_deref(), Ok("vkhash0123456789"));
    }

    #[test]
    fn a_link_says_calls_only_for_a_way_that_is_not_the_default() {
        let own = decrypt_csqtt_link(&make_client_link("1.2.3.4", 46000, "client-pass-0001", "", false, "h1", "own", &crate::teams_links::LinkCalls::default(), "")).unwrap();
        assert!(!own.contains("calls="), "{own}");
        let hashes =
            decrypt_csqtt_link(&make_client_link("1.2.3.4", 46000, "client-pass-0001", "", false, "h1", "hashes", &crate::teams_links::LinkCalls::default(), "")).unwrap();
        assert!(hashes.ends_with("&calls=hashes"), "{hashes}");
        // «С сервера» (D7): `calls=server`, and no port of the panel — a first login comes from the tunnel's port (Q30)
        let server =
            decrypt_csqtt_link(&make_client_link("1.2.3.4", 46000, "client-pass-0001", "", false, "", "server", &crate::teams_links::LinkCalls::default(), "")).unwrap();
        assert!(server.ends_with("&calls=server") && !server.contains("api="), "{server}");
        let mut db = crate::model::Database::default();
        assert_eq!(db.vk_calls(), "own");
        db.vk_calls = "hashes".to_owned();
        assert_eq!(db.vk_calls(), "hashes");
        assert!(decrypt_csqtt_link(&super::make_main_link("1.2.3.4", 46000, &db)).unwrap().contains("&calls=hashes"));
        db.vk_calls = "server".to_owned();
        assert_eq!(db.vk_calls(), "server");
        assert!(decrypt_csqtt_link(&super::make_main_link("1.2.3.4", 46000, &db)).unwrap().contains("&calls=server"));
        db.vk_calls = "anything".to_owned();
        assert_eq!(db.vk_calls(), "own");
    }

    /// Card p3-swg-server §4: MCRF Android 2.1.1 refuses a csqtt link with any key but `v host peer password hashes token
    /// workers name`. While the server's links carry our app's keys (a way of calls, VK Teams links, a Dion room, Dion as the
    /// provider) the panel and the pages also give a link for other apps: the same link with none of them. With none, no
    /// second link (the one is every app's); the feeds, read by our app, never carry it.
    #[test]
    fn a_link_for_other_apps_carries_none_of_our_apps_keys_and_only_while_the_link_does() {
        const MCRF: [&str; 8] = ["v", "host", "peer", "password", "hashes", "token", "workers", "name"];
        let keys = |link: &str| -> Vec<String> {
            let payload = decrypt_csqtt_link(link).unwrap();
            let query = payload.split_once('?').unwrap().1.to_owned();
            query.split('&').map(|pair| pair.split('=').next().unwrap().to_owned()).collect()
        };
        let mut db = crate::model::Database { main_password: "owner-main-password".into(), ..Default::default() };
        let entry = crate::model::PasswordEntry { vk_hashes: "vkhash0123456789".into(), name: "Маша".into(), ..Default::default() };
        let plain = |db: &crate::model::Database| super::make_entry_link_plain("1.2.3.4", 46000, "client-pass-0001", &entry, db);
        assert_eq!((plain(&db), super::make_main_link_plain("1.2.3.4", 46000, &db)), (None, None), "«Свой звонок» on VK: one link");
        assert!(super::entry_client_info(&db, "1.2.3.4", 46000, (0, 0), "client-pass-0001", &entry).link_plain.is_none());
        let teams = crate::vk_teams::link_of("abcdefghijklmnopqrstuvwxyz012345");
        for (calls, prov, room, teams) in [
            (crate::model::VK_CALLS_HASHES, "", "", ""),
            (crate::model::VK_CALLS_SERVER, "", "", ""),
            ("", crate::model::PROV_DION, "", ""),
            (crate::model::VK_CALLS_HASHES, crate::model::PROV_DION, "kqz-mtr-wpa", teams.as_str()),
        ] {
            (db.vk_calls, db.prov, db.dion_room, db.teams_links) = (calls.into(), prov.into(), room.into(), teams.into());
            let case = format!("{calls}/{prov}/{room}/{teams}");
            let full = make_entry_link("1.2.3.4", 46000, "client-pass-0001", &entry, &db);
            assert!(keys(&full).iter().any(|key| ["calls", "teams", "dion", "prov"].contains(&key.as_str())), "{case}");
            let other = plain(&db).expect(&case);
            assert_eq!(keys(&other), ["v", "host", "peer", "password", "hashes", "name"], "{case}: every key one MCRF takes");
            assert!(keys(&other).iter().all(|key| MCRF.contains(&key.as_str())));
            // the same link but for those keys: its hashes and title as they are
            let strip = |payload: String| {
                payload.split('&').filter(|pair| !["calls=", "teams=", "dion=", "prov="].iter().any(|key| pair.starts_with(key))).collect::<Vec<_>>().join("&")
            };
            assert_eq!(strip(decrypt_csqtt_link(&full).unwrap()), decrypt_csqtt_link(&other).unwrap(), "{case}");
            let owner = super::make_main_link_plain("1.2.3.4", 46000, &db).expect(&case);
            assert!(keys(&owner).iter().all(|key| MCRF.contains(&key.as_str())), "{case}: the owner's too");
            let info = super::entry_client_info(&db, "1.2.3.4", 46000, (0, 0), "client-pass-0001", &entry);
            assert_eq!(serde_json::to_value(&info).unwrap()["link_plain"], other.as_str(), "{case}: the clients list says it");
        }
        // the pages: the second link and «Ссылка для CSQTT» only while there is one
        let page = super::render_client_sub_html("Маша", "csqtt://full", Some("csqtt://plain"), false);
        assert!(page.contains(r#"<input id="qrDlgLink" readonly="" value="csqtt://full""#) && page.contains(r#"<input id="qrDlgLinkPlain" readonly="" value="csqtt://plain""#));
        assert!(page.contains(r#"<div class="row-label">Ссылка для CSQTT</div>"#));
        assert!(!page.contains("__PLAIN_HIDDEN__") && !page.contains("__CSQTT_LINK_PLAIN__"));
        let page = super::render_client_sub_html("Маша", "csqtt://full", None, false);
        assert!(page.contains(r#"<div class="row-label" hidden>Ссылка для CSQTT</div>"#) && page.contains(r#"<div class="link-block" hidden>"#));
        let item = super::GroupSubClientItem { name: "Маша".into(), link: "csqtt://full".into(), link_plain: None, sub_uuid: "s".into(), expired: false };
        assert!(serde_json::to_value(&item).unwrap().get("link_plain").is_none(), "the feed's item carries one link");
        for (page, call) in [(PANEL_HTML, "showPlainLink(client.link_plain);"), (GROUP_ADMIN_HTML, "showPlainLink(activeClient.link_plain);")] {
            assert!(page.contains(call) && page.contains(r#"id="qrDlgPlainGroup""#) && page.contains("'Ссылка для CSQTT'"));
        }
        // each opener of a QR dialog says the second link (or none): the definition and one call an opener
        assert_eq!(PANEL_HTML.matches("showPlainLink(").count(), 2);
        assert_eq!(GROUP_ADMIN_HTML.matches("showPlainLink(").count(), 3, "the list's opener and the hub's");
        assert_eq!(GROUP_ADMIN_HTML.matches("document.getElementById('qrDlgLink').value = link;").count(), 2);
        // the verify: each dialog's second row says the second link (none: empty), and the hub's opener passes its own client's
        for page in [PANEL_HTML, GROUP_ADMIN_HTML] {
            assert!(page.contains("document.getElementById('qrDlgLinkPlain').value = plain || '';"));
        }
        assert!(GROUP_ADMIN_HTML.contains("showPlainLink(client.link_plain);"), "the hub's opener");
        // the row «Для других приложений» copies its own link
        for page in [super::CLIENT_SUB_HTML, PANEL_HTML] {
            assert!(page.contains("copyQrDlgLink(this, 'qrDlgLinkPlain')") && page.contains("document.getElementById(field || 'qrDlgLink')"));
        }
        assert!(GROUP_ADMIN_HTML.contains("copyQrLink('qrDlgLinkPlain')") && GROUP_ADMIN_HTML.contains("document.getElementById(field || 'qrDlgLink')"));
        assert!(super::GROUP_SUB_HTML.contains(r#"<input class="link-input" readonly value="${esc(c.link_plain)}""#));
        assert!(super::GROUP_SUB_HTML.contains("copyCardLink(this, '${esc(c.link_plain)}')"));
        assert!(super::GROUP_SUB_HTML.contains("${c.link_plain ? `<div class=\"row-label\">Для других приложений</div>"));
    }

    /// Card p3-swg-server §4 (the review): the second link through the real handlers — a client's page and the owner's, the
    /// group's page and the group admin's data give it while the links carry our app's keys; the feeds, read by our app,
    /// give the one link, the full one.
    #[tokio::test]
    async fn the_second_link_reaches_each_page_that_gives_one_and_no_feed() {
        use axum::extract::{Path, State};
        async fn text(response: axum::response::Response) -> String {
            String::from_utf8(axum::body::to_bytes(response.into_body(), usize::MAX).await.unwrap().to_vec()).unwrap()
        }
        let app = router_app("");
        let host = "203.0.113.7"; // router_app's configured address: every link dials it
        let (full, plain, owner_plain) = {
            let mut db = app.db.write().await;
            db.vk_calls = crate::model::VK_CALLS_HASHES.into();
            let entry = crate::model::PasswordEntry { name: "Маша".into(), group_id: "g1".into(), sub_uuid: "masha-sub".into(), ..Default::default() };
            db.passwords.insert("masha-password-01".into(), entry.clone());
            let plain = super::make_entry_link_plain(host, 46000, "masha-password-01", &entry, &db).expect("«По ссылкам»: a second link");
            (make_entry_link(host, 46000, "masha-password-01", &entry, &db), plain, super::make_main_link_plain(host, 46000, &db).unwrap())
        };
        assert_ne!(full, plain);
        let state = || super::WebState { app: app.clone() };
        let headers = axum::http::HeaderMap::new;
        let page = text(super::client_sub_page(State(state()), Path("masha-sub".to_owned()), headers(), None).await).await;
        let row = |id: &str, link: &str| format!(r#"<input id="{id}" readonly="" value="{}""#, super::html_escape(link));
        assert!(page.contains(&row("qrDlgLink", &full)) && page.contains(&row("qrDlgLinkPlain", &plain)), "a client's page");
        let page = text(super::client_sub_page(State(state()), Path("owner-sub".to_owned()), headers(), None).await).await;
        assert!(page.contains(&row("qrDlgLinkPlain", &owner_plain)), "the owner's page");
        let page = text(super::group_sub_page(State(state()), Path("group-sub".to_owned()), headers(), None).await).await;
        assert!(page.contains(&format!(r#""link":"{full}","link_plain":"{plain}""#)), "the group's page");
        let admin: serde_json::Value = serde_json::from_str(&text(super::group_admin_data_get(State(state()), Path("group-admin".to_owned())).await).await).unwrap();
        assert_eq!((admin["clients"][0]["link"].as_str(), admin["clients"][0]["link_plain"].as_str()), (Some(full.as_str()), Some(plain.as_str())), "the group admin's");
        // the feeds: one link, the full one
        let feed: serde_json::Value = serde_json::from_str(&text(super::group_sub_json(State(state()), Path("group-sub".to_owned()), headers(), None).await).await).unwrap();
        assert_eq!(feed["clients"][0]["link"], full.as_str());
        assert!(feed["clients"][0].get("link_plain").is_none(), "the group's feed");
        let single = text(super::client_sub_json(State(state()), Path("masha-sub".to_owned()), headers(), None).await).await;
        assert!(single.contains(&full) && !single.contains(&plain), "the client's feed");
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    /// Card p3-vk-url (the operator, 2026-12-16: «paste the entire URL», as csq-socks; «if it works — make that link clickable»):
    /// the card and its (?) link to the very VK sign-in csq-socks uses, each opening apart from the panel, say what the address
    /// starts with and what to do with a silent_token, keep the cookie way as «Другой способ», and say why VK refused.
    #[test]
    fn the_vk_sign_in_is_csq_socks_link_opened_apart_and_its_address_explained() {
        // csq-socks (branch csq-socks-26) `VKURL`, proven live with the server 2026-12-16
        const VKURL: &str = "https://oauth.vk.ru/authorize?client_id=7793118&scope=1073737727&redirect_uri=https%3A%2F%2Foauth.vk.ru%2Fblank.html&display=page&response_type=token&revoke=1&v=5.199";
        let links: Vec<&str> = PANEL_HTML.split("<a ").skip(1).filter(|tag| tag.contains("oauth.vk.ru/authorize")).collect();
        assert_eq!(links.len(), 2, "the card's step 1 and the (?)");
        for tag in links {
            let href = tag.split("href=\"").nth(1).and_then(|rest| rest.split('"').next()).unwrap();
            assert_eq!(href.replace("&amp;", "&"), VKURL);
            assert!(tag.contains(r#"target="_blank" rel="noopener noreferrer""#), "{tag}");
        }
        assert_eq!(PANEL_HTML.matches("oauth.vk.ru/authorize").count(), 2, "no bare copy of the address to copy by hand");
        assert!(PANEL_HTML.contains("Адрес должен начинаться с https://oauth.vk.ru/blank.html#access_token=. Если в нём silent_token, откройте вход VK ещё раз в том же браузере."));
        assert!(PANEL_HTML.contains("<strong>Через вход VK — проще всего.</strong>") && PANEL_HTML.contains("<strong>Другой способ: cookie из браузера.</strong>"));
        assert!(PANEL_HTML.contains("Адрес после входа — полный доступ к аккаунту: никому его не передавайте."));
        // the address goes as «cookies» and the server reads it (vk_server pasted_token): the script decides nothing more
        assert!(PANEL_HTML.contains("const body = /^vk1\\.a\\./.test(raw) ? { token: raw, via: 'paste' } : { cookies: raw, via: 'paste' };"));
        // a refused account says why, and a captcha says when VK asked
        assert!(PANEL_HTML.contains("line.textContent = vkRefusedText(st.refused);") && !PANEL_HTML.contains("'Не работает: войдите заново';"));
        assert!(PANEL_HTML.contains("'Не работает: VK пишет, что аккаунт удалён или заблокирован (API 18). Войдите другим аккаунтом.'"));
        assert_eq!(PANEL_HTML.matches("+ vkCaptchaText(st.captcha);").count(), 2, "the account in use and the reserve");
    }

    /// Card p3-swg-server (the operator, 2026-12-16): «Аккаунт VK сервера» and «Аккаунт Dion сервера» each have a (?) with how
    /// to get the sign-in — from the app or a browser — and the two cards read one way: the steps only in the (?), the cookie
    /// names that work (Dion's access cookie renamed vc-authentication-token on 2026-12-12; VK's the Cookie header the browser
    /// sends to login.vk.ru, what the app's own sign-in takes).
    #[test]
    fn both_server_accounts_say_how_to_get_one_and_read_one_way() {
        for (dialog, what) in [("vkAccountInfoDlg", "Как получить аккаунт VK"), ("dionAccountInfoDlg", "Как получить вход в Dion")] {
            assert!(PANEL_HTML.contains(&format!(r#"<dialog id="{dialog}">"#)), "{dialog}");
            assert!(PANEL_HTML.contains(&format!(r#"aria-label="{what}" title="{what}" onclick="document.getElementById('{dialog}').showModal()""#)), "{dialog}");
        }
        assert!(PANEL_HTML.contains("«Аккаунт VK сервера» → «Перенести аккаунт с телефона»") && PANEL_HTML.contains("«Аккаунт Dion сервера» → «Войти в Dion»"));
        assert!(PANEL_HTML.contains("в фильтре наберите login.vk.ru") && PANEL_HTML.contains("vc-authentication-token (у старых входов — vc-access-token)"));
        // VK's browser path in an ordinary window (the operator, 2026-12-16 «Ordinary window»): a private one blocks another
        // site's cookies, and login.vk.ru is another site than vk.com
        assert!(PANEL_HTML.contains("Откройте vk.com в обычном окне браузера и войдите.") && !PANEL_HTML.contains("vk.com в приватном окне"));
        assert!(PANEL_HTML.contains("Не выходите из VK в этом браузере: выход обрывает и вход сервера."));
        assert!(PANEL_HTML.contains(r#"placeholder="vc-authentication-token=…; vc-refresh-token=…""#));
        assert!(PANEL_HTML.contains(r##"placeholder="https://oauth.vk.ru/blank.html#access_token=…""##) && !PANEL_HTML.contains("remixsid=…; p=…"));
        assert!(!PANEL_HTML.contains("Как взять: откройте dion.vc"), "the steps only in the (?)");
        // each card says where it is kept, in every state: VK in its markup and its script's three notes, Dion with and
        // without an account
        assert_eq!(PANEL_HTML.matches("Хранится на сервере зашифрованным, в резервную копию попадает только с паролем.").count(), 6);
        for state in ["'Сервер вернётся к гостям сам, как только VK снова их пустит.", "'Для «С сервера»: сервер войдёт через этот аккаунт, только если VK закроет вход гостям."] {
            let state = format!("{state} Им же сервер создаёт и проверяет ссылки VK.");
            assert!(PANEL_HTML.contains(&format!("{state} Хранится на сервере зашифрованным, в резервную копию попадает только с паролем.'")), "{state}");
        }
        // what the dialog promises, the server takes: both names of Dion's access cookie, and a whole Cookie header for VK
        let (access, refresh) = crate::dion_server::tests::tokens(3600, 7200);
        for name in ["vc-authentication-token", "vc-access-token"] {
            assert!(crate::dion::cookies_of(&format!("other=1; {name}={access}; vc-refresh-token={refresh}; x=y")).is_some(), "{name}");
        }
    }

    #[test]
    fn make_client_link_contains_password_and_aes_roundtrip() {
        let link = make_client_link("1.2.3.4", 46000, "abc1234567890123", "", false, "", "own", &crate::teams_links::LinkCalls::default(), "");
        assert!(link.starts_with("csqtt://"));
        let decrypted = decrypt_csqtt_link(&link).expect("must decrypt");
        assert!(decrypted.contains("password=abc1234567890123"));
        assert!(!decrypted.contains("client="));
        assert!(!decrypted.contains("&workers="));
    }

    #[test]
    fn no_link_carries_a_token() {
        // M-169: token mode hands out the owner's hashes, never a token; own hashes win; no owner hashes → no credential
        let token_mode = decrypt_csqtt_link(&make_client_link("1.2.3.4", 46000, "client-pass-0001", "", true, "h1,h2", "own", &crate::teams_links::LinkCalls::default(), ""))
            .expect("must decrypt");
        assert!(token_mode.contains("&hashes=h1+h2"), "{token_mode}");
        let own = decrypt_csqtt_link(&make_client_link("1.2.3.4", 46000, "client-pass-0001", "own1", true, "h1,h2", "own", &crate::teams_links::LinkCalls::default(), ""))
            .expect("must decrypt");
        assert!(own.contains("&hashes=own1") && !own.contains("h1"), "{own}");
        let bare = decrypt_csqtt_link(&make_client_link("1.2.3.4", 46000, "client-pass-0001", "", true, "", "own", &crate::teams_links::LinkCalls::default(), ""))
            .expect("must decrypt");
        assert!(!bare.contains("hashes=") && !bare.contains("token="), "{bare}");
        let not_token_mode = decrypt_csqtt_link(&make_client_link("1.2.3.4", 46000, "client-pass-0001", "", false, "h1", "own", &crate::teams_links::LinkCalls::default(), ""))
            .expect("must decrypt");
        assert!(!not_token_mode.contains("hashes="), "{not_token_mode}");
        for link in [token_mode, own, bare, not_token_mode] {
            assert!(!link.contains("token="), "{link}");
        }
    }

    #[test]
    fn token_mode_falls_back_to_group_then_default_hashes() {
        let mut db = crate::model::Database {
            vk_hashes: "default1".to_owned(),
            vk_access_token: "vk1.must-never-appear".to_owned(),
            ..Default::default()
        };
        db.groups.insert(
            "g1".to_owned(),
            crate::model::ClientGroup { id: "g1".to_owned(), vk_hashes: Some("group1".to_owned()), ..Default::default() },
        );
        db.groups.insert(
            "g2".to_owned(),
            crate::model::ClientGroup { id: "g2".to_owned(), vk_hashes: Some("  ".to_owned()), ..Default::default() },
        );
        let entry = |group: &str| crate::model::PasswordEntry {
            vk_token_enabled: true,
            group_id: group.to_owned(),
            ..Default::default()
        };
        let link = |group: &str| {
            decrypt_csqtt_link(&make_entry_link("1.2.3.4", 46000, "client-pass-0001", &entry(group), &db)).unwrap()
        };
        assert!(link("g1").contains("&hashes=group1"));
        assert!(link("g2").contains("&hashes=default1"), "a blank group list falls back to the default");
        assert!(link("").contains("&hashes=default1"));
        for group in ["g1", "g2", ""] {
            assert!(!link(group).contains("vk1.must-never-appear"));
        }
    }

    #[test]
    fn setting_a_token_is_refused() {
        assert!(refuse_vk_token(Some("vk1.a.token")).is_some());
        assert!(refuse_vk_token(Some("   ")).is_none(), "an empty token still switches token mode off");
        assert!(refuse_vk_token(None).is_none());
    }

    #[test]
    fn owner_link_contains_owner_password_without_workers() {
        let link = make_client_link("1.2.3.4", 46000, "ownerpass1234567", "", false, "", "own", &crate::teams_links::LinkCalls::default(), "");
        let decrypted = decrypt_csqtt_link(&link).expect("must decrypt");
        assert!(decrypted.contains("password=ownerpass1234567"));
        assert!(!decrypted.contains("client="));
        assert!(!decrypted.contains("&workers="));
    }

    #[test]
    fn count_active_sessions_isolates_passwords() {
        use crate::protocol::Session;
        use dashmap::DashMap;
        use std::net::SocketAddr;
        use std::sync::Arc;
        use std::sync::atomic::AtomicBool;

        let sessions = DashMap::new();
        let debug_flag = Arc::new(AtomicBool::new(false));
        let addr: SocketAddr = "127.0.0.1:46001".parse().unwrap();

        let s1 = Session::new(
            1,
            addr,
            "pass_a",
            crate::protocol::DeviceKey::Legacy,
            1,
            "salt1",
            false,
            debug_flag.clone(),
            100,
        );
        sessions.insert(1, s1);

        assert_eq!(count_active_sessions(&sessions, "pass_a"), 1);
        assert_eq!(count_active_sessions(&sessions, "pass_b"), 0);

        let s_owner = Session::new(
            2,
            addr,
            "owner_pass",
            crate::protocol::DeviceKey::Legacy,
            2,
            "salt2",
            false,
            debug_flag,
            100,
        );
        sessions.insert(2, s_owner);

        assert_eq!(count_active_sessions(&sessions, "owner_pass"), 1);
        assert_eq!(count_active_sessions(&sessions, "pass_a"), 1);
        assert_eq!(count_active_sessions(&sessions, "pass_b"), 0);
    }

    #[test]
    fn workers_validation() {
        assert_eq!(validate_workers(None), Ok(None));
        assert_eq!(validate_workers(Some(0)), Ok(None));
        assert_eq!(validate_workers(Some(3)), Ok(Some(3)));
        assert_eq!(validate_workers(Some(36)), Ok(Some(36)));
        assert_eq!(validate_workers(Some(99)), Ok(Some(99)));
        assert_eq!(validate_workers(Some(100)), Ok(Some(100)));
        assert!(validate_workers(Some(1)).is_err());
        assert!(validate_workers(Some(2)).is_err());
        assert!(validate_workers(Some(101)).is_err());
    }

    // ---- the panel in the app's design (P3 B10): the look changed, what the pages ask the server for did not

    use std::collections::BTreeSet;

    /// What the router serves: the path of every `.route(` in this file.
    fn served_routes() -> Vec<String> {
        let call = [".route", "("].concat();
        let mut routes = Vec::new();
        let mut rest = include_str!("web_panel.rs");
        while let Some(at) = rest.find(&call) {
            rest = &rest[at + call.len()..];
            if let Some(body) = rest.trim_start().strip_prefix('"')
                && let Some(end) = body.find('"')
            {
                routes.push(body[..end].to_string());
            }
        }
        routes
    }

    /// A path with every computed part written `{}`: `/api/clients/{password}/toggle` and the script's
    /// `"/api/clients/" + encodeURIComponent(p) + "/toggle"` come out the same.
    fn shape(path: &str) -> String {
        path.split('/')
            .map(|part| if part.starts_with('{') { "{}" } else { part })
            .collect::<Vec<_>>()
            .join("/")
    }

    /// The paths a page's script asks for: the first argument of every call of `call`, its string literals kept and
    /// whatever is computed between them written `{}`. A call whose path is wholly computed (the helper's own
    /// `fetch(url)`) is left out; a base path in front of the first literal is dropped.
    fn called_paths(page: &str, call: &str) -> BTreeSet<String> {
        let script = &page[page.rfind("<script>").expect("a page has a script")..];
        let mut paths = BTreeSet::new();
        let mut rest = script;
        while let Some(at) = rest.find(call) {
            let before = rest[..at].chars().next_back();
            rest = &rest[at + call.len()..];
            if before.is_some_and(|c| c.is_alphanumeric() || c == '_' || c == '.') {
                continue; // another function whose name ends the same way
            }
            let (mut path, mut literal, mut computed, mut depth) = (String::new(), false, false, 0usize);
            let mut chars = rest.chars().peekable();
            while let Some(c) = chars.next() {
                match c {
                    '"' | '\'' | '`' => {
                        if computed {
                            path.push_str("{}");
                            computed = false;
                        }
                        literal = true;
                        while let Some(d) = chars.next() {
                            if d == c {
                                break;
                            }
                            if c == '`' && d == '$' && chars.peek() == Some(&'{') {
                                for e in chars.by_ref() {
                                    if e == '}' {
                                        break;
                                    }
                                }
                                path.push_str("{}");
                            } else {
                                path.push(d);
                            }
                        }
                    }
                    '(' | '[' | '{' => depth += 1,
                    ')' | ']' | '}' | ',' if depth == 0 => break,
                    ')' | ']' | '}' => depth -= 1,
                    c if c.is_alphanumeric() || c == '_' => computed = true,
                    _ => {}
                }
            }
            if computed {
                path.push_str("{}");
            }
            if literal {
                paths.insert(path.strip_prefix("{}").unwrap_or(&path).to_string());
            }
        }
        paths
    }

    /// The values of an attribute over a page, the script's own markup strings included: `attribute_values(page, "href")`.
    fn attribute_values<'a>(page: &'a str, attribute: &str) -> Vec<&'a str> {
        let open = format!(" {attribute}=\"");
        page.match_indices(&open)
            .map(|(at, _)| {
                let value = &page[at + open.len()..];
                &value[..value.find('"').unwrap_or(0)]
            })
            .collect()
    }

    /// The functions a page's markup calls from its handlers, by name.
    fn handler_names(page: &str) -> BTreeSet<String> {
        let mut names = BTreeSet::new();
        for event in ["onclick", "onchange", "oninput", "onblur"] {
            for handler in attribute_values(page, event) {
                // a button on a card that is itself tapped keeps the tap to itself first
                let handler = handler.strip_prefix("event.stopPropagation(); ").unwrap_or(handler);
                let name: String = handler.chars().take_while(|c| c.is_alphanumeric() || *c == '_').collect();
                if !["document", "this"].contains(&name.as_str()) {
                    names.insert(name);
                }
            }
        }
        names
    }

    fn set(names: &[&str]) -> BTreeSet<String> {
        names.iter().map(|name| name.to_string()).collect()
    }

    #[test]
    fn the_provider_stands_under_every_way_and_under_own_calls_names_the_phones_dion() {
        // card p3-dion-account (D43, S-1): «Провайдер» is shown under «Свой звонок» too, its line there the phones' own
        // Dion — never the server's Dion-account warning, which speaks of the server's logins
        let body = PANEL_HTML.split("function renderProv(x) {").nth(1).and_then(|rest| rest.split("\n        }\n").next()).unwrap();
        assert!(body.contains("group.style.display = '';") && !body.contains("group.style.display = savedVkCalls"), "shown under every way");
        let own = body.find("if (savedVkCalls === 'own') {").expect("an own-call branch");
        assert!(body[own..].starts_with("if (savedVkCalls === 'own') {\n                    // a phone's own call"));
        let own_branch = &body[own..body.find("} else if (savedProv === 'dion') {").unwrap()];
        assert!(own_branch.contains("'Свой звонок в Dion — у тех, кто вошёл в Dion в приложении; у остальных VK'"));
        assert!(own_branch.contains("'Запасной: Dion — у тех, кто вошёл в Dion в приложении'"));
        assert!(!own_branch.contains("аккаунт"), "no word of the server's account there");
        assert!(own_branch.contains("reserve.style.color = '';"), "grey: the server's choice colours nothing (D18)");
    }

    /// Card p3-ice-in-channel (plan §3b.2–§3b.3): the card's numbers — the keys seen on an app with no checks or with a
    /// clock off in the last 7 days (the owner's from its own rows), most recent first, none older; the unknown count;
    /// since when the server counts — and the switch, which reaches the dataplane only after the store has it.
    #[tokio::test]
    async fn the_lock_card_lists_the_last_7_days_and_its_switch_reaches_the_dataplane_after_the_store() {
        use axum::extract::{Json, State};
        let app = router_app("");
        let now = 1_800_000_000;
        {
            let mut db = app.db.write().await;
            let entry = |name: &str, old_app_at, clock_off_at, wrap_at| crate::model::PasswordEntry {
                name: name.into(),
                old_app_at,
                clock_off_at,
                wrap_at,
                ..crate::model::PasswordEntry::default()
            };
            db.passwords.insert("alice-password-01".into(), entry("Алиса", Some(now - 86_400), None, None));
            db.passwords.insert("bob-password-0001".into(), entry("Боб", None, Some(now - 3 * 86_400), None));
            db.passwords.insert("vera-password-001".into(), entry("Вера", Some(now - 8 * 86_400), None, Some(now - 9 * 86_400)));
            db.passwords.insert("gleb-password-001".into(), entry("Глеб", None, None, None));
            // card p3-server-panel-fixes: a 2.5 app on WRAP (both), a 2.6 app with WRAP chosen (WRAP alone)
            db.passwords.insert("dina-password-001".into(), entry("Дина", Some(now - 2 * 86_400), None, Some(now - 7_200)));
            db.passwords.insert("egor-password-001".into(), entry("Егор", None, None, Some(now - 5 * 86_400)));
            db.main_clock_off_at = Some(now - 60);
            db.ice_count_since = now - 2 * 86_400;
        }
        app.ice_unknown.store(37, std::sync::atomic::Ordering::Relaxed);
        let view = super::ice_lock_view(&*app.db.read().await, &app, now);
        assert_eq!(
            view,
            serde_json::json!({
                "on": true,
                "dtls_only": true,
                "keys": [
                    {"name": "Владелец", "old_app": null, "clock_off": now - 60, "wrap": null},
                    {"name": "Дина", "old_app": now - 2 * 86_400, "clock_off": null, "wrap": now - 7_200},
                    {"name": "Алиса", "old_app": now - 86_400, "clock_off": null, "wrap": null},
                    {"name": "Боб", "old_app": null, "clock_off": now - 3 * 86_400, "wrap": null},
                    {"name": "Егор", "old_app": null, "clock_off": null, "wrap": now - 5 * 86_400},
                ],
                "unknown": 37,
                "since": now - 2 * 86_400,
            })
        );
        let post = |value: serde_json::Value| serde_json::from_value::<super::SettingsRequest>(value).unwrap();
        let state = || super::WebState { app: app.clone() };
        let relaxed = std::sync::atomic::Ordering::Relaxed;
        let stored = || crate::model::load_database(&app.config_dir).unwrap();
        // as a start sets them from the store (router_app's are off)
        app.ice_lock.store(true, relaxed);
        app.dtls_only.store(true, relaxed);
        for (body, lock, dtls_only) in [
            (serde_json::json!({"ice_lock": false}), false, true),
            (serde_json::json!({"dtls_only": false}), false, false),
            (serde_json::json!({"ice_lock": true}), true, false),
            (serde_json::json!({"dtls_only": true}), true, true),
        ] {
            let response = super::settings_post(State(state()), Json(post(body.clone()))).await;
            assert_eq!(response.status(), axum::http::StatusCode::OK);
            assert_eq!((app.ice_lock.load(relaxed), app.dtls_only.load(relaxed)), (lock, dtls_only), "{body}");
            let db = stored();
            assert_eq!((!db.ice_lock_off, !db.dtls_only_off), (lock, dtls_only), "the store had it first: {body}");
        }
        // a settings change that names neither leaves them alone
        app.db.write().await.ice_lock_off = true;
        app.ice_lock.store(false, relaxed);
        let response = super::settings_post(State(state()), Json(post(serde_json::json!({"prov": "vk"})))).await;
        assert_eq!(response.status(), axum::http::StatusCode::OK);
        assert!(!app.ice_lock.load(relaxed) && app.db.read().await.ice_lock_off);
        assert!(app.dtls_only.load(relaxed) && !app.db.read().await.dtls_only_off);
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    /// Card p3-ice-in-channel (plan §3b.2): a key seen on an old app or with its clock off is written at most once an hour,
    /// the owner's into its own rows; a key the store no longer holds is passed over.
    #[tokio::test]
    async fn a_key_is_noted_once_an_hour_and_the_owners_in_its_rows() {
        use crate::protocol::{IceSeen, note_ice_key};
        let app = router_app("");
        app.db.write().await.passwords.insert("alice-password-01".into(), crate::model::PasswordEntry::default());
        let t = 1_800_000_000;
        note_ice_key(&app, "alice-password-01", IceSeen::OldApp, t).await;
        note_ice_key(&app, "alice-password-01", IceSeen::OldApp, t + 3_599).await;
        assert_eq!(app.db.read().await.passwords["alice-password-01"].old_app_at, Some(t));
        note_ice_key(&app, "alice-password-01", IceSeen::OldApp, t + 3_600).await;
        note_ice_key(&app, "alice-password-01", IceSeen::ClockOff, t + 10).await;
        note_ice_key(&app, "alice-password-01", IceSeen::Wrap, t + 20).await;
        note_ice_key(&app, "alice-password-01", IceSeen::Wrap, t + 3_000).await;
        let db = app.db.read().await.clone();
        assert_eq!(db.passwords["alice-password-01"].old_app_at, Some(t + 3_600));
        assert_eq!(db.passwords["alice-password-01"].clock_off_at, Some(t + 10));
        assert_eq!(db.passwords["alice-password-01"].wrap_at, Some(t + 20));
        note_ice_key(&app, "owner-main-password", IceSeen::OldApp, t).await;
        note_ice_key(&app, "owner-main-password", IceSeen::Wrap, t + 5).await;
        note_ice_key(&app, "gone-password-001", IceSeen::OldApp, t).await;
        let db = app.db.read().await.clone();
        assert_eq!((db.main_old_app_at, db.main_clock_off_at, db.main_wrap_at), (Some(t), None, Some(t + 5)));
        assert!(!db.passwords.contains_key("gone-password-001"));
        let revision = app.db_persistence.submit(db);
        app.db_persistence.wait(revision).await.unwrap();
        let stored = crate::model::load_database(&app.config_dir).unwrap();
        assert_eq!(stored.passwords["alice-password-01"].clock_off_at, Some(t + 10));
        assert_eq!(stored.main_old_app_at, Some(t));
        assert_eq!((stored.passwords["alice-password-01"].wrap_at, stored.main_wrap_at), (Some(t + 20), Some(t + 5)));
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    /// Card p3-ice-in-channel (plan §3b.4): a server run by the swg panel takes the switches from desired.json, kept in its
    /// store as standalone. Card p3-server-panel-fixes (the operator, 2026-12-13: «Everywhere, swg too»): a key the file
    /// leaves out reads ON; `false` switches each off.
    #[tokio::test]
    async fn a_desired_server_takes_both_switches_from_the_panel_and_a_missing_one_reads_on() {
        let app = router_app("");
        let relaxed = std::sync::atomic::Ordering::Relaxed;
        let path = app.config_dir.join("desired.json");
        let switches = |app: &crate::App| (app.ice_lock.load(relaxed), app.dtls_only.load(relaxed));
        for (file, expected) in [
            (r#"{"passwords": [], "ice_lock": false, "dtls_only": false}"#, (false, false)),
            (r#"{"passwords": [], "ice_lock": false}"#, (false, true)),
            (r#"{"passwords": []}"#, (true, true)),
            (r#"{"passwords": [], "dtls_only": false, "ice_lock": true}"#, (true, false)),
        ] {
            std::fs::write(&path, file).unwrap();
            crate::swgpanel_reconcile_desired(&app, &path).await;
            assert_eq!(switches(&app), expected, "{file}");
            let db = app.db.read().await;
            assert_eq!((!db.ice_lock_off, !db.dtls_only_off), expected, "{file}");
        }
        // an unreadable file changes nothing
        std::fs::write(&path, "{").unwrap();
        crate::swgpanel_reconcile_desired(&app, &path).await;
        assert_eq!(switches(&app), (true, false));
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    #[tokio::test]
    async fn a_desired_server_takes_its_way_of_calls_from_the_panel_and_a_missing_or_unknown_one_is_own_call() {
        let app = router_app("");
        let path = app.config_dir.join("desired.json");
        for (file, stored, way) in [
            (r#"{"passwords": [], "vk_calls": "hashes"}"#, "hashes", "hashes"),
            (r#"{"passwords": [], "vk_calls": "server"}"#, "server", "server"),
            (r#"{"passwords": [], "vk_calls": "own"}"#, "", "own"),
            (r#"{"passwords": [], "vk_calls": "hashes"}"#, "hashes", "hashes"),
            (r#"{"passwords": [], "vk_calls": "teams"}"#, "", "own"),
            (r#"{"passwords": [], "vk_calls": "server"}"#, "server", "server"),
            (r#"{"passwords": []}"#, "", "own"),
        ] {
            std::fs::write(&path, file).unwrap();
            crate::swgpanel_reconcile_desired(&app, &path).await;
            let db = app.db.read().await;
            assert_eq!((db.vk_calls.as_str(), db.vk_calls()), (stored, way), "{file}");
        }
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    #[tokio::test]
    async fn the_provider_is_vk_or_dion_and_the_dion_accounts_removal_keeps_a_way_that_still_works() {
        use axum::extract::{Json, State};
        let app = router_app("");
        let state = || super::WebState { app: app.clone() };
        let post = |value: serde_json::Value| serde_json::from_value::<super::SettingsRequest>(value).unwrap();
        let response = super::settings_post(State(state()), Json(post(serde_json::json!({"prov": "dion"})))).await;
        assert_eq!(response.status(), axum::http::StatusCode::OK);
        assert_eq!(app.db.read().await.prov(), "dion");
        let response = super::settings_post(State(state()), Json(post(serde_json::json!({"prov": "teams"})))).await;
        assert_eq!(response.status(), axum::http::StatusCode::BAD_REQUEST);
        assert_eq!(app.db.read().await.prov(), "dion", "a bad value changes nothing");
        let response = super::settings_post(State(state()), Json(post(serde_json::json!({"prov": "vk"})))).await;
        assert_eq!(response.status(), axum::http::StatusCode::OK);
        assert_eq!(app.db.read().await.prov, "", "VK is the default, stored empty");
        // the Dion account's «Убрать» on «С сервера»: the way stays while VK's guests can still make logins
        app.db.write().await.vk_calls = "server".to_owned();
        let response = super::dion_account_delete(State(state())).await;
        assert_eq!(response.status(), axum::http::StatusCode::OK);
        assert_eq!(app.db.read().await.vk_calls(), "server");
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    #[test]
    fn an_export_carries_the_servers_vk_calls_and_an_older_file_keeps_it() {
        assert_eq!(super::imported_vk_calls("hashes", false).as_deref(), Some("hashes"));
        assert_eq!(super::imported_vk_calls("own", false).as_deref(), Some(""));
        assert_eq!(super::imported_vk_calls("", true), None);
        assert_eq!(super::imported_vk_calls("guest", true), None);
        assert_eq!(super::imported_vk_calls("server", true).as_deref(), Some("server"));
        assert_eq!(super::imported_vk_calls("server", false), None, "no account here: the server keeps its own way");
        let older = r#"{"version":1,"exported_at":0,"main_password":"p","dns":"","dns_provider":"","auto_restart_interval_hours":null,
            "vk_access_token":"","vk_hashes":"","groups":{},"routing_rules":{},"clients":[]}"#;
        let parsed: super::ServerExportData = serde_json::from_str(older).unwrap();
        assert_eq!(parsed.vk_calls, "");
        assert_eq!(parsed.prov, "", "an older file names no provider: the server keeps its own");
        assert_eq!((parsed.strict_apps, parsed.bind_devices, parsed.net_dns, parsed.client_set), (None, None, None, None));
    }

    /// Card p3-controls-panel: the files «Импорт и экспорт» wrote until 2.6.1 — both boxes, «Клиенты» alone, «Настройки» alone —
    /// on another server: each brings its half and touches nothing of the other.
    #[tokio::test]
    async fn each_file_the_panel_wrote_is_taken_back() {
        use axum::extract::State;
        use axum::{Json, response::IntoResponse};
        let set = |names: &[&str]| -> BTreeSet<String> { names.iter().map(|name| (*name).to_owned()).collect() };
        let clients = set(&["clients", "groups", "routing_rules"]);
        let settings = set(&[
            "main_password", "dns", "dns_provider", "auto_restart_interval_hours", "vk_access_token", "vk_hashes", "vk_calls", "prov",
            "link_title", "device_limit", "strict_apps", "bind_devices", "net_dns", "client_set", "default_routing_rule_id",
        ]);

        let app = router_app("");
        {
            let mut db = app.db.write().await;
            db.main_password = "the-exported-main-1".to_owned();
            db.dns = "9.9.9.9, 1.1.1.1".to_owned();
            (db.strict_apps, db.device_limit, db.net_dns_off) = (true, Some(7), true);
            db.default_routing_rule_id = "r9".to_owned();
            db.set_bind_devices(true);
            db.client_set = crate::owner_controls::ClientSet { calls: true, streams: Some(0), lan: Some(false), ..Default::default() };
            db.passwords.insert("an-exported-key-1".to_owned(), crate::model::PasswordEntry { name: "Маша".into(), group_id: "g9".into(), ..Default::default() });
            db.groups.insert("g9".to_owned(), crate::model::ClientGroup { id: "g9".into(), name: "Друзья".into(), device_limit: Some(2), ..Default::default() });
            let forced = crate::model::RoutingRule { id: "r9".into(), ips: vec!["1.2.3.4".into()], forced: true, ..Default::default() };
            db.routing_rules.insert("r9".to_owned(), forced);
        }
        let response = super::api_export_get(State(super::WebState { app: app.clone() })).await.into_response();
        let mut whole: serde_json::Value =
            serde_json::from_slice(&axum::body::to_bytes(response.into_body(), usize::MAX).await.unwrap()).unwrap();
        // no field of the export is forgotten here (vk_access_token is always empty)
        let all: BTreeSet<String> = whole.as_object().unwrap().keys().cloned().collect();
        let named: BTreeSet<String> = clients.iter().chain(&settings).cloned().chain(["version".to_owned(), "exported_at".to_owned()]).collect();
        assert_eq!(all, named);

        for (with_clients, with_settings) in [(true, true), (true, false), (false, true)] {
            let mut file = whole.clone();
            file.as_object_mut().unwrap().retain(|key, _| {
                key == "version" || key == "exported_at" || (with_clients && clients.contains(key)) || (with_settings && settings.contains(key))
            });
            let other = router_app("");
            let before = other.db.read().await.clone();
            // both boxes are ticked at the import, as they stand when the window opens
            let body = serde_json::json!({ "import_clients": true, "import_settings": true, "config": file });
            let request = Json(serde_json::from_value(body).unwrap());
            let response = super::api_import_post(State(super::WebState { app: other.clone() }), request).await;
            assert_eq!(response.status(), axum::http::StatusCode::OK, "{with_clients} {with_settings}");
            let db = other.db.read().await.clone();
            assert_eq!(db.passwords.contains_key("an-exported-key-1"), with_clients);
            assert_eq!(db.groups.get("g9").and_then(|group| group.device_limit), with_clients.then_some(2));
            assert_eq!(db.routing_rules.get("r9").is_some_and(|rule| rule.forced), with_clients);
            let from = if with_settings { app.db.read().await.clone() } else { before };
            assert_eq!((&db.main_password, &db.dns, &db.dns_provider), (&from.main_password, &from.dns, &from.dns_provider));
            assert_eq!((db.strict_apps, db.bind_devices, &db.client_set), (from.strict_apps, from.bind_devices, &from.client_set));
            assert_eq!(db.net_dns_off, from.net_dns_off);
            // «Настройки» alone name a rule that is not here
            assert_eq!(db.default_routing_rule_id, if with_clients && with_settings { "r9" } else { "" });
            assert_eq!(db.server_device_limit(), from.server_device_limit());
            let _ = std::fs::remove_dir_all(&other.config_dir);
        }

        // the switch coming on by a file ends the old apps' sessions, as in «Настройки», but not the owner's; without «Настройки»
        // at the import it does nothing. A count of streams no app takes is no setting
        whole["client_set"]["streams"] = 2.into();
        whole["main_password"] = "".into();
        for (with_settings, on) in [(false, vec![1, 2, 3]), (true, vec![2, 3])] {
            let other = router_app("");
            for (id, password, follows) in [(1u64, "bob-password-001", false), (2, "bob-password-001", true), (3, "owner-main-password", false)] {
                use std::sync::atomic::{AtomicBool, Ordering};
                let address = std::net::SocketAddr::from(([198, 51, 100, 1], 10_000 + id as u16));
                let device = crate::protocol::DeviceKey::Id(id.into());
                let session = crate::protocol::Session::new(id, address, password, device, 1, "salt", false, std::sync::Arc::new(AtomicBool::new(false)), 0);
                session.follows.store(follows, Ordering::Release);
                *crate::lock_unpoison(&session.tunnel_ip) = Some([10, 66, 67, 3]);
                other.sessions.insert(id, session);
            }
            let body = serde_json::json!({ "import_clients": true, "import_settings": with_settings, "config": whole });
            let request = Json(serde_json::from_value(body).unwrap());
            let response = super::api_import_post(State(super::WebState { app: other.clone() }), request).await;
            assert_eq!(response.status(), axum::http::StatusCode::OK);
            let mut still: Vec<u64> = other.sessions.iter().map(|session| session.id).collect();
            still.sort();
            assert_eq!(still, on);
            assert_eq!(other.db.read().await.client_set.streams, None);
            let _ = std::fs::remove_dir_all(&other.config_dir);
        }
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    #[test]
    fn panel_html_calls_only_served_routes() {
        let served: BTreeSet<String> = served_routes().iter().map(|route| shape(route)).collect();
        assert!(served.contains("/api/clients/{}/toggle") && served.contains("/{}/api/data"), "{served:?}");

        // every request of the three pages, by name: one that goes away or a new one changes this list
        let panel = called_paths(PANEL_HTML, "api(");
        assert_eq!(
            panel,
            set(&[
                "/api/backup",
                "/api/call-links",
                "/api/call-links/check",
                "/api/clients",
                "/api/clients/expired-seen",
                "/api/clients/{}",
                "/api/clients/{}/extend",
                "/api/clients/{}/new-password",
                "/api/clients/{}/sub-link/regenerate",
                "/api/clients/{}/toggle",
                "/api/clients/{}/unbind",
                "/api/dion-account",
                "/api/groups",
                "/api/groups/{}",
                "/api/groups/{}/admin-link",
                "/api/groups/{}/admin-link/regenerate",
                "/api/groups/{}/sub-link/regenerate",
                "/api/local-proxy",
                "/api/local-proxy/activate/{}",
                "/api/local-proxy/deactivate",
                "/api/local-proxy/profiles/{}",
                "/api/logout",
                "/api/logs",
                "/api/logs/clear",
                "/api/logs/toggle",
                "/api/notices",
                "/api/notices/{}",
                "/api/reboot",
                "/api/restore/add",
                "/api/restore/apply",
                "/api/restore/check",
                "/api/routing-rules",
                "/api/routing-rules/{}",
                "/api/settings",
                "/api/settings/link-title-preview",
                "/api/settings/net-dns-look",
                "/api/stats",
                "/api/template-apps",
                "/api/template-domains",
                "/api/third-party",
                "/api/vk-account",
            ])
        );
        assert!(called_paths(PANEL_HTML, "fetch(").is_empty(), "the panel asks through api() alone");
        let group_admin = called_paths(GROUP_ADMIN_HTML, "fetch(");
        assert_eq!(
            group_admin,
            set(&[
                "/{}/api/clients",
                "/{}/api/clients/{}",
                "/{}/api/clients/{}/extend",
                "/{}/api/clients/{}/reset-traffic",
                "/{}/api/clients/{}/toggle",
                "/{}/api/clients/{}/unbind",
                "/{}/api/data",
                "/{}/api/settings",
            ])
        );
        let login = called_paths(LOGIN_HTML, "fetch(");
        assert_eq!(login, set(&["/api/login"]));
        for path in panel.iter().chain(&group_admin).chain(&login) {
            assert!(served.contains(path), "the router does not serve {path}");
        }

        // what the markup itself points at on this server, and the links the scripts put together to be copied
        for page in [PANEL_HTML, GROUP_ADMIN_HTML, LOGIN_HTML] {
            for local in attribute_values(page, "href")
                .into_iter()
                .chain(attribute_values(page, "src"))
                .filter(|value| value.starts_with('/'))
            {
                assert!(served.contains(local), "the router does not serve {local}");
            }
        }
        // the panel's own files, linked relative to its page (at `/` or `/<secret>/`): the panel's routes beside it
        // (card p3-panel-no-fingerprint)
        for page in [PANEL_HTML, LOGIN_HTML] {
            let relative: Vec<&str> = attribute_values(page, "href")
                .into_iter()
                .chain(attribute_values(page, "src"))
                .filter(|value| !value.is_empty() && !value.starts_with(['/', '#', '$', '_']) && !value.contains(':'))
                .collect();
            assert!(relative.contains(&"manifest.webmanifest") && relative.contains(&"pwa-icon.svg"), "{relative:?}");
            for file in relative {
                assert!(served.contains(&format!("/{file}")), "the router does not serve {file} beside the page");
            }
        }
        assert!(attribute_values(PANEL_HTML, "href").contains(&"/api/logs/download"));
        for (page, tail) in [
            (PANEL_HTML, "/sub"),
            (PANEL_HTML, "/sub-group"),
            (PANEL_HTML, "/admin"),
            (PANEL_HTML, "/sw.js"),
            (GROUP_ADMIN_HTML, "/sub"),
        ] {
            assert!(page.contains(&format!("+ '{tail}'")), "the script no longer builds a link ending {tail}");
            let route = if tail == "/sw.js" { tail.to_string() } else { format!("/{{}}{tail}") };
            assert!(served.contains(&route), "the router does not serve {route}");
        }
    }

    /// Card p3-server-panel-fixes: «О панели» says this server's own version, and «Лицензия» shows this build's LICENSE and
    /// NOTICE, carried as script text — neither may hold the tag's end, or the rest would be read as the page. The group
    /// admin's page has no «О панели».
    #[test]
    fn about_says_this_builds_version_and_carries_its_own_licence() {
        assert!(PANEL_HTML.contains(&format!("<span class=\"t\">CSQTT {}</span>", env!("CARGO_PKG_VERSION"))));
        for (id, text) in [("licenceNotice", include_str!("../NOTICE")), ("licenceLicense", include_str!("../LICENSE"))] {
            assert!(!text.to_ascii_lowercase().contains("</script"), "{id}");
            assert!(PANEL_HTML.contains(&format!("<script type=\"text/plain\" id=\"{id}\">{text}</script>")), "{id}");
        }
        assert!(include_str!("../NOTICE").contains("amurcanov") && include_str!("../LICENSE").contains("PolyForm Noncommercial"));
        // NOTICE's title line is said in the panel's words (the operator, 2026-12-15: «Remove the line csqtt, SanityProtocol'
        // fork. Instead put "сборка SanityProtocol"»); the line reads «build» since the repository stopped being a fork
        // (the operator, 2026-12-18, csqtt 2.6.1 item 5)
        assert!(include_str!("../NOTICE").starts_with("CSQTT, SanityProtocol's build\n"));
        assert!(PANEL_HTML.contains("const notice = 'сборка SanityProtocol\\n\\n' + text('licenceNotice').replace(/^[^\\n]*\\n/, '');"));
        assert!(!GROUP_ADMIN_HTML.contains("about-card") && !GROUP_ADMIN_HTML.contains("licenceDlg"));
    }

    /// Card p3-third-party: the server carries THIRD-PARTY.txt and serves it behind the login; «О панели» → «Сторонние
    /// компоненты» reads the server's part of it when it opens, never as part of the page, and lists it as the app does (one
    /// list, a search); the QR script names its licence
    /// wherever it goes, the panel's file and each link's own page.
    #[test]
    fn the_panel_shows_the_servers_third_party_list_and_the_qr_script_names_its_licence() {
        let server: Vec<&str> = super::THIRD_PARTY_TXT.lines().filter(|l| l.starts_with("- ") && l.ends_with(" server")).collect();
        for name in ["- axum ", "- tokio ", "- rusqlite ", "- musl ", "- qrcode-generator ", "- Rust standard library ", "- Lucide "] {
            assert!(server.iter().any(|l| l.starts_with(name)), "{name}");
        }
        assert!(!server.iter().any(|l| l.starts_with("- netstack-smoltcp ")), "the client core's own stack is not the server's");
        assert!(PANEL_HTML.contains("onclick=\"openThirdPartyDlg()\"") && PANEL_HTML.contains("await api('/api/third-party')"));
        // as the app's «Лицензии» (the operator, 2026-12-16): one list by name with a search over names and licences
        assert!(PANEL_HTML.contains("oninput=\"filterThirdParty(this.value)\"") && PANEL_HTML.contains("c.licences.some((l) => l.title.toLowerCase().includes(q)"));
        // a file of several licences is found by the licences it carries (the operator, 2026-12-16: «Yes, in this card»)
        assert!(PANEL_HTML.contains("l.includes.some((n) => n.toLowerCase().includes(q))"));
        let ring = super::THIRD_PARTY_TXT.split("\n- ring ").nth(1).unwrap();
        assert!(ring.lines().nth(1).unwrap().starts_with("    Licences: ") && ring.lines().nth(1).unwrap().contains("ISC License"), "{ring:.200}");
        assert!(!PANEL_HTML.contains(super::THIRD_PARTY_TXT.lines().next().unwrap()), "never part of the page");
        // behind the login: among the routes the auth layer wraps
        let source = include_str!("web_panel.rs");
        let (start, end) = (source.find("let protected = Router::new()").unwrap(), source.find("auth_middleware,\n        ));").unwrap());
        let at = source.find(&[".route(", "\"/api/third-party\""].concat()).unwrap();
        assert!(start < at && at < end);
        assert!(super::QRCODE_JS.starts_with("/*! qrcode-generator · Copyright (c) 2009 Kazuhiko Arase · MIT License · "));
        // sent gzipped where the browser takes it: the same text, a fifth of the size
        let mut text = String::new();
        std::io::Read::read_to_string(&mut flate2::read::GzDecoder::new(&super::THIRD_PARTY_GZ[..]), &mut text).unwrap();
        assert_eq!(text, super::THIRD_PARTY_TXT);
        assert!(super::THIRD_PARTY_GZ.len() * 4 < super::THIRD_PARTY_TXT.len(), "{}", super::THIRD_PARTY_GZ.len());
        assert!(include_str!("../NOTICE").contains("- qrcode-generator by Kazuhiko Arase"));
    }

    /// Card p3-server-panel-fixes: the app tells a server that keeps «Защита от сканеров»'s two switches by these two ids
    /// in its binary (deploy-bundle/inspect.sh's one grep): renamed here, every update would say in orange that they turn on.
    #[test]
    fn the_switches_ids_are_the_ones_the_apps_inspection_reads() {
        let inspect = include_str!("../deploy-bundle/inspect.sh");
        for id in ["iceLockToggle", "dtlsOnlyToggle"] {
            assert!(PANEL_HTML.contains(&format!("<input type=\"checkbox\" id=\"{id}\"")), "{id}");
            assert!(inspect.contains(&format!("|{id}")) && inspect.contains(&format!("\t\t{id}) ie_")), "{id}");
        }
        // and the store's column it reads beside them
        assert!(inspect.contains("|wrap_at' \"$is_db\""));
    }

    const VK_SIGN_IN_HREF: &str = "https://oauth.vk.ru/authorize?client_id=7793118&amp;scope=1073737727&amp;redirect_uri=https%3A%2F%2Foauth.vk.ru%2Fblank.html&amp;display=page&amp;response_type=token&amp;revoke=1&amp;v=5.199";

    #[test]
    fn the_panel_asks_for_no_support() {
        // The operator, 2026-11-26: no donations, no support. «О панели» credits the author and links this build's
        // source and channel; nothing else leads out of the pages, and nothing of the old block is left as text. Card
        // p3-server-panel-fixes (the operator, 2026-12-13: «Make the panel's О панели same as app's О приложении»): the
        // app's links — both makers, the source, the channel, its issues and a new one.
        let outside = |page: &'static str| {
            attribute_values(page, "href")
                .into_iter()
                .filter(|value| value.starts_with("http"))
                .collect::<Vec<_>>()
        };
        assert_eq!(
            outside(PANEL_HTML),
            [
                "https://github.com/amurcanov",
                "https://github.com/SanityProtocol",
                "https://github.com/SanityProtocol/csqtt",
                "https://t.me/swgPanel",
                "https://github.com/SanityProtocol/csqtt/issues",
                "https://github.com/SanityProtocol/csqtt/issues/new",
                // card p3-vk-url (the operator, 2026-12-16: «make that link clickable»): the VK sign-in of «Аккаунт VK сервера»,
                // in its (?) and on the card
                VK_SIGN_IN_HREF,
                VK_SIGN_IN_HREF,
            ]
        );
        assert!(outside(GROUP_ADMIN_HTML).is_empty() && outside(LOGIN_HTML).is_empty());
        for page in [PANEL_HTML, GROUP_ADMIN_HTML, LOGIN_HTML] {
            for gone in ["amurcanov_telegram", "Поддержать", "Криптовалют", "ryptoDonate", "UQCsHSj", "TD1oiQiH"] {
                assert!(!page.contains(gone), "{gone}");
            }
        }
    }

    #[test]
    fn panel_scripts_find_every_element_and_handler_they_name() {
        // The pages were redrawn around scripts that look their elements up by id and by class and are called from
        // the markup by name: one of them lost in a redrawing is a button that does nothing.
        for (page, never_in_the_page) in [(PANEL_HTML, &["groupDlgStatsSummary"][..]), (GROUP_ADMIN_HTML, &[][..])] {
            let script = &page[page.rfind("<script>").unwrap()..];
            // an id is asked for by getElementById itself, through the helpers that take one, and by a segmented
            // control naming the select it sets
            let mut asked = 0;
            for call in ["getElementById(", "show(", "togglePasswordReveal(", "limitValue(", "setLimit(", "iceLine("] {
                let mut rest = page;
                while let Some(at) = rest.find(call) {
                    rest = &rest[at + call.len()..];
                    let Some(quote) = rest.chars().next().filter(|c| *c == '\'' || *c == '"') else { continue };
                    let Some(end) = rest[1..].find(quote) else { continue };
                    let id = &rest[1..1 + end];
                    if !rest[1 + end + 1..].starts_with([')', ',']) || never_in_the_page.contains(&id) {
                        continue; // an id put together from parts, or one this page never had
                    }
                    asked += 1;
                    assert!(page.contains(&format!(" id=\"{id}\"")), "the script asks for #{id}, which the page lacks");
                }
            }
            assert!(asked > 50, "{asked}");

            // a class the script looks elements up by is a class some element of the page has
            let classes: Vec<&str> = attribute_values(page, "class");
            let has_class = |class: &str| {
                classes
                    .iter()
                    .any(|value| value.split(|c: char| !(c.is_alphanumeric() || c == '-' || c == '_')).any(|word| word == class))
            };
            let mut looked_up = 0;
            for call in ["querySelectorAll(", "querySelector(", "closest("] {
                let mut rest = script;
                while let Some(at) = rest.find(call) {
                    rest = &rest[at + call.len()..];
                    let Some(quote) = rest.chars().next().filter(|c| *c == '\'' || *c == '"') else { continue };
                    let Some(end) = rest[1..].find(quote) else { continue };
                    for piece in rest[1..1 + end].split('.').skip(1) {
                        let class: String = piece.chars().take_while(|c| c.is_alphanumeric() || *c == '-' || *c == '_').collect();
                        looked_up += 1;
                        assert!(has_class(&class), "the script looks for .{class}, which no element of the page has");
                    }
                }
            }
            assert!(looked_up >= 3, "{looked_up}");

            for name in handler_names(page) {
                assert!(script.contains(&format!("function {name}(")), "the markup calls {name}(), which the script lacks");
            }
        }

        // a segmented control offers the values of the select it sets, no other and no fewer
        let controls = attribute_values(PANEL_HTML, "data-for");
        assert_eq!(controls, ["noticeTo", "edit_bind", "noticeEditTo", "group_bind", "ruleMode", "ruleDomainsMode", "ruleIpMode"]);
        for id in controls {
            let control = &PANEL_HTML[PANEL_HTML.find(&format!(" data-for=\"{id}\"")).unwrap()..];
            let control = &control[..control.find("</div>").unwrap()];
            let select = &PANEL_HTML[PANEL_HTML.find(&format!("<select id=\"{id}\"")).unwrap()..];
            let select = &select[..select.find("</select>").unwrap()];
            assert_eq!(attribute_values(control, "data-value"), attribute_values(select, "value"), "{id}");
        }
    }

    #[test]
    fn a_backups_password_is_kept_by_the_browser_under_a_name_of_its_own() {
        // a password manager takes the text field nearest before a password, in its form, for the login: outside a form that
        // was the links' title on another page of the panel
        for id in ["backupPass", "restorePass"] {
            let field = PANEL_HTML.find(&format!("<input id=\"{id}\"")).unwrap();
            let form = &PANEL_HTML[PANEL_HTML[..field].rfind("<form ").unwrap()..field];
            assert!(!form.contains("</form>"), "{id} stands in no form");
            assert!(form.contains("autocomplete=\"username\" value=\"Файл копии csqttPanel\" readonly hidden"), "{id}: {form}");
        }
    }

    #[test]
    fn every_action_of_the_pages_is_still_on_them() {
        // What the owner and a group's admin can do, by the function each button, field and switch calls. A button
        // dropped in a redrawing leaves its function in the script and every other test green: this list does not.
        assert_eq!(
            handler_names(PANEL_HTML),
            set(&[
                "activateProxy",
                "addRestore",
                "applyHubDeviceLimitDirect",
                "hideExpired",
                "askNewGroupSubLink",
                "askNewPassword",
                "askNewSubLink",
                "extendKey",
                "filterClients",
                "regenerateGroupAdminLink",
                "saveRuleForAll",
                "sayRule",
                "applyHubVkHashesDirect",
                "applyHubVkTokenDirect",
                "applyHubWorkersDirect",
                "askUnbind",
                "askUnbindAll",
                "autoSaveHubVkHashes",
                "changeUpdateInterval",
                "checkRestore",
                "checkVkLinks",
                "renderVkLinkMake",
                "clearGroupSearch",
                "clearHubSearch",
                "clearLogs",
                "clearMainSearch",
                "clientSetChanged",
                "copyClientSubLink",
                "copyGroupAdminLink",
                "copyGroupSubLink",
                "copyHubClientLink",
                "copyPasswordText",
                "copyQrDlgLink",
                "copyTeamsLink",
                "copyText",
                "createClient",
                "createClientInCurrentGroup",
                "createGroup",
                "createOrCopyGroupAdminLink",
                "deactivateProxy",
                "deleteCurrentGroup",
                "deleteCurrentRoutingRule",
                "deleteEditedNotice",
                "deleteGroupAdminLink",
                "deleteProxy",
                "executeDelete",
                "executeReboot",
                "executeToggle",
                "filterTemplateList",
                "handleGroupSearch",
                "handleHubClientCbChange",
                "handleHubSearch",
                "filterThirdParty",
                "handleMainSearch",
                "insertLinkTitleToken",
                "limitValue",
                "linkTitleChanged",
                "listRestore",
                "logout",
                "makeCallLink",
                "nameEmptyLimits",
                "noticeGroupHint",
                "noticeTextChanged",
                "noticeToChanged",
                "onRuleDomainsModeChange",
                "onRuleModeChange",
                "openApiDocsDlg",
                "openBackupDlg",
                "openEditClientDlgByPassword",
                "openEditRoutingRuleDlg",
                "openGroupDlg",
                "openIceLockDlg",
                "openLicenceDlg",
                "openLinksAndTokensDlg",
                "openNewClientDlg",
                "openNewGroupDlg",
                "openOwnerSwitchDlg",
                "openProfileDlg",
                "openQrModalForActiveClient",
                "openQrModalForClient",
                "openRestoreDlg",
                "openRoutingRulesDlg",
                "openTemplateListDlg",
                "openThirdPartyDlg",
                "pickRestore",
                "promptBatchAction",
                "removeDionAccount",
                "removeTeamsLink",
                "renderBackupDlg",
                "renderNoticePick",
                "removeVkAccount",
                "saveAutoRestartInterval",
                "saveBackup",
                "saveClientChanges",
                "saveClientSet",
                "saveDionAccount",
                "saveDnsSettings",
                "saveGroupSettings",
                "saveLinkTitle",
                "saveMainPassword",
                "saveNetDns",
                "saveNoticeEdit",
                "saveProfileDlg",
                "saveProv",
                "saveRoutingRule",
                "saveServerDeviceLimit",
                "saveVkAccount",
                "saveVkCalls",
                "sayBind",
                "selectAllRuleTargets",
                "sendNotice",
                "serverDeviceLimitChanged",
                "switchApiDocsTab",
                "switchTab",
                "takeRestoreFile",
                "toggleGroupInlineEdit",
                "toggleIceSwitch",
                "toggleLoggingActive",
                "toggleOwnerSwitch",
                "togglePasswordReveal",
                "toggleRuleTargetItem",
                "toggleSelectAllHubClients",
                "toggleTheme",
                "undoRestore",
            ])
        );
        assert_eq!(
            handler_names(GROUP_ADMIN_HTML),
            set(&[
                "applyHubVkHashesDirect",
                "applyHubVkTokenDirect",
                "applyHubWorkersDirect",
                "askUnbind",
                "askUnbindAll",
                "autoSaveHubVkHashes",
                "clearHubSearch",
                "copyClientSubLink",
                "copyHubClientLink",
                "copyPasswordText",
                "copyQrLink",
                "executeDeleteClient",
                "executeExtend30",
                "executeResetTraffic",
                "executeToggleClient",
                "handleHubClientCbChange",
                "handleHubSearch",
                "handleSearch",
                "openEditModal",
                "openLinksAndTokensDlg",
                "openNewClientModal",
                "openQrModalForActiveClient",
                "openQrModalForClient",
                "promptBatchAction",
                "saveClientChanges",
                "submitNewClient",
                "toggleSelectAllHubClients",
                "toggleTheme",
                "workersValue",
            ])
        );
        // a key's own subscription link is copied from its dialog, in a group or not (a group's keys are rows)
        for page in [PANEL_HTML, GROUP_ADMIN_HTML] {
            assert!(page.contains("onclick=\"copyClientSubLink(activeClient && activeClient.sub_uuid, this)\""));
        }
    }

    #[test]
    fn the_sheet_draws_every_state_the_scripts_set() {
        // The scripts say a state by a class; the sheet is what shows it. A rule lost from the sheet leaves a banner
        // that never appears or a sheet that stays a window on a phone, with nothing else to notice it.
        let sheet = include_str!("web_panel.css");
        for rule in [
            ".restart-required-banner.visible {",
            ".dns-selection.is-custom .dns-manual-input {",
            ".proxy-profile-card.is-active {",
            ".btn.save-success {",
            ".toast.hide {",
            ".tab-btn.active {",
            ".seg > button.on,",
            ".switch input:checked + .slider {",
            "input.bad, input.bad:focus {",
            ".hint.bad {",
            "dialog[open] {",
            "    dialog.sheet {",
        ] {
            assert!(sheet.contains(rule), "the sheet lost `{rule}`");
        }
        for page in [PANEL_HTML, GROUP_ADMIN_HTML, LOGIN_HTML] {
            assert_eq!(page.matches("<style>").count(), 1);
            assert!(page.contains(sheet), "the three pages share the one sheet");
        }
    }

    #[test]
    fn owner_entry_is_flagged() {
        let db = crate::model::Database {
            main_password: "owner-main-password".into(),
            main_workers: Some(12),
            ..Default::default()
        };
        let owner = super::owner_client_info(&db, "203.0.113.5", 46000, "Владелец", (3, 4), (2, 0));
        assert!(owner.is_owner);
        assert_eq!(owner.device_limit, None, "the owner's key has no device limit");
        assert_eq!((owner.expires, owner.active, owner.up, owner.down, owner.workers), (0, true, 3, 4, Some(12)));
        let json = serde_json::to_value(&owner).unwrap();
        assert_eq!(json["is_owner"], true);
        assert_eq!(json["password"], "owner-main-password");

        // and no other entry is: every key of the list and of a group's list comes from this one builder
        let entry = crate::model::PasswordEntry {
            name: "Маша".into(),
            workers: Some(5),
            device_limit: Some(2),
            dtls_port: 0,
            ..Default::default()
        };
        let key = super::entry_client_info(&db, "203.0.113.5", 46000, (1, 0), "key-password", &entry);
        assert!(!key.is_owner);
        assert_eq!(serde_json::to_value(&key).unwrap()["is_owner"], false);
        assert_eq!((key.device_limit, key.workers, key.peer_port, key.active_sessions), (Some(2), Some(5), 46000, 1));
        let literal = ["ClientInfo {", "\n        password:"].concat();
        assert_eq!(include_str!("web_panel.rs").matches(&literal).count(), 2, "the two builders, no third way to an entry");

        // the panel goes by the flag, never by the name: «Владелец» in the list and «Главный пароль» alone were two
        // names for it, and the page looked for the one the list did not send
        assert!(PANEL_HTML.contains("const owner = Boolean(c.is_owner);"));
        assert!(!PANEL_HTML.contains("=== \"Главный пароль\""));
        // the owner's sheet: no name, no group, no term, no device limit; neither «Удалить» nor «Выключить», which
        // the server answers with 404; «Закрыть» in their place, for the owner alone
        for hidden in ["edit_name_group", "edit_group_group", "edit_days_group", "edit_device_limit_group", "edit_rule_group", "edit_new_password"] {
            assert!(PANEL_HTML.contains(&format!("show('{hidden}', !owner);")), "{hidden}");
        }
        assert!(PANEL_HTML.contains("document.getElementById('edit_statusBtn').style.display = c.is_owner || (over"));
        assert!(PANEL_HTML.contains("show('edit_deleteBtn', !owner);"));
        assert!(PANEL_HTML.contains("show('edit_closeBtn', owner);"));
    }

    #[test]
    fn workers_field_takes_empty_or_0_for_no_limit_and_3_to_100() {
        // what the field can send: 0 for empty or 0 (and nothing at all, from an older page), or 3–100
        assert_eq!(validate_workers(None), Ok(None));
        assert_eq!(validate_workers(Some(0)), Ok(None));
        for workers in 3..=100 {
            assert_eq!(validate_workers(Some(workers)), Ok(Some(workers)));
        }
        for refused in [1, 2, 101] {
            assert!(validate_workers(Some(refused)).is_err(), "{refused}");
        }
        // card p3-server-panel-fixes (the operator, 2026-12-13: «Those must be numeric field, not dropdown. 0 or empty means
        // unlimited»): every place that sets streams is a number field, in both pages, read and checked by one function
        let field = |page: &str, id: &str| {
            let at = page.find(&format!("<input type=\"number\" id=\"{id}\" class=\"workers-input\" min=\"3\" max=\"100\""));
            at.map(|at| page[at..at + page[at..].find('>').unwrap()].to_owned())
        };
        for (id, empty) in [
            ("new_workers", "без ограничения"),
            ("edit_workers", "без ограничения"),
            ("group_workers", "без ограничения"),
            // the batch sets keys in groups too, where an empty field takes the group's (the verify's V1)
            ("hubWorkersInput", "без своего ограничения"),
        ] {
            let tag = field(PANEL_HTML, id).unwrap_or_else(|| panic!("{id}"));
            assert!(tag.contains("oninput=\"limitValue(this.id)\""), "{id}");
            assert!(tag.contains(&format!("placeholder=\"{empty}\"")), "{id}");
        }
        // card p3-controls-panel: «Подключений одновременно» the same way, from 1; the server's number and a fixed count of the
        // client settings are never empty
        for (id, min, tail) in [
            ("new_device_limit", 1, "placeholder=\"как у сервера: 3\" oninput=\"limitValue(this.id)\""),
            ("edit_device_limit", 1, "placeholder=\"как у сервера: 3\" oninput=\"limitValue(this.id)\""),
            ("group_device_limit", 1, "placeholder=\"как у сервера: 3\" oninput=\"limitValue(this.id)\""),
            ("hubDeviceLimitInput", 1, "placeholder=\"без своего числа\" oninput=\"limitValue(this.id)\""),
            ("server_device_limit", 1, "required oninput=\"serverDeviceLimitChanged()\""),
            ("setStreamsCount", 3, "required aria-label=\"Число потоков\" oninput=\"clientSetChanged()\""),
        ] {
            let tag = format!("<input type=\"number\" id=\"{id}\" min=\"{min}\" max=\"100\" step=\"1\" inputmode=\"numeric\" {tail}");
            assert!(PANEL_HTML.contains(&tag), "{id}");
        }
        assert!(field(GROUP_ADMIN_HTML, "hubWorkersInput").unwrap().contains("placeholder=\"как у группы\""));
        for page in [PANEL_HTML, GROUP_ADMIN_HTML] {
            assert!(!page.contains("workers-select"), "no select is left");
            for id in ["new_workers", "edit_workers", "group_workers", "hubWorkersInput", "new_device_limit", "edit_device_limit", "group_device_limit", "hubDeviceLimitInput", "server_device_limit"] {
                for read in [format!("getElementById('{id}')?.value"), format!("getElementById('{id}').value")] {
                    assert!(!page.contains(&read), "{id} is read past the check");
                }
            }
        }
        assert!(GROUP_ADMIN_HTML.contains("(n === 0 || (n >= 3 && n <= 100))"));
        assert!(GROUP_ADMIN_HTML.contains("`3–100, пусто — ${esc(input.placeholder)}`"));
        assert!(PANEL_HTML.contains("(n === 0 ? !input.required : n >= min && n <= 100)"));
        assert!(PANEL_HTML.contains("`${min}–100` + (input.required ? '' : `, пусто — ${esc(input.placeholder)}`)"));
        // a key of a group says the group's limit in its empty field
        assert!(PANEL_HTML.contains("placeholder = groupId ? 'как у группы' : 'без ограничения'"));
    }

    /// Card p3-controls-panel: a dialog that stored the number in force would make it the key's own, and the group's and the
    /// server's would reach nobody (card p3-limits-server); «Отвязать» goes by the one word that says it was done.
    #[test]
    fn the_dialogs_show_and_send_a_keys_own_number_and_one_exact_unbind() {
        let body = |page: &'static str, name: &str| {
            page.split(&format!("function {name}(")).nth(1).unwrap().split("\n        }\n").next().unwrap().to_owned()
        };
        assert!(body(PANEL_HTML, "openEditClientDlg").contains("setLimit('edit_device_limit', c.device_limit_own);"));
        assert!(body(PANEL_HTML, "openNewClientDlg").contains("setLimit('new_device_limit', 0);"));
        for (name, field) in [("createClient", "new_device_limit"), ("saveClientChanges", "edit_device_limit")] {
            let body = body(PANEL_HTML, name);
            assert!(body.contains(&format!("limitValue('{field}')")) && body.contains("device_limit: deviceLimit"), "{name}");
        }
        assert!(!PANEL_HTML.contains("device_limit').value"));
        assert!(body(PANEL_HTML, "saveRoutingRule").contains("forced: document.getElementById('ruleForced').checked"));
        for page in [PANEL_HTML, GROUP_ADMIN_HTML] {
            let unbind = body(page, "unbindDevice");
            assert!(unbind.contains("JSON.stringify({ device: bound.device, bound_at: bound.bound_at })") && unbind.contains(".unbound"));
            let asks = body(page, "askUnbind");
            assert!(asks.contains("10 минут не сможет подключиться") && asks.contains("ваш VPN отключится"));
            assert!(unbind.contains("Сервер не ответил.") && unbind.contains("').close()"));
            // card p3-unbind-all: the number said is the server's, the page's list may be older
            let all = body(page, "unbindAll");
            assert!(all.contains("JSON.stringify({ all: true })") && all.contains(".unbound") && all.contains("${done}"));
            // one of them may carry this very page: said before, and a lost answer leaves no old list to press again
            assert!(all.contains("Сервер не ответил.") && all.contains("').close()"));
            let asks = body(page, "askUnbindAll");
            assert!(asks.contains("10 минут не смогут подключиться") && asks.contains("ваш VPN отключится"));
            assert!(body(page, "renderBound").contains(".hidden = bound.length < 2;"));
        }
        // the server gives the client settings in an order of its own: a comparison of texts would take them for edited, and save
        // the old ones over what an import has just brought
        assert!(!PANEL_HTML.contains("JSON.stringify(savedClientSet)") && !PANEL_HTML.contains("JSON.stringify(typedClientSet())"));
        // a switch waits for the settings: before them it cannot name who would be cut off
        for id in ["strictAppsToggle", "bindDevicesToggle"] {
            assert!(PANEL_HTML.contains(&format!("id=\"{id}\" disabled onchange=")), "{id}");
        }
        // the group's owner sees the number and has no field for it
        assert!(GROUP_ADMIN_HTML.contains("id=\"editDeviceLimit\"") && !GROUP_ADMIN_HTML.contains("device_limit:"));
    }

    #[test]
    fn a_groups_stream_limit_is_set_by_its_owner() {
        // Only the group's admin could set it; the owner's group dialog sends it with the group's own request.
        let update = |body: &str| serde_json::from_str::<super::UpdateGroupRequest>(body).unwrap();
        let mut group = crate::model::ClientGroup { id: "grp_1".into(), name: "Друзья".into(), ..Default::default() };
        super::apply_group_update(&mut group, update(r#"{"workers":20}"#)).unwrap();
        assert_eq!(group.workers, Some(20));
        assert_eq!(super::group_info(&group, 3, (1, 2), 4).workers, Some(20), "and the list gives it back");
        super::apply_group_update(&mut group, update(r#"{"name":" Семья "}"#)).unwrap();
        assert_eq!((group.name.as_str(), group.workers), ("Семья", Some(20)), "a rename leaves the limit alone");
        // refused whole: the name and the rule of a request whose limit is refused are not taken either
        for refused in [1, 2, 101] {
            let body = format!(r#"{{"name":"Другое","routing_rule_id":"rule","workers":{refused}}}"#);
            assert!(super::apply_group_update(&mut group, update(&body)).is_err(), "{refused}");
            assert_eq!((group.name.as_str(), group.routing_rule_id.as_str(), group.workers), ("Семья", "", Some(20)));
        }
        assert!(super::apply_group_update(&mut group, update(r#"{"name":"  ","workers":10}"#)).is_err());
        assert_eq!(group.workers, Some(20));
        super::apply_group_update(&mut group, update(r#"{"workers":0}"#)).unwrap();
        assert_eq!(group.workers, None, "0 is no limit");
        assert_eq!(super::group_info(&group, 0, (0, 0), 0).workers, None);
    }

    #[test]
    fn a_message_outlives_the_dialog_it_was_shown_in() {
        // A message goes into the dialog on top, where it is seen. Most of them are said by a dialog that closes at once
        // («Изменения сохранены»): a closed dialog draws nothing, so each page's dialogs hand the message on when they
        // close, to the dialog now on top or to the page. The group admin's page had no such handler and lost every one.
        let hands_on = |page: &str, message: &str| {
            let moved = format!(".closest('dialog[open]') || document.body).appendChild({message});");
            page.split("dlg.addEventListener('close', () => {").skip(1).any(|after| {
                let handler = after.split("});").next().unwrap_or_default();
                handler.contains(&format!("{message}.parentElement === dlg")) && handler.contains(&moved)
            })
        };
        assert!(hands_on(PANEL_HTML, "toastBox"), "the panel");
        assert!(hands_on(GROUP_ADMIN_HTML, "t"), "the group admin's page");
        for page in [PANEL_HTML, GROUP_ADMIN_HTML] {
            // and the handler is put on every dialog of the page, not on one
            assert!(page.contains("document.querySelectorAll('dialog').forEach(dlg => {"));
        }
    }

    #[test]
    fn the_version_label_is_the_panel_headers_alone() {
        // The detectors read the header's aria-label (the version, then the author) out of the binary: the drawing is
        // shared by the group admin's page, the label is not, so the binary carries it once.
        // It carries the crate's version: a bump cannot leave it stale (2.5.2 said 2.5.0).
        assert_eq!(PANEL_HTML.matches("by amurcanov\"").count(), 1);
        assert_eq!(PANEL_HTML.matches(concat!("aria-label=\"v", env!("CARGO_PKG_VERSION"), " by amurcanov\"")).count(), 1);
        assert!(!GROUP_ADMIN_HTML.contains("by amurcanov\"") && !LOGIN_HTML.contains("by amurcanov\""));
        assert_eq!(GROUP_ADMIN_HTML.matches("id=\"versionLogoGradient\"").count(), 1);
        // the icons' licence goes wherever the icons go, and so into the binary
        let licence = include_str!("../app/src/main/assets/licenses/Lucide-LICENSE.txt");
        for page in [PANEL_HTML, GROUP_ADMIN_HTML, LOGIN_HTML] {
            // the login page says no name (card p3-panel-no-fingerprint; the operator, 2026-12-08: «Neutral words»)
            assert_eq!(page.contains("сборка SanityProtocol"), page != LOGIN_HTML);
            assert_eq!(page.contains("<symbol id=\"i-"), page.contains(licence));
        }
        assert!(PANEL_HTML.contains(licence) && GROUP_ADMIN_HTML.contains(licence));
    }

    /// The header's drawn version is the crate's: 2.6.1's panel still showed v2.6.0, its drawing made by hand.
    #[test]
    fn the_version_drawn_in_the_header_is_the_servers() {
        use crate::version_drawing::draw;
        let (drawn, path) = (draw(env!("CARGO_PKG_VERSION")), |svg: &str| svg.split(" d=\"").nth(1).unwrap().split('"').next().unwrap().to_owned());
        for page in [PANEL_HTML, GROUP_ADMIN_HTML] {
            assert_eq!(page.matches("class=\"brand-version\"").count(), 1);
            assert!(page.contains(&drawn), "not v{}", env!("CARGO_PKG_VERSION"));
        }
        assert!(!LOGIN_HTML.contains("brandVersionGradient"));
        // v2.6.0 is as wide as the drawing made by hand was, and each sign of a version is in it, no two of them alike
        assert!(draw("2.6.0").contains("style=\"--wide: 1.000\" viewBox=\"4 10 146 42\""));
        for version in ["2.6.10", "0.123.456", "7.8.9"] {
            assert_eq!(path(&draw(version)).matches('M').count(), 1 + version.len(), "{version}");
        }
        let signs: std::collections::HashSet<String> = "0123456789.".chars().map(|sign| path(&draw(&sign.to_string()))).collect();
        assert_eq!(signs.len(), 11);
        assert_eq!(draw("2.7.0-test"), draw("2.7.0"));
    }

    /// Card p3-link-titles (S11, D1–D5): every link the server makes carries its title last — the client's name by
    /// default — and a link with none is byte for byte the one made before the card; the feeds name their items by it; the
    /// setting is stored (the default as nothing), refused past 200 characters, previewed on a real row without being
    /// stored, and carried by export and import.
    #[tokio::test]
    async fn a_link_carries_its_connections_title() {
        use axum::extract::{Json, Path, State};
        use axum::response::IntoResponse;
        let app = router_app("");
        {
            let mut db = app.db.write().await;
            let entry = |name: &str, group: &str, sub: &str| crate::model::PasswordEntry {
                name: name.into(),
                group_id: group.into(),
                sub_uuid: sub.into(),
                ..crate::model::PasswordEntry::default()
            };
            db.passwords.insert("masha-password-01".into(), entry("Маша", "g1", "masha-sub"));
            db.passwords.insert("oleg-password-001".into(), entry("Олег", "", "oleg-sub"));
            db.passwords.insert("noname-password-1".into(), entry("", "", "noname-sub"));
        }
        let state = || super::WebState { app: app.clone() };
        let host = "203.0.113.7"; // router_app's configured address: every link and the preview dial it
        async fn made(app: &crate::App, host: &str) -> Vec<String> {
            let db = app.db.read().await;
            let entry = |password: &str| decrypt_csqtt_link(&make_entry_link(host, 46000, password, &db.passwords[password], &db)).unwrap();
            vec![
                decrypt_csqtt_link(&super::make_main_link(host, 46000, &db)).unwrap(),
                entry("masha-password-01"),
                entry("oleg-password-001"),
                entry("noname-password-1"),
            ]
        }
        let names = |payloads: &[String]| -> Vec<Option<String>> {
            payloads
                .iter()
                .map(|payload| {
                    let last = payload.rsplit('&').next().unwrap();
                    assert_eq!(payload.matches("name=").count(), usize::from(last.starts_with("name=")), "the title is last: {payload}");
                    last.strip_prefix("name=").map(str::to_owned)
                })
                .collect()
        };
        let encoded = |title: &str| Some(super::url_encode(title));
        // the default: the password's name, «Владелец» for the main one, none for a client with no name
        assert_eq!(names(&made(&app, host).await), [encoded("Владелец"), encoded("Маша"), encoded("Олег"), None]);
        assert!(super::url_encode("Ма ша").contains("%20"), "a space is %20, never + (MCRF reads + as +)");
        {
            let db = app.db.read().await;
            let (own, token_mode, owner) = db.entry_link_inputs(&db.passwords["noname-password-1"]);
            let before = make_client_link(host, 46000, "noname-password-1", own, token_mode, owner, db.vk_calls(), &crate::teams_links::link_calls(&db), "");
            assert_eq!(made(&app, host).await[3], decrypt_csqtt_link(&before).unwrap(), "no title: the link as before");
        }
        let post = |value: serde_json::Value| Json(serde_json::from_value::<super::SettingsRequest>(value).unwrap());
        let stored = || crate::model::load_database(&app.config_dir).unwrap().link_title;
        let ok = axum::http::StatusCode::OK;
        // «Своё…»: stored, and every link follows at once
        let response = super::settings_post(State(state()), post(serde_json::json!({"link_title": "{client} · {group}"}))).await;
        assert_eq!(response.status(), ok);
        assert_eq!(stored().as_deref(), Some("{client} · {group}"));
        assert_eq!(names(&made(&app, host).await), [encoded("Владелец"), encoded("Маша · Группа"), encoded("Олег"), None]);
        // the feeds: an item is named by the title, else as before
        let body = |response: axum::response::Response| async move {
            serde_json::from_slice::<serde_json::Value>(&axum::body::to_bytes(response.into_body(), usize::MAX).await.unwrap()).unwrap()
        };
        let single = |sub: &str| super::client_sub_json(State(state()), Path(sub.to_owned()), axum::http::HeaderMap::new(), None);
        let group = || super::group_sub_json(State(state()), Path("group-sub".to_owned()), axum::http::HeaderMap::new(), None);
        assert_eq!(body(single("masha-sub").await).await["name"], "Маша · Группа");
        assert_eq!(body(single("noname-sub").await).await["name"], "Клиент");
        assert_eq!(body(group().await).await["clients"][0]["name"], "Маша · Группа");
        // the preview: the template on a real row (a named client in a group), nothing stored
        let preview = |template: &str| {
            super::link_title_preview(State(state()), axum::http::HeaderMap::new(), Json(super::LinkTitlePreviewRequest { link_title: template.to_owned() }))
        };
        assert_eq!(body(preview("{server} — {client} · {group}").await).await["title"], "203.0.113.7 — Маша · Группа");
        assert_eq!(body(preview("").await).await["title"], "");
        assert_eq!(preview(&"Ж".repeat(201)).await.status(), axum::http::StatusCode::BAD_REQUEST);
        assert_eq!(stored().as_deref(), Some("{client} · {group}"), "a preview stores nothing");
        // past 200 characters: refused, nothing changed; 200 Cyrillic letters (400 bytes) taken
        let response = super::settings_post(State(state()), post(serde_json::json!({"link_title": "Ж".repeat(201)}))).await;
        assert_eq!(response.status(), axum::http::StatusCode::BAD_REQUEST);
        assert_eq!(stored().as_deref(), Some("{client} · {group}"));
        assert_eq!(super::settings_post(State(state()), post(serde_json::json!({"link_title": "Ж".repeat(200)}))).await.status(), ok);
        // an empty template: no titles anywhere, the feeds as before
        assert_eq!(super::settings_post(State(state()), post(serde_json::json!({"link_title": ""}))).await.status(), ok);
        assert_eq!(stored().as_deref(), Some(""));
        assert_eq!(names(&made(&app, host).await), [None, None, None, None]);
        assert_eq!(body(single("masha-sub").await).await["name"], "Маша");
        assert_eq!(body(single("owner-sub").await).await["name"], "Владелец");
        // export carries it; an import takes it when the file names it, keeps the server's own when not
        let exported = body(super::api_export_get(State(state())).await.into_response()).await;
        assert_eq!(exported["link_title"], "");
        let import = |config: serde_json::Value| {
            super::api_import_post(State(state()), Json(serde_json::from_value(serde_json::json!({"import_clients": false, "config": config})).unwrap()))
        };
        let mut file = exported.clone();
        file["link_title"] = serde_json::json!("{server}");
        assert_eq!(import(file).await.status(), ok);
        assert_eq!(stored().as_deref(), Some("{server}"));
        let mut older = exported.clone();
        older.as_object_mut().unwrap().remove("link_title");
        assert_eq!(import(older).await.status(), ok);
        assert_eq!(stored().as_deref(), Some("{server}"), "a file without it keeps the server's own");
        // «Имя клиента» again: stored as nothing, GET says the template in force
        assert_eq!(super::settings_post(State(state()), post(serde_json::json!({"link_title": "{client}"}))).await.status(), ok);
        assert_eq!(stored(), None);
        assert_eq!(body(super::settings_get(State(state())).await.into_response()).await["link_title"], "{client}");
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    /// Card p3-limits-server: the connections number through the API — a key's own, its group's, the server's — and through
    /// an export and an import, a version 1 file's 3 being no key's own number.
    #[tokio::test]
    async fn the_connections_number_through_the_api_and_an_export() {
        use axum::extract::{Path, State};
        use axum::{Json, response::IntoResponse};
        let app = router_app("");
        let state = || super::WebState { app: app.clone() };
        let (ok, bad) = (axum::http::StatusCode::OK, axum::http::StatusCode::BAD_REQUEST);
        async fn body(response: axum::response::Response) -> serde_json::Value {
            serde_json::from_slice(&axum::body::to_bytes(response.into_body(), usize::MAX).await.unwrap()).unwrap()
        }
        fn read<T: serde::de::DeserializeOwned>(value: serde_json::Value) -> Json<T> {
            Json(serde_json::from_value(value).unwrap())
        }
        let settings = |limit: u32| super::settings_post(State(state()), read(serde_json::json!({ "device_limit": limit })));
        let group = |limit: u32| {
            super::groups_update(State(state()), Path("g1".to_owned()), read(serde_json::json!({ "device_limit": limit })))
        };
        let key = |password: &str, limit: Option<u32>| {
            let mut value = serde_json::json!({"name": password, "days": 0, "password": password, "group_id": "g1"});
            if let Some(limit) = limit {
                value["device_limit"] = limit.into();
            }
            value
        };
        let create = |password: &'static str, limit| {
            super::clients_create(State(state()), axum::http::HeaderMap::new(), read(key(password, limit)))
        };
        let update = |password: &'static str, limit| {
            super::client_update(State(state()), Path(password.to_owned()), read(key(password, limit)))
        };
        // the number in force and the key's own, as the lists give them
        let shown = || async {
            let db = app.db.read().await;
            ["with-own-number-1", "with-none-of-its-1"].map(|password| {
                let info = super::entry_client_info(&db, "203.0.113.5", 46000, (0, 0), password, &db.passwords[password]);
                (info.device_limit.unwrap(), info.device_limit_own)
            })
        };
        assert_eq!(create("with-own-number-1", Some(3)).await.status(), ok);
        assert_eq!(create("with-none-of-its-1", None).await.status(), ok);
        assert_eq!(shown().await, [(3, Some(3)), (3, None)]);
        assert_eq!(settings(8).await.status(), ok);
        assert_eq!(shown().await, [(3, Some(3)), (8, None)]);
        assert_eq!(group(5).await.status(), ok);
        assert_eq!(shown().await, [(3, Some(3)), (5, None)]);
        let data = body(super::group_admin_data_get(State(state()), Path("group-admin".to_owned())).await.into_response()).await;
        let numbers: BTreeSet<u64> = data["clients"].as_array().unwrap().iter().map(|c| c["device_limit"].as_u64().unwrap()).collect();
        assert_eq!(numbers, BTreeSet::from([3, 5]), "the group's owner sees the number in force");
        // absent keeps a key's own, 0 clears it; the group's 0 leaves the server's; out of range is refused, the server's 0 too
        assert_eq!(update("with-own-number-1", None).await.status(), ok);
        assert_eq!(shown().await[0], (3, Some(3)));
        assert_eq!(update("with-own-number-1", Some(0)).await.status(), ok);
        assert_eq!(shown().await[0], (5, None));
        assert_eq!(group(0).await.status(), ok);
        assert_eq!(shown().await, [(8, None), (8, None)]);
        for response in [settings(0).await, settings(101).await, group(101).await, update("with-own-number-1", Some(101)).await] {
            assert_eq!(response.status(), bad);
        }
        assert_eq!(body(super::settings_get(State(state())).await.into_response()).await["device_limit"], 8);

        // an export and an import on another server: a 3 of a key's own stays one, also where the file has no server's number
        assert_eq!(update("with-own-number-1", Some(3)).await.status(), ok);
        let exported = body(super::api_export_get(State(state())).await.into_response()).await;
        assert_eq!((&exported["version"], &exported["device_limit"]), (&2.into(), &8.into()));
        let mut no_number = exported.clone();
        no_number.as_object_mut().unwrap().remove("device_limit");
        let mut version_1 = no_number.clone();
        version_1["version"] = 1.into();
        for (file, own, servers) in [(exported, Some(3), Some(8)), (no_number, Some(3), None), (version_1, None, None)] {
            let other = router_app("");
            let response = super::api_import_post(State(super::WebState { app: other.clone() }), read(serde_json::json!({ "config": file }))).await;
            assert_eq!(response.status(), ok);
            let db = other.db.read().await;
            assert_eq!((db.passwords["with-own-number-1"].device_limit, db.device_limit), (own, servers));
            let _ = std::fs::remove_dir_all(&other.config_dir);
        }
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    /// Card p3-bind-per-key: a key's and a group's own binding through the API, and what forgets a key's devices.
    #[tokio::test]
    async fn a_keys_and_a_groups_own_binding_through_the_api() {
        use axum::extract::{Path, State};
        use axum::{Json, response::IntoResponse};
        let app = router_app("");
        let state = || super::WebState { app: app.clone() };
        let ok = axum::http::StatusCode::OK;
        async fn body(response: axum::response::Response) -> serde_json::Value {
            serde_json::from_slice(&axum::body::to_bytes(response.into_body(), usize::MAX).await.unwrap()).unwrap()
        }
        fn read<T: serde::de::DeserializeOwned>(value: serde_json::Value) -> Json<T> {
            Json(serde_json::from_value(value).unwrap())
        }
        let now = crate::model::now();
        let create = async |name: &str, more: serde_json::Value| {
            let mut value = serde_json::json!({ "name": name, "days": 0, "password": format!("{name}-password-1") });
            value.as_object_mut().unwrap().extend(more.as_object().unwrap().clone());
            assert_eq!(super::clients_create(State(state()), Default::default(), read(value)).await.status(), ok);
            app.db.write().await.passwords.get_mut(&format!("{name}-password-1")).unwrap().no_id_at = Some(now - 30);
        };
        create("follows", serde_json::json!({})).await;
        create("grouped", serde_json::json!({ "group_id": "g1" })).await;
        create("own", serde_json::json!({ "bind_devices": true })).await;
        let edit = async |name: &str, more: serde_json::Value| {
            let mut value = serde_json::json!({ "name": name, "days": 0 });
            value.as_object_mut().unwrap().extend(more.as_object().unwrap().clone());
            assert_eq!(super::client_update(State(state()), Path(format!("{name}-password-1")), read(value)).await.status(), ok);
        };
        let group = async |value: serde_json::Value| {
            assert_eq!(super::groups_update(State(state()), Path("g1".to_owned()), read(value)).await.status(), ok);
        };
        let switch = async |on: bool| {
            assert_eq!(super::settings_post(State(state()), read(serde_json::json!({ "bind_devices": on }))).await.status(), ok);
        };
        // every key a phone connects with takes a place where it is bound; then: in force, its own, how many places are taken
        let connect = async || {
            let mut db = app.db.write().await;
            for name in ["follows", "grouped", "own"] {
                db.bind_device(&format!("{name}-password-1"), 0xa, true, 1_000);
            }
        };
        let shown = async |name: &str| {
            let key = format!("{name}-password-1");
            let db = app.db.read().await;
            let value = serde_json::to_value(super::entry_client_info(&db, "203.0.113.5", 46000, (0, 0), &key, &db.passwords[&key])).unwrap();
            assert_eq!(value["no_id_at"], now - 30);
            assert_eq!(value.get("bound_devices").is_some(), value["bind_devices"] == true);
            (value["bind_devices"].as_bool().unwrap(), value["bind_devices_own"].as_bool(), db.passwords[&key].bound.len())
        };
        let settings = async || {
            let value = body(super::settings_get(State(state())).await.into_response()).await["bind_devices"].clone();
            let names: Vec<String> = value["keys"].as_array().unwrap().iter().map(|key| key["name"].as_str().unwrap().to_owned()).collect();
            (value["on"].as_bool().unwrap(), value["own_groups"].as_u64().unwrap(), value["own_keys"].as_u64().unwrap(), names.join(" "))
        };
        connect().await;
        assert_eq!((shown("follows").await, shown("grouped").await, shown("own").await), ((false, None, 0), (false, None, 0), (true, Some(true), 1)));
        // while the switch is off the list names whom it would cut: not the key that is bound already
        assert_eq!(settings().await, (false, 0, 1, "follows grouped".into()));

        group(serde_json::json!({ "bind_devices": false })).await;
        switch(true).await;
        connect().await;
        assert_eq!((shown("follows").await, shown("grouped").await), ((true, None, 1), (false, None, 0)));
        assert_eq!(settings().await, (true, 1, 1, "follows own".into()), "a group that is off is cut by nothing");
        // a save that does not name it changes nothing, for a key and for a group
        edit("own", serde_json::json!({ "device_limit": 2 })).await;
        group(serde_json::json!({ "workers": 9 })).await;
        assert_eq!((shown("own").await, shown("grouped").await), ((true, Some(true), 1), (false, None, 0)));
        assert_eq!(body(super::groups_get(State(state())).await).await[0]["bind_devices"], false);

        // off for one key; and a key that goes into a group where it is off
        edit("own", serde_json::json!({ "bind_devices": false })).await;
        edit("follows", serde_json::json!({ "group_id": "g1" })).await;
        assert_eq!((shown("own").await, shown("follows").await), ((false, Some(false), 0), (false, None, 0)));
        // null is «По умолчанию» again
        edit("own", serde_json::json!({ "bind_devices": null })).await;
        group(serde_json::json!({ "bind_devices": null })).await;
        connect().await;
        for name in ["own", "follows", "grouped"] {
            assert_eq!(shown(name).await, (true, None, 1), "{name}");
        }
        assert_eq!(settings().await, (true, 0, 0, "follows grouped own".into()));
        // several moved at once
        group(serde_json::json!({ "bind_devices": false })).await;
        assert_eq!((shown("follows").await, shown("grouped").await, shown("own").await.2), ((false, None, 0), (false, None, 0), 1));
        let moved = super::api_clients_batch_group(State(state()), read(serde_json::json!({ "passwords": ["own-password-1"], "group_id": "g1" }))).await;
        assert_eq!(moved.status(), ok);
        assert_eq!(shown("own").await, (false, None, 0));
        // the owner's main password is never bound
        let owner = serde_json::to_value(super::owner_client_info(&*app.db.read().await, "h", 1, "", (0, 0), (0, 0))).unwrap();
        assert!(owner["bind_devices"].is_null() && owner.get("bound_devices").is_none());

        // an export has the choices, and another server takes them; a file of 2.6.1 has none
        edit("own", serde_json::json!({ "bind_devices": true })).await;
        let file = body(super::api_export_get(State(state())).await.into_response()).await;
        let mut older = file.clone();
        older["groups"]["g1"].as_object_mut().unwrap().remove("bind_devices");
        older["clients"].as_array_mut().unwrap().iter_mut().for_each(|client| drop(client.as_object_mut().unwrap().remove("bind_devices")));
        for (file, key, of_group) in [(file, Some(true), Some(false)), (older, None, None)] {
            let other = router_app("");
            {
                // a key here that names a group the file brings
                let mut db = other.db.write().await;
                db.groups.clear();
                db.bind_devices = true;
                db.passwords.insert("here".into(), crate::model::PasswordEntry { group_id: "g1".into(), ..Default::default() });
                assert!(db.bind_device("here", 0xa, true, 1_000));
            }
            let taken = super::api_import_post(State(super::WebState { app: other.clone() }), read(serde_json::json!({ "config": file, "import_settings": false }))).await;
            assert_eq!(taken.status(), ok);
            {
                let db = other.db.read().await;
                assert_eq!((db.passwords["own-password-1"].bind_devices, db.groups["g1"].bind_devices), (key, of_group));
                assert_eq!(db.passwords["here"].bound.len(), usize::from(of_group.is_none()));
            }
            let _ = std::fs::remove_dir_all(&other.config_dir);
        }
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    /// Card p3-controls-server: the two switches, the client settings, the forced mark and an exact unbind through the API.
    #[tokio::test]
    async fn the_owners_controls_through_the_api() {
        use axum::extract::{Path, State};
        use axum::{Json, response::IntoResponse};
        let app = router_app("");
        let state = || super::WebState { app: app.clone() };
        let (ok, bad) = (axum::http::StatusCode::OK, axum::http::StatusCode::BAD_REQUEST);
        async fn body(response: axum::response::Response) -> serde_json::Value {
            serde_json::from_slice(&axum::body::to_bytes(response.into_body(), usize::MAX).await.unwrap()).unwrap()
        }
        fn read<T: serde::de::DeserializeOwned>(value: serde_json::Value) -> Json<T> {
            Json(serde_json::from_value(value).unwrap())
        }
        let settings = |value: serde_json::Value| super::settings_post(State(state()), read(value));
        let shown = || async { body(super::settings_get(State(state())).await.into_response()).await };
        let now = crate::model::now();
        {
            let mut db = app.db.write().await;
            db.vk_calls = crate::model::VK_CALLS_SERVER.into();
            db.words_since = 5;
            for (password, name, no_word_at, no_id_at) in [
                ("alice-password-1", "Алиса", Some(now - 60), None),
                ("bob-password-001", "Боб", Some(now - 30), Some(now - 30)),
                ("carol-password-1", "Карина", Some(now - 8 * 86_400), None),
            ] {
                let entry = crate::model::PasswordEntry {
                    name: name.into(),
                    group_id: "g1".into(),
                    ip: "10.66.67.3".into(),
                    device_limit: Some(1),
                    no_word_at,
                    no_id_at,
                    ..Default::default()
                };
                db.passwords.insert(password.into(), entry);
            }
        }
        let first = shown().await;
        assert_eq!(first["strict_apps"], serde_json::json!({"on": false, "since": 5, "keys": [{"name": "Боб", "at": now - 30}, {"name": "Алиса", "at": now - 60}]}));
        assert_eq!(first["bind_devices"], serde_json::json!({"on": false, "since": 5, "keys": [{"name": "Боб", "at": now - 30}], "own_groups": 0, "own_keys": 0}));
        assert_eq!(first["client_set"], serde_json::json!({}));
        let key = || async {
            let db = app.db.read().await;
            super::entry_client_info(&db, "203.0.113.5", 46000, (0, 0), "alice-password-1", &db.passwords["alice-password-1"])
        };
        assert!(key().await.link_plain.is_some());
        assert!(serde_json::to_value(key().await).unwrap().get("bound_devices").is_none(), "nothing new while it is off");

        assert_eq!(settings(serde_json::json!({"client_set": {"streams": 2}})).await.status(), bad);
        assert_eq!(settings(serde_json::json!({"client_set": {"streams": 101}})).await.status(), bad);
        let set = serde_json::json!({"prov": true, "streams": 3, "lan": false});
        // three phones on: one came without the word, one with it, and the owner's own
        let phone = |id: u64, password: &str, device: u128, follows: bool| {
            use std::sync::atomic::{AtomicBool, Ordering};
            let (address, device) = (std::net::SocketAddr::from(([198, 51, 100, 1], 10_000 + id as u16)), crate::protocol::DeviceKey::Id(device));
            let session = crate::protocol::Session::new(id, address, password, device, 1, "salt", false, std::sync::Arc::new(AtomicBool::new(false)), 0);
            session.follows.store(follows, Ordering::Release);
            *crate::lock_unpoison(&session.tunnel_ip) = Some([10, 66, 67, 3]);
            app.sessions.insert(id, session);
        };
        let on = || {
            let mut ids: Vec<u64> = app.sessions.iter().map(|session| session.id).collect();
            ids.sort();
            ids
        };
        phone(1, "bob-password-001", 0xb, false);
        phone(2, "alice-password-1", 0xa, true);
        phone(3, "owner-main-password", 0xc, false);
        assert_eq!(settings(serde_json::json!({"client_set": set, "strict_apps": true, "bind_devices": true})).await.status(), ok);
        assert_eq!(on(), [2, 3], "the switch ends what came without the word, but not the owner's own");
        assert_eq!(shown().await["net_dns"]["on"], true, "on by itself");
        assert_eq!(settings(serde_json::json!({"net_dns": false})).await.status(), ok);
        // a save of something else keeps all four
        assert_eq!(settings(serde_json::json!({"device_limit": 2})).await.status(), ok);
        let now_shown = shown().await;
        assert_eq!(now_shown["net_dns"]["on"], false);
        assert_eq!(
            (&now_shown["strict_apps"]["on"], &now_shown["bind_devices"]["on"], &now_shown["client_set"]),
            (&true.into(), &true.into(), &set)
        );
        assert!(key().await.link_plain.is_none(), "no link is offered for an app that would be refused");

        app.db.write().await.bind_device("alice-password-1", 0xa, true, 1_000);
        let named = "0000000000000000000000000000000a";
        assert_eq!(
            serde_json::to_value(key().await).unwrap()["bound_devices"],
            serde_json::json!([{"device": named, "bound_at": 1_000, "last_at": 1_000}])
        );
        let unbind = |value: Option<serde_json::Value>| {
            let sent = value.map(|value| value.to_string()).unwrap_or_default();
            super::client_unbind(State(state()), Path("alice-password-1".to_owned()), sent.into())
        };
        let unbind_raw = |sent: &'static str| super::client_unbind(State(state()), Path("alice-password-1".to_owned()), sent.into());
        // the old call, with no body, ends the key's sessions and unbinds nothing
        assert_eq!(unbind(None).await.status(), ok);
        assert_eq!(on(), [3]);
        phone(4, "alice-password-1", 0xa, true);
        phone(5, "alice-password-1", 0xd, true);
        assert_eq!(app.db.read().await.passwords["alice-password-1"].bound.len(), 1);
        for wrong in [serde_json::json!({"bound_at": 1_000}), serde_json::json!({"device": "a", "bound_at": 1_000}), serde_json::json!({"device": named})] {
            assert_eq!(unbind(Some(wrong)).await.status(), bad);
        }
        let exact = || Some(serde_json::json!({"device": named, "bound_at": 1_000}));
        assert_eq!(body(unbind(Some(serde_json::json!({"device": named, "bound_at": 999}))).await).await["unbound"], false);
        assert_eq!(on(), [3, 4, 5]);
        assert_eq!(body(unbind(exact()).await).await["unbound"], true);
        assert_eq!(on(), [3, 5], "that device is cut, no other of the key");
        assert_eq!(body(unbind(exact()).await).await["unbound"], false, "a second time it does nothing");
        assert!(app.db.read().await.passwords["alice-password-1"].bound.is_empty());
        assert_eq!(unbind(Some(serde_json::json!({"anything": 1}))).await.status(), ok, "a body that names nothing: the old call");
        assert_eq!(on(), [3]);
        assert_eq!(unbind_raw("{\"device\": \"00").await.status(), ok, "nor does a body that is no JSON: the old call, which reads none");

        // the group's admin: their own group's keys only
        app.db.write().await.bind_device("bob-password-001", 0xb, true, 2_000);
        app.db.write().await.passwords.get_mut("carol-password-1").unwrap().group_id.clear();
        let by_admin = |password: &'static str| {
            let sent = serde_json::json!({"device": "0000000000000000000000000000000b", "bound_at": 2_000}).to_string();
            super::group_admin_client_unbind(State(state()), Path(("group-admin".to_owned(), password.to_owned())), sent.into())
        };
        assert_eq!(by_admin("carol-password-1").await.status(), axum::http::StatusCode::FORBIDDEN);
        assert_eq!(body(by_admin("bob-password-001").await).await["unbound"], true);

        // a forced rule: with something in it, and kept by a save that does not name the mark (today's dialog)
        let rule = |mut value: serde_json::Value| {
            value["name"] = "Правило".into();
            value
        };
        let create = |value| super::routing_rules_create(State(state()), read(rule(value)));
        assert_eq!(create(serde_json::json!({"forced": true})).await.status(), bad);
        assert_eq!(create(serde_json::json!({"forced": true, "direct_domains": ["ya.ru"]})).await.status(), ok);
        let id = app.db.read().await.routing_rules.keys().next().unwrap().clone();
        let update = |value| super::routing_rules_update(State(state()), Path(id.clone()), read(rule(value)));
        assert_eq!(update(serde_json::json!({"direct_domains": ["vk.com"]})).await.status(), ok);
        assert!(app.db.read().await.routing_rules[&id].forced);
        assert_eq!(update(serde_json::json!({"direct_domains": []})).await.status(), bad, "nothing left to force");
        assert_eq!(update(serde_json::json!({"direct_domains": [], "forced": false})).await.status(), ok);
        assert!(!app.db.read().await.routing_rules[&id].forced);
        // the store holds the rule's last mark, not its first (the save waits for the writer)
        assert!(!crate::model::load_database(&app.config_dir).unwrap().routing_rules[&id].forced);
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    /// Card p3-unbind-all: «Отвязать все», by the owner and by a group's admin: every device of the key goes in one write, is cut and
    /// refused for ten minutes, and nothing but the exact word means it.
    #[tokio::test]
    async fn every_device_of_a_key_is_unbound_at_once() {
        use crate::protocol::{DeviceKey, Session};
        use axum::extract::{Path, State};
        use axum::http::StatusCode;
        const KEY: &str = "alice-password-1";
        const OTHER: &str = "carol-password-1";
        for by_admin in [false, true] {
            let app = router_app("");
            let ask = async |password: &str, sent: &str| {
                let (state, sent) = (State(super::WebState { app: app.clone() }), sent.to_owned().into());
                let response = if by_admin {
                    super::group_admin_client_unbind(state, Path(("group-admin".to_owned(), password.to_owned())), sent).await
                } else {
                    super::client_unbind(state, Path(password.to_owned()), sent).await
                };
                let status = response.status();
                let body = axum::body::to_bytes(response.into_body(), usize::MAX).await.unwrap();
                (status, serde_json::from_slice::<serde_json::Value>(&body).unwrap_or_default()["unbound"].clone())
            };
            {
                let mut db = app.db.write().await;
                db.bind_devices = true;
                db.device_limit = Some(3);
                for (password, group) in [(KEY, "g1"), (OTHER, "")] {
                    db.passwords.insert(password.into(), crate::model::PasswordEntry { group_id: group.into(), ..Default::default() });
                    for device in [0xa, 0xb, 0xc] {
                        assert!(db.bind_device(password, device, true, 1_000 + device as i64));
                    }
                }
                crate::model::save_database(&app.config_dir, &db).unwrap();
            }
            // each bound device is on, and one of them with the other key as well
            let come = || {
                for (id, password, device) in [(1, KEY, 0xa), (2, KEY, 0xb), (3, KEY, 0xc), (4, OTHER, 0xa)] {
                    let address = std::net::SocketAddr::from(([198, 51, 100, 1], 10_000 + id as u16));
                    let stop = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
                    app.sessions.insert(id, Session::new(id, address, password, DeviceKey::Id(device), 1, "salt", false, stop, 0));
                }
            };
            let on = || {
                let mut ids: Vec<u64> = app.sessions.iter().map(|session| session.id).collect();
                ids.sort();
                ids
            };
            let bound = async |password: &str| app.db.read().await.passwords[password].bound.len();

            come();
            let named = "0000000000000000000000000000000a";
            for wrong in [
                r#"{"all": false}"#.to_owned(),
                r#"{"all": null}"#.to_owned(),
                r#"{"all": 1}"#.to_owned(),
                r#"{"all": "true"}"#.to_owned(),
                format!(r#"{{"all": true, "device": "{named}", "bound_at": 1010}}"#),
                format!(r#"{{"all": false, "device": "{named}", "bound_at": 1010}}"#),
                r#"{"all": true, "bound_at": 1010}"#.to_owned(),
                r#"{"all": true, "password": "carol-password-1"}"#.to_owned(),
            ] {
                assert_eq!(ask(KEY, &wrong).await.0, StatusCode::BAD_REQUEST, "{wrong}");
                assert_eq!((on(), bound(KEY).await), (vec![1, 2, 3, 4], 3), "{wrong}");
            }
            // what names nothing is the old call: the sessions end, no device is unbound
            for old in ["", "{}", r#"{"All": true}"#, r#"{"all": true"#, "all", r#""all""#, r#"["all"]"#, "true"] {
                come();
                assert_eq!(ask(KEY, old).await, (StatusCode::OK, serde_json::Value::Null), "{old}");
                assert_eq!((on(), bound(KEY).await), (vec![4], 3), "{old}");
            }

            come();
            if by_admin {
                assert_eq!(ask(OTHER, r#"{"all": true}"#).await.0, StatusCode::FORBIDDEN, "not a key of their group");
                let state = State(super::WebState { app: app.clone() });
                let stranger = Path(("no-such-admin".to_owned(), KEY.to_owned()));
                // no such admin: the connection is broken off, whatever its status line says
                let answer = super::group_admin_client_unbind(state, stranger, r#"{"all": true}"#.into()).await;
                assert!(answer.headers().contains_key(super::STEALTH_ABORT_HEADER));
                assert_eq!((on(), bound(KEY).await, bound(OTHER).await), (vec![1, 2, 3, 4], 3, 3));
            }
            // one bound since the page was read goes too, and is counted
            app.db.write().await.passwords.get_mut(KEY).unwrap().device_limit = Some(4);
            assert!(app.db.write().await.bind_device(KEY, 0xd, true, 2_000));
            let before = crate::model::now();
            assert_eq!(ask(KEY, r#"{"all": true}"#).await, (StatusCode::OK, 4.into()));
            let after = crate::model::now();
            assert_eq!((on(), bound(KEY).await, bound(OTHER).await), (vec![4], 0, 3), "another key's devices stay");
            {
                let db = app.db.read().await;
                for device in [0xa, 0xb, 0xc, 0xd] {
                    assert!(db.turns_away(KEY, Some(device), true, before + 599).is_some(), "{device:x} rests");
                    assert!(db.turns_away(KEY, Some(device), true, after + 600).is_none(), "{device:x} may come back");
                }
                assert!(db.turns_away(KEY, Some(0xe), true, after).is_none(), "a new device takes a place meanwhile");
                assert!(db.turns_away(OTHER, Some(0xa), true, after).is_none());
            }
            // in the store by itself
            let mut stored = usize::MAX;
            for _ in 0..100 {
                stored = crate::model::load_database(&app.config_dir).unwrap().passwords[KEY].bound.len();
                if stored == 0 {
                    break;
                }
                tokio::time::sleep(std::time::Duration::from_millis(50)).await;
            }
            assert_eq!(stored, 0);

            // a second press: nobody, and a wait that runs does not start again
            let rests = app.db.read().await.unbound_at.clone();
            assert_eq!(ask(KEY, r#"{"all": true}"#).await, (StatusCode::OK, 0.into()));
            assert_eq!(app.db.read().await.unbound_at, rests);
            assert_eq!(ask("no-such-key", r#"{"all": true}"#).await.0 == StatusCode::OK, !by_admin, "as for one device");
            let _ = std::fs::remove_dir_all(&app.config_dir);
        }
    }

    /// An App as `main` makes one, its store in a fresh directory: the panel's path `secret`, the owner's link page at
    /// `/owner-sub/sub`, a group's at `/group-sub/sub-group` and its admin page at `/group-admin/admin`.
    pub(crate) fn router_app(secret: &str) -> std::sync::Arc<crate::App> {
        use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
        static NEXT: AtomicU64 = AtomicU64::new(0);
        let dir = std::env::temp_dir().join(format!(
            "csqtt-web-router-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ));
        std::fs::create_dir_all(&dir).unwrap();
        let mut db = crate::model::Database {
            main_password: "owner-main-password".into(),
            main_sub_uuid: "owner-sub".into(),
            ..Default::default()
        };
        db.groups.insert(
            "g1".into(),
            crate::model::ClientGroup {
                id: "g1".into(),
                name: "Группа".into(),
                admin_uuid: "group-admin".into(),
                sub_uuid: "group-sub".into(),
                ..Default::default()
            },
        );
        let (auto_restart_interval_tx, _) = tokio::sync::watch::channel(0u8);
        std::sync::Arc::new(crate::App {
            db_persistence: crate::model::DatabasePersistence::new(dir.clone()).unwrap(),
            db: tokio::sync::RwLock::new(db),
            dns: tokio::sync::RwLock::new(String::new()),
            startup_main_password: "owner-main-password".into(),
            config_dir: dir.clone(),
            listen: "127.0.0.1:46000".parse().unwrap(),
            web_port: 46002,
            web_bind: "127.0.0.1".parse().unwrap(),
            web_user: "admin".into(),
            web_pass: "web-password".into(),
            web_secret_path: secret.into(),
            public_ip: std::sync::Arc::new(tokio::sync::RwLock::new("203.0.113.7".into())),
            configured_public_ip: "203.0.113.7".into(),
            secure_cookie: true,
            sessions: dashmap::DashMap::new(),
            password_epochs: dashmap::DashMap::new(),
            web_sessions: dashmap::DashMap::new(),
            login_limits: dashmap::DashMap::new(),
            web_auth_admission: std::sync::Mutex::new(()),
            ended_traffic: Default::default(),
            bytes_from_client: std::sync::Arc::new(AtomicU64::new(0)),
            bytes_to_client: std::sync::Arc::new(AtomicU64::new(0)),
            total_connections: AtomicU64::new(0),
            cpu_percent: AtomicU64::new(0),
            cpu_cores: AtomicU64::new(1),
            started: 0,
            derived_keys: dashmap::DashMap::new(),
            logs: std::sync::Mutex::new(std::collections::VecDeque::new()),
            logging_active: AtomicBool::new(false),
            stream_debug_active: std::sync::Arc::new(AtomicBool::new(false)),
            ice_lock: std::sync::Arc::new(AtomicBool::new(false)),
            dtls_only: std::sync::Arc::new(AtomicBool::new(false)),
            ice_unknown: std::sync::Arc::new(std::sync::atomic::AtomicU64::new(0)),
            log_file_path: dir.join("csqtt.log"),
            proxy_route: tokio::sync::RwLock::new(None),
            proxy_operation: tokio::sync::Mutex::new(()),
            proxy_trigger: tokio::sync::Notify::new(),
            proxy_port_listening: AtomicBool::new(true),
            proxy_health_error: std::sync::RwLock::new(None),
            memory_trim_gate: tokio::sync::Mutex::new(()),
            memory_trim_count: AtomicU64::new(0),
            memory_trim_last_unix: AtomicU64::new(0),
            auto_restart_interval_tx,
            restart_pending: AtomicBool::new(false),
            networks: Default::default(),
            dataplane: std::sync::OnceLock::new(),
            vk: crate::vk_server::VkServer::new(dir.clone(), Box::new(crate::vk_http::Https::new(&dir))),
        })
    }

    /// One unauthenticated GET through the panel's router: its status, headers and body.
    async fn probe(router: &axum::Router, path: &str) -> (axum::http::StatusCode, axum::http::HeaderMap, Vec<u8>) {
        use tower_service::Service;
        let request = axum::http::Request::builder()
            .uri(path)
            .header(axum::http::header::HOST, "203.0.113.7:46002")
            .body(axum::body::Body::empty())
            .unwrap();
        let response = router.clone().call(request).await.unwrap();
        let (status, headers) = (response.status(), response.headers().clone());
        let body = axum::body::to_bytes(response.into_body(), usize::MAX).await.unwrap();
        (status, headers, body.to_vec())
    }

    /// Card p3-panel-rule-size: a rule and a copy of the store have limits of their own, after the login check; every other
    /// route keeps the 16 KB. Whatever the panel exports it loads again, and a refused file changes nothing.
    #[tokio::test]
    async fn a_whole_rule_and_the_panels_own_copy_fit_and_nothing_else_grows() {
        use super::{EXPORT_LIMIT_BYTES, IMPORT_BODY_LIMIT_BYTES, RULE_BODY_LIMIT_BYTES, WEB_BODY_LIMIT_BYTES};
        use axum::{body::Body, http::StatusCode};
        use tower_service::Service;
        let ask = async |app: &std::sync::Arc<crate::App>, method: &str, path: &str, login: bool, body: Body| {
            let from = axum::extract::ConnectInfo(std::net::SocketAddr::from(([203, 0, 113, 9], 50_000)));
            let mut request = axum::http::Request::builder().method(method).uri(path).header("content-type", "application/json").extension(from);
            if login {
                request = request.header("x-api-key", "owner-main-password");
            }
            let response = super::web_router(app).call(request.body(body).unwrap()).await.unwrap();
            let (status, stealth) = (response.status(), response.headers().contains_key(super::STEALTH_ABORT_HEADER));
            let text = axum::body::to_bytes(response.into_body(), usize::MAX).await.unwrap();
            (status, String::from_utf8(text.to_vec()).unwrap(), stealth)
        };
        let store = async |app: &std::sync::Arc<crate::App>| serde_json::to_string(&*app.db.read().await).unwrap();
        let app = router_app("");

        // the longest rule the server keeps, every list full of the longest names
        let name = |i: usize, dot: &str, len: usize| format!("{}{dot}n{i:04}", "a".repeat(len - 5 - dot.len()));
        let list = |dot: &str, len: usize| (0..crate::model::ROUTING_LIST_MAX).map(|i| name(i, dot, len)).collect::<Vec<_>>();
        let ips: Vec<String> = (0..crate::model::ROUTING_LIST_MAX).map(|i| format!("100.100.{}.{}-200.200.200.200", 100 + i / 256, i % 256)).collect();
        let longest = serde_json::json!({ "name": "r", "packages": list(".", 255), "domains": list(".", 254), "ips": ips, "forced": true }).to_string();
        assert!((2_200_000..RULE_BODY_LIMIT_BYTES).contains(&longest.len()), "{}", longest.len());
        let (status, text, _) = ask(&app, "POST", "/api/routing-rules", true, longest.clone().into()).await;
        assert_eq!(status, StatusCode::OK, "{}", &text[..text.len().min(200)]);
        let id = serde_json::from_str::<serde_json::Value>(&text).unwrap()["id"].as_str().unwrap().to_owned();
        let rule = format!("/api/routing-rules/{id}");
        assert_eq!(ask(&app, "PUT", &rule, true, longest.into()).await.0, StatusCode::OK);
        assert_eq!(app.db.read().await.routing_rules[&id].direct_domains.len(), crate::model::ROUTING_LIST_MAX);

        // over its limit: the owner's own language, and the store as it was
        let filler = |bytes: usize| Body::from(format!("{{\"name\":\"{}\"}}", "x".repeat(bytes)));
        let before = store(&app).await;
        for (method, path, limit, words) in [
            ("POST", "/api/routing-rules", RULE_BODY_LIMIT_BYTES, super::RULE_TOO_BIG),
            ("PUT", rule.as_str(), RULE_BODY_LIMIT_BYTES, super::RULE_TOO_BIG),
            ("POST", "/api/import", IMPORT_BODY_LIMIT_BYTES, super::IMPORT_TOO_BIG),
        ] {
            assert_eq!(ask(&app, method, path, true, filler(limit)).await, (StatusCode::PAYLOAD_TOO_LARGE, words.to_owned(), false));
        }
        // every other route as before
        for path in ["/api/groups", "/api/clients", "/api/settings", "/api/notices", "/api/login"] {
            assert_eq!(ask(&app, "POST", path, true, filler(WEB_BODY_LIMIT_BYTES)).await.0, StatusCode::PAYLOAD_TOO_LARGE, "{path}");
        }
        // nobody's body is read before the login check
        for (method, path) in [("POST", "/api/routing-rules"), ("PUT", rule.as_str()), ("POST", "/api/import")] {
            let unread = Body::from_stream(tokio_util::io::ReaderStream::new(NeverRead));
            assert!(ask(&app, method, path, false, unread).await.2, "{method} {path}");
        }
        // a file cut short, and one that waits, unread, while another is loading
        let half = Body::from(r#"{"import_clients":true,"config":{"version":2,"exported_at":1,"clients":[{"password":"half-a-file-1","na"#);
        assert_eq!(ask(&app, "POST", "/api/import", true, half).await.0, StatusCode::BAD_REQUEST);
        {
            let _one = super::IMPORTING.lock().await;
            let unread = Body::from_stream(tokio_util::io::ReaderStream::new(NeverRead));
            let waits = tokio::time::timeout(std::time::Duration::from_millis(200), ask(&app, "POST", "/api/import", true, unread)).await;
            assert!(waits.is_err(), "{waits:?}");
        }
        assert_eq!(store(&app).await, before);

        // the largest copy the panel gives out, to the last bytes, is loaded whole by a new server as the page sends it
        {
            let mut db = app.db.write().await;
            for i in 0..248 {
                let key = crate::model::PasswordEntry { name: format!("Телефон {i}"), sub_uuid: format!("sub-{i}"), ..Default::default() };
                db.passwords.insert(format!("a-key-of-the-copy-{i:03}"), key);
            }
            let mut more = db.routing_rules[&id].clone();
            for i in 0..2 {
                more.id = format!("rule_more{i}");
                db.routing_rules.insert(more.id.clone(), more.clone());
            }
        }
        let size = ask(&app, "GET", "/api/export", true, Body::empty()).await.1.len();
        let fill = crate::model::RoutingRule { id: "rule_fill".into(), direct_domains: vec![String::new()], ..Default::default() };
        app.db.write().await.routing_rules.insert("rule_fill".into(), fill);
        let with_rule = ask(&app, "GET", "/api/export", true, Body::empty()).await.1.len();
        assert!(size < with_rule && with_rule < EXPORT_LIMIT_BYTES);
        let to_the_brim = "x".repeat(EXPORT_LIMIT_BYTES - with_rule);
        app.db.write().await.routing_rules.get_mut("rule_fill").unwrap().direct_domains = vec![to_the_brim.clone()];
        let (status, copy, _) = ask(&app, "GET", "/api/export", true, Body::empty()).await;
        assert_eq!((status, copy.len()), (StatusCode::OK, EXPORT_LIMIT_BYTES));
        let other = router_app("");
        let sent = format!("{{\"import_clients\":true,\"import_settings\":true,\"config\":{copy}}}");
        let (status, text, _) = ask(&other, "POST", "/api/import", true, sent.into()).await;
        assert_eq!(status, StatusCode::OK, "{text}");
        assert!(text.contains("\"added_clients\":248"), "{text}");
        assert_eq!(serde_json::to_string(&other.db.read().await.routing_rules).unwrap(), serde_json::to_string(&app.db.read().await.routing_rules).unwrap());
        // one byte more is not given out: it could not be loaded
        app.db.write().await.routing_rules.get_mut("rule_fill").unwrap().direct_domains = vec![to_the_brim + "x"];
        let refused = ask(&app, "GET", "/api/export", true, Body::empty()).await;
        assert_eq!(refused, (StatusCode::CONFLICT, super::EXPORT_TOO_BIG.to_owned(), false));

        // a term a group's admin mistyped is ten years at most, as one the owner types: with 15 digits the page could not write it back
        let mistyped = r#"{"name":"Срок","days":999999999999999}"#;
        assert_eq!(ask(&other, "POST", "/group-admin/api/clients", false, mistyped.into()).await.0, StatusCode::OK);
        let term = other.db.read().await.passwords.values().find(|key| key.name == "Срок").unwrap().expires_at - crate::model::now();
        assert!((3649 * 86400..=3650 * 86400).contains(&term), "{term}");

        // the page holds a body to the same numbers before it sends it
        let numbers = format!("const RULE_BODY_LIMIT = {RULE_BODY_LIMIT_BYTES};");
        let copies = format!("const BACKUP_FILE_LIMIT = {};", super::backup::FILE_LIMIT_BYTES);
        assert!(PANEL_HTML.contains(&copies) && PANEL_HTML.contains(super::backup::TOO_BIG));
        assert!(PANEL_HTML.contains(&numbers) && PANEL_HTML.contains(super::RULE_TOO_BIG));
        for app in [app, other] {
            let _ = std::fs::remove_dir_all(&app.config_dir);
        }
    }

    /// A file that stops on its way does not hold the next one's turn for ever.
    #[tokio::test(start_paused = true)]
    async fn an_import_that_stops_coming_ends_in_two_minutes() {
        let (_never_written, stalled) = tokio::io::duplex(16);
        let body = axum::body::Body::from_stream(tokio_util::io::ReaderStream::new(stalled));
        let request = axum::http::Request::builder().header("content-type", "application/json").body(body).unwrap();
        let begun = tokio::time::Instant::now();
        let ended = super::read_big_json::<serde_json::Value>(request, "").await.map(|_| ()).unwrap_err();
        assert_eq!((ended.status(), begun.elapsed().as_secs()), (axum::http::StatusCode::REQUEST_TIMEOUT, 120));
    }

    /// A body nobody may touch.
    struct NeverRead;
    impl tokio::io::AsyncRead for NeverRead {
        fn poll_read(self: std::pin::Pin<&mut Self>, _: &mut std::task::Context<'_>, _: &mut tokio::io::ReadBuf<'_>) -> std::task::Poll<std::io::Result<()>> {
            panic!("the body was read before the login check")
        }
    }

    /// The files the panel's page links beside itself.
    const PANEL_FILES: [&str; 7] = [
        "manifest.webmanifest",
        "sw.js",
        "pwa-icon.svg",
        "pwa-icon-192.png",
        "pwa-icon-512.png",
        "qrcode.min.js",
        "favicon.ico",
    ];

    #[tokio::test]
    async fn a_prober_without_the_secret_path_gets_nothing_but_the_rst() {
        // Card p3-panel-no-fingerprint, O1 of the DPI audit: with a secret path set the root still answered
        // /manifest.webmanifest with the product's name and the path itself, and /favicon.ico with one icon for every
        // panel. Each of these is now the stealth answer (the acceptor turns it into an RST, no HTTP byte sent).
        let app = router_app("s3cretpath");
        let router = super::web_router(&app);
        let mut paths: Vec<String> = PANEL_FILES.iter().map(|file| format!("/{file}")).collect();
        paths.extend(
            ["/", "/api/login", "/apple-touch-icon.png", "/robots.txt", "/s3cret", "/s3cretpath2/", "/nobody/sub", "/nobody/admin"]
                .map(String::from),
        );
        for path in paths {
            let (_, headers, body) = probe(&router, &path).await;
            assert!(headers.contains_key(super::STEALTH_ABORT_HEADER), "{path} answered a prober");
            assert!(body.is_empty(), "{path} sent a body");
        }
        // a path the router knows, asked with another method, was axum's 405 (`POST /` with the path set): the RST too
        for (method, path) in [("POST", "/"), ("PUT", "/"), ("OPTIONS", "/"), ("POST", "/nobody/sub"), ("DELETE", "/api/sub/nobody")] {
            use tower_service::Service;
            let request = axum::http::Request::builder()
                .method(method)
                .uri(path)
                .body(axum::body::Body::empty())
                .unwrap();
            let response = router.clone().call(request).await.unwrap();
            assert!(response.headers().contains_key(super::STEALTH_ABORT_HEADER), "{method} {path}: {}", response.status());
        }
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    #[tokio::test]
    async fn the_panel_and_its_files_answer_beside_its_page_and_name_no_product() {
        for secret in ["s3cretpath", ""] {
            let app = router_app(secret);
            let router = super::web_router(&app);
            let page = if secret.is_empty() { "/".to_string() } else { format!("/{secret}/") };
            if !secret.is_empty() {
                // without its slash, the page is sent to its own address, where its relative links resolve
                let (status, headers, _) = probe(&router, &format!("/{secret}")).await;
                assert_eq!(status, axum::http::StatusCode::TEMPORARY_REDIRECT);
                assert_eq!(headers[axum::http::header::LOCATION], page.as_str());
            }
            let (status, headers, body) = probe(&router, &page).await;
            let login = String::from_utf8(body).unwrap();
            assert_eq!(status, axum::http::StatusCode::OK, "{page}");
            assert!(!headers.contains_key(super::STEALTH_ABORT_HEADER));
            // the operator, 2026-12-08: «Neutral words»
            assert!(login.contains("<title>Вход</title>") && login.contains("<h1>Вход</h1>"), "{page}");
            for named in ["aria-label=\"CSQTT\"", "class=\"brand-logo\"", "class=\"brand-version\"", "сборка SanityProtocol", "og:title"] {
                assert!(!login.contains(named), "the login page says {named}");
            }
            // nor in its source (the review's F3; the operator, 2026-12-08: «Clean it too»): the sheet's comments, the
            // theme's key
            for named in ["csqtt", "sanityprotocol", "amurcanov", "p3-", env!("CARGO_PKG_VERSION")] {
                assert!(!login.to_lowercase().contains(named), "the login page's source says {named}");
            }
            for file in PANEL_FILES {
                let (status, headers, body) = probe(&router, &format!("{page}{file}")).await;
                assert_eq!(status, axum::http::StatusCode::OK, "{page}{file}");
                assert!(!headers.contains_key(super::STEALTH_ABORT_HEADER) && !body.is_empty(), "{page}{file}");
                let text = String::from_utf8_lossy(&body).to_lowercase();
                assert!(!text.contains("csqtt"), "{file} names the product");
                assert!(secret.is_empty() || !text.contains(secret), "{file} gives the path away");
            }
            let _ = std::fs::remove_dir_all(&app.config_dir);
        }
    }

    #[tokio::test]
    async fn a_link_page_carries_its_qr_script_and_icon() {
        // A page at a link's own address is outside the secret path, where nothing else answers now: it loads nothing
        // from the root (card p3-panel-no-fingerprint).
        let app = router_app("s3cretpath");
        let router = super::web_router(&app);
        for path in ["/owner-sub/sub", "/group-sub/sub-group", "/group-admin/admin"] {
            let (status, _, body) = probe(&router, path).await;
            let page = String::from_utf8(body).unwrap();
            assert_eq!(status, axum::http::StatusCode::OK, "{path}");
            assert!(page.contains(&format!("<script>{}</script>", super::QRCODE_JS)), "{path}");
            assert_eq!(attribute_values(&page, "href").iter().filter(|v| v.starts_with("data:image/svg+xml;base64,")).count(), 2);
            for value in attribute_values(&page, "href").into_iter().chain(attribute_values(&page, "src")) {
                assert!(!value.starts_with('/'), "{path} loads {value} from the root");
            }
            assert!(!page.contains("__PWA_ICON__") && !page.contains("__QRCODE_JS__") && !page.contains("og:image"));
        }
        // the templates' own names go in after the page's parts: a name that reads like a part stays a name
        let page = super::render_client_sub_html("__QRCODE_JS__", "csqtt://x", None, false);
        assert!(page.contains("<title>Подписка: __QRCODE_JS__</title>"));
        // card p3-swg-server: the link parts too
        let page = super::render_client_sub_html("__PLAIN_HIDDEN__ __CSQTT_LINK__", "csqtt://x", None, false);
        assert!(page.contains("<title>Подписка: __PLAIN_HIDDEN__ __CSQTT_LINK__</title>"));
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    #[test]
    fn the_messages_form_and_sheet_have_every_field_their_helpers_name() {
        // the helpers take a prefix and put each id together ('notice' + 'Text'): the id test above cannot see them
        for prefix in ["notice", "noticeEdit"] {
            for part in ["Text", "TextCount", "To", "GroupBox", "Group", "GroupHint", "PickBox", "PickSearch", "PickList", "PickCount", "Days"] {
                assert!(PANEL_HTML.contains(&format!(" id=\"{prefix}{part}\"")), "#{prefix}{part}");
            }
        }
        for id in ["messages-section", "noticeCards", "noticeCount", "noticeSendBtn", "noticeFullLine", "noticeEditDlg", "noticeEditKeep", "noticeEditFacts", "noticeEditSaveBtn"] {
            assert!(PANEL_HTML.contains(&format!(" id=\"{id}\"")), "#{id}");
        }
        // a message's text is put in as text, never as markup
        let script = &PANEL_HTML[PANEL_HTML.find("function renderNotices()").unwrap()..];
        let script = &script[..script.find("function noticeTextChanged").unwrap()];
        assert!(script.contains("text.textContent = item.text") && !script.contains("item.text +") && !script.contains("${item.text"));
        // the words the operator chose (2026-12-16, «Build as drawn»)
        for words in [
            "Покажут только новые версии приложения: в старых сообщение не будет доставлено.",
            "Активных уже 20 — удалите одно, чтобы отправить новое.",
            "Пока нет сообщений",
            "Отправленное появится здесь: кому, до какого дня и сколько клиентов его уже получили.",
            "после правки текст заменится у тех, кто его уже видел",
        ] {
            assert!(PANEL_HTML.contains(words), "{words}");
        }
    }

    #[tokio::test]
    async fn the_owner_writes_messages_and_sees_who_got_them() {
        use axum::extract::{Json, Path, State};
        use axum::http::StatusCode;
        use axum::response::Response;
        let app = router_app("");
        {
            let mut db = app.db.write().await;
            let entry = |name: &str, group: &str| crate::model::PasswordEntry { name: name.into(), group_id: group.into(), ..Default::default() };
            db.passwords.insert("masha-password-01".into(), entry("Маша", "g1"));
            db.passwords.insert("laptop-password-1".into(), entry("Ноутбук", ""));
        }
        let state = || super::WebState { app: app.clone() };
        let request = |value: serde_json::Value| Json(serde_json::from_value::<super::NoticeRequest>(value).unwrap());
        let body = |response: Response| async move {
            let bytes = axum::body::to_bytes(response.into_body(), usize::MAX).await.unwrap();
            String::from_utf8(bytes.to_vec()).unwrap()
        };
        let list = || async { serde_json::from_str::<serde_json::Value>(&body(super::notices_get(State(state())).await).await).unwrap()["notices"].clone() };

        // to all, by default for 7 days
        let response = super::notices_create(State(state()), request(serde_json::json!({"text": "Работы в субботу", "to": {"kind": "all"}}))).await;
        assert_eq!(response.status(), StatusCode::OK);
        // to the chosen ones (the owner too), for a day
        let chosen = serde_json::json!({"text": "Вам двоим", "to": {"kind": "passwords", "passwords": ["laptop-password-1", "owner-main-password", "laptop-password-1"]}, "days": 1});
        assert_eq!(super::notices_create(State(state()), request(chosen)).await.status(), StatusCode::OK);
        let notices = list().await;
        assert_eq!(notices.as_array().unwrap().len(), 2);
        let all = notices.as_array().unwrap().iter().find(|n| n["text"] == "Работы в субботу").unwrap().clone();
        let two = notices.as_array().unwrap().iter().find(|n| n["text"] == "Вам двоим").unwrap().clone();
        let now = crate::model::now();
        assert!((all["expires_at"].as_i64().unwrap() - now - 7 * 86_400).abs() <= 2);
        assert!((two["expires_at"].as_i64().unwrap() - now - 86_400).abs() <= 2);
        assert_eq!((all["delivered"].as_u64(), all["targeted"].as_u64()), (Some(0), Some(3)), "the owner, Маша, Ноутбук");
        assert_eq!(two["to"]["names"], serde_json::json!(["Ноутбук", "Владелец"]));
        assert_eq!((two["delivered"].as_u64(), two["targeted"].as_u64()), (Some(0), Some(2)));
        assert!(all.get("rev").is_none(), "rev is the server's business");
        // a phone of Маша confirms «all»: N moves
        let id = all["id"].as_str().unwrap().to_owned();
        assert!(app.db.write().await.record_notice_ack(&id, 1, "masha-password-01", now, true).is_some());
        let all = list().await.as_array().unwrap().iter().find(|n| n["id"] == id.as_str()).unwrap().clone();
        assert_eq!(all["delivered"].as_u64(), Some(1));

        // an edit of the group and the expiry keeps the confirmations; a new text raises rev and drops them
        let edit = |text: &str, days: Option<i64>| request(serde_json::json!({"text": text, "to": {"kind": "group", "group": "g1"}, "days": days}));
        let kept = app.db.read().await.notices[&id].expires_at;
        assert_eq!(super::notices_update(State(state()), Path(id.clone()), edit("Работы в субботу", None)).await.status(), StatusCode::OK);
        {
            let db = app.db.read().await;
            assert_eq!((db.notices[&id].rev, db.notices[&id].acks.len(), db.notices[&id].expires_at), (1, 1, kept));
            assert_eq!(db.notices[&id].to, crate::model::NoticeTo::Group("g1".into()));
        }
        assert_eq!(super::notices_update(State(state()), Path(id.clone()), edit("Работы в воскресенье", Some(3))).await.status(), StatusCode::OK);
        {
            let db = app.db.read().await;
            assert_eq!((db.notices[&id].rev, db.notices[&id].acks.len()), (2, 0));
            assert!((db.notices[&id].expires_at - now - 3 * 86_400).abs() <= 2);
        }
        // what is refused, before anything is taken
        for (bad, why) in [
            (serde_json::json!({"text": "  ", "to": {"kind": "all"}}), "Текст пуст"),
            (serde_json::json!({"text": "x", "to": {"kind": "all"}, "days": 91}), "Показывать от 1 до 90 дней"),
            (serde_json::json!({"text": "x", "to": {"kind": "group", "group": "nope"}}), "Нет такой группы"),
            (serde_json::json!({"text": "x", "to": {"kind": "passwords", "passwords": []}}), "Выберите хотя бы одного клиента"),
            (serde_json::json!({"text": "x", "to": {"kind": "passwords", "passwords": ["stranger"]}}), "Выберите хотя бы одного клиента"),
            (serde_json::json!({"text": "x", "to": {"kind": "everyone"}}), "Кому — всем, группе или выбранным"),
        ] {
            let response = super::notices_create(State(state()), request(bad)).await;
            assert_eq!(response.status(), StatusCode::BAD_REQUEST);
            assert_eq!(body(response).await, why);
        }
        assert_eq!(super::notices_update(State(state()), Path("gone".into()), edit("x", None)).await.status(), StatusCode::NOT_FOUND);
        // the review's F2: a chosen key deleted since is left out of an edit, not refused
        let two_id = two["id"].as_str().unwrap().to_owned();
        let gone = request(serde_json::json!({"text": "Вам двоим", "to": {"kind": "passwords", "passwords": ["laptop-password-1", "deleted-since"]}}));
        assert_eq!(super::notices_update(State(state()), Path(two_id.clone()), gone).await.status(), StatusCode::OK);
        assert_eq!(app.db.read().await.notices[&two_id].to, crate::model::NoticeTo::Passwords(vec!["laptop-password-1".into()]));
        // and the list names a chosen key only while the server has it (the verify's V2)
        app.db.write().await.notices.get_mut(&two_id).unwrap().to =
            crate::model::NoticeTo::Passwords(vec!["laptop-password-1".into(), "deleted-since".into()]);
        let listed = list().await.as_array().unwrap().iter().find(|n| n["id"] == two_id.as_str()).unwrap()["to"].clone();
        assert_eq!(listed, serde_json::json!({"kind": "passwords", "passwords": ["laptop-password-1"], "names": ["Ноутбук"]}));
        // 20 live at most
        for i in 0..18 {
            let response = super::notices_create(State(state()), request(serde_json::json!({"text": format!("№{i}"), "to": {"kind": "all"}}))).await;
            assert_eq!(response.status(), StatusCode::OK);
        }
        let response = super::notices_create(State(state()), request(serde_json::json!({"text": "21-е", "to": {"kind": "all"}}))).await;
        assert_eq!(response.status(), StatusCode::CONFLICT);
        assert_eq!(body(response).await, "Активных уже 20 — удалите одно, чтобы отправить новое.");
        // a delete frees a place, and the store has it all after a restart
        assert_eq!(super::notices_delete(State(state()), Path(id.clone())).await.status(), StatusCode::OK);
        assert_eq!(super::notices_delete(State(state()), Path(id.clone())).await.status(), StatusCode::NOT_FOUND);
        let stored = crate::model::load_database(&app.config_dir).unwrap();
        assert_eq!(stored.notices.len(), 19);
        assert!(!stored.notices.contains_key(&id));
        assert_eq!(list().await.as_array().unwrap().len(), 19);
    }
}
