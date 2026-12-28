//! «С сервера» (plan VK-ACCOUNT-ENTRY §4c, card p3-vk-server-calls): the TURN logins the server makes under its VK
//! account and hands to a client, and the one request that reaches the server without a tunnel. Shared by the server
//! and the core, so both read one format.
//!
//! A client's first logins cannot come through the tunnel: the tunnel rides VK's relay, which needs a login. So they
//! come straight from the tunnel's own UDP port (the operator, 2026-12-04, Q30: «why don't we send via the tunnel
//! port?»): one request sealed with a key from the connection password, and an answer sealed with another key from it.
//! Neither carries a mark (card p3-direct-request-disguise, the review's F22): to anyone without the password the
//! request and each part of its answer are random bytes of a length drawn for each, where a fixed prefix, a fixed length
//! and the password's id in clear let one DPI rule drop every request, name the server, and link one password's first
//! starts. The server finds a request's password by trying each password's key on it. To anyone without the password the
//! port stays as silent as it is to any stray packet. Once the tunnel runs, fresh logins come through it (`TURNLOGINS`,
//! chunked as `HASHES`), and the app keeps the last ones, so a start within their life needs nothing but VK's relays.
#![allow(dead_code)]

use aws_lc_rs::aead::{AES_256_GCM, Aad, LessSafeKey, Nonce, UnboundKey};
use hkdf::Hkdf;
use serde::{Deserialize, Serialize};
use sha2::Sha256;

/// One TURN login: VK's username and credential, the relay URLs VK named for it, and when the client stops using it
/// (unix s: VK's own end, 8 h after issue, less 30 min).
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Login {
    #[serde(rename = "u")]
    pub username: String,
    #[serde(rename = "p")]
    pub credential: String,
    #[serde(rename = "a")]
    pub urls: Vec<String>,
    #[serde(rename = "e")]
    pub until: u64,
    /// Card p3-ice-in-channel: whose call the login is of — [`KIND_TEAMS`] a VK Teams guest's, [`KIND_DION`] Dion's; none
    /// (every login before) VK's. The client's checks look like that service's client. An older client ignores it.
    #[serde(rename = "k", default, skip_serializing_if = "String::is_empty")]
    pub kind: String,
}

pub const KIND_TEAMS: &str = "t";
pub const KIND_DION: &str = "d";

/// The look of a login's streams (card p3-ice-in-channel).
pub fn look_of(login: &Login) -> crate::ice::Look {
    match login.kind.as_str() {
        KIND_TEAMS => crate::ice::Look::Teams,
        KIND_DION => crate::ice::Look::Dion,
        _ => crate::ice::Look::Vk,
    }
}

/// What the server hands a client: one group of logins per 10 streams, each group two logins on two relay hosts (the
/// second is the one a reconnect takes when the first's host still holds the client's dropped relays, M18), and the
/// streams the server allows this run (its password's limit; a direct answer may carry fewer groups — the rest come
/// through the tunnel). A refusal instead says why no logins come (`refused`, see [`refusal`]).
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct Logins {
    #[serde(rename = "v")]
    pub version: u32,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub groups: Vec<Vec<Login>>,
    #[serde(default)]
    pub streams: u32,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub refused: String,
    /// The owner closed the way through the network's DNS (card p3-dns-question): a client that keeps these logins asks no
    /// name of this server, not even once they have ended.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub no_dns: bool,
}

/// Why a server that knows the password gives no logins.
pub mod refusal {
    /// The server's «Звонки VK» is not «С сервера».
    pub const OFF: &str = "off";
    /// The server holds no VK account, or VK refused it («Аккаунт VK сервера не работает»).
    pub const NO_ACCOUNT: &str = "no_account";
    /// VK did not give logins now (a rate limit, a captcha, VK unreachable from the server): try again later.
    pub const BUSY: &str = "busy";
    /// The password is switched off or has run out.
    pub const DENIED: &str = "denied";
    /// The password's devices already hold logins: B6's device limit.
    pub const DEVICES: &str = "devices";
}

/// The logins' own version (the JSON the app keeps and the tunnel pushes), not the wire's: the wire is told apart by its
/// keys (the HKDF salt names its version).
pub const VERSION: u32 = 1;
/// A request is this long, drawn for each request. The band's low end bounds every answer part ([`PART_MAX`]).
pub const REQUEST_MIN: usize = 1000;
pub const REQUEST_MAX: usize = 1200;
/// An answer part is this long, drawn for each part: never longer than the shortest request, so no datagram of an answer
/// is longer than the one that asked for it (and an answer goes only to a password's holder, to the address it came from).
pub const PART_MIN: usize = 600;
pub const PART_MAX: usize = REQUEST_MIN;
pub const MAX_PARTS: usize = 8;
/// A request older or newer than this is not answered (a replay of a captured one).
pub const REQUEST_WINDOW_SECS: u64 = 600;
const SALT: &[u8] = b"csqtt turn logins v2";
const NONCE_LEN: usize = 12;
const TAG_LEN: usize = 16;
/// A request's body: the ask (8), when (8), the streams (2), the device (16).
const BODY_LEN: usize = 8 + 8 + 2 + 16;
const SEALED_BODY: usize = BODY_LEN + TAG_LEN;
/// An answer part's head, sealed with its chunk: the answer's id (8), the part's place and the count, the chunk's length (2).
const PART_HEAD: usize = 8 + 1 + 1 + 2;
/// The bytes of a part that are not its chunk.
const PART_ROOM: usize = NONCE_LEN + PART_HEAD + TAG_LEN;

/// The key a request is sealed with — what the server tries on a datagram, one a password (the dataplane keeps them).
pub struct RequestKey(LessSafeKey);

impl RequestKey {
    pub fn of(password: &str) -> Self {
        Self(derive(password, b"request"))
    }
}

/// A password's two keys: the request's and the answer's.
pub struct Keys {
    pub request: RequestKey,
    answer: LessSafeKey,
}

impl Keys {
    pub fn of(password: &str) -> Self {
        Self { request: RequestKey::of(password), answer: derive(password, b"answer") }
    }
}

fn derive(password: &str, what: &[u8]) -> LessSafeKey {
    let mut key = [0u8; 32];
    let _ = Hkdf::<Sha256>::new(Some(SALT), password.as_bytes()).expand(what, &mut key);
    LessSafeKey::new(UnboundKey::new(&AES_256_GCM, &key).expect("a 32-byte AES-256 key"))
}

fn fill(dest: &mut [u8]) -> Option<()> {
    aws_lc_rs::rand::fill(dest).ok()
}

/// A length drawn from `low..=high`.
fn drawn(low: usize, high: usize) -> Option<usize> {
    let mut bytes = [0u8; 4];
    fill(&mut bytes)?;
    Some(low + u32::from_be_bytes(bytes) as usize % (high - low + 1))
}

/// One ask of a client: the same in every resend of its request, so the server takes the resends for one ask and the
/// client opens an answer to any of them. Each resend is a request of its own — its nonce, its length, its random bytes —
/// so no two datagrams of one ask are alike (the review's F2: a resent datagram the same byte for byte is a mark).
pub type Ask = [u8; 8];

/// A fresh ask; None only when the system gives no random bytes.
pub fn new_ask() -> Option<Ask> {
    let mut ask = [0u8; 8];
    fill(&mut ask)?;
    Some(ask)
}

/// A request as the server reads it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Request {
    pub ask: Ask,
    pub at: u64,
    pub streams: u16,
    /// The B6 device (`dev=` in GETCONF); None for a client that sends none.
    pub device: Option<u128>,
}

/// Whether a datagram opens as the tunnel's own do: a DTLS record (20..=63) or RTP/SRTP (128..=191, a WRAP datagram too).
/// A request never does, so the tunnel's datagrams that reach no session (a server restarted under running clients) never
/// spend the dataplane's budget for requests (the review's F1).
fn tunnel_like(packet: &[u8]) -> bool {
    crate::dtls::is_dtls_packet(packet) || crate::dtls::is_srtp_packet(packet)
}

/// Whether a datagram may be a request: its length is in the band and it does not open as the tunnel's own — the
/// dataplane's check before it tries any key.
pub fn may_be_request(packet: &[u8]) -> bool {
    (REQUEST_MIN..=REQUEST_MAX).contains(&packet.len()) && !tunnel_like(packet)
}

/// The request's length is sealed with it: one cut or grown on the way does not open.
fn request_aad(len: usize) -> [u8; 2] {
    (len as u16).to_be_bytes()
}

/// The length of a request in its short form ([`short_request`]): the nonce and the sealed body, no random bytes after.
pub const SHORT_LEN: usize = NONCE_LEN + SEALED_BODY;
/// What the short form and its answer are sealed with besides their key: neither opens as the direct form, nor the reverse.
const SHORT_AAD: &[u8] = b"dns";

/// Whether a datagram may be a request in its short form. The dataplane tries keys on one only when it comes from the
/// server's own machine (card p3-dns-question): from anywhere else the port stays silent.
pub fn may_be_short_request(packet: &[u8]) -> bool {
    packet.len() == SHORT_LEN && !tunnel_like(packet)
}

/// A request of the ask `ask` for `streams` streams of `device`, made at `at` (unix s): a fresh random nonce, the sealed
/// body, then random bytes to a length drawn from the band. The datagram opens with the nonce, so the nonce's first byte
/// is never one the tunnel's own datagrams open with ([`tunnel_like`]): the server's dataplane hands a DTLS one to its
/// handshakes before anything else, and tries no key on an RTP one. None only when the system gives no random bytes.
pub fn request(keys: &Keys, ask: Ask, at: u64, streams: u16, device: Option<u128>) -> Option<Vec<u8>> {
    let len = drawn(REQUEST_MIN, REQUEST_MAX)?;
    let mut packet = sealed_request(keys, ask, at, streams, device, &request_aad(len))?;
    let sealed_end = packet.len();
    packet.resize(len, 0);
    fill(&mut packet[sealed_end..])?;
    Some(packet)
}

/// The same request in its short form: what a DNS name carries (card p3-dns-question, [`crate::dns_question`]).
pub fn short_request(keys: &Keys, ask: Ask, at: u64, streams: u16, device: Option<u128>) -> Option<[u8; SHORT_LEN]> {
    sealed_request(keys, ask, at, streams, device, SHORT_AAD)?.try_into().ok()
}

/// A nonce no tunnel datagram opens with, then the sealed body.
fn sealed_request(keys: &Keys, ask: Ask, at: u64, streams: u16, device: Option<u128>, aad: &[u8]) -> Option<Vec<u8>> {
    let mut nonce = [0u8; NONCE_LEN];
    loop {
        fill(&mut nonce)?;
        if !tunnel_like(&nonce) {
            break;
        }
    }
    let mut body = Vec::with_capacity(SEALED_BODY);
    body.extend_from_slice(&ask);
    body.extend_from_slice(&at.to_be_bytes());
    body.extend_from_slice(&streams.to_be_bytes());
    body.extend_from_slice(&device.unwrap_or(0).to_be_bytes());
    keys.request
        .0
        .seal_in_place_append_tag(Nonce::assume_unique_for_key(nonce), Aad::from(aad), &mut body)
        .ok()?;
    let mut packet = Vec::with_capacity(SHORT_LEN);
    packet.extend_from_slice(&nonce);
    packet.extend_from_slice(&body);
    Some(packet)
}

/// The request in `packet` if `key`'s password sealed it and it was made within [`REQUEST_WINDOW_SECS`] of `now`; None
/// for anything else, at the cost of one AES-GCM open of 50 bytes. The random bytes after the sealed body are not read.
pub fn open_request(packet: &[u8], key: &RequestKey, now: u64) -> Option<Request> {
    if !may_be_request(packet) {
        return None;
    }
    open_sealed(packet, key, now, &request_aad(packet.len()))
}

/// [`open_request`] of the short form.
pub fn open_short_request(packet: &[u8], key: &RequestKey, now: u64) -> Option<Request> {
    if !may_be_short_request(packet) {
        return None;
    }
    open_sealed(packet, key, now, SHORT_AAD)
}

fn open_sealed(packet: &[u8], key: &RequestKey, now: u64, aad: &[u8]) -> Option<Request> {
    let nonce: [u8; NONCE_LEN] = packet[..NONCE_LEN].try_into().ok()?;
    let mut sealed = [0u8; SEALED_BODY];
    sealed.copy_from_slice(&packet[NONCE_LEN..NONCE_LEN + SEALED_BODY]);
    let body = key
        .0
        .open_in_place(Nonce::assume_unique_for_key(nonce), Aad::from(aad), &mut sealed)
        .ok()?;
    let ask: Ask = body[0..8].try_into().ok()?;
    let at = u64::from_be_bytes(body[8..16].try_into().ok()?);
    if at.abs_diff(now) > REQUEST_WINDOW_SECS {
        return None;
    }
    let streams = u16::from_be_bytes(body[16..18].try_into().ok()?);
    let device = u128::from_be_bytes(body[18..34].try_into().ok()?);
    Some(Request { ask, at, streams, device: (device != 0).then_some(device) })
}

/// An answer to the ask `ask`: `logins` in as few parts as hold them, each part sealed on its own under a fresh nonce (the
/// answer's id, its place and the count inside) and of a length drawn from the part band. Each call is a new answer, so
/// the server seals one for each resend it answers and no two are alike. Empty when it would need more than
/// [`MAX_PARTS`], or the system gives no random bytes.
pub fn seal_answer(keys: &Keys, ask: Ask, logins: &Logins) -> Vec<Vec<u8>> {
    let Ok(json) = serde_json::to_vec(logins) else {
        return Vec::new();
    };
    let count = json.len().div_ceil(PART_MAX - PART_ROOM).max(1);
    if count > MAX_PARTS {
        return Vec::new();
    }
    let mut answer = [0u8; 8];
    if fill(&mut answer).is_none() {
        return Vec::new();
    }
    // the chunks as even as they split, so each part has room to vary its length
    let chunk_len = json.len().div_ceil(count).max(1);
    let mut parts = Vec::with_capacity(count);
    for (index, chunk) in json.chunks(chunk_len).enumerate() {
        let Some(len) = drawn(PART_MIN.max(chunk.len() + PART_ROOM), PART_MAX) else {
            return Vec::new();
        };
        let mut nonce = [0u8; NONCE_LEN];
        if fill(&mut nonce).is_none() {
            return Vec::new();
        }
        let mut sealed = Vec::with_capacity(len - NONCE_LEN);
        sealed.extend_from_slice(&answer);
        sealed.push(index as u8);
        sealed.push(count as u8);
        sealed.extend_from_slice(&(chunk.len() as u16).to_be_bytes());
        sealed.extend_from_slice(chunk);
        sealed.resize(len - NONCE_LEN - TAG_LEN, 0);
        if keys
            .answer
            .seal_in_place_append_tag(Nonce::assume_unique_for_key(nonce), Aad::from(&ask[..]), &mut sealed)
            .is_err()
        {
            return Vec::new();
        }
        let mut part = Vec::with_capacity(len);
        part.extend_from_slice(&nonce);
        part.extend_from_slice(&sealed);
        parts.push(part);
    }
    parts
}

/// The longest a short answer is, sealed: 200 characters as text, one TXT record that every resolver tried has carried.
pub const SHORT_ANSWER_MAX: usize = 150;
/// The most relay addresses a short answer names (a login is on one host, or on two).
const SHORT_RELAYS: usize = 2;
const SHORT_KINDS: [&str; 3] = ["", KIND_TEAMS, KIND_DION];
/// A short answer's first byte: 0 a login, else why there is none, by its place here (from 1).
const SHORT_REFUSALS: [&str; 5] = [refusal::OFF, refusal::NO_ACCOUNT, refusal::BUSY, refusal::DENIED, refusal::DEVICES];
/// How a relay's URL ends, by its place here.
const SHORT_TRANSPORTS: [&str; 3] = ["", "?transport=udp", "?transport=tcp"];

/// The answer to an ask that came in the short form: ONE login, all a start needs (the rest come through the tunnel at the
/// first connect, as after a direct answer), or why there is none. None when the login does not fit.
pub fn seal_short_answer(keys: &Keys, ask: Ask, logins: &Logins) -> Option<Vec<u8>> {
    let mut sealed = pack(logins)?;
    if NONCE_LEN + sealed.len() + TAG_LEN > SHORT_ANSWER_MAX {
        return None;
    }
    let mut nonce = [0u8; NONCE_LEN];
    fill(&mut nonce)?;
    keys.answer
        .seal_in_place_append_tag(Nonce::assume_unique_for_key(nonce), Aad::from(short_answer_aad(ask)), &mut sealed)
        .ok()?;
    let mut answer = nonce.to_vec();
    answer.extend_from_slice(&sealed);
    Some(answer)
}

/// The logins of a short answer to the ask `ask`; None for anything else.
pub fn open_short_answer(packet: &[u8], keys: &Keys, ask: Ask) -> Option<Logins> {
    if packet.len() <= NONCE_LEN + TAG_LEN || packet.len() > SHORT_ANSWER_MAX {
        return None;
    }
    let nonce: [u8; NONCE_LEN] = packet[..NONCE_LEN].try_into().ok()?;
    let mut sealed = packet[NONCE_LEN..].to_vec();
    let plain = keys
        .answer
        .open_in_place(Nonce::assume_unique_for_key(nonce), Aad::from(short_answer_aad(ask)), &mut sealed)
        .ok()?;
    unpack(plain)
}

fn short_answer_aad(ask: Ask) -> [u8; 11] {
    let mut aad = [0u8; 11];
    aad[..8].copy_from_slice(&ask);
    aad[8..].copy_from_slice(SHORT_AAD);
    aad
}

/// `turn:<IPv4>:<port>` with a transport or none, as 7 bytes; None for any other relay (a name, IPv6, `turns:`).
fn pack_relay(url: &str) -> Option<[u8; 7]> {
    let (host, transport) = match url.trim().strip_prefix("turn:")?.split_once('?') {
        Some((host, query)) => (host, SHORT_TRANSPORTS.iter().position(|known| known.strip_prefix('?') == Some(query))?),
        None => (url.trim().strip_prefix("turn:")?, 0),
    };
    let address: std::net::SocketAddrV4 = host.parse().ok()?;
    let mut packed = [0u8; 7];
    packed[..4].copy_from_slice(&address.ip().octets());
    packed[4..6].copy_from_slice(&address.port().to_be_bytes());
    packed[6] = transport as u8;
    Some(packed)
}

/// What a short answer carries of `logins`: the first login of its first group, with a relay of the group's other place
/// when that is the same login on its other host (the server splits one login so).
fn pack(logins: &Logins) -> Option<Vec<u8>> {
    if !logins.refused.is_empty() {
        let code = SHORT_REFUSALS.iter().position(|known| *known == logins.refused)?;
        return Some(vec![code as u8 + 1]);
    }
    let group = logins.groups.first()?;
    let login = group.first()?;
    let places = group.iter().filter(|other| other.username == login.username && other.credential == login.credential);
    // one relay of each place first, so both hosts are named; then the first place's next ones
    let firsts = places.filter_map(|place| place.urls.iter().find_map(|url| pack_relay(url)));
    let mut relays: Vec<[u8; 7]> = Vec::new();
    for relay in firsts.chain(login.urls.iter().filter_map(|url| pack_relay(url))) {
        if relays.len() < SHORT_RELAYS && !relays.contains(&relay) {
            relays.push(relay);
        }
    }
    if relays.is_empty() {
        return None;
    }
    let mut packed = vec![0u8, SHORT_KINDS.iter().position(|kind| *kind == login.kind)? as u8];
    packed.extend_from_slice(&u32::try_from(login.until).ok()?.to_be_bytes());
    packed.extend_from_slice(&u16::try_from(logins.streams).unwrap_or(u16::MAX).to_be_bytes());
    packed.push(relays.len() as u8);
    packed.extend(relays.iter().flatten());
    for text in [&login.username, &login.credential] {
        packed.push(u8::try_from(text.len()).ok()?);
        packed.extend_from_slice(text.as_bytes());
    }
    Some(packed)
}

fn unpack(plain: &[u8]) -> Option<Logins> {
    fn cut<'a>(rest: &mut &'a [u8], len: usize) -> Option<&'a [u8]> {
        let (head, tail) = rest.split_at_checked(len)?;
        *rest = tail;
        Some(head)
    }
    let mut rest = plain;
    let code = cut(&mut rest, 1)?[0] as usize;
    if code > 0 {
        let refused = SHORT_REFUSALS.get(code - 1)?;
        return rest.is_empty().then(|| Logins { version: VERSION, refused: (*refused).to_owned(), ..Default::default() });
    }
    let kind = *SHORT_KINDS.get(cut(&mut rest, 1)?[0] as usize)?;
    let until = u64::from(u32::from_be_bytes(cut(&mut rest, 4)?.try_into().ok()?));
    let streams = u32::from(u16::from_be_bytes(cut(&mut rest, 2)?.try_into().ok()?));
    let count = cut(&mut rest, 1)?[0] as usize;
    if count == 0 || count > SHORT_RELAYS {
        return None;
    }
    let mut urls: Vec<String> = Vec::with_capacity(count);
    for _ in 0..count {
        let relay = cut(&mut rest, 7)?;
        let ip = std::net::Ipv4Addr::new(relay[0], relay[1], relay[2], relay[3]);
        let transport = SHORT_TRANSPORTS.get(relay[6] as usize)?;
        urls.push(format!("turn:{ip}:{}{transport}", u16::from_be_bytes([relay[4], relay[5]])));
    }
    let mut text = || -> Option<String> {
        let len = cut(&mut rest, 1)?[0] as usize;
        String::from_utf8(cut(&mut rest, len)?.to_vec()).ok()
    };
    let (username, credential) = (text()?, text()?);
    if !rest.is_empty() {
        return None;
    }
    let of = |urls: Vec<String>| Login { username: username.clone(), credential: credential.clone(), urls, until, kind: kind.to_owned() };
    let host = |url: &str| url.rsplit_once(':').map(|(host, _)| host.to_owned());
    // two hosts are two places of the group, as the server gives them; two relays of one host are one
    let group = if urls.len() == 2 && host(&urls[0]) != host(&urls[1]) {
        urls.into_iter().map(|url| of(vec![url])).collect()
    } else {
        vec![of(urls)]
    };
    Some(Logins { version: VERSION, groups: vec![group], streams, ..Default::default() })
}

/// A client's collector of one answer: the datagrams of an answer to its ask, in any order; the logins once every part
/// of one answer has come and they open. A datagram its key does not open (another ask's, another password's, anything)
/// is ignored; a part of another answer to the same ask (one to another resend) starts the collection over on it.
pub struct AnswerParts {
    ask: Ask,
    answer: Option<[u8; 8]>,
    parts: Vec<Option<Vec<u8>>>,
}

impl AnswerParts {
    pub fn to(ask: Ask) -> Self {
        Self { ask, answer: None, parts: Vec::new() }
    }

    pub fn take(&mut self, packet: &[u8], keys: &Keys) -> Option<Logins> {
        if packet.len() < PART_ROOM {
            return None;
        }
        let nonce: [u8; NONCE_LEN] = packet[..NONCE_LEN].try_into().ok()?;
        let mut sealed = packet[NONCE_LEN..].to_vec();
        let plain = keys
            .answer
            .open_in_place(Nonce::assume_unique_for_key(nonce), Aad::from(&self.ask[..]), &mut sealed)
            .ok()?;
        let answer: [u8; 8] = plain[..8].try_into().ok()?;
        let (index, total) = (plain[8] as usize, plain[9] as usize);
        let chunk_len = u16::from_be_bytes([plain[10], plain[11]]) as usize;
        if total == 0 || total > MAX_PARTS || index >= total || chunk_len > plain.len() - PART_HEAD {
            return None;
        }
        if self.answer != Some(answer) {
            // the first part of an answer, or one of another answer to the same request: start over on it
            self.answer = Some(answer);
            self.parts = vec![None; total];
        }
        if self.parts.len() != total {
            return None;
        }
        self.parts[index] = Some(plain[PART_HEAD..PART_HEAD + chunk_len].to_vec());
        if self.parts.iter().any(Option::is_none) {
            return None;
        }
        let json: Vec<u8> = self.parts.iter().flatten().flatten().copied().collect();
        let logins: Logins = serde_json::from_slice(&json).ok()?;
        (logins.version == VERSION).then_some(logins)
    }
}

/// The logins of `logins` still usable at `now`, in their groups (a group keeps the logins that have not ended).
pub fn usable(logins: &Logins, now: u64) -> Vec<Vec<Login>> {
    logins
        .groups
        .iter()
        .map(|group| group.iter().filter(|login| login.until > now).cloned().collect::<Vec<_>>())
        .filter(|group| !group.is_empty())
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn login(name: &str, until: u64) -> Login {
        Login { username: name.into(), credential: "c".into(), urls: vec!["turn:1.2.3.4:3478?transport=udp".into()], until, kind: String::new() }
    }

    fn logins(groups: usize) -> Logins {
        Logins {
            version: VERSION,
            groups: (0..groups).map(|g| vec![login(&format!("{g}a-1764889911:abcdefghijklmnopqrstuvwxyz0123456789"), 9), login(&format!("{g}b"), 9)]).collect(),
            streams: (groups * 10) as u32,
            ..Default::default()
        }
    }

    /// Whether every datagram of `samples` has the same byte at some place (within the shortest), and how many lengths
    /// they come in.
    fn shape(samples: &[Vec<u8>]) -> (Option<usize>, usize) {
        let shortest = samples.iter().map(Vec::len).min().unwrap();
        let fixed = (0..shortest).find(|&at| samples.iter().all(|sample| sample[at] == samples[0][at]));
        let lengths: std::collections::HashSet<usize> = samples.iter().map(Vec::len).collect();
        (fixed, lengths.len())
    }

    /// A login as a VK Teams guest's is (2026-12-26, a test server's, lengths and shape only): 27 and 28 characters.
    fn guest(host: &str) -> Login {
        Login {
            username: "1798300000:1234567890123456".into(),
            credential: "AbCdEfGhIjKlMnOpQrStUvWxYz0=".into(),
            urls: vec![format!("turn:{host}:19302")],
            until: 1_798_298_200,
            kind: KIND_TEAMS.into(),
        }
    }

    fn group_of(group: Vec<Login>) -> Logins {
        Logins { version: VERSION, groups: vec![group], streams: 30, ..Default::default() }
    }

    #[test]
    fn a_short_request_opens_only_as_itself_under_its_password_and_within_its_window() {
        let keys = Keys::of("pass-1");
        let packet = short_request(&keys, [9; 8], 1_000_000, 30, Some(0xabc)).unwrap();
        assert!(may_be_short_request(&packet) && !may_be_request(&packet));
        let opened = open_short_request(&packet, &keys.request, 1_000_100).unwrap();
        assert_eq!(opened, Request { ask: [9; 8], at: 1_000_000, streams: 30, device: Some(0xabc) });
        assert!(open_short_request(&packet, &RequestKey::of("pass-2"), 1_000_100).is_none(), "another password's key");
        assert!(open_short_request(&packet, &keys.request, 1_000_000 + REQUEST_WINDOW_SECS + 1).is_none(), "past the window");
        for at in 0..SHORT_LEN {
            let mut forged = packet;
            forged[at] ^= 1;
            assert!(open_short_request(&forged, &keys.request, 1_000_100).is_none(), "byte {at} changed");
        }
        assert!(open_short_request(&packet[..SHORT_LEN - 1], &keys.request, 1_000_100).is_none(), "cut");
        // neither form is the other's: the direct one cut to the short length, the short one filled to the direct length
        let direct = request(&keys, [9; 8], 1_000_000, 30, Some(0xabc)).unwrap();
        assert!(open_short_request(&direct[..SHORT_LEN], &keys.request, 1_000_100).is_none());
        for len in REQUEST_MIN..=REQUEST_MAX {
            let mut filled = packet.to_vec();
            filled.resize(len, 0);
            assert!(open_request(&filled, &keys.request, 1_000_100).is_none(), "filled to {len}");
        }
        // it reaches the dataplane as a datagram: never one of the tunnel's own
        for _ in 0..2_000 {
            assert!(may_be_short_request(&short_request(&keys, [9; 8], 1, 1, None).unwrap()));
        }
    }

    #[test]
    fn a_short_answer_brings_one_login_with_both_its_hosts() {
        let keys = Keys::of("pass-1");
        let logins = group_of(vec![guest("95.163.34.156"), guest("95.163.34.150")]);
        let answer = seal_short_answer(&keys, [9; 8], &logins).unwrap();
        assert_eq!(answer.len(), 108, "80 packed, the nonce and the tag");
        assert_eq!(open_short_answer(&answer, &keys, [9; 8]).unwrap(), logins);
        assert!(open_short_answer(&answer, &keys, [8; 8]).is_none(), "another ask's");
        assert!(open_short_answer(&answer, &Keys::of("pass-2"), [9; 8]).is_none(), "another password's");
        assert!(AnswerParts::to([9; 8]).take(&answer, &keys).is_none(), "not a direct answer");
        for part in seal_answer(&keys, [9; 8], &logins) {
            assert!(open_short_answer(&part, &keys, [9; 8]).is_none(), "a direct answer is not a short one");
        }
        assert_ne!(answer, seal_short_answer(&keys, [9; 8], &logins).unwrap(), "no two alike");
        for len in 0..answer.len() {
            assert!(open_short_answer(&answer[..len], &keys, [9; 8]).is_none(), "cut to {len}");
        }
    }

    #[test]
    fn a_short_answer_keeps_what_fits_and_is_none_when_nothing_does() {
        let keys = Keys::of("p");
        let through = |logins: &Logins| seal_short_answer(&keys, [1; 8], logins).and_then(|answer| open_short_answer(&answer, &keys, [1; 8]));
        // two logins of two guests: the first alone
        let mut other = guest("95.163.34.150");
        other.username = "1798300000:6543210987654321".into();
        assert_eq!(through(&group_of(vec![guest("95.163.34.156"), other])).unwrap(), group_of(vec![guest("95.163.34.156")]));
        // one host's two relays are one place, each with its transport
        let mut one = guest("95.163.34.156");
        one.kind = String::new();
        one.urls = vec!["turn:95.163.34.156:19302?transport=udp".into(), "turn:95.163.34.156:443?transport=tcp".into()];
        assert_eq!(through(&group_of(vec![one.clone()])).unwrap(), group_of(vec![one.clone()]));
        // what is no IPv4 `turn:` relay is left out, and a login with no other is not answered
        let mut mixed = one.clone();
        mixed.urls = vec!["turns:95.163.34.156:443".into(), "turn:relay.example:3478".into(), "turn:[2001:db8::1]:3478".into(), "turn:1.2.3.4:1?transport=sctp".into()];
        assert!(through(&group_of(vec![mixed.clone()])).is_none());
        mixed.urls.push("turn:1.2.3.4:3478".into());
        assert_eq!(through(&group_of(vec![mixed])).unwrap().groups[0][0].urls, vec!["turn:1.2.3.4:3478".to_owned()]);
        // the longest that fits is one text of 200 characters; one more does not go
        let mut long = guest("95.163.34.156");
        long.credential = "c".repeat(SHORT_ANSWER_MAX - NONCE_LEN - TAG_LEN - 9 - 7 - 2 - long.username.len());
        assert_eq!(seal_short_answer(&keys, [1; 8], &group_of(vec![long.clone()])).unwrap().len(), SHORT_ANSWER_MAX);
        assert_eq!(through(&group_of(vec![long.clone()])).unwrap(), group_of(vec![long.clone()]));
        long.credential.push('c');
        assert!(seal_short_answer(&keys, [1; 8], &group_of(vec![long])).is_none());
        assert!(through(&group_of(Vec::new())).is_none(), "no login at all");
        for refused in SHORT_REFUSALS {
            let logins = Logins { version: VERSION, refused: refused.into(), ..Default::default() };
            assert_eq!(through(&logins).unwrap(), logins);
        }
        assert!(through(&Logins { version: VERSION, refused: "later".into(), ..Default::default() }).is_none());
    }

    #[test]
    fn a_packed_answer_cut_or_changed_never_panics() {
        let packed = pack(&group_of(vec![guest("95.163.34.156"), guest("95.163.34.150")])).unwrap();
        for len in 0..packed.len() {
            assert!(unpack(&packed[..len]).is_none(), "cut to {len}");
        }
        for at in 0..packed.len() {
            for value in 0..=255u8 {
                let mut changed = packed.clone();
                changed[at] = value;
                let _ = unpack(&changed);
            }
        }
        let mut longer = packed;
        longer.push(0);
        assert!(unpack(&longer).is_none());
    }

    #[test]
    fn a_request_opens_only_under_its_password_and_within_its_window() {
        let keys = Keys::of("pass-1");
        let packet = request(&keys, [9; 8], 1_000_000, 30, Some(0xabc)).unwrap();
        assert!((REQUEST_MIN..=REQUEST_MAX).contains(&packet.len()));
        assert!(may_be_request(&packet));
        let opened = open_request(&packet, &keys.request, 1_000_100).unwrap();
        assert_eq!(opened, Request { ask: [9; 8], at: 1_000_000, streams: 30, device: Some(0xabc) });
        assert!(open_request(&packet, &RequestKey::of("pass-2"), 1_000_100).is_none(), "another password's key");
        assert!(open_request(&packet, &keys.request, 1_000_000 + REQUEST_WINDOW_SECS + 1).is_none(), "a replay after the window");
        assert!(open_request(&packet, &keys.request, 1_000_000 - REQUEST_WINDOW_SECS - 1).is_none(), "one from the future");
        for at in [0, 12, 30, 45, 61] {
            let mut forged = packet.clone();
            forged[at] ^= 1; // the nonce, the sealed body or its tag changed
            assert!(open_request(&forged, &keys.request, 1_000_100).is_none(), "byte {at} changed");
        }
        // its length is sealed: cut or grown, it does not open
        let mut cut = packet.clone();
        cut.pop();
        let mut grown = packet.clone();
        grown.push(0);
        assert!(open_request(&cut, &keys.request, 1_000_100).is_none() && open_request(&grown, &keys.request, 1_000_100).is_none());
        assert!(!may_be_request(&packet[..REQUEST_MIN - 1]) && !may_be_request(&[packet.clone(), vec![0; REQUEST_MAX]].concat()));
        let none = request(&keys, [1; 8], 5, 10, None).unwrap();
        assert_eq!(open_request(&none, &keys.request, 5).unwrap().device, None);
    }

    #[test]
    fn requests_carry_no_fixed_byte_and_vary_in_length_and_never_open_as_dtls() {
        let keys = Keys::of("pass-1");
        // the resends of one ask — the same password, ask, time, streams and device every time: what a DPI rule could key
        // on would repeat here, and no two resends are alike (the review's F2)
        let samples: Vec<Vec<u8>> = (0..64).map(|_| request(&keys, [9; 8], 1_000_000, 30, Some(0xabc)).unwrap()).collect();
        let (fixed, lengths) = shape(&samples);
        assert_eq!(fixed, None, "a byte the same in all 64");
        assert!(lengths >= 32, "64 requests in {lengths} lengths");
        assert!(samples.iter().all(|sample| !crate::dtls::is_dtls_packet(sample)), "the server's dataplane would read one as DTLS");
        assert!(samples.iter().all(|sample| !crate::dtls::is_srtp_packet(sample)), "the server's dataplane would read one as the tunnel's RTP");
        assert!(samples.iter().all(|sample| may_be_request(sample)));
        assert!(samples.iter().all(|sample| open_request(sample, &keys.request, 1_000_000).is_some()));
    }

    #[test]
    fn trying_each_password_finds_the_one_that_sealed_a_request_and_no_other() {
        let keys: Vec<RequestKey> = (0..1000).map(|n| RequestKey::of(&format!("pass-{n}"))).collect();
        let packet = request(&Keys::of("pass-737"), [1; 8], 77, 10, None).unwrap();
        let opened: Vec<usize> = (0..keys.len()).filter(|&n| open_request(&packet, &keys[n], 77).is_some()).collect();
        assert_eq!(opened, vec![737]);
        let stranger = request(&Keys::of("not on this server"), [1; 8], 77, 10, None).unwrap();
        assert!(keys.iter().all(|key| open_request(&stranger, key, 77).is_none()));
    }

    #[test]
    fn an_answer_opens_from_its_parts_in_any_order_and_only_for_its_ask() {
        let keys = Keys::of("pass-1");
        let sent = logins(7);
        let parts = seal_answer(&keys, [3; 8], &sent);
        assert!(parts.len() > 1, "seven groups take more than one datagram");
        assert!(parts.iter().all(|part| (PART_MIN..=REQUEST_MIN).contains(&part.len())), "no part longer than the shortest request");
        let mut answer = AnswerParts::to([3; 8]);
        let mut got = None;
        for part in parts.iter().rev() {
            got = answer.take(part, &keys).or(got);
        }
        assert_eq!(got.as_ref(), Some(&sent));
        let mut other = AnswerParts::to([4; 8]);
        assert!(parts.iter().all(|part| other.take(part, &keys).is_none()), "another ask's answer");
        let mut wrong = AnswerParts::to([3; 8]);
        assert!(parts.iter().all(|part| wrong.take(part, &Keys::of("pass-2")).is_none()), "another password");
        // a part of another answer to the same ask, of another count (the answer to another resend, after a server's
        // restart), starts the collection over on it
        let again = seal_answer(&keys, [3; 8], &logins(30));
        assert!(again.len() > parts.len(), "{} parts after {}", again.len(), parts.len());
        let mut mixed = AnswerParts::to([3; 8]);
        assert!(mixed.take(&parts[0], &keys).is_none());
        let last = again.iter().map(|part| mixed.take(part, &keys)).last().unwrap();
        assert_eq!(last, Some(logins(30)));
        // too many groups for the parts an answer may have: none
        assert!(seal_answer(&keys, [3; 8], &logins(60)).is_empty());
    }

    #[test]
    fn answer_parts_carry_no_fixed_byte_and_vary_in_length() {
        let keys = Keys::of("pass-1");
        // the same logins to the same ask every time: the server's answers to the resends of one ask
        let samples: Vec<Vec<u8>> = (0..64).flat_map(|_| seal_answer(&keys, [3; 8], &logins(1))).collect();
        assert_eq!(samples.len(), 64, "one group, one part");
        let (fixed, lengths) = shape(&samples);
        assert_eq!(fixed, None, "a byte the same in all 64");
        assert!(lengths >= 32, "64 parts in {lengths} lengths");
        let refusal = Logins { version: VERSION, refused: refusal::BUSY.into(), ..Default::default() };
        let small: Vec<Vec<u8>> = (0..64).flat_map(|_| seal_answer(&keys, [3; 8], &refusal)).collect();
        assert!(small.iter().all(|part| (PART_MIN..=REQUEST_MIN).contains(&part.len())), "a refusal is as long as any part");
        assert!(shape(&small).1 >= 32);
    }

    #[test]
    fn a_refusal_is_an_answer_too_and_usable_keeps_what_has_not_ended() {
        let keys = Keys::of("p");
        let refusal = Logins { version: VERSION, refused: refusal::NO_ACCOUNT.into(), ..Default::default() };
        let parts = seal_answer(&keys, [1; 8], &refusal);
        assert_eq!(AnswerParts::to([1; 8]).take(&parts[0], &keys), Some(refusal));
        let mut mixed = logins(2);
        mixed.groups[0][0].until = 5;
        mixed.groups[1][0].until = 5;
        mixed.groups[1][1].until = 5;
        let left = usable(&mixed, 6);
        assert_eq!(left.len(), 1);
        assert_eq!(left[0].len(), 1);
    }

    /// The server's cost of a datagram no password made: every password's key tried. `cargo test --release -- --ignored
    /// --nocapture what_a_stray_datagram_costs` (card p3-direct-request-disguise's measure).
    #[test]
    #[ignore]
    fn what_a_stray_datagram_costs() {
        for count in [10usize, 100, 1000] {
            let keys: Vec<RequestKey> = (0..count).map(|n| RequestKey::of(&format!("pass-{n}"))).collect();
            let stray = request(&Keys::of("not on this server"), [1; 8], 77, 10, None).unwrap();
            let rounds = (200_000 / count).max(20);
            let started = std::time::Instant::now();
            let mut opened = 0;
            for _ in 0..rounds {
                opened += keys.iter().filter(|key| open_request(std::hint::black_box(&stray), key, 77).is_some()).count();
            }
            let each = started.elapsed() / rounds as u32;
            assert_eq!(opened, 0);
            println!("passwords {count:>5}: a stray datagram {each:?} ({:.0} ns a key)", each.as_nanos() as f64 / count as f64);
        }
    }

    /// Card p3-ice-in-channel: a login says whose call it is of ("k"), read back as its streams' look; a login without it
    /// (every server before) is VK's, and a login with it reads in an older client as before (the field is unknown there).
    #[test]
    fn a_login_carries_its_call_service_and_an_old_one_reads_as_vk() {
        let mut dion = login("d", 100);
        dion.kind = KIND_DION.to_owned();
        let json = serde_json::to_string(&dion).unwrap();
        assert!(json.contains("\"k\":\"d\""));
        let back: Login = serde_json::from_str(&json).unwrap();
        assert_eq!(look_of(&back), crate::ice::Look::Dion);
        let teams = Login { kind: KIND_TEAMS.to_owned(), ..login("t", 100) };
        assert_eq!(look_of(&teams), crate::ice::Look::Teams);
        let old: Login = serde_json::from_str(r#"{"u":"u","p":"c","a":["turn:1.2.3.4:3478"],"e":5}"#).unwrap();
        assert_eq!(look_of(&old), crate::ice::Look::Vk);
        assert!(!serde_json::to_string(&old).unwrap().contains("\"k\""), "a VK login says nothing new");
    }
}

