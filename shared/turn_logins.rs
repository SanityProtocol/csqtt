//! «С сервера» (plan VK-ACCOUNT-ENTRY §4c, card p3-vk-server-calls): the TURN logins the server makes under its VK
//! account and hands to a client, and the one request that reaches the server without a tunnel. Shared by the server
//! and the core, so both read one format.
//!
//! A client's first logins cannot come through the tunnel: the tunnel rides VK's relay, which needs a login. So they
//! come straight from the tunnel's own UDP port (the operator, 2026-12-04, Q30: «why don't we send via the tunnel
//! port?»): one padded request, authenticated with a key from the connection password, and an answer sealed with
//! another key from it. To anyone without the password the port stays as silent as it is to any stray packet. Once the
//! tunnel runs, fresh logins come through it (`TURNLOGINS`, chunked as `HASHES`), and the app keeps the last ones, so a
//! start within their life needs nothing but VK's relays.
#![allow(dead_code)]

use aws_lc_rs::aead::{AES_256_GCM, Aad, LessSafeKey, Nonce, UnboundKey};
use hkdf::Hkdf;
use hmac::digest::KeyInit;
use hmac::{Hmac, Mac};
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

pub const VERSION: u32 = 1;
pub const REQUEST_MAGIC: &[u8; 14] = b"\xffCSQTT_TURN_Q1";
pub const ANSWER_MAGIC: &[u8; 14] = b"\xffCSQTT_TURN_A1";
/// A request is padded to this, so that an answer (at most [`MAX_PARTS`] datagrams of at most [`PART_MAX`] bytes, and
/// only ever to a password's holder) is never much more than what asked for it.
pub const REQUEST_LEN: usize = 1100;
pub const PART_MAX: usize = 1000;
pub const MAX_PARTS: usize = 8;
/// A request older or newer than this is not answered (a replay of a captured one).
pub const REQUEST_WINDOW_SECS: u64 = 600;
const HEADER_LEN: usize = 14 + 12 + 32 + 8 + 2 + 16;
const TAG_LEN: usize = 16;
const ANSWER_HEAD: usize = 14 + 12 + 12 + 1 + 1;

/// The three keys a password gives: its id (what a request names it by), the request's MAC key and the answer's key.
pub struct Keys {
    pub id: [u8; 32],
    mac: [u8; 32],
    seal: [u8; 32],
}

impl Keys {
    pub fn of(password: &str) -> Self {
        let hk = Hkdf::<Sha256>::new(Some(b"csqtt turn logins v1"), password.as_bytes());
        let mut keys = Self { id: [0; 32], mac: [0; 32], seal: [0; 32] };
        let _ = hk.expand(b"id", &mut keys.id);
        let _ = hk.expand(b"mac", &mut keys.mac);
        let _ = hk.expand(b"seal", &mut keys.seal);
        keys
    }

    fn tag(&self, data: &[u8]) -> [u8; TAG_LEN] {
        let mut mac = <Hmac<Sha256> as KeyInit>::new_from_slice(&self.mac).expect("hmac takes any key length");
        mac.update(data);
        let full = mac.finalize().into_bytes();
        let mut tag = [0u8; TAG_LEN];
        tag.copy_from_slice(&full[..TAG_LEN]);
        tag
    }

    fn sealing_key(&self) -> LessSafeKey {
        LessSafeKey::new(UnboundKey::new(&AES_256_GCM, &self.seal).expect("a 32-byte AES-256 key"))
    }
}

/// A request as the server reads it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Request {
    pub nonce: [u8; 12],
    pub at: u64,
    pub streams: u16,
    /// The B6 device (`dev=` in GETCONF); None for a client that sends none.
    pub device: Option<u128>,
}

/// Whether a datagram is a logins request at all — the dataplane's check, before anything is looked up.
pub fn is_request(packet: &[u8]) -> bool {
    packet.len() == REQUEST_LEN && packet.starts_with(REQUEST_MAGIC)
}

/// The password id a request names (only the shape is checked; [`open_request`] checks the rest).
pub fn request_id(packet: &[u8]) -> Option<[u8; 32]> {
    if !is_request(packet) {
        return None;
    }
    packet[26..58].try_into().ok()
}

/// A request of `streams` streams for `device`, at `at` (unix s), under a fresh random `nonce`.
pub fn request(keys: &Keys, nonce: [u8; 12], at: u64, streams: u16, device: Option<u128>) -> Vec<u8> {
    let mut packet = Vec::with_capacity(REQUEST_LEN);
    packet.extend_from_slice(REQUEST_MAGIC);
    packet.extend_from_slice(&nonce);
    packet.extend_from_slice(&keys.id);
    packet.extend_from_slice(&at.to_be_bytes());
    packet.extend_from_slice(&streams.to_be_bytes());
    packet.extend_from_slice(&device.unwrap_or(0).to_be_bytes());
    let tag = keys.tag(&packet);
    packet.extend_from_slice(&tag);
    packet.resize(REQUEST_LEN, 0);
    packet
}

/// The request in `packet` if `keys` made it (its MAC holds) and it is within [`REQUEST_WINDOW_SECS`] of `now`.
pub fn open_request(packet: &[u8], keys: &Keys, now: u64) -> Option<Request> {
    if !is_request(packet) || packet[26..58] != keys.id {
        return None;
    }
    let tag = keys.tag(&packet[..HEADER_LEN]);
    if !bool::from(subtle_eq(&tag, &packet[HEADER_LEN..HEADER_LEN + TAG_LEN])) {
        return None;
    }
    let at = u64::from_be_bytes(packet[58..66].try_into().ok()?);
    if at.abs_diff(now) > REQUEST_WINDOW_SECS {
        return None;
    }
    let streams = u16::from_be_bytes(packet[66..68].try_into().ok()?);
    let device = u128::from_be_bytes(packet[68..84].try_into().ok()?);
    Some(Request {
        nonce: packet[14..26].try_into().ok()?,
        at,
        streams,
        device: (device != 0).then_some(device),
    })
}

fn subtle_eq(a: &[u8], b: &[u8]) -> bool {
    a.len() == b.len() && a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

/// The answer to the request `request_nonce`: `logins` sealed under a fresh `answer_nonce`, in datagrams of at most
/// [`PART_MAX`] sealed bytes. Empty when it would need more than [`MAX_PARTS`].
pub fn seal_answer(keys: &Keys, request_nonce: [u8; 12], answer_nonce: [u8; 12], logins: &Logins) -> Vec<Vec<u8>> {
    let Ok(mut sealed) = serde_json::to_vec(logins) else {
        return Vec::new();
    };
    let aad = answer_aad(&request_nonce);
    if keys
        .sealing_key()
        .seal_in_place_append_tag(Nonce::assume_unique_for_key(answer_nonce), Aad::from(&aad[..]), &mut sealed)
        .is_err()
    {
        return Vec::new();
    }
    let parts = sealed.len().div_ceil(PART_MAX);
    if parts == 0 || parts > MAX_PARTS {
        return Vec::new();
    }
    sealed
        .chunks(PART_MAX)
        .enumerate()
        .map(|(index, chunk)| {
            let mut packet = Vec::with_capacity(ANSWER_HEAD + chunk.len());
            packet.extend_from_slice(ANSWER_MAGIC);
            packet.extend_from_slice(&request_nonce);
            packet.extend_from_slice(&answer_nonce);
            packet.push(index as u8);
            packet.push(parts as u8);
            packet.extend_from_slice(chunk);
            packet
        })
        .collect()
}

fn answer_aad(request_nonce: &[u8; 12]) -> Vec<u8> {
    let mut aad = ANSWER_MAGIC.to_vec();
    aad.extend_from_slice(request_nonce);
    aad
}

/// A client's collector of one answer: the datagrams of the answer to its request, in any order; the logins once every
/// part has come and they open. A datagram of another request, or of another answer to it, is ignored.
pub struct AnswerParts {
    request_nonce: [u8; 12],
    answer_nonce: Option<[u8; 12]>,
    parts: Vec<Option<Vec<u8>>>,
}

impl AnswerParts {
    pub fn to(request_nonce: [u8; 12]) -> Self {
        Self { request_nonce, answer_nonce: None, parts: Vec::new() }
    }

    pub fn take(&mut self, packet: &[u8], keys: &Keys) -> Option<Logins> {
        if packet.len() <= ANSWER_HEAD || !packet.starts_with(ANSWER_MAGIC) || packet[14..26] != self.request_nonce {
            return None;
        }
        let answer_nonce: [u8; 12] = packet[26..38].try_into().ok()?;
        let (index, total) = (packet[38] as usize, packet[39] as usize);
        if total == 0 || total > MAX_PARTS || index >= total {
            return None;
        }
        if self.answer_nonce != Some(answer_nonce) {
            // the first part of an answer, or one of a newer answer to the same request: start over on it
            self.answer_nonce = Some(answer_nonce);
            self.parts = vec![None; total];
        }
        if self.parts.len() != total {
            return None;
        }
        self.parts[index] = Some(packet[ANSWER_HEAD..].to_vec());
        if self.parts.iter().any(Option::is_none) {
            return None;
        }
        let mut sealed: Vec<u8> = self.parts.iter().flatten().flatten().copied().collect();
        let aad = answer_aad(&self.request_nonce);
        let opened = keys
            .sealing_key()
            .open_in_place(Nonce::assume_unique_for_key(answer_nonce), Aad::from(&aad[..]), &mut sealed)
            .ok()?;
        let logins: Logins = serde_json::from_slice(opened).ok()?;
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
        Login { username: name.into(), credential: "c".into(), urls: vec!["turn:1.2.3.4:3478?transport=udp".into()], until }
    }

    fn logins(groups: usize) -> Logins {
        Logins {
            version: VERSION,
            groups: (0..groups).map(|g| vec![login(&format!("{g}a-1764889911:abcdefghijklmnopqrstuvwxyz0123456789"), 9), login(&format!("{g}b"), 9)]).collect(),
            streams: (groups * 10) as u32,
            refused: String::new(),
        }
    }

    #[test]
    fn a_request_opens_only_under_its_password_and_within_its_window() {
        let keys = Keys::of("pass-1");
        let packet = request(&keys, [7; 12], 1_000_000, 30, Some(0xabc));
        assert_eq!(packet.len(), REQUEST_LEN, "padded: an answer is never much more than its request");
        assert!(is_request(&packet));
        assert_eq!(request_id(&packet), Some(keys.id));
        let opened = open_request(&packet, &keys, 1_000_100).unwrap();
        assert_eq!(opened, Request { nonce: [7; 12], at: 1_000_000, streams: 30, device: Some(0xabc) });
        assert!(open_request(&packet, &Keys::of("pass-2"), 1_000_100).is_none(), "another password's key");
        assert!(open_request(&packet, &keys, 1_000_000 + REQUEST_WINDOW_SECS + 1).is_none(), "a replay after the window");
        let mut forged = packet.clone();
        forged[66] ^= 1; // the streams changed under the same tag
        assert!(open_request(&forged, &keys, 1_000_100).is_none());
        assert!(!is_request(&packet[..REQUEST_LEN - 1]));
        assert_eq!(open_request(&request(&keys, [1; 12], 5, 10, None), &keys, 5).unwrap().device, None);
    }

    #[test]
    fn an_answer_opens_from_its_parts_in_any_order_and_only_for_its_request() {
        let keys = Keys::of("pass-1");
        let sent = logins(7);
        let parts = seal_answer(&keys, [3; 12], [9; 12], &sent);
        assert!(parts.len() > 1, "seven groups take more than one datagram");
        assert!(parts.iter().all(|part| part.len() <= ANSWER_HEAD + PART_MAX));
        let mut answer = AnswerParts::to([3; 12]);
        let mut got = None;
        for part in parts.iter().rev() {
            got = answer.take(part, &keys).or(got);
        }
        assert_eq!(got.as_ref(), Some(&sent));
        let mut other = AnswerParts::to([4; 12]);
        assert!(parts.iter().all(|part| other.take(part, &keys).is_none()), "another request's answer");
        let mut wrong = AnswerParts::to([3; 12]);
        assert!(parts.iter().all(|part| wrong.take(part, &Keys::of("pass-2")).is_none()), "another password");
    }

    #[test]
    fn a_refusal_is_an_answer_too_and_usable_keeps_what_has_not_ended() {
        let keys = Keys::of("p");
        let refusal = Logins { version: VERSION, refused: refusal::NO_ACCOUNT.into(), ..Default::default() };
        let parts = seal_answer(&keys, [1; 12], [2; 12], &refusal);
        assert_eq!(AnswerParts::to([1; 12]).take(&parts[0], &keys), Some(refusal));
        let mut mixed = logins(2);
        mixed.groups[0][0].until = 5;
        mixed.groups[1][0].until = 5;
        mixed.groups[1][1].until = 5;
        let left = usable(&mixed, 6);
        assert_eq!(left.len(), 1);
        assert_eq!(left[0].len(), 1);
    }
}
