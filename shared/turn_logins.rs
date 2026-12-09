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
/// A request's body: when (8), the streams (2), the device (16).
const BODY_LEN: usize = 8 + 2 + 16;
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

/// A request as the server reads it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Request {
    pub nonce: [u8; 12],
    pub at: u64,
    pub streams: u16,
    /// The B6 device (`dev=` in GETCONF); None for a client that sends none.
    pub device: Option<u128>,
}

/// Whether a datagram may be a request: its length is in the band — the dataplane's check before it tries any key.
pub fn may_be_request(packet: &[u8]) -> bool {
    (REQUEST_MIN..=REQUEST_MAX).contains(&packet.len())
}

/// The request's length is sealed with it: one cut or grown on the way does not open.
fn request_aad(len: usize) -> [u8; 2] {
    (len as u16).to_be_bytes()
}

/// A request of `streams` streams for `device`, made at `at` (unix s): its nonce (its answer is sealed to it) and the
/// datagram — the nonce, the sealed body, then random bytes to a length drawn from the band. The datagram opens with the
/// nonce, so the nonce's first byte is never one the server reads as DTLS (20..=63): its dataplane hands such a datagram
/// to its DTLS handshakes before anything else. None only when the system gives no random bytes.
pub fn request(keys: &Keys, at: u64, streams: u16, device: Option<u128>) -> Option<([u8; 12], Vec<u8>)> {
    let mut nonce = [0u8; NONCE_LEN];
    loop {
        fill(&mut nonce)?;
        if !crate::dtls::is_dtls_packet(&nonce) {
            break;
        }
    }
    let len = drawn(REQUEST_MIN, REQUEST_MAX)?;
    let mut body = Vec::with_capacity(SEALED_BODY);
    body.extend_from_slice(&at.to_be_bytes());
    body.extend_from_slice(&streams.to_be_bytes());
    body.extend_from_slice(&device.unwrap_or(0).to_be_bytes());
    keys.request
        .0
        .seal_in_place_append_tag(Nonce::assume_unique_for_key(nonce), Aad::from(request_aad(len)), &mut body)
        .ok()?;
    let mut packet = Vec::with_capacity(len);
    packet.extend_from_slice(&nonce);
    packet.extend_from_slice(&body);
    let sealed_end = packet.len();
    packet.resize(len, 0);
    fill(&mut packet[sealed_end..])?;
    Some((nonce, packet))
}

/// The request in `packet` if `key`'s password sealed it and it was made within [`REQUEST_WINDOW_SECS`] of `now`; None
/// for anything else, at the cost of one AES-GCM open of 42 bytes. The random bytes after the sealed body are not read.
pub fn open_request(packet: &[u8], key: &RequestKey, now: u64) -> Option<Request> {
    if !may_be_request(packet) {
        return None;
    }
    let nonce: [u8; NONCE_LEN] = packet[..NONCE_LEN].try_into().ok()?;
    let mut sealed = [0u8; SEALED_BODY];
    sealed.copy_from_slice(&packet[NONCE_LEN..NONCE_LEN + SEALED_BODY]);
    let body = key
        .0
        .open_in_place(Nonce::assume_unique_for_key(nonce), Aad::from(request_aad(packet.len())), &mut sealed)
        .ok()?;
    let at = u64::from_be_bytes(body[0..8].try_into().ok()?);
    if at.abs_diff(now) > REQUEST_WINDOW_SECS {
        return None;
    }
    let streams = u16::from_be_bytes(body[8..10].try_into().ok()?);
    let device = u128::from_be_bytes(body[10..26].try_into().ok()?);
    Some(Request { nonce, at, streams, device: (device != 0).then_some(device) })
}

/// The answer to the request `request_nonce`: `logins` in as few parts as hold them, each part sealed on its own under a
/// fresh nonce (the answer's id, its place and the count inside) and of a length drawn from the part band. Empty when
/// it would need more than [`MAX_PARTS`], or the system gives no random bytes.
pub fn seal_answer(keys: &Keys, request_nonce: [u8; 12], logins: &Logins) -> Vec<Vec<u8>> {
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
            .seal_in_place_append_tag(Nonce::assume_unique_for_key(nonce), Aad::from(&request_nonce[..]), &mut sealed)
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

/// A client's collector of one answer: the datagrams of the answer to its request, in any order; the logins once every
/// part has come and they open. A datagram its key does not open (another request's, another password's, anything) is
/// ignored; a part of another answer to the same request starts the collection over on that answer.
pub struct AnswerParts {
    request_nonce: [u8; 12],
    answer: Option<[u8; 8]>,
    parts: Vec<Option<Vec<u8>>>,
}

impl AnswerParts {
    pub fn to(request_nonce: [u8; 12]) -> Self {
        Self { request_nonce, answer: None, parts: Vec::new() }
    }

    pub fn take(&mut self, packet: &[u8], keys: &Keys) -> Option<Logins> {
        if packet.len() < PART_ROOM {
            return None;
        }
        let nonce: [u8; NONCE_LEN] = packet[..NONCE_LEN].try_into().ok()?;
        let mut sealed = packet[NONCE_LEN..].to_vec();
        let plain = keys
            .answer
            .open_in_place(Nonce::assume_unique_for_key(nonce), Aad::from(&self.request_nonce[..]), &mut sealed)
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

    /// Whether every datagram of `samples` has the same byte at some place (within the shortest), and how many lengths
    /// they come in.
    fn shape(samples: &[Vec<u8>]) -> (Option<usize>, usize) {
        let shortest = samples.iter().map(Vec::len).min().unwrap();
        let fixed = (0..shortest).find(|&at| samples.iter().all(|sample| sample[at] == samples[0][at]));
        let lengths: std::collections::HashSet<usize> = samples.iter().map(Vec::len).collect();
        (fixed, lengths.len())
    }

    #[test]
    fn a_request_opens_only_under_its_password_and_within_its_window() {
        let keys = Keys::of("pass-1");
        let (nonce, packet) = request(&keys, 1_000_000, 30, Some(0xabc)).unwrap();
        assert!((REQUEST_MIN..=REQUEST_MAX).contains(&packet.len()));
        assert!(may_be_request(&packet));
        let opened = open_request(&packet, &keys.request, 1_000_100).unwrap();
        assert_eq!(opened, Request { nonce, at: 1_000_000, streams: 30, device: Some(0xabc) });
        assert!(open_request(&packet, &RequestKey::of("pass-2"), 1_000_100).is_none(), "another password's key");
        assert!(open_request(&packet, &keys.request, 1_000_000 + REQUEST_WINDOW_SECS + 1).is_none(), "a replay after the window");
        assert!(open_request(&packet, &keys.request, 1_000_000 - REQUEST_WINDOW_SECS - 1).is_none(), "one from the future");
        for at in [0, 12, 20, 37, 53] {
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
        let (_, none) = request(&keys, 5, 10, None).unwrap();
        assert_eq!(open_request(&none, &keys.request, 5).unwrap().device, None);
    }

    #[test]
    fn requests_carry_no_fixed_byte_and_vary_in_length_and_never_open_as_dtls() {
        let keys = Keys::of("pass-1");
        // the same password, time, streams and device every time: what a DPI rule could key on would repeat here
        let samples: Vec<Vec<u8>> = (0..64).map(|_| request(&keys, 1_000_000, 30, Some(0xabc)).unwrap().1).collect();
        let (fixed, lengths) = shape(&samples);
        assert_eq!(fixed, None, "a byte the same in all 64");
        assert!(lengths >= 32, "64 requests in {lengths} lengths");
        assert!(samples.iter().all(|sample| !crate::dtls::is_dtls_packet(sample)), "the server's dataplane would read one as DTLS");
        assert!(samples.iter().all(|sample| open_request(sample, &keys.request, 1_000_000).is_some()));
    }

    #[test]
    fn trying_each_password_finds_the_one_that_sealed_a_request_and_no_other() {
        let keys: Vec<RequestKey> = (0..1000).map(|n| RequestKey::of(&format!("pass-{n}"))).collect();
        let (_, packet) = request(&Keys::of("pass-737"), 77, 10, None).unwrap();
        let opened: Vec<usize> = (0..keys.len()).filter(|&n| open_request(&packet, &keys[n], 77).is_some()).collect();
        assert_eq!(opened, vec![737]);
        let (_, stranger) = request(&Keys::of("not on this server"), 77, 10, None).unwrap();
        assert!(keys.iter().all(|key| open_request(&stranger, key, 77).is_none()));
    }

    #[test]
    fn an_answer_opens_from_its_parts_in_any_order_and_only_for_its_request() {
        let keys = Keys::of("pass-1");
        let sent = logins(7);
        let parts = seal_answer(&keys, [3; 12], &sent);
        assert!(parts.len() > 1, "seven groups take more than one datagram");
        assert!(parts.iter().all(|part| (PART_MIN..=PART_MAX).contains(&part.len())), "no part longer than the shortest request");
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
        // a part of another answer to the same request starts the collection over on it
        let again = seal_answer(&keys, [3; 12], &logins(9));
        assert!(again.len() > 1);
        let mut mixed = AnswerParts::to([3; 12]);
        assert!(mixed.take(&parts[0], &keys).is_none());
        let last = again.iter().map(|part| mixed.take(part, &keys)).last().unwrap();
        assert_eq!(last, Some(logins(9)));
        // too many groups for the parts an answer may have: none
        assert!(seal_answer(&keys, [3; 12], &logins(60)).is_empty());
    }

    #[test]
    fn answer_parts_carry_no_fixed_byte_and_vary_in_length() {
        let keys = Keys::of("pass-1");
        // the same logins to the same request every time
        let samples: Vec<Vec<u8>> = (0..64).flat_map(|_| seal_answer(&keys, [3; 12], &logins(1))).collect();
        assert_eq!(samples.len(), 64, "one group, one part");
        let (fixed, lengths) = shape(&samples);
        assert_eq!(fixed, None, "a byte the same in all 64");
        assert!(lengths >= 32, "64 parts in {lengths} lengths");
        let refusal = Logins { version: VERSION, refused: refusal::BUSY.into(), ..Default::default() };
        let small: Vec<Vec<u8>> = (0..64).flat_map(|_| seal_answer(&keys, [3; 12], &refusal)).collect();
        assert!(small.iter().all(|part| (PART_MIN..=PART_MAX).contains(&part.len())), "a refusal is as long as any part");
        assert!(shape(&small).1 >= 32);
    }

    #[test]
    fn a_refusal_is_an_answer_too_and_usable_keeps_what_has_not_ended() {
        let keys = Keys::of("p");
        let refusal = Logins { version: VERSION, refused: refusal::NO_ACCOUNT.into(), ..Default::default() };
        let parts = seal_answer(&keys, [1; 12], &refusal);
        assert_eq!(AnswerParts::to([1; 12]).take(&parts[0], &keys), Some(refusal));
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
            let (_, stray) = request(&Keys::of("not on this server"), 77, 10, None).unwrap();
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
}
