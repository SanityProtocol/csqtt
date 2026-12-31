//! «С сервера» through one DNS question (card p3-dns-question): on a network that lets nothing through but its own DNS the
//! direct request ([`crate::turn_logins`]) never arrives. The phone then asks the network's DNS for a name that carries the
//! same sealed request, the question reaches port 53 of the server's machine, and one TXT record brings one login back.
//!
//! The name lies below a zone. The automatic one is sslip.io's, made from the server's address: it hands every name below
//! `_acme-challenge.<address>.sslip.io` on to that address, so nothing is registered and links given out long ago work.
//! Whatever makes or reads a name here takes the zone as a value: a zone of the owner's own is one more value, not one
//! more kind of name.
#![allow(dead_code)]

use crate::turn_logins::SHORT_LEN;
use std::net::Ipv4Addr;

/// The characters of a request in a name: 62 bytes are 496 bits, 5 a character.
const TEXT_LEN: usize = (SHORT_LEN * 8).div_ceil(5);
const LABEL_MAX: usize = 63;
const NAME_MAX: usize = 253;
const ALPHABET: &[u8; 32] = b"abcdefghijklmnopqrstuvwxyz234567";

pub const TYPE_TXT: u16 = 16;
const TYPE_SOA: u16 = 6;
const CLASS_IN: u16 = 1;
const HEAD: usize = 12;
/// The longest answer: what every resolver takes over UDP without asking for more.
pub const MESSAGE_MAX: usize = 512;
/// What a name gets that brings no answer: its login is still being made, or no server here knows its password. One text
/// for both, so a stranger learns nothing. A record and not silence or an empty answer: several public resolvers ask an
/// empty one twice.
pub const NOTHING: &str = "-";

/// The zone that needs nobody's registration.
pub fn automatic_zone(address: Ipv4Addr) -> String {
    let [a, b, c, d] = address.octets();
    format!("_acme-challenge.{a}-{b}-{c}-{d}.sslip.io")
}

/// The name that carries `request` below `zone`: its characters in two labels, cut at a random place. None when the zone
/// is too long for it, or the system gives no random bytes.
pub fn name_of(request: &[u8; SHORT_LEN], zone: &str) -> Option<String> {
    let mut text = String::with_capacity(TEXT_LEN);
    let (mut held, mut bits) = (0u32, 0u32);
    for byte in request {
        held = held << 8 | u32::from(*byte);
        bits += 8;
        while bits >= 5 {
            bits -= 5;
            text.push(ALPHABET[(held >> bits & 31) as usize] as char);
        }
    }
    text.push(ALPHABET[(held << (5 - bits) & 31) as usize] as char);
    let mut random = [0u8; 1];
    aws_lc_rs::rand::fill(&mut random).ok()?;
    let least = TEXT_LEN - LABEL_MAX;
    let cut = least + random[0] as usize % (LABEL_MAX - least + 1);
    let name = format!("{}.{}.{zone}", &text[..cut], &text[cut..]);
    (name.len() <= NAME_MAX).then_some(name)
}

/// What a name asked for is to the server.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Asked {
    /// It carries a request.
    Request([u8; SHORT_LEN]),
    /// The zone itself or a name below it that carries none: some resolvers ask for shorter names first, and silence there
    /// would keep them from asking the whole one.
    Below,
    /// Nothing of ours.
    Foreign,
}

/// Reads `name` against the zones of this server. Letter case means nothing: resolvers change it.
pub fn asked(name: &str, zones: &[String]) -> Asked {
    let name = name.to_ascii_lowercase();
    for zone in zones {
        let Some(head) = name.strip_suffix(&zone.to_ascii_lowercase()) else { continue };
        if head.is_empty() {
            return Asked::Below;
        }
        // a longer last label that only ends alike is another zone
        let Some(head) = head.strip_suffix('.') else { continue };
        return request_in(head).map_or(Asked::Below, Asked::Request);
    }
    Asked::Foreign
}

fn request_in(head: &str) -> Option<[u8; SHORT_LEN]> {
    let (first, second) = head.split_once('.')?;
    if first.len() + second.len() != TEXT_LEN {
        return None;
    }
    let mut request = [0u8; SHORT_LEN];
    let (mut held, mut bits, mut at) = (0u32, 0u32, 0usize);
    for character in first.bytes().chain(second.bytes()) {
        let value = ALPHABET.iter().position(|known| *known == character)? as u32;
        held = held << 5 | value;
        bits += 5;
        if bits >= 8 {
            bits -= 8;
            *request.get_mut(at)? = (held >> bits) as u8;
            at += 1;
        }
    }
    // the last character's spare bits are zero, so one request has one text
    (at == SHORT_LEN && held & ((1 << bits) - 1) == 0).then_some(request)
}

/// A question as a resolver sends it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Question {
    pub name: String,
    pub kind: u16,
    /// The id and the question's own bytes, given back as they came.
    id: [u8; 2],
    wants_recursion: bool,
    asked: Vec<u8>,
}

/// The one question of a DNS query; None for anything else (a response, another operation, several questions, a name that
/// is not plain).
pub fn question_in(packet: &[u8]) -> Option<Question> {
    let head = packet.get(..HEAD)?;
    if head[2] & 0xf8 != 0 || head[4..6] != [0, 1] || head[6..10] != [0; 4] {
        return None;
    }
    let (name, end) = read_name(packet, HEAD)?;
    let tail = packet.get(end..end + 4)?;
    if tail[2..4] != CLASS_IN.to_be_bytes() {
        return None;
    }
    Some(Question {
        name,
        kind: u16::from_be_bytes([tail[0], tail[1]]),
        id: [head[0], head[1]],
        wants_recursion: head[2] & 1 == 1,
        asked: packet[HEAD..end + 4].to_vec(),
    })
}

/// A name written out in `packet` at `from` (no pointers) and where it ends. Printable characters other than a dot only.
fn read_name(packet: &[u8], from: usize) -> Option<(String, usize)> {
    let mut name = String::new();
    let mut at = from;
    loop {
        let len = *packet.get(at)? as usize;
        at += 1;
        if len == 0 {
            return Some((name, at));
        }
        let label = packet.get(at..at + len).filter(|_| len <= LABEL_MAX)?;
        if !label.iter().all(|byte| byte.is_ascii_graphic() && *byte != b'.') {
            return None;
        }
        if !name.is_empty() {
            name.push('.');
        }
        name.extend(label.iter().map(|byte| *byte as char));
        if name.len() > NAME_MAX {
            return None;
        }
        at += len;
    }
}

impl Question {
    /// One TXT record, kept by nobody (TTL 0). None when `text` does not fit one string or the message its size.
    pub fn text(&self, text: &str) -> Option<Vec<u8>> {
        let mut data = vec![u8::try_from(text.len()).ok()?];
        data.extend_from_slice(text.as_bytes());
        self.answer(TYPE_TXT, &data, true)
    }

    /// No record of this kind, said as an owner of the name says it (a SOA record): a resolver takes it as final.
    pub fn no_record(&self) -> Option<Vec<u8>> {
        // the server's name and the owner's: the name asked for; the times of a zone nobody copies
        let mut data = vec![0xc0, HEAD as u8, 0xc0, HEAD as u8];
        for number in [1u32, 60, 60, 60, 0] {
            data.extend_from_slice(&number.to_be_bytes());
        }
        self.answer(TYPE_SOA, &data, false)
    }

    /// One record of the asked name, as the answer or as the authority.
    fn answer(&self, kind: u16, data: &[u8], found: bool) -> Option<Vec<u8>> {
        let mut message = self.id.to_vec();
        // a response, by the name's owner, no error
        message.extend_from_slice(&[0x84 | u8::from(self.wants_recursion), 0]);
        message.extend_from_slice(&[0, 1, 0, u8::from(found), 0, u8::from(!found), 0, 0]);
        message.extend_from_slice(&self.asked);
        message.extend_from_slice(&[0xc0, HEAD as u8]);
        message.extend_from_slice(&kind.to_be_bytes());
        message.extend_from_slice(&CLASS_IN.to_be_bytes());
        message.extend_from_slice(&0u32.to_be_bytes());
        message.extend_from_slice(&u16::try_from(data.len()).ok()?.to_be_bytes());
        message.extend_from_slice(data);
        (message.len() <= MESSAGE_MAX).then_some(message)
    }
}

/// The phone's question: the TXT record of `name`. None for a name DNS does not carry.
pub fn query(name: &str, id: u16) -> Option<Vec<u8>> {
    if name.is_empty() || name.len() > NAME_MAX {
        return None;
    }
    let mut packet = id.to_be_bytes().to_vec();
    packet.extend_from_slice(&[1, 0, 0, 1, 0, 0, 0, 0, 0, 0]);
    for label in name.split('.') {
        if label.is_empty() || label.len() > LABEL_MAX {
            return None;
        }
        packet.push(label.len() as u8);
        packet.extend_from_slice(label.as_bytes());
    }
    packet.push(0);
    packet.extend_from_slice(&TYPE_TXT.to_be_bytes());
    packet.extend_from_slice(&CLASS_IN.to_be_bytes());
    Some(packet)
}

/// `packet` sent to `resolver` and its response to the question `id`; waits for as long as it is let.
pub async fn over_udp(resolver: std::net::SocketAddr, packet: &[u8], id: u16) -> std::io::Result<Vec<u8>> {
    let any: std::net::IpAddr = if resolver.is_ipv4() { Ipv4Addr::UNSPECIFIED.into() } else { std::net::Ipv6Addr::UNSPECIFIED.into() };
    let socket = tokio::net::UdpSocket::bind((any, 0)).await?;
    socket.connect(resolver).await?;
    socket.send(packet).await?;
    let mut buffer = [0u8; 2048];
    loop {
        let read = socket.recv(&mut buffer).await?;
        // another answer than this question's: keep listening
        if buffer[..read].starts_with(&id.to_be_bytes()) {
            return Ok(buffer[..read].to_vec());
        }
    }
}

/// Whether a response says the name's owner was reached: no error, with a record or without one.
pub fn is_found(response: &[u8]) -> bool {
    response.get(2..4).is_some_and(|flags| flags[0] & 0x80 != 0 && flags[1] & 15 == 0)
}

/// The texts of the TXT records in a response to the question `id`; empty for an error, another question's or a cut one.
/// Whose texts they are is not looked at: what is ours opens under the password's key.
pub fn texts(response: &[u8], id: u16) -> Vec<String> {
    texts_in(response, id).unwrap_or_default()
}

fn texts_in(response: &[u8], id: u16) -> Option<Vec<String>> {
    let head = response.get(..HEAD)?;
    if head[..2] != id.to_be_bytes() || head[2] & 0x80 == 0 || head[3] & 15 != 0 {
        return None;
    }
    let mut at = HEAD;
    for _ in 0..u16::from_be_bytes([head[4], head[5]]) {
        at = past_name(response, at)? + 4;
    }
    let mut found = Vec::new();
    for _ in 0..u16::from_be_bytes([head[6], head[7]]) {
        at = past_name(response, at)?;
        let record = response.get(at..at + 10)?;
        let len = u16::from_be_bytes([record[8], record[9]]) as usize;
        let data = response.get(at + 10..at + 10 + len)?;
        at += 10 + len;
        if record[..2] != TYPE_TXT.to_be_bytes() {
            continue;
        }
        let mut rest = data;
        let mut text = String::new();
        while let Some((len, tail)) = rest.split_first() {
            let (string, tail) = tail.split_at_checked(*len as usize)?;
            text.push_str(std::str::from_utf8(string).ok()?);
            rest = tail;
        }
        found.push(text);
    }
    Some(found)
}

/// Where the name at `at` ends, a pointer in it included.
fn past_name(packet: &[u8], mut at: usize) -> Option<usize> {
    loop {
        let len = *packet.get(at)? as usize;
        match len {
            0 => return Some(at + 1),
            1..=LABEL_MAX => at += 1 + len,
            0xc0.. => return Some(at + 2),
            _ => return None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn zone() -> String {
        automatic_zone(Ipv4Addr::new(203, 0, 113, 7))
    }

    fn request(seed: u8) -> [u8; SHORT_LEN] {
        std::array::from_fn(|at| (at as u8).wrapping_mul(37).wrapping_add(seed))
    }

    #[test]
    fn a_request_goes_into_a_name_and_comes_back_whatever_the_case() {
        assert_eq!(zone(), "_acme-challenge.203-0-113-7.sslip.io");
        let zones = [zone()];
        let mut cuts = std::collections::HashSet::new();
        for seed in 0..=255 {
            let name = name_of(&request(seed), &zones[0]).unwrap();
            let labels: Vec<&str> = name.split('.').collect();
            assert_eq!(labels[0].len() + labels[1].len(), 100);
            assert!(labels.iter().all(|label| (1..=LABEL_MAX).contains(&label.len())), "{name}");
            cuts.insert(labels[0].len());
            assert_eq!(asked(&name, &zones), Asked::Request(request(seed)));
            let mixed: String = name.chars().enumerate().map(|(at, c)| if at % 3 == 0 { c.to_ascii_uppercase() } else { c }).collect();
            assert_eq!(asked(&mixed, &zones), Asked::Request(request(seed)), "a resolver changed the case");
        }
        assert!(cuts.len() > 15, "cut at {} places", cuts.len());
        for extreme in [[0u8; SHORT_LEN], [255; SHORT_LEN]] {
            assert_eq!(asked(&name_of(&extreme, &zones[0]).unwrap(), &zones), Asked::Request(extreme));
        }
    }

    #[test]
    fn only_a_whole_name_below_a_zone_of_ours_carries_a_request() {
        let zones = [zone(), "calls.example.org".to_owned()];
        let name = name_of(&request(1), &zones[0]).unwrap();
        let (first, rest) = name.split_once('.').unwrap();
        assert_eq!(asked(&zones[0], &zones), Asked::Below, "the zone itself");
        assert_eq!(asked(rest, &zones), Asked::Below, "the shorter name some resolvers ask first");
        assert_eq!(asked(&name[1..], &zones), Asked::Below, "a character short");
        assert_eq!(asked(&format!("a.{name}"), &zones), Asked::Below, "a label more");
        assert_eq!(asked(&format!("{}1.{rest}", &first[1..]), &zones), Asked::Below, "a character no request has");
        assert_eq!(asked(&name_of(&request(1), "_acme-challenge.203-0-113-8.sslip.io").unwrap(), &zones), Asked::Foreign);
        assert_eq!(asked(&format!("x{}", zones[0]), &zones), Asked::Foreign, "a last label that only ends alike");
        assert_eq!(asked("sslip.io", &zones), Asked::Foreign);
        assert_eq!(asked("", &zones), Asked::Foreign);
        // another zone is one more value
        assert_eq!(asked(&name_of(&request(2), &zones[1]).unwrap(), &zones), Asked::Request(request(2)));
        assert!(name_of(&request(1), &"a".repeat(NAME_MAX - 101)).is_none(), "no room below a zone this long");
    }

    #[test]
    fn a_question_is_answered_with_one_text_nobody_keeps() {
        let name = name_of(&request(3), &zone()).unwrap();
        let packet = query(&name, 0x1234).unwrap();
        let question = question_in(&packet).unwrap();
        assert_eq!((question.name.as_str(), question.kind), (name.as_str(), TYPE_TXT));
        let longest = "k".repeat(200);
        let answer = question.text(&longest).unwrap();
        assert!(answer.len() <= MESSAGE_MAX, "{}", answer.len());
        assert_eq!(answer[HEAD..packet.len()], packet[HEAD..], "the question goes back as it came");
        assert_eq!(texts(&answer, 0x1234), vec![longest]);
        assert!(texts(&answer, 0x1235).is_empty(), "another question's");
        let ttl = packet.len() + 6;
        assert_eq!(answer[ttl..ttl + 4], [0; 4], "TTL 0");
        assert!(question.text(&"k".repeat(256)).is_none());
        let none = question.no_record().unwrap();
        assert_eq!((none[7], none[9]), (0, 1), "no answer, one authority");
        assert!(texts(&none, 0x1234).is_empty());
        // an additional record (EDNS) after the question is not in the way
        let mut edns = packet.clone();
        edns[11] = 1;
        edns.extend_from_slice(&[0, 0, 41, 4, 208, 0, 0, 0, 0, 0, 0]);
        assert_eq!(question_in(&edns).unwrap(), question);
    }

    #[test]
    fn a_cut_or_changed_message_is_read_as_nothing_and_never_panics() {
        let packet = query(&name_of(&request(4), &zone()).unwrap(), 7).unwrap();
        let answer = question_in(&packet).unwrap().text("text").unwrap();
        for len in 0..packet.len() {
            assert!(question_in(&packet[..len]).is_none(), "a question cut to {len}");
        }
        for len in 0..answer.len() {
            assert!(texts(&answer[..len], 7).is_empty(), "an answer cut to {len}");
        }
        for at in 0..answer.len() {
            for value in 0..=255u8 {
                let mut changed = answer.clone();
                changed[at] = value;
                let _ = (texts(&changed, 7), question_in(&changed));
            }
        }
        let with = |at: usize, value: u8| {
            let mut changed = packet.clone();
            changed[at] = value;
            changed
        };
        assert!(question_in(&with(2, 0x81)).is_none(), "a response is not answered: two servers would talk for ever");
        assert!(question_in(&with(5, 2)).is_none(), "two questions");
        assert!(question_in(&with(packet.len() - 1, 3)).is_none(), "another class");
        assert!(question_in(&with(HEAD + 1, b'.')).is_none(), "a dot inside a label");
    }

    #[test]
    fn a_text_in_several_strings_and_after_another_record_is_read_whole() {
        let packet = query("x.example", 9).unwrap();
        let mut response = packet.clone();
        response[2] = 0x81;
        response[7] = 2;
        response.extend_from_slice(&[0xc0, 12, 0, 5, 0, 1, 0, 0, 0, 0, 0, 2, 0xc0, 12]); // a CNAME first
        response.extend_from_slice(&[0xc0, 12, 0, 16, 0, 1, 0, 0, 0, 0, 0, 6, 2, b'a', b'b', 2, b'c', b'd']);
        assert_eq!(texts(&response, 9), vec!["abcd".to_owned()]);
        response[3] = 2;
        assert!(texts(&response, 9).is_empty(), "an error");
    }
}
