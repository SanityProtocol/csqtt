// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//
// Card p3-backup (2.6.1 item 35): the panel's «Резервная копия» — a file this server can be put together from again, and the
// way back from it. A restore replaces everything the store holds, in one transaction, and the restart that follows makes every
// setting live; what was here before is kept, sealed, for «Вернуть как было». Nothing changes before the owner has seen what
// will, by name, and the panel's own sign-in, ports and address are never in the file: they come from the server's flags.
//
// The file is one JSON object, "product" first; the content is a STRING in it, so that its checksum is over the same bytes for
// whoever reads it (the app does too). With a password the string is base64 of AES-256-GCM over the content, the key made by
// PBKDF2-HMAC-SHA256. The server's VK and Dion accounts and the panel's certificate are only in a file with a password.

use super::*;
use crate::model::{Database, Restored};
use crate::vk_server::Store;
use anyhow::Context as _;
use base64::engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD};

const PRODUCT: &str = "csqttPanel";
/// Rises with every field a restore must understand: a file with a greater number is refused as newer.
const FORMAT: u32 = 2;
/// Card p3-bind-per-key: the number before a key or a group could have its own «Привязка к устройству». A file where none has is
/// still written with it, so that 2.6.1 takes it; one where some has must not be taken by a server that would lose it unsaid.
const FORMAT_BEFORE_OWN_BINDING: u32 = 1;
const ITERATIONS: u32 = 600_000;
const FILE_AAD: &[u8] = b"csqttPanel backup 1";
const COPY_AAD: &[u8] = b"csqtt backup copy";
const FILES_AAD: &[u8] = b"csqtt restore files";
pub(super) const PASSWORD_MIN: usize = 8;
const PASSWORD_MAX: usize = 256;
/// The content keeps to [EXPORT_LIMIT_BYTES]; quoted or in base64 it is a third longer.
pub(super) const FILE_LIMIT_BYTES: usize = 11 * 1024 * 1024;
pub(super) const BODY_LIMIT_BYTES: usize = FILE_LIMIT_BYTES + 16 * 1024;
pub(super) const TOO_BIG: &str = "Файл больше 8 МБ: это не копия этой панели. Ничего не изменилось.";
const COPY_TOO_BIG: &str = "Копия больше 8 МБ, восстановить её панель не сможет. Сократите списки в правилах маршрутизации.";

/// What the panel had before the last restore.
const BEFORE: &str = "before-restore";
/// The accounts and the certificate of a restore, until the start that puts them in place.
const FILES: &str = "restore-files.sealed";
/// [Facts::cert] of a certificate from an authority.
const CERT_ISSUED: &str = "issued";
const DAYS_KEPT: i64 = 7;
const DAY: i64 = 86_400;

fn copy_file(name: &str) -> String {
    format!("{name}.sealed")
}

/// The copies that may be kept on the server. A name the page sends is looked up here and never becomes a path by itself.
fn kept_names() -> impl Iterator<Item = String> {
    std::iter::once(BEFORE.to_owned()).chain((0..DAYS_KEPT).map(|day| format!("copy-{day}")))
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
struct Facts {
    pub host: String,
    pub port: u16,
    pub web_port: u16,
    /// the panel's certificate: the SHA-256 of the one the server made itself, [CERT_ISSUED] for another, empty: not said
    pub cert: String,
    /// the name its owner gave the server in the app, empty: none. For a new server made from the copy: a restore here changes none
    #[serde(skip_serializing_if = "String::is_empty")]
    pub title: String,
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
struct Secrets {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub vk: Option<serde_json::Value>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub dion: Option<serde_json::Value>,
    /// the panel's self-signed certificate and its key, PEM
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cert: Option<(String, String)>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(default)]
struct Content {
    pub made_at: i64,
    pub made_by: String,
    pub server: Facts,
    pub store: Database,
    /// only in a file with a password, and in the copies kept on the server
    #[serde(skip_serializing_if = "Option::is_none")]
    pub secrets: Option<Secrets>,
    /// the accounts the server had that a file without a password leaves out: "vk", "dion"
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub left_out: Vec<String>,
}

#[derive(Serialize, Deserialize)]
struct Locked {
    iter: u32,
    salt: String,
    nonce: String,
}

#[derive(Serialize, Deserialize)]
struct Envelope {
    product: String,
    backup: u32,
    #[serde(default)]
    made_by: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    locked: Option<Locked>,
    /// over the bytes of the data string, as it stands
    #[serde(default)]
    sha256: String,
    #[serde(default)]
    data: String,
}

/// Why a file is not taken; each says so in the owner's words, and nothing has been touched.
#[derive(Debug, Clone, PartialEq, Eq)]
enum Refusal {
    Damaged,
    NotOurs,
    OtherPanel(String),
    Newer(String),
    NeedsPassword,
    WrongPassword,
}

impl Refusal {
    fn text(&self) -> String {
        let why = match self {
            Self::Damaged => "Файл повреждён или скачан не полностью. Возьмите другую копию.".to_owned(),
            Self::NotOurs => "Это не копия csqttPanel.".to_owned(),
            Self::OtherPanel(name) => format!("Это копия {name}. Её восстанавливают в {name}."),
            Self::Newer(version) if version.is_empty() => "Копия сделана в более новой версии. Сначала обновите сервер.".to_owned(),
            Self::Newer(version) => format!("Копия сделана в более новой версии ({version}). Сначала обновите сервер."),
            Self::NeedsPassword => "Копия с паролем: введите его.".to_owned(),
            Self::WrongPassword => "Пароль не подошёл.".to_owned(),
        };
        format!("{why} Ничего не изменилось.")
    }
}

fn hex_sha256(bytes: &[u8]) -> String {
    hex::encode(Sha256::digest(bytes))
}

fn file_key(password: &str, salt: &[u8], iterations: u32) -> Option<aws_lc_rs::aead::LessSafeKey> {
    use aws_lc_rs::{aead, pbkdf2};
    let mut key = [0u8; 32];
    pbkdf2::derive(pbkdf2::PBKDF2_HMAC_SHA256, std::num::NonZeroU32::new(iterations)?, salt, password.as_bytes(), &mut key);
    Some(aead::LessSafeKey::new(aead::UnboundKey::new(&aead::AES_256_GCM, &key).ok()?))
}

/// Takes the accounts and the certificate out of a content, and writes in it which accounts there were.
fn leave_out(content: &mut Content) {
    if let Some(secrets) = content.secrets.take() {
        let there = [("vk", secrets.vk.is_some()), ("dion", secrets.dion.is_some())];
        content.left_out.extend(there.into_iter().filter(|(_, there)| *there).map(|(name, _)| name.to_owned()));
    }
}

/// Whether the store says something 2.6.1 does not know and would lose unseen.
fn is_of_format_2(store: &Database) -> bool {
    has_own_binding(&store.passwords, &store.groups)
        || !store.default_routing_rule_id.is_empty()
        || store.routing_rules.values().any(|rule| rule.template_apps)
        || store.passwords.values().any(|entry| entry.routing_rule_id == model::NO_ROUTING_RULE)
        || store.groups.values().any(|group| group.routing_rule_id == model::NO_ROUTING_RULE)
}

/// Whether any key or group has its own «Привязка к устройству».
fn has_own_binding(keys: &std::collections::BTreeMap<String, PasswordEntry>, groups: &std::collections::BTreeMap<String, ClientGroup>) -> bool {
    keys.values().any(|entry| entry.bind_devices.is_some()) || groups.values().any(|group| group.bind_devices.is_some())
}

/// The file of a content. Without a password its accounts and certificate are left out.
fn pack(mut content: Content, password: Option<&str>) -> anyhow::Result<Vec<u8>> {
    if password.is_none() {
        leave_out(&mut content);
    }
    let plain = serde_json::to_string(&content)?;
    if plain.len() > EXPORT_LIMIT_BYTES {
        anyhow::bail!(COPY_TOO_BIG);
    }
    let (locked, data) = match password {
        None => (None, plain),
        Some(password) => {
            use aws_lc_rs::aead::{Aad, Nonce};
            let (mut salt, mut nonce) = ([0u8; 16], [0u8; 12]);
            rand::RngCore::fill_bytes(&mut rand::rngs::OsRng, &mut salt);
            rand::RngCore::fill_bytes(&mut rand::rngs::OsRng, &mut nonce);
            let key = file_key(password, &salt, ITERATIONS).context("ключ копии")?;
            let mut sealed = plain.into_bytes();
            key.seal_in_place_append_tag(Nonce::assume_unique_for_key(nonce), Aad::from(FILE_AAD), &mut sealed)
                .map_err(|_| anyhow::anyhow!("шифрование копии"))?;
            let locked = Locked { iter: ITERATIONS, salt: STANDARD.encode(salt), nonce: STANDARD.encode(nonce) };
            (Some(locked), STANDARD.encode(sealed))
        }
    };
    let made_by = content.made_by;
    let backup = if is_of_format_2(&content.store) { FORMAT } else { FORMAT_BEFORE_OWN_BINDING };
    let file = serde_json::to_vec(&Envelope { product: PRODUCT.to_owned(), backup, made_by, locked, sha256: hex_sha256(data.as_bytes()), data })?;
    if file.len() > FILE_LIMIT_BYTES {
        anyhow::bail!(COPY_TOO_BIG);
    }
    Ok(file)
}

/// An opened file: one of this card's, or an export of 2.5 / 2.6.0 (which holds less, see [old_next]).
enum Opened {
    New(Box<Content>),
    Old(Box<ServerExportData>),
}

impl Opened {
    fn made_at(&self) -> i64 {
        match self {
            Self::New(content) => content.made_at,
            Self::Old(old) => old.exported_at,
        }
    }
}

fn open(file: &[u8], password: Option<&str>) -> Result<Opened, Refusal> {
    let file = file.trim_ascii();
    // the other panel's file is not one JSON object: its first line says whose it is
    #[derive(Deserialize)]
    struct Mark {
        product: String,
    }
    let first = file.split(|byte| *byte == b'\n').next().unwrap_or_default();
    if first.len() <= 4096
        && let Ok(mark) = serde_json::from_slice::<Mark>(first)
        && mark.product != PRODUCT
    {
        return Err(if mark.product == "swgPanel" { Refusal::OtherPanel(mark.product) } else { Refusal::NotOurs });
    }
    let shape: serde_json::Map<String, serde_json::Value> = match serde_json::from_slice(file) {
        Ok(shape) => shape,
        Err(_) if file.first() == Some(&b'{') => return Err(Refusal::Damaged),
        Err(_) => return Err(Refusal::NotOurs),
    };
    match shape.get("product").and_then(|product| product.as_str()) {
        Some(PRODUCT) => {}
        Some("swgPanel") => return Err(Refusal::OtherPanel("swgPanel".to_owned())),
        None => return open_old(shape),
        _ => return Err(Refusal::NotOurs),
    }
    let number = shape.get("backup").and_then(|number| number.as_u64()).ok_or(Refusal::Damaged)?;
    if number > u64::from(FORMAT) {
        let version = shape.get("made_by").and_then(|version| version.as_str()).unwrap_or_default();
        return Err(Refusal::Newer(version.chars().filter(|c| c.is_ascii_alphanumeric() || ".-".contains(*c)).take(20).collect()));
    }
    let envelope: Envelope = serde_json::from_value(shape.into()).map_err(|_| Refusal::Damaged)?;
    if hex_sha256(envelope.data.as_bytes()) != envelope.sha256 {
        return Err(Refusal::Damaged);
    }
    let plain = match envelope.locked {
        None => envelope.data.into_bytes(),
        Some(locked) => {
            use aws_lc_rs::aead::{Aad, Nonce};
            let password = password.filter(|password| !password.is_empty()).ok_or(Refusal::NeedsPassword)?;
            let salt = STANDARD.decode(&locked.salt).map_err(|_| Refusal::Damaged)?;
            let nonce: [u8; 12] = STANDARD.decode(&locked.nonce).ok().and_then(|nonce| nonce.try_into().ok()).ok_or(Refusal::Damaged)?;
            let mut sealed = STANDARD.decode(&envelope.data).map_err(|_| Refusal::Damaged)?;
            // a number from a file: it must not keep a core busy for minutes
            if !(1..=10 * ITERATIONS).contains(&locked.iter) {
                return Err(Refusal::Damaged);
            }
            let key = file_key(password, &salt, locked.iter).ok_or(Refusal::Damaged)?;
            key.open_in_place(Nonce::assume_unique_for_key(nonce), Aad::from(FILE_AAD), &mut sealed)
                .map_err(|_| Refusal::WrongPassword)?
                .to_vec()
        }
    };
    match read_content(&plain) {
        Some(content) => Ok(Opened::New(Box::new(content))),
        // the app seals an old export the same way for a new server
        None => open_old(serde_json::from_slice(&plain).map_err(|_| Refusal::Damaged)?).map_err(|_| Refusal::Damaged),
    }
}

/// An export of 2.5 or 2.6.0.
fn open_old(shape: serde_json::Map<String, serde_json::Value>) -> Result<Opened, Refusal> {
    if !(shape.contains_key("version") && shape.contains_key("exported_at")) {
        return Err(Refusal::NotOurs);
    }
    // the phone app's own file has a version and a time too, but nothing of a server
    let of_a_server = ["clients", "main_password", "dns"].iter().any(|part| shape.contains_key(*part));
    let old = serde_json::from_value::<ServerExportData>(shape.into()).map_err(|_| Refusal::Damaged)?;
    match (old.version > EXPORT_VERSION, of_a_server) {
        (true, _) => Err(Refusal::Newer(String::new())),
        (false, true) => Ok(Opened::Old(Box::new(old))),
        (false, false) => Err(Refusal::NotOurs),
    }
}

fn read_content(plain: &[u8]) -> Option<Content> {
    let mut content: Content = serde_json::from_slice(plain).ok()?;
    scrub(&mut content.store);
    content.store.local_proxy.normalize();
    (content.made_at > 0).then_some(content)
}

/// What is of one run, of swgPanel, or dead since 2.6.0 stays out of a copy.
fn scrub(store: &mut Database) {
    store.admin_id.clear();
    store.bot_token.clear();
    store.web_sessions.clear();
    store.swg_vk_account.clear();
    store.swg_dion_account.clear();
    store.swg_made_link.clear();
    store.ice_unknown.clear();
    store.restored = None;
    store.forget_vk_tokens();
}

// ── the certificate ──

/// One DER element: its tag, its content and what follows it.
pub(crate) fn der_next(input: &[u8]) -> Option<(u8, &[u8], &[u8])> {
    let (&tag, rest) = input.split_first()?;
    let (&first, rest) = rest.split_first()?;
    let (length, rest) = if first < 0x80 {
        (usize::from(first), rest)
    } else {
        let bytes = usize::from(first & 0x7f);
        if !(1..=4).contains(&bytes) || rest.len() < bytes {
            return None;
        }
        (rest[..bytes].iter().fold(0usize, |length, byte| length << 8 | usize::from(*byte)), &rest[bytes..])
    };
    (rest.len() >= length).then(|| (tag, &rest[..length], &rest[length..]))
}

/// Whether the first certificate of a PEM file names itself as its issuer: the one the server made. One from an authority
/// belongs to the box that renews it, so it is neither copied nor replaced.
fn self_signed(pem: &str) -> bool {
    let body: String = pem
        .lines()
        .map(str::trim)
        .skip_while(|line| *line != "-----BEGIN CERTIFICATE-----")
        .skip(1)
        .take_while(|line| *line != "-----END CERTIFICATE-----")
        .collect();
    STANDARD.decode(&body).is_ok_and(|der| self_signed_der(&der))
}

pub(crate) fn self_signed_der(der: &[u8]) -> bool {
    let same = || {
        let (_, certificate, _) = der_next(der)?;
        let (_, mut fields, _) = der_next(certificate)?;
        // [0] version, only where it is written; then serial, algorithm, issuer, validity, subject
        if fields.first() == Some(&0xa0) {
            fields = der_next(fields)?.2;
        }
        let mut next = || {
            let (_, content, rest) = der_next(fields)?;
            fields = rest;
            Some(content)
        };
        let (_serial, _algorithm, issuer, _validity, subject) = (next()?, next()?, next()?, next()?, next()?);
        Some(issuer == subject)
    };
    same().unwrap_or(false)
}

/// [Facts::cert] of the certificate in place. One from the owner's own files is theirs to renew, whoever issued it (card p3-own-cert).
fn certificate_mark(dir: &std::path::Path) -> String {
    if dir.join(crate::panel_cert::FROM).exists() {
        return CERT_ISSUED.to_owned();
    }
    match std::fs::read_to_string(dir.join("web_cert.pem")) {
        Ok(pem) if self_signed(&pem) => hex_sha256(pem.as_bytes()),
        Ok(_) => CERT_ISSUED.to_owned(),
        Err(_) => String::new(),
    }
}

fn own_certificate(dir: &std::path::Path) -> Option<(String, String)> {
    if dir.join(crate::panel_cert::FROM).exists() {
        return None;
    }
    let cert = std::fs::read_to_string(dir.join("web_cert.pem")).ok()?;
    let key = std::fs::read_to_string(dir.join("web_key.pem")).ok()?;
    self_signed(&cert).then_some((cert, key))
}

// ── making one ──

fn facts(app: &App, detected: &str) -> Facts {
    let host = if app.configured_public_ip.trim().is_empty() { detected } else { app.configured_public_ip.as_str() };
    Facts { host: host.trim().to_owned(), port: app.listen.port(), web_port: app.web_port, ..Default::default() }
}

/// The app's file beside the store (deploy-bundle/run.sh title_put): one line, base64url of the name's UTF-8. Anything else is none.
const TITLE_FILE: &str = "title";
const TITLE_LIMIT_BYTES: usize = 400;

fn server_title(dir: &std::path::Path) -> String {
    use std::io::Read as _;
    let mut kept = String::new();
    let read = std::fs::File::open(dir.join(TITLE_FILE)).and_then(|file| file.take(TITLE_LIMIT_BYTES as u64 + 1).read_to_string(&mut kept));
    if read.is_err() {
        return String::new();
    }
    URL_SAFE_NO_PAD.decode(kept.trim_end()).ok().and_then(|name| String::from_utf8(name).ok()).unwrap_or_default()
}

/// A sealed account of the server; one that cannot be read is none, as it is for the server itself.
fn account(dir: &std::path::Path, file: &str, aad: &'static [u8]) -> Option<serde_json::Value> {
    let plain = Store::new(dir.to_path_buf()).load_sealed(file, aad).ok()??;
    serde_json::from_slice(&plain).ok()
}

fn read_secrets(dir: &std::path::Path) -> Secrets {
    Secrets {
        vk: account(dir, crate::vk_server::SEALED_FILE, crate::vk_server::VK_AAD),
        dion: account(dir, crate::dion_server::SEALED_FILE, crate::dion_server::AAD),
        cert: own_certificate(dir),
    }
}

/// The server as it is now, its accounts and certificate with it.
async fn content_now(app: &Arc<App>) -> anyhow::Result<Content> {
    let mut store = app.db.read().await.clone();
    let mut server = facts(app, &app.public_ip.read().await.clone());
    scrub(&mut store);
    let dir = app.config_dir.clone();
    let (secrets, cert, title) = tokio::task::spawn_blocking(move || (read_secrets(&dir), certificate_mark(&dir), server_title(&dir))).await?;
    (server.cert, server.title) = (cert, title);
    Ok(Content { made_at: now(), made_by: env!("CARGO_PKG_VERSION").to_owned(), server, store, secrets: Some(secrets), left_out: Vec::new() })
}

// ── the copies kept on the server ──

/// Written whole or not at all; what a full disk cut short does not stay.
fn save_private(dir: &std::path::Path, file: &str, aad: &'static [u8], plain: &[u8]) -> anyhow::Result<()> {
    Store::new(dir.to_path_buf()).save_sealed(file, aad, plain).inspect_err(|_| {
        let _ = std::fs::remove_file(dir.join(format!("{file}.tmp")));
    })
}

fn load_copy(dir: &std::path::Path, name: &str) -> Option<Content> {
    let name = kept_names().find(|kept| kept == name)?;
    let plain = Store::new(dir.to_path_buf()).load_sealed(&copy_file(&name), COPY_AAD).ok()??;
    read_content(&plain)
}

fn save_copy(dir: &std::path::Path, name: &str, content: &Content) -> anyhow::Result<()> {
    save_private(dir, &copy_file(name), COPY_AAD, &serde_json::to_vec(content)?)
}

/// Makes today's copy when there is none. Never while the store has no clients: one that came up empty must not push the good
/// copies out one by one.
async fn daily_copy(app: &Arc<App>, at: i64) -> anyhow::Result<bool> {
    let day = at.div_euclid(DAY);
    let name = format!("copy-{}", day.rem_euclid(DAYS_KEPT));
    let made = tokio::fs::metadata(app.config_dir.join(copy_file(&name))).await.and_then(|file| file.modified()).ok();
    let made_day = made.and_then(|made| made.duration_since(std::time::UNIX_EPOCH).ok()).map(|since| since.as_secs() as i64 / DAY);
    if made_day == Some(day) || app.db.read().await.passwords.is_empty() {
        return Ok(false);
    }
    let content = content_now(app).await?;
    let dir = app.config_dir.clone();
    tokio::task::spawn_blocking(move || save_copy(&dir, &name, &content)).await??;
    Ok(true)
}

/// «Копии на этом сервере»: one a day, the last seven. Not under --desired, where swgPanel keeps the clients.
pub(crate) async fn copies_loop(app: Arc<App>) {
    let mut timer = tokio::time::interval(Duration::from_secs(3_600));
    loop {
        timer.tick().await;
        if let Err(error) = daily_copy(&app, now()).await {
            log_event(&app, "WARN", "SYSTEM", &format!("The daily copy was not made: {error:#}"));
        }
    }
}

// ── what will change ──

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
struct Note {
    title: String,
    text: String,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
struct Changes {
    pub gone: Vec<String>,
    pub back: Vec<String>,
    pub changed: Vec<String>,
    pub same: usize,
    pub settings: Vec<String>,
    pub notes: Vec<Note>,
}

impl Changes {
    fn nothing(&self) -> bool {
        self.gone.is_empty() && self.back.is_empty() && self.changed.is_empty() && self.settings.is_empty()
    }

    fn seen(&self) -> String {
        hex_sha256(&serde_json::to_vec(self).unwrap_or_default())
    }
}

pub(super) const DNS_NAMES: [(&str, &str); 14] = [
    ("custom", "Ручной DNS"),
    ("yandex", "Yandex DNS"),
    ("cloudflare", "Cloudflare DNS"),
    ("google", "Google DNS"),
    ("adguard", "AdGuard DNS"),
    ("xbox", "Xbox DNS"),
    ("comms", "Comms DNS"),
    ("geohide", "Geohide DNS"),
    ("quad9", "Quad9 DNS"),
    ("opendns", "OpenDNS"),
    ("rostelecom", "Rostelecom DNS"),
    ("nextdns", "NextDNS"),
    ("bizone", "BI.ZONE DNS"),
    ("nsdi", "НСДИ DNS"),
];

fn on_off(on: bool) -> &'static str {
    if on { "вкл." } else { "выкл." }
}

/// The names that go, come and change in a list of named things: «Группы: пропадут А; вернутся Б; изменятся В».
fn named_changes<T: PartialEq>(
    title: &str,
    here: &std::collections::BTreeMap<String, T>,
    next: &std::collections::BTreeMap<String, T>,
    name: impl Fn(&T) -> &str,
) -> Option<String> {
    let names = |from: &std::collections::BTreeMap<String, T>, other: &std::collections::BTreeMap<String, T>| {
        from.iter().filter(|(id, _)| !other.contains_key(*id)).map(|(_, one)| name(one).to_owned()).collect::<Vec<_>>().join(", ")
    };
    let changed = next.iter().filter(|(id, one)| here.get(*id).is_some_and(|old| old != *one)).map(|(_, one)| name(one).to_owned());
    let parts: Vec<String> = [
        ("пропадут", names(here, next)),
        ("вернутся", names(next, here)),
        ("изменятся", changed.collect::<Vec<_>>().join(", ")),
    ]
    .into_iter()
    .filter(|(_, names)| !names.is_empty())
    .map(|(word, names)| format!("{word} {names}"))
    .collect();
    (!parts.is_empty()).then(|| format!("{title}: {}", parts.join("; ")))
}

/// The settings that differ, by the names they have on the page.
fn settings_changes(here: &Database, next: &Database) -> Vec<String> {
    let calls = |db: &Database| match db.vk_calls() {
        model::VK_CALLS_HASHES => "По ссылкам",
        model::VK_CALLS_SERVER => "С сервера",
        _ => "Свой звонок",
    };
    let dns = |db: &Database| match DNS_NAMES.iter().find(|(id, _)| *id == db.dns_provider && *id != "custom") {
        Some((_, name)) => (*name).to_owned(),
        None => db.dns.clone(),
    };
    let owner = |db: &Database| {
        (db.main_sub_uuid.clone(), db.main_vk_hashes.clone(), db.main_vk_token_enabled, db.main_workers, db.main_routing_rule_id.clone())
    };
    let proxy = |db: &Database| db.local_proxy.active_profile().map_or("выкл.".to_owned(), |profile| profile.name.clone());
    let rule_of_all = |db: &Database| {
        let id = db.default_routing_rule_id.clone();
        let name = db.routing_rules.get(&id).map_or("нет".to_owned(), |rule| rule.name.clone());
        (id, name)
    };
    let hours = |db: &Database| match db.auto_restart_interval_hours() {
        0 => "отключён".to_owned(),
        hours => format!("{hours} ч"),
    };
    let logs = |db: &Database| db.logging_active.unwrap_or(true);
    // those past their day are nobody's: a start removes them
    let at = now();
    let messages = |db: &Database| {
        db.notices.iter().filter(|(_, notice)| notice.expires_at > at).map(|(id, notice)| (id.clone(), notice.rev, notice.to.clone())).collect::<Vec<_>>()
    };
    [
        (here.main_password != next.main_password).then(|| "Главный пароль".to_owned()),
        (owner(here) != owner(next)).then(|| "Владелец".to_owned()),
        (dns(here) != dns(next)).then(|| format!("DNS: {}", dns(next))),
        (here.server_device_limit() != next.server_device_limit()).then(|| format!("Подключений одновременно: {}", next.server_device_limit())),
        (here.strict_apps != next.strict_apps).then(|| format!("Только новые приложения: {}", on_off(next.strict_apps))),
        (here.bind_devices != next.bind_devices).then(|| format!("Привязка к устройству: {}", on_off(next.bind_devices))),
        (here.client_set != next.client_set).then(|| "Настройки клиентов".to_owned()),
        (calls(here) != calls(next)).then(|| format!("Звонки: {}", calls(next))),
        (here.prov() != next.prov()).then(|| format!("Провайдер: {}", if next.prov() == model::PROV_DION { "Dion" } else { "VK" })),
        (here.net_dns_off != next.net_dns_off).then(|| format!("Запасной путь через DNS: {}", on_off(!next.net_dns_off))),
        (here.vk_hashes != next.vk_hashes).then(|| "Ссылки VK".to_owned()),
        (here.link_title_template() != next.link_title_template()).then(|| "Название подключения".to_owned()),
        (here.auto_restart_interval_hours() != next.auto_restart_interval_hours()).then(|| format!("Автоперезапуск: {}", hours(next))),
        (here.ice_lock_off != next.ice_lock_off).then(|| format!("Только приложения с проверкой (DTLS): {}", on_off(!next.ice_lock_off))),
        (here.dtls_only_off != next.dtls_only_off).then(|| format!("Без WRAP (только DTLS): {}", on_off(!next.dtls_only_off))),
        (here.local_proxy.profiles != next.local_proxy.profiles || proxy(here) != proxy(next)).then(|| format!("Локальный прокси: {}", proxy(next))),
        (logs(here) != logs(next)).then(|| format!("Логи: {}", on_off(logs(next)))),
        named_changes("Группы", &here.groups, &next.groups, |group| &group.name),
        (rule_of_all(here) != rule_of_all(next)).then(|| format!("Правило для всех ключей: {}", rule_of_all(next).1)),
        named_changes("Правила", &here.routing_rules, &next.routing_rules, |rule| &rule.name),
        (messages(here) != messages(next)).then(|| format!("Сообщения: станет {}", messages(next).len())),
    ]
    .into_iter()
    .flatten()
    .collect()
}

/// What of a client a restore changes, in the words of the page. Traffic alone is no change: one line says it goes back too.
fn entry_changes(here: &PasswordEntry, next: &PasswordEntry) -> Vec<&'static str> {
    let bound = |entry: &PasswordEntry| entry.bound.iter().map(|one| one.device).collect::<std::collections::BTreeSet<_>>();
    [
        (here.name.trim() != next.name.trim(), "имя"),
        (here.expires_at != next.expires_at, "срок"),
        (here.is_deactivated != next.is_deactivated, if next.is_deactivated { "выключен" } else { "включён" }),
        (here.group_id != next.group_id, "группа"),
        (here.routing_rule_id != next.routing_rule_id, "правило"),
        (here.workers != next.workers, "потоки"),
        (here.device_limit != next.device_limit, "подключения"),
        ((&here.vk_hash, &here.vk_hashes, here.vk_token_enabled) != (&next.vk_hash, &next.vk_hashes, next.vk_token_enabled), "ссылки VK"),
        ((&here.ports, here.dtls_port, here.local_port) != (&next.ports, next.dtls_port, next.local_port), "порты"),
        (here.sub_uuid != next.sub_uuid, "ссылка подписки"),
        (here.bind_devices != next.bind_devices || bound(here) != bound(next), "привязка"),
    ]
    .into_iter()
    .filter_map(|(differs, word)| differs.then_some(word))
    .collect()
}

fn is_ip(host: &str) -> bool {
    host.trim_matches(['[', ']']).parse::<std::net::IpAddr>().is_ok()
}

fn shown_name(entry: &PasswordEntry) -> String {
    let name = entry.name.trim();
    if name.is_empty() { "Клиент".to_owned() } else { name.to_owned() }
}

/// What else the owner must know, each with what to do.
struct Around<'a> {
    here: &'a Facts,
    /// of an old file only the port, as its clients say it
    file: &'a Facts,
    /// accounts the file's server had that neither the file nor this server has
    accounts_missing: Vec<&'static str>,
    /// what is put in place beside the store
    bring: &'a Bring,
    /// an old file on a server that has none of its clients and does not answer older apps
    old_apps_cut: bool,
    /// the file's main password is not taken: the server's own flags set one at every start
    main_password_stays: bool,
    /// the server is only being made: nobody uses it yet
    fresh: bool,
    /// the file is an export of 2.5 or 2.6.0
    old: bool,
    /// the server's own address, where it is reached by another
    own: &'a str,
    /// where its panel is opened, while it is only being made
    panel: &'a str,
    now: i64,
}

fn notes(here: &Database, next: &Database, around: &Around<'_>) -> Vec<Note> {
    let mut notes = Vec::new();
    let mut note = |title: &str, text: String| notes.push(Note { title: title.to_owned(), text });
    let (facts, file) = (around.here, around.file);
    let other_host = !file.host.is_empty() && !facts.host.is_empty() && ![facts.host.as_str(), around.own].iter().any(|host| file.host.eq_ignore_ascii_case(host));
    // (a new server's notes are read in the app, once it is there)
    let (when, clients) = if around.fresh { ("", "«Клиенты» веб-панели сервера") } else { ("после восстановления ", "«Клиенты»") };
    // no old link leads here, whatever the ports are
    let links_dead = other_host && is_ip(&file.host);
    if links_dead {
        note(
            "У этого сервера другой адрес",
            format!("В копии {}, здесь {}. Старые ссылки сюда не ведут: {when}раздайте новые, они в разделе {clients}.", file.host, facts.host),
        );
    } else if other_host {
        note(
            "У этого сервера другой адрес",
            format!(
                "В копии {}, здесь {}. Старые ссылки заработают, когда домен ведёт на этот сервер. Новые будут с адресом {}. Чтобы и они были с доменом, создайте сервер заново и укажите в нём домен.",
                file.host, facts.host, facts.host
            ),
        );
    }
    if !links_dead && file.port != 0 && file.port != facts.port {
        let ports = match file.web_port {
            0 => format!("с портом {}. Порт панели в такой копии не записан", file.port),
            web => format!("с портом {} и портом панели {web}", file.port),
        };
        note(
            "У этого сервера другой порт",
            format!("В копии {}, здесь {}. Чтобы старые ссылки работали, создайте сервер заново {ports}. Иначе раздайте новые ссылки.", file.port, facts.port),
        );
    } else if !links_dead && file.web_port != 0 && file.web_port != facts.web_port {
        note(
            "У панели другой порт",
            format!("В копии {}, здесь {}. Ссылки подписок и администраторов групп со старым портом не откроются: раздайте новые.", file.web_port, facts.web_port),
        );
    }
    if around.fresh && !other_host && !file.host.is_empty() && !file.host.eq_ignore_ascii_case(around.panel) {
        // the copy's address is still this server's, but its panel is at another now, and so is its certificate: whether an app
        // can be told to trust that one is its subscription's own setting
        note(
            "Подписки могут не обновляться",
            format!("Адрес панели здесь другой: {}. Если подписка не обновляется, раздайте новую ссылку, она в разделе {clients}. VPN у клиентов работает.", around.panel),
        );
    } else if around.bring.other_cert && !links_dead {
        note(
            "Сертификат панели здесь другой",
            if around.fresh {
                "Если подписка в приложении не обновляется, нажмите в ней «Проверить сертификат», затем «Доверять новому». VPN у клиентов работает.".to_owned()
            } else {
                "Подписки в приложении не обновятся, пока в них не нажать «Проверить сертификат», затем «Доверять новому». VPN у клиентов работает.".to_owned()
            },
        );
    }
    if around.fresh && around.old {
        note(
            "В старой копии есть не всё",
            format!(
                "В ней нет адреса сервера, порта веб-панели и её сертификата. Если адрес теперь другой или подписки у клиентов не обновляются, раздайте им новые ссылки из раздела {clients}."
            ),
        );
    }
    if around.old_apps_cut {
        note(
            "Старые приложения сюда не подключатся",
            format!(
                "Здесь включена «Защита от сканеров», а в такой копии о ней ничего нет. Если приложения у клиентов старые, {when}выключите в {} оба её переключателя.",
                if around.fresh { "веб-панели сервера" } else { "настройках" }
            ),
        );
    }
    if let Some(profile) = next.local_proxy.active_profile()
        && here.local_proxy.active_profile() != Some(profile)
    {
        note(
            &format!("В копии включён прокси «{}»", profile.name),
            if profile.fail_closed {
                format!("Пока {} не отвечает, клиенты останутся без интернета.", profile.socks_addr())
            } else {
                format!("Пока {} не отвечает, клиенты выходят в интернет с адреса сервера.", profile.socks_addr())
            },
        );
    }
    let devices = |entry: &PasswordEntry| entry.bound.iter().map(|one| one.device).collect::<std::collections::BTreeSet<_>>();
    let binding_moves = |key: &String, entry: &PasswordEntry| here.passwords.get(key).map(devices).unwrap_or_default() != devices(entry);
    if !around.fresh && next.passwords.iter().any(|(key, entry)| next.binds(entry) && binding_moves(key, entry)) {
        note(
            "Привязки устройств станут как в копии",
            "Устройство, которое привязали после копии, может не подключиться. Лишнее отвяжите в окне клиента.".to_owned(),
        );
    }
    if !around.accounts_missing.is_empty() {
        note(
            &format!("Входа {} в копии нет", around.accounts_missing.join(" и ")),
            format!(
                "{} копия его не хранит. Войдите заново в разделе {clients}, если звонки даёт сервер.",
                if around.old { "Такая" } else { "Без пароля" }
            ),
        );
    }
    if around.main_password_stays {
        note("Главный пароль останется прежним", "Его задают настройки запуска этого сервера.".to_owned());
    } else if !around.fresh && here.main_password != next.main_password {
        note(
            "Главный пароль станет как в копии",
            "Телефон, который подключён по нынешнему, подключите заново: «Подключиться» у этого сервера в приложении.".to_owned(),
        );
    }
    let mut ended: Vec<String> = next.passwords.values().filter(|entry| entry.expires_at > 0 && entry.expires_at <= around.now).map(shown_name).collect();
    if !ended.is_empty() {
        ended.sort_by_key(|name| name.to_lowercase());
        let more = if ended.len() > 10 { format!(" и ещё {}", ended.len() - 10) } else { String::new() };
        ended.truncate(10);
        note("Срок уже вышел", format!("{}{more}. Они не смогут подключиться. В разделе {clients} продлите тех, кто нужен, остальных удалите.", ended.join(", ")));
    }
    notes
}

fn changes(here: &Database, next: &Database, around: &Around<'_>) -> Changes {
    let mut found = Changes { settings: settings_changes(here, next), notes: notes(here, next, around), ..Default::default() };
    let secrets = &around.bring.secrets;
    let beside = [(secrets.vk.is_some(), "Вход VK: вернётся"), (secrets.dion.is_some(), "Вход Dion: вернётся"), (secrets.cert.is_some(), "Сертификат панели: станет как в копии")];
    found.settings.extend(beside.into_iter().filter(|(comes, _)| *comes).map(|(_, words)| words.to_owned()));
    for (key, entry) in &here.passwords {
        if !next.passwords.contains_key(key) {
            found.gone.push(shown_name(entry));
        }
    }
    for (key, entry) in &next.passwords {
        match here.passwords.get(key) {
            None => found.back.push(shown_name(entry)),
            Some(old) => match entry_changes(old, entry) {
                words if words.is_empty() => found.same += 1,
                words => found.changed.push(format!("{}: {}", shown_name(entry), words.join(", "))),
            },
        }
    }
    for names in [&mut found.gone, &mut found.back, &mut found.changed] {
        names.sort_by_key(|name| name.to_lowercase());
    }
    found
}

// ── the state a file makes ──

/// The store after a restore of an export of 2.5 or 2.6.0: its clients, groups and rules in place of the ones here, its settings
/// over them, and what such a file does not have as it is now. Second: what it does not have, by name.
fn old_next(here: &Database, file: &ServerExportData, vk_works: bool) -> (Database, Vec<&'static str>) {
    let mut next = here.clone();
    next.groups = file.groups.clone();
    next.routing_rules = file.routing_rules.clone();
    next.passwords = file
        .clients
        .iter()
        .map(|client| {
            let mut entry = imported_entry(client.clone(), file.version);
            if let Some(old) = here.passwords.get(&client.password) {
                entry.bound = old.bound.clone();
                (entry.old_app_at, entry.clock_off_at, entry.wrap_at) = (old.old_app_at, old.clock_off_at, old.wrap_at);
                (entry.no_word_at, entry.no_id_at) = (old.no_word_at, old.no_id_at);
                if entry.sub_uuid.trim().is_empty() {
                    entry.sub_uuid = old.sub_uuid.clone();
                }
                if entry.ip.trim().is_empty() {
                    entry.ip = old.ip.clone();
                }
            }
            (client.password.clone(), entry)
        })
        .collect();
    next.forget_vk_tokens();
    // a file of 2.6.1 or older says nothing of anyone's own binding: whoever stays keeps the choice made here
    let no_own_binding = !has_own_binding(&next.passwords, &next.groups) && has_own_binding(&here.passwords, &here.groups);
    if no_own_binding {
        for (key, entry) in &mut next.passwords {
            entry.bind_devices = here.passwords.get(key).and_then(|old| old.bind_devices);
        }
        for (id, group) in &mut next.groups {
            group.bind_devices = here.groups.get(id).and_then(|old| old.bind_devices);
        }
    }
    import_settings(&mut next, file, vk_works);
    // nor of who is to have no rule; and a rule for everyone kept from here may be one the file does not have
    if file.default_routing_rule_id.is_none() {
        let none = |id: Option<&String>| id.is_some_and(|id| id == model::NO_ROUTING_RULE);
        for (key, entry) in &mut next.passwords {
            if entry.routing_rule_id.is_empty() && none(here.passwords.get(key).map(|old| &old.routing_rule_id)) {
                entry.routing_rule_id = model::NO_ROUTING_RULE.to_owned();
            }
        }
        for (id, group) in &mut next.groups {
            if group.routing_rule_id.is_empty() && none(here.groups.get(id).map(|old| &old.routing_rule_id)) {
                group.routing_rule_id = model::NO_ROUTING_RULE.to_owned();
            }
        }
    }
    if !next.routing_rules.contains_key(&next.default_routing_rule_id) {
        next.default_routing_rule_id.clear();
    }
    next.forget_unbound();
    if !next.main_routing_rule_id.is_empty() && !next.routing_rules.contains_key(&next.main_routing_rule_id) {
        next.main_routing_rule_id.clear();
    }
    let missing = [
        (file.main_password.is_empty(), "главный пароль"),
        (file.dns.is_empty(), "DNS"),
        (file.vk_calls.is_empty(), "звонки и провайдер"),
        (file.link_title.is_none(), "название подключения"),
        (file.device_limit.is_none(), "подключений одновременно"),
        (file.client_set.is_none(), "настройки клиентов"),
        (file.strict_apps.is_none(), "«Только новые приложения»"),
        (file.bind_devices.is_none(), "«Привязка к устройству»"),
        (no_own_binding, "«Привязка к устройству» у групп и ключей"),
        (file.net_dns.is_none(), "запасной путь через DNS"),
        (true, "защита от сканеров"),
        (true, "локальный прокси"),
        (true, "сообщения"),
        (true, "логи"),
        (true, "настройки владельца"),
        (true, "входы VK и Dion"),
        (true, "сертификат панели"),
    ];
    (next, missing.into_iter().filter_map(|(gone, name)| gone.then_some(name)).collect())
}

/// The connection port of the server an old file is from: the one most of its clients name. 0: they name none.
fn old_port(file: &ServerExportData) -> u16 {
    let mut named = std::collections::BTreeMap::<u16, usize>::new();
    for port in file.clients.iter().map(|client| client.dtls_port).filter(|port| *port != 0) {
        *named.entry(port).or_default() += 1;
    }
    named.into_iter().max_by_key(|(_, clients)| *clients).map_or(0, |(port, _)| port)
}

/// A client keeps the port its server had when it was made, and its links name it: from a server with another port it takes this
/// one's, or every link given out here would lead nowhere. One with a port of its own keeps it.
fn move_port(was: u16, here: u16, dtls_port: &mut u16, ports: &mut String) {
    if was == 0 || was == here || *dtls_port != was {
        return;
    }
    *dtls_port = here;
    if let Some((first, rest)) = ports.split_once(',')
        && first.trim() == was.to_string()
    {
        *ports = format!("{here},{rest}");
    }
}

/// Whether the server's own flags or environment name the main password: it is written over the store's at every start.
fn main_password_fixed() -> bool {
    std::env::var("CSQTT_MAIN_PASSWORD").is_ok_and(|value| !value.is_empty())
        || std::env::args().any(|arg| arg == "--password" || arg.starts_with("--password="))
}

/// The server a file is put into.
struct Place<'a> {
    server: Facts,
    dir: &'a std::path::Path,
    vk_works: bool,
    /// it is only being made ([restore_in])
    fresh: bool,
    /// its own address, where it is reached by another (a domain); else empty
    own: &'a str,
    /// where its panel is opened; told only of one being made
    panel: &'a str,
}

fn place<'a>(app: &'a App, detected: &str) -> Place<'a> {
    Place { server: facts(app, detected), dir: &app.config_dir, vk_works: app.vk.works(), fresh: false, own: "", panel: "" }
}

/// A file against the server as it is: the store it makes, and all that is said of it.
struct Plan {
    next: Database,
    changes: Changes,
    missing: Vec<&'static str>,
}

fn plan(place: &Place<'_>, here: &Database, opened: &Opened, bring: &Bring) -> Plan {
    let server = &place.server;
    let mut old_apps_cut = false;
    let (mut next, missing, file, accounts_missing) = match opened {
        Opened::Old(old) => {
            let (next, missing) = old_next(here, old, place.vk_works);
            old_apps_cut = !(here.ice_lock_off && here.dtls_only_off) && !old.clients.iter().any(|client| here.passwords.contains_key(&client.password));
            // (a server that is there keeps its own setting, and the page lists what the file has not)
            let accounts = [(old.vk_calls == model::VK_CALLS_SERVER, "VK"), (old.prov == model::PROV_DION, "Dion")];
            let accounts = accounts.into_iter().filter_map(|(used, name)| (place.fresh && used).then_some(name)).collect();
            (next, missing, Facts { port: old_port(old), ..Default::default() }, accounts)
        }
        Opened::New(content) => {
            let accounts: Vec<&'static str> = [("vk", "VK", crate::vk_server::SEALED_FILE), ("dion", "Dion", crate::dion_server::SEALED_FILE)]
                .into_iter()
                .filter(|(name, _, file)| content.left_out.iter().any(|left| left == name) && !place.dir.join(file).exists())
                .map(|(_, shown, _)| shown)
                .collect();
            let mut store = content.store.clone();
            // the calls the server made for itself: the ones here are the newer ones
            for (mine, theirs) in [(&here.teams_links, &mut store.teams_links), (&here.dion_room, &mut store.dion_room)] {
                if !mine.is_empty() {
                    theirs.clone_from(mine);
                }
            }
            (store, Vec::new(), content.server.clone(), accounts)
        }
    };
    for entry in next.passwords.values_mut() {
        move_port(file.port, server.port, &mut entry.dtls_port, &mut entry.ports);
    }
    // a copy of a server that was never restarted has none yet: the one links were given with stays
    if next.main_sub_uuid.is_empty() {
        next.main_sub_uuid.clone_from(&here.main_sub_uuid);
    }
    // nor may a restore leave the server without a main password
    if next.main_password.is_empty() {
        next.main_password.clone_from(&here.main_password);
    }
    let main_password_stays = main_password_fixed() && next.main_password != here.main_password;
    if main_password_stays {
        next.main_password.clone_from(&here.main_password);
    }
    let around = Around { here: server, file: &file, accounts_missing, bring, old_apps_cut, main_password_stays, fresh: place.fresh, old: matches!(opened, Opened::Old(_)), own: place.own, panel: place.panel, now: now() };
    let changes = changes(here, &next, &around);
    // what a start would mend anyway (addresses of another subnet, messages past their day), so that nothing of it is news
    next.repair_stale_password_bindings();
    next.drop_expired_notices(now());
    if matches!(opened, Opened::New(_)) {
        // what the phones said between the copy and now was not noted in it: the count starts anew
        next.words_since = 0;
    }
    Plan { changes, next, missing }
}

// ── putting it in ──

#[derive(Serialize, Deserialize)]
struct PendingFiles {
    id: String,
    secrets: Secrets,
}

/// What of a file is put in place beside the store, and whether the certificate stays another one than the file's server had.
#[derive(Debug, Clone, Default, PartialEq)]
struct Bring {
    secrets: Secrets,
    other_cert: bool,
}

async fn to_bring(place: &Place<'_>, opened: &Opened) -> Bring {
    let Opened::New(content) = opened else {
        return Bring::default();
    };
    let (dir, file) = (place.dir, &content.server);
    let same_host = !file.host.is_empty() && [place.server.host.as_str(), place.own].iter().any(|host| file.host.eq_ignore_ascii_case(host));
    let secrets = match &content.secrets {
        Some(secrets) => files_to_bring(dir, secrets, same_host).await,
        None => Secrets::default(),
    };
    // the app takes any certificate of an authority, and of those a server makes itself only the one it knows
    let here = certificate_mark(dir);
    let mut other_cert = secrets.cert.is_none() && !file.cert.is_empty() && here != file.cert && here != CERT_ISSUED;
    // (a new server asks an authority for its own; that one was not got is said by the install)
    other_cert &= !(place.fresh && file.cert == CERT_ISSUED);
    Bring { other_cert, secrets }
}

/// What of a file's accounts and certificate this server takes: an account only where it has none — its own is the newer one —
/// and the certificate only at the file's own address, over one the server made itself or where there is none yet.
async fn files_to_bring(dir: &std::path::Path, secrets: &Secrets, same_host: bool) -> Secrets {
    let mine = read_secrets(dir);
    let mut cert = secrets.cert.clone().filter(|cert| same_host && self_signed(&cert.0) && certificate_mark(dir) != CERT_ISSUED && mine.cert.as_ref() != Some(cert));
    // a pair the panel could not start with would lock the owner out
    if let Some((pem, key)) = &cert
        && axum_server::tls_rustls::RustlsConfig::from_pem(pem.clone().into_bytes(), key.clone().into_bytes()).await.is_err()
    {
        cert = None;
    }
    Secrets { vk: secrets.vk.clone().filter(|_| mine.vk.is_none()), dion: secrets.dion.clone().filter(|_| mine.dion.is_none()), cert }
}

/// At the start, before the accounts and the certificate are read: puts in place the files of the restore the store says it had.
/// A restore whose store was not written left files of an id the store does not know; they go. A cut or a full disk in the middle:
/// it is done again at the next start, since the staged file goes last; what the server got by itself meanwhile stays.
pub(crate) fn finish_restore(dir: &std::path::Path, restored: Option<&Restored>) {
    let store = Store::new(dir.to_path_buf());
    // of a server cut while it wrote it
    let _ = std::fs::remove_file(dir.join(format!("{FILES}.tmp")));
    let staged = match store.load_sealed(FILES, FILES_AAD) {
        Ok(None) => return,
        Ok(Some(plain)) => serde_json::from_slice::<PendingFiles>(&plain).ok(),
        Err(_) => None,
    };
    let Some(files) = staged.filter(|files| restored.is_some_and(|restored| restored.id == files.id)) else {
        let _ = store.remove_file(FILES);
        return;
    };
    let place = || -> anyhow::Result<()> {
        use crate::{dion_server, vk_server};
        let accounts = [(files.secrets.vk, vk_server::SEALED_FILE, vk_server::VK_AAD), (files.secrets.dion, dion_server::SEALED_FILE, dion_server::AAD)];
        for (account, file, aad) in accounts {
            if let Some(brought) = account
                && self::account(dir, file, aad).is_none()
            {
                save_private(dir, file, aad, &serde_json::to_vec(&brought)?)?;
            }
        }
        if let Some((cert, key)) = files.secrets.cert
            && certificate_mark(dir) != CERT_ISSUED
        {
            // both written before either takes its place: a key without its certificate would keep the panel from starting
            let pair = [("web_key.pem", key), ("web_cert.pem", cert)];
            for (name, pem) in &pair {
                crate::vk_server::write_private(&dir.join(format!("{name}.new")), pem.as_bytes())?;
            }
            for (name, _) in &pair {
                std::fs::rename(dir.join(format!("{name}.new")), dir.join(name))?;
            }
        }
        store.remove_file(FILES)
    };
    if let Err(error) = place() {
        eprintln!("[RESTORE] the accounts and the certificate of the copy are not in place yet, the next start tries again: {error:#}");
    }
}

enum Applied {
    /// whether the panel's certificate becomes the copy's at the restart
    Done { cert: bool },
    /// the server changed since the owner looked: the new list, and what an old file does not have
    Changed(Box<Changes>, Vec<&'static str>),
}

/// The restore itself, all but the restart. The state before it is kept first; then the memory becomes the new state under its
/// lock and is written in one transaction: whatever writes the store after that — the final save at the stop — writes the new one.
/// When it cannot be written, the old state goes back into the memory and over whatever reached the disk.
async fn apply(app: &Arc<App>, opened: &Opened, seen: &str) -> anyhow::Result<Applied> {
    let detected = app.public_ip.read().await.clone();
    let before = content_now(app).await?;
    let dir = app.config_dir.clone();
    let id = random_token(16);
    let place = place(app, &detected);
    let bring = to_bring(&place, opened).await;
    let from = opened.made_at();
    // asked before anything is written, and once more under the lock
    {
        let here = app.db.read().await;
        let plan = plan(&place, &here, opened, &bring);
        if plan.changes.seen() != seen {
            return Ok(Applied::Changed(Box::new(plan.changes), plan.missing));
        }
    }
    let pending = PendingFiles { id: id.clone(), secrets: bring.secrets.clone() };
    let previous = tokio::task::spawn_blocking({
        let dir = dir.clone();
        move || -> anyhow::Result<Option<Vec<u8>>> {
            let previous = std::fs::read(dir.join(copy_file(BEFORE))).ok();
            save_copy(&dir, BEFORE, &before)?;
            if pending.secrets != Secrets::default() {
                save_private(&dir, FILES, FILES_AAD, &serde_json::to_vec(&pending)?).inspect_err(|_| put_back(&dir, previous.as_deref()))?;
            }
            Ok(previous)
        }
    })
    .await??;
    let undo_files = || {
        put_back(&dir, previous.as_deref());
        let _ = std::fs::remove_file(dir.join(FILES));
    };
    let (old, revision) = {
        let mut db = app.db.write().await;
        let mut plan = plan(&place, &db, opened, &bring);
        if plan.changes.seen() != seen {
            drop(db);
            undo_files();
            return Ok(Applied::Changed(Box::new(plan.changes), plan.missing));
        }
        plan.next.restored = Some(Restored { id, at: now(), from });
        let old = std::mem::replace(&mut *db, plan.next);
        (old, app.db_persistence.submit(db.clone()))
    };
    let written = tokio::time::timeout(Duration::from_secs(60), app.db_persistence.wait(revision)).await;
    let failed = match written {
        Ok(Ok(())) => return Ok(Applied::Done { cert: bring.secrets.cert.is_some() }),
        Ok(Err(error)) => error.context("запись"),
        Err(_) => anyhow::anyhow!("диск не отвечает"),
    };
    {
        let mut db = app.db.write().await;
        *db = old;
        app.db_persistence.submit(db.clone());
    }
    undo_files();
    Err(failed)
}

/// The copy the app sends with the install of a new server, and the password it sealed it with for the way.
const RESTORE_IN: &str = "restore-in";
const RESTORE_KEY: &str = "restore-key";

/// `--restore-in`: the store of a server that has never run, made from the copy its install left in [dir], by the same rules as
/// a restore in the panel; its accounts and certificate wait for the first start. Says, as marker lines, what the owner must
/// know and whether the main password is the copy's.
/// [host]: what the clients dial; [own]: the server's own address, where that is another; [panel]: the panel's.
pub(crate) async fn restore_in(dir: &std::path::Path, host: &str, own: &str, panel: &str, port: u16, web_port: u16) -> anyhow::Result<String> {
    if crate::model::holds_store(dir) {
        anyhow::bail!("здесь уже есть сервер со своими клиентами");
    }
    let file = std::fs::read(dir.join(RESTORE_IN)).context(RESTORE_IN)?;
    let key = std::fs::read_to_string(dir.join(RESTORE_KEY)).context(RESTORE_KEY)?;
    let opened = open(&file, Some(key.trim())).map_err(|refusal| anyhow::anyhow!(refusal.text()))?;
    let server = Facts { host: host.trim().to_owned(), port, web_port, ..Default::default() };
    // («С сервера» of an old file stays: VK's guests may do without an account, and that there is none is said)
    let place = Place { server, dir, vk_works: true, fresh: true, own: own.trim(), panel: if panel.trim().is_empty() { host.trim() } else { panel.trim() } };
    let bring = to_bring(&place, &opened).await;
    let mut plan = plan(&place, &Database::default(), &opened, &bring);
    // (a store of its own draws one: a file without a main password leaves it to the install, which has the owner's)
    let theirs = match &opened {
        Opened::New(content) => &content.store.main_password,
        Opened::Old(old) => &old.main_password,
    };
    let main_password = !theirs.is_empty() && plan.next.main_password == *theirs;
    let id = random_token(16);
    plan.next.restored = Some(Restored { id: id.clone(), at: now(), from: opened.made_at() });
    let write = || -> anyhow::Result<()> {
        if bring.secrets != Secrets::default() {
            save_private(dir, FILES, FILES_AAD, &serde_json::to_vec(&PendingFiles { id, secrets: bring.secrets.clone() })?)?;
        }
        crate::model::save_database(dir, &plan.next)
    };
    write().map_err(|error| anyhow::anyhow!(said(&error)))?;
    let mut lines: Vec<String> = plan
        .changes
        .notes
        .iter()
        .map(|note| format!("CSQTT_NOTE|{}|{}", crate::marker_field(&note.title), crate::marker_field(&note.text)))
        .collect();
    lines.push(format!("CSQTT_RESTORED|clients={}|main_password={}", plan.next.passwords.len(), u8::from(main_password)));
    Ok(format!("{}\nCSQTT_END|{}\n", lines.join("\n"), lines.len()))
}

fn put_back(dir: &std::path::Path, previous: Option<&[u8]>) {
    let path = dir.join(copy_file(BEFORE));
    let _ = match previous {
        Some(bytes) => crate::vk_server::write_private(&path, bytes),
        None => std::fs::remove_file(&path).map_err(anyhow::Error::from),
    };
}

// ── the routes ──

/// An error in the owner's words where the owner can do something about it.
fn said(error: &anyhow::Error) -> String {
    let text = format!("{error:#}");
    let full = ["No space left on device", "disk is full"].iter().any(|words| text.contains(words));
    if full { "на диске сервера нет места".to_owned() } else { text }
}

fn refused(status: StatusCode, text: impl Into<String>) -> Response {
    (status, [(header::CACHE_CONTROL, "no-store")], text.into()).into_response()
}

fn no_store(value: serde_json::Value) -> Response {
    ([(header::CACHE_CONTROL, "no-store")], Json(value)).into_response()
}

/// What is in a copy, for the window that saves it.
fn summary(content: &Content) -> serde_json::Value {
    let (store, secrets) = (&content.store, content.secrets.clone().unwrap_or_default());
    let host = content.server.host.as_str();
    serde_json::json!({
        "at": content.made_at, "clients": store.passwords.len(), "groups": store.groups.len(), "rules": store.routing_rules.len(),
        "notices": store.notices.len(), "vk": secrets.vk.is_some(), "dion": secrets.dion.is_some(), "cert": secrets.cert.is_some(),
        "cert_issued": content.server.cert == CERT_ISSUED, "host": host, "host_is_ip": is_ip(host),
    })
}

/// «Резервная копия»: what a copy would hold, the copies kept here, and the last restore.
pub(super) async fn backup_get(State(state): State<WebState>) -> Response {
    let restored = state.app.db.read().await.restored.clone();
    let present = match content_now(&state.app).await {
        Ok(content) => content,
        Err(error) => return refused(StatusCode::INTERNAL_SERVER_ERROR, said(&error)),
    };
    let dir = state.app.config_dir.clone();
    let kept = tokio::task::spawn_blocking(move || {
        let mut kept: Vec<(i64, serde_json::Value)> = kept_names()
            .filter_map(|name| {
                let copy = load_copy(&dir, &name)?;
                let mut said = summary(&copy);
                said["name"] = name.as_str().into();
                Some((copy.made_at, said))
            })
            .collect();
        kept.sort_by_key(|(at, _)| std::cmp::Reverse(*at));
        kept.into_iter().map(|(_, copy)| copy).collect::<Vec<_>>()
    })
    .await
    .unwrap_or_default();
    no_store(serde_json::json!({
        "now": summary(&present), "kept": kept,
        "restored": restored.map(|restored| serde_json::json!({ "at": restored.at, "from": restored.from })),
    }))
}

#[derive(Deserialize)]
pub(super) struct BackupRequest {
    /// none: a file without a password
    #[serde(default)]
    password: Option<String>,
    /// one of the copies kept here, in place of the server as it is now
    #[serde(default)]
    kept: Option<String>,
}

/// «Сохранить копию», and «Скачать» of a copy kept here: always the same file, never the copy as it lies on the disk. The accounts
/// and the certificate's key only for who signed in to the panel: the main password alone, which every phone of the owner's has,
/// opens this API too.
pub(super) async fn backup_post(State(state): State<WebState>, headers: HeaderMap, Json(request): Json<BackupRequest>) -> Response {
    let _one = IMPORTING.lock().await;
    if let Some(password) = &request.password
        && (password.chars().count() < PASSWORD_MIN || password.len() > PASSWORD_MAX)
    {
        return refused(StatusCode::BAD_REQUEST, "Пароль копии: не меньше 8 символов.");
    }
    let content = match &request.kept {
        None => content_now(&state.app).await,
        Some(name) => {
            let (dir, name) = (state.app.config_dir.clone(), name.clone());
            match tokio::task::spawn_blocking(move || load_copy(&dir, &name)).await {
                Ok(Some(copy)) => Ok(copy),
                _ => return refused(StatusCode::NOT_FOUND, "Этой копии на сервере больше нет."),
            }
        }
    };
    let made = match content {
        Ok(mut content) => {
            if !signed_in_to_panel(&state.app, &headers) {
                leave_out(&mut content);
            }
            tokio::task::spawn_blocking(move || pack(content, request.password.as_deref())).await.map_err(anyhow::Error::from).flatten()
        }
        Err(error) => Err(error),
    };
    match made {
        Ok(file) => ([(header::CONTENT_TYPE, "application/json"), (header::CACHE_CONTROL, "no-store")], file).into_response(),
        Err(error) => refused(StatusCode::CONFLICT, format!("Копия не сделана: {}", said(&error))),
    }
}

/// What the page says with a file: one line of JSON, then the file's own bytes.
#[derive(Debug, Default, Deserialize)]
#[serde(default)]
struct RestoreHead {
    password: Option<String>,
    kept: Option<String>,
    /// the list the owner looked at
    seen: String,
    panel_password: String,
    clients: bool,
    settings: bool,
}

async fn read_restore(state: &WebState, request: Request<Body>) -> Result<(RestoreHead, Opened), Response> {
    read_file(state, request).await?.map_err(|refusal| refused(StatusCode::UNPROCESSABLE_ENTITY, refusal.text()))
}

async fn read_file(state: &WebState, request: Request<Body>) -> Result<Result<(RestoreHead, Opened), Refusal>, Response> {
    let body = match tokio::time::timeout(BIG_BODY_TIMEOUT, axum::body::to_bytes(request.into_body(), BODY_LIMIT_BYTES)).await {
        Ok(Ok(body)) => body,
        Ok(Err(_)) => return Err(refused(StatusCode::PAYLOAD_TOO_LARGE, TOO_BIG)),
        Err(_) => return Err(refused(StatusCode::REQUEST_TIMEOUT, "Файл не пришёл за 2 минуты. Попробуйте ещё раз.")),
    };
    let line = body.iter().position(|byte| *byte == b'\n').unwrap_or(body.len());
    let Ok(head) = serde_json::from_slice::<RestoreHead>(&body[..line]) else {
        return Err(refused(StatusCode::BAD_REQUEST, "invalid request"));
    };
    let (dir, kept, password) = (state.app.config_dir.clone(), head.kept.clone(), head.password.clone());
    let opened = tokio::task::spawn_blocking(move || match kept {
        Some(name) => load_copy(&dir, &name).map(|copy| Opened::New(Box::new(copy))).ok_or(Refusal::Damaged),
        None => open(body.get(line + 1..).unwrap_or_default(), password.as_deref()),
    })
    .await;
    Ok(opened.unwrap_or(Err(Refusal::Damaged)).map(|opened| (head, opened)))
}

/// What the page shows before anything is changed.
fn shown(opened: &Opened, changes: &Changes, missing: &[&str]) -> serde_json::Value {
    let (at, by, clients, groups) = match opened {
        Opened::New(content) => (content.made_at, content.made_by.as_str(), content.store.passwords.len(), content.store.groups.len()),
        Opened::Old(old) => (old.exported_at, "", old.clients.len(), old.groups.len()),
    };
    serde_json::json!({
        "made_at": at, "made_by": by, "clients": clients, "groups": groups, "changes": changes, "seen": changes.seen(),
        "nothing": changes.nothing(), "missing": missing,
        // an old file of the settings alone would remove every client: it can only be added
        "restore": matches!(opened, Opened::New(_)) || clients > 0,
    })
}

/// «Что изменится»: writes nothing.
pub(super) async fn restore_check(State(state): State<WebState>, request: Request<Body>) -> Response {
    let _one = IMPORTING.lock().await;
    let opened = match read_file(&state, request).await {
        Ok(Ok((_, opened))) => opened,
        Ok(Err(Refusal::NeedsPassword)) => return no_store(serde_json::json!({ "locked": true })),
        Ok(Err(refusal)) => return refused(StatusCode::UNPROCESSABLE_ENTITY, refusal.text()),
        Err(response) => return response,
    };
    let detected = state.app.public_ip.read().await.clone();
    let place = place(&state.app, &detected);
    let bring = to_bring(&place, &opened).await;
    let here = state.app.db.read().await.clone();
    let plan = plan(&place, &here, &opened, &bring);
    no_store(shown(&opened, &plan.changes, &plan.missing))
}

/// «Восстановить»: the panel's password again, the same list as the owner saw, then the swap and the restart.
pub(super) async fn restore_apply(State(state): State<WebState>, ConnectInfo(peer): ConnectInfo<SocketAddr>, request: Request<Body>) -> Response {
    let one = IMPORTING.lock().await;
    let source = login_source(peer.ip(), request.headers().get("x-forwarded-for").and_then(|v| v.to_str().ok()), trust_xff());
    let (head, opened) = match read_restore(&state, request).await {
        Ok(read) => read,
        Err(response) => return response,
    };
    if let Err(response) = panel_password_ok(&state, source, &head.panel_password) {
        return response;
    }
    if matches!(&opened, Opened::Old(old) if old.clients.is_empty()) {
        return refused(StatusCode::BAD_REQUEST, "В этой копии нет клиентов: её можно только добавить к имеющимся.");
    }
    to_the_end(state.app.clone(), opened, head.seen, one, |app| crate::request_managed_restart(app, "restore").is_ok()).await
}

/// `restart_pending` while a restore runs, given back however it ends, unless the restart is on its way.
struct Restarting(Arc<App>);

impl Restarting {
    fn new(app: &Arc<App>) -> Option<Self> {
        (!app.restart_pending.swap(true, Ordering::AcqRel)).then(|| Self(app.clone()))
    }
}

impl Drop for Restarting {
    fn drop(&mut self) {
        self.0.restart_pending.store(false, Ordering::Release);
    }
}

/// The restore and its restart as a task of their own: a page that goes away in the middle ends its request, not them.
async fn to_the_end(app: Arc<App>, opened: Opened, seen: String, one: tokio::sync::MutexGuard<'static, ()>, restart: fn(&Arc<App>) -> bool) -> Response {
    let run = tokio::spawn(async move {
        let _one = one;
        let Some(restarting) = Restarting::new(&app) else {
            return refused(StatusCode::CONFLICT, "Сервер уже перезапускается. Попробуйте через минуту. Ничего не изменилось.");
        };
        match apply(&app, &opened, &seen).await {
            Ok(Applied::Done { cert }) => {
                log_event(&app, "INFO", "SYSTEM", "The server was restored from a copy; restarting");
                let restarts = restart(&app);
                if restarts {
                    std::mem::forget(restarting);
                }
                no_store(serde_json::json!({ "ok": true, "restarts": restarts, "cert": cert }))
            }
            Ok(Applied::Changed(changes, missing)) => (StatusCode::CONFLICT, no_store(shown(&opened, &changes, &missing))).into_response(),
            Err(error) => {
                log_event(&app, "ERROR", "SYSTEM", &format!("The restore failed, nothing changed: {error:#}"));
                refused(StatusCode::INTERNAL_SERVER_ERROR, format!("Восстановить не вышло: {}. Ничего не изменилось.", said(&error)))
            }
        }
    });
    run.await.unwrap_or_else(|_| refused(StatusCode::INTERNAL_SERVER_ERROR, "Восстановить не вышло. Обновите страницу и посмотрите, что в карточке «Резервная копия»."))
}

/// The panel's password, asked again before a restore, with the sign-in's own count of wrong ones.
fn panel_password_ok(state: &WebState, source: String, password: &str) -> Result<(), Response> {
    let current = now();
    if state.app.login_limits.get(&source).is_some_and(|limit| limit.1 > current && limit.0 >= 3) {
        return Err(refused(StatusCode::TOO_MANY_REQUESTS, "Слишком много неверных паролей. Попробуйте через 3 минуты. Ничего не изменилось."));
    }
    if secret_eq(password, &state.app.web_pass) {
        return Ok(());
    }
    state.record_failed_login(source, current);
    Err(refused(StatusCode::FORBIDDEN, "Пароль от этой панели не подошёл. Ничего не изменилось."))
}

/// «Добавить к имеющимся»: what the import has always done, from either kind of file.
pub(super) async fn restore_add(State(state): State<WebState>, request: Request<Body>) -> Response {
    let _one = IMPORTING.lock().await;
    let (head, opened) = match read_restore(&state, request).await {
        Ok(read) => read,
        Err(response) => return response,
    };
    let was;
    let mut config = match opened {
        Opened::Old(old) => {
            was = old_port(&old);
            *old
        }
        Opened::New(content) => {
            was = content.server.port;
            export_of(&content.store, content.made_at)
        }
    };
    // what the page says an addition takes over does not name the rule for everyone: the server keeps its own
    config.default_routing_rule_id = None;
    let here = state.app.listen.port();
    for client in &mut config.clients {
        move_port(was, here, &mut client.dtls_port, &mut client.ports);
    }
    let payload = ServerImportPayload { import_clients: Some(head.clients), import_settings: Some(head.settings), config: Some(config), direct_config: None };
    api_import_post(State(state), Json(payload)).await
}

#[cfg(test)]
#[path = "backup_tests.rs"]
mod tests;
