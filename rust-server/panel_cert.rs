// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//! Card p3-own-cert: the panel's certificate from files the owner has on the server, kept new by a program of their own.
//!
//! The choice is the file [FROM] of the state dir: two lines, the paths of the full chain and of its key. The host's timer runs
//! `--take-cert <state dir>` for it (deploy-bundle/run.sh, cert_script), the same for a service and for a container, which sees
//! none of the host's files: the pair is copied over the panel's own, after the checks here, and the server is told to read it.
//! A refused one leaves the pair in place, and the reason in [WHY] for the panel, the app and the command.
use crate::web_panel::backup::{der_next, self_signed_der};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, ServerName, UnixTime, pem::PemObject};
use std::path::Path;

pub(crate) const FROM: &str = "cert_from";
const WHY: &str = "cert_why";
const LIMIT: u64 = 1 << 20;

/// Why a pair is not taken: the form's field it stands under (`cert` | `key` | `host`) and the words, the only copy of them.
#[derive(Debug, PartialEq)]
pub(crate) struct Refusal {
    field: &'static str,
    words: String,
}

/// A pair the panel can use: its last day, what the owner should know of it, and the names it has.
#[derive(Debug, PartialEq)]
pub(crate) struct Good {
    until: i64,
    warning: Option<&'static str>,
    names: String,
}

struct Pair {
    cert: Vec<u8>,
    key: Vec<u8>,
}

fn no<T>(field: &'static str, words: impl Into<String>) -> Result<T, Refusal> {
    Err(Refusal { field, words: words.into() })
}

/// A file the owner named: links followed (certbot's `live/` holds links), a plain file only (a pipe would hold root's program
/// for ever), and no more of it than a certificate can be.
fn read(field: &'static str, path: &str) -> Result<Vec<u8>, Refusal> {
    use std::io::Read;
    if !path.starts_with('/') {
        return no(field, "Укажите полный путь, от /");
    }
    // (the words never hold the path: they go into the app's log, and the field says which file)
    let what = if field == "key" { "ключа" } else { "сертификата" };
    match std::fs::metadata(path) {
        Err(_) => return no(field, format!("Файла {what} нет на сервере")),
        Ok(facts) if !facts.is_file() || facts.len() > LIMIT => return no(field, format!("Это не файл {what}")),
        Ok(_) => {}
    }
    let mut bytes = Vec::new();
    match std::fs::File::open(path).and_then(|file| file.take(LIMIT).read_to_end(&mut bytes)) {
        Ok(_) => Ok(bytes),
        Err(_) => no(field, format!("Файл {what} не читается")),
    }
}

fn read_pair(cert: &str, key: &str) -> Result<Pair, Refusal> {
    Ok(Pair { cert: read("cert", cert)?, key: read("key", key)? })
}

/// What the checks need of a certificate: from when and until when it is valid, and the names it has.
struct Facts {
    from: i64,
    until: i64,
    names: Vec<String>,
}

fn when(tag: u8, text: &[u8]) -> Option<i64> {
    let text = std::str::from_utf8(text).ok()?;
    // (UTCTime has two digits of the year: 50 to 99 are of the last century)
    let text = match tag {
        0x17 => format!("{}{text}", if text.get(..2)? >= "50" { "19" } else { "20" }),
        0x18 => text.to_owned(),
        _ => return None,
    };
    Some(chrono::NaiveDateTime::parse_from_str(&text, "%Y%m%d%H%M%SZ").ok()?.and_utc().timestamp())
}

fn facts(certificate: &[u8]) -> Option<Facts> {
    let (_, certificate, _) = der_next(certificate)?;
    let (_, mut fields, _) = der_next(certificate)?;
    if fields.first() == Some(&0xa0) {
        fields = der_next(fields)?.2;
    }
    // serial, algorithm, issuer; validity; subject, key
    for _ in 0..3 {
        fields = der_next(fields)?.2;
    }
    let (_, validity, mut fields) = der_next(fields)?;
    let (from_tag, from, rest) = der_next(validity)?;
    let (until_tag, until, _) = der_next(rest)?;
    let mut names = Vec::new();
    while let Some((tag, content, rest)) = der_next(fields) {
        fields = rest;
        if tag != 0xa3 {
            continue;
        }
        let (_, mut extensions, _) = der_next(content)?;
        while let Some((_, extension, rest)) = der_next(extensions) {
            extensions = rest;
            let (_, id, mut value) = der_next(extension)?;
            if id != [0x55, 0x1d, 0x11] {
                continue;
            }
            // (a critical one says so between its id and its value)
            if value.first() == Some(&0x01) {
                value = der_next(value)?.2;
            }
            let (_, value, _) = der_next(value)?;
            let (_, mut list, _) = der_next(value)?;
            while let Some((tag, name, rest)) = der_next(list) {
                list = rest;
                match (tag, name.len()) {
                    (0x82, _) => names.push(String::from_utf8_lossy(name).into_owned()),
                    (0x87, 4) => names.push(std::net::Ipv4Addr::from(<[u8; 4]>::try_from(name).ok()?).to_string()),
                    (0x87, 16) => names.push(std::net::Ipv6Addr::from(<[u8; 16]>::try_from(name).ok()?).to_string()),
                    _ => {}
                }
            }
        }
    }
    Some(Facts { from: when(from_tag, from)?, until: when(until_tag, until)?, names })
}

fn day(at: i64) -> String {
    chrono::DateTime::from_timestamp(at, 0).map(|at| at.format("%d.%m.%Y").to_string()).unwrap_or_default()
}

/// The checks of a pair, in the panel's own way of loading one; `host` empty: the panel's address is not known, any name does.
async fn check(pair: &Pair, host: &str, now: i64) -> Result<Good, Refusal> {
    let chain: Vec<CertificateDer> = CertificateDer::pem_slice_iter(&pair.cert).collect::<Result<_, _>>().unwrap_or_default();
    let Some(leaf) = chain.first() else {
        return no("cert", "В файле сертификата нет сертификата");
    };
    if PrivateKeyDer::from_pem_slice(&pair.key).is_err() {
        return no("key", if String::from_utf8_lossy(&pair.key).contains("ENCRYPTED") {
            "Ключ закрыт паролем: панель не сможет его открыть"
        } else {
            "В файле ключа нет ключа"
        });
    }
    let (Some(facts), Ok(parsed)) = (facts(leaf), rustls::server::ParsedCertificate::try_from(leaf)) else {
        return no("cert", "Панель не может прочитать этот сертификат");
    };
    if let Err(error) = axum_server::tls_rustls::RustlsConfig::from_pem(pair.cert.clone(), pair.key.clone()).await {
        let other = matches!(error.get_ref().and_then(|error| error.downcast_ref()), Some(rustls::Error::InconsistentKeys(_)));
        return no("key", if other { "Ключ не от этого сертификата" } else { "Панель не может открыть этот ключ" });
    }
    if facts.until <= now {
        return no("cert", format!("Сертификат кончился {}", day(facts.until)));
    }
    if facts.from > now {
        return no("cert", format!("Сертификат начнёт действовать {}", day(facts.from)));
    }
    let more = if facts.names.len() > 3 { " и другие" } else { "" };
    let names = facts.names[..facts.names.len().min(3)].join(", ") + more;
    let host = host.trim().trim_matches(['[', ']']);
    let named = ServerName::try_from(host).is_ok_and(|name| rustls::client::verify_server_name(&parsed, &name).is_ok());
    if !host.is_empty() && !named {
        return no("host", if names.is_empty() {
            format!("В сертификате нет ни одного адреса, а панель открывается по {host}")
        } else {
            format!("Сертификат выдан на {names}, а панель открывается по {host}")
        });
    }
    let mut roots = rustls::RootCertStore::empty();
    roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
    let at = UnixTime::since_unix_epoch(std::time::Duration::from_secs(now.max(0) as u64));
    let known = rustls::crypto::aws_lc_rs::default_provider().signature_verification_algorithms.all;
    let trusted = rustls::client::verify_server_cert_signed_by_trust_anchor(&parsed, &roots, &chain[1..], at, known).is_ok();
    let warning = match () {
        _ if trusted => None,
        _ if chain.len() == 1 && !self_signed_der(leaf) => Some("В файле нет промежуточного сертификата: укажите fullchain.pem"),
        _ => Some("Телефоны не знают, кто выдал этот сертификат: подписки попросят подтвердить его, и снова после каждого продления"),
    };
    Ok(Good { until: facts.until, warning, names })
}

fn line(parts: &[&str]) -> String {
    let parts: Vec<String> = parts.iter().map(|part| crate::marker_field(part)).collect();
    format!("CSQTT_CERT|{}\n", parts.join("|"))
}

fn refused(why: &Refusal) -> String {
    line(&["refused", why.field, &why.words])
}

/// `--check-cert <chain> <key> <the panel's address>`: whether the panel could use the pair; nothing is written.
pub(crate) async fn check_report(cert: &str, key: &str, host: &str) -> String {
    let looked = match read_pair(cert, key) {
        Ok(pair) => check(&pair, host, crate::now()).await,
        Err(why) => Err(why),
    };
    match looked {
        Ok(good) => line(&["good", &day(good.until), good.warning.unwrap_or_default(), &good.names]),
        Err(why) => refused(&why),
    }
}

/// The panel's address as our runs write it into the state dir's env, plain or in double quotes.
fn panel_host(dir: &Path) -> String {
    let env = std::fs::read_to_string(dir.join("env")).unwrap_or_default();
    env.lines().rev().find_map(|line| line.trim().strip_prefix("CSQTT_PANEL_HOST=")).unwrap_or_default().trim().trim_matches('"').to_owned()
}

/// `--take-cert <state dir>`: the pair [FROM] names put in place when it is another one and passes the checks. What is checked is
/// what is written: the owner's program may be writing the files right now. With no [FROM] (the owner stopped using theirs) the
/// server's own certificate is made anew, as a first start makes it.
pub(crate) async fn take_report(dir: &Path) -> anyhow::Result<String> {
    let from = match std::fs::read_to_string(dir.join(FROM)) {
        Ok(from) => from,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            let made = crate::panel_self_signed(&panel_host(dir))?;
            put(dir, made.cert.pem().as_bytes(), made.key_pair.serialize_pem().as_bytes())?;
            return Ok(line(&["taken"]));
        }
        Err(error) => return Err(error.into()),
    };
    let mut paths = from.lines();
    let taken = take(dir, paths.next().unwrap_or_default(), paths.next().unwrap_or_default(), crate::now()).await?;
    let why = dir.join(WHY);
    match &taken {
        Err(refusal) => crate::vk_server::write_private(&why, refusal.words.as_bytes())?,
        Ok(_) if why.exists() => std::fs::remove_file(&why)?,
        Ok(_) => {}
    }
    Ok(match taken {
        Ok(true) => line(&["taken"]),
        Ok(false) => line(&["same"]),
        Err(why) => refused(&why),
    })
}

/// Whether another pair was put in place.
async fn take(dir: &Path, cert: &str, key: &str, now: i64) -> anyhow::Result<Result<bool, Refusal>> {
    let pair = match read_pair(cert, key) {
        Ok(pair) => pair,
        Err(why) => return Ok(Err(why)),
    };
    if [("web_key.pem", &pair.key), ("web_cert.pem", &pair.cert)].iter().all(|(name, bytes)| std::fs::read(dir.join(name)).is_ok_and(|own| own == **bytes)) {
        return Ok(Ok(false));
    }
    if let Err(why) = check(&pair, &panel_host(dir), now).await {
        return Ok(Err(why));
    }
    put(dir, &pair.cert, &pair.key)?;
    Ok(Ok(true))
}

/// The panel's pair replaced: both on the disk before either takes its place.
fn put(dir: &Path, cert: &[u8], key: &[u8]) -> anyhow::Result<()> {
    let places = [("web_key.pem", key), ("web_cert.pem", cert)];
    for (name, bytes) in &places {
        crate::vk_server::write_private(&dir.join(format!("{name}.new")), bytes)?;
    }
    for (name, _) in &places {
        std::fs::rename(dir.join(format!("{name}.new")), dir.join(name))?;
    }
    Ok(std::fs::File::open(dir)?.sync_all()?)
}

/// For the panel: why the owner's new certificate was not taken, and until when the one in place is valid; nothing when all is well.
pub(crate) fn notice(dir: &Path) -> Option<serde_json::Value> {
    let words = std::fs::read_to_string(dir.join(WHY)).ok()?;
    let until = std::fs::read(dir.join("web_cert.pem")).ok().and_then(|pem| facts(&CertificateDer::from_pem_slice(&pem).ok()?)).map(|facts| facts.until);
    Some(serde_json::json!({ "words": words.trim(), "until": until }))
}

#[cfg(test)]
#[path = "panel_cert_tests.rs"]
mod tests;
