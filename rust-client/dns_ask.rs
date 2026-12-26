//! «С сервера» through one DNS question, the phone's half (card p3-dns-question): when the direct request
//! ([`crate::server_logins::request`]) has brought no answer for [`AFTER`], the same ask goes as a DNS name to the network's
//! own resolvers, which work where nothing else does. The first answer of either way starts the run.

use crate::dns_question::{automatic_zone, name_of, query, texts};
use crate::turn_logins::{Ask, Keys, Logins, open_short_answer, short_request};
use base64::Engine as _;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::{Arc, OnceLock};
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::task::JoinSet;

/// The direct request has had two or three tries by then; where the server is in reach no name is ever asked for, and so
/// its address is not said to anybody's DNS.
const AFTER: Duration = Duration::from_secs(4);
/// The gap between two rounds, each with a name of its own: the server needs 1–12 s to make a login.
const ROUND_MS: std::ops::RangeInclusive<u64> = 1200..=1800;
/// How long one question waits: a resolver may have to look the zone up first.
const ANSWER_WITHIN: Duration = Duration::from_secs(5);
const MOST_OWN: usize = 2;
/// Asked beside the network's own from the second round: a network may let them through when its own does not know the zone.
const PUBLIC: [SocketAddr; 2] = [
    SocketAddr::new(IpAddr::V4(Ipv4Addr::new(77, 88, 8, 8)), 53),
    SocketAddr::new(IpAddr::V4(Ipv4Addr::new(195, 208, 4, 1)), 53),
];

/// The resolvers of the network under the VPN, as the app names them at the start (`-network-dns`).
static NETWORK: OnceLock<Vec<SocketAddr>> = OnceLock::new();

/// `list`: addresses with commas between; what is no address is passed over.
pub fn set_network(list: &str) {
    let _ = NETWORK.set(resolvers(list));
}

fn resolvers(list: &str) -> Vec<SocketAddr> {
    let addresses = list.split(',').filter_map(|address| address.trim().parse::<IpAddr>().ok());
    addresses.filter(|address| !address.is_loopback() && !address.is_unspecified()).take(MOST_OWN).map(|address| SocketAddr::new(address, 53)).collect()
}

/// Which name is asked for, of whom, and when.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Way {
    pub zone: String,
    pub own: Vec<SocketAddr>,
    pub public: Vec<SocketAddr>,
    pub after: Duration,
}

impl Way {
    /// The way to the server at `peer`; None where the automatic zone leads nowhere: an IPv6 address, or one of a home network.
    pub fn to(peer: SocketAddr) -> Option<Self> {
        let IpAddr::V4(address) = peer.ip() else { return None };
        if address.is_private() || address.is_loopback() || address.is_link_local() || address.is_unspecified() {
            return None;
        }
        Some(Self {
            zone: automatic_zone(address),
            own: NETWORK.get().cloned().unwrap_or_default(),
            public: PUBLIC.to_vec(),
            after: AFTER,
        })
    }

    /// Whom a round asks, and whether over TCP: the network's own first, the public ones too from the second round, and
    /// the network's own over TCP from the third (a network may cut long answers over UDP).
    fn round(&self, round: usize) -> Vec<(SocketAddr, bool)> {
        let udp = |resolvers: &[SocketAddr]| resolvers.iter().map(|at| (*at, false)).collect::<Vec<_>>();
        let mut asked = udp(&self.own);
        if round > 0 || self.own.is_empty() {
            asked.extend(udp(&self.public).into_iter().filter(|(at, _)| !self.own.contains(at)));
        }
        if round > 1 {
            asked.extend(self.own.iter().map(|at| (*at, true)));
        }
        asked
    }
}

/// Asks round after round until the server's answer comes; never returns without one, and ends when it is dropped.
pub async fn ask(way: Way, keys: Arc<Keys>, ask: Ask, streams: u16, device: Option<u128>) -> Logins {
    tokio::time::sleep(way.after).await;
    crate::log_error!("[С СЕРВЕРА] Прямого ответа нет, запрос через DNS сети");
    let mut questions: JoinSet<Option<Logins>> = JoinSet::new();
    let mut round = 0;
    loop {
        // no random bytes now: the next round tries again
        let name = short_request(&keys, ask, crate::server_logins::now_secs(), streams, device).and_then(|request| name_of(&request, &way.zone));
        if let Some(name) = name {
            for (resolver, tcp) in way.round(round) {
                let (name, keys) = (name.clone(), keys.clone());
                questions.spawn(async move {
                    let said = tokio::time::timeout(ANSWER_WITHIN, one_question(resolver, tcp, &name)).await.ok()?;
                    said.iter().find_map(|text| {
                        let sealed = base64::engine::general_purpose::STANDARD_NO_PAD.decode(text).ok()?;
                        open_short_answer(&sealed, &keys, ask)
                    })
                });
            }
            round += 1;
        }
        let next = tokio::time::sleep(gap());
        tokio::pin!(next);
        loop {
            tokio::select! {
                Some(said) = questions.join_next() => if let Ok(Some(logins)) = said {
                    crate::log_error!("[С СЕРВЕРА] Ответ сервера пришёл через DNS сети");
                    return logins;
                },
                () = &mut next => break,
            }
        }
    }
}

fn gap() -> Duration {
    use rand::RngExt;
    Duration::from_millis(rand::rng().random_range(ROUND_MS))
}

/// The texts `resolver` gives for `name`; empty when it says there are none or cannot be asked.
async fn one_question(resolver: SocketAddr, tcp: bool, name: &str) -> Vec<String> {
    let id = rand::random::<u16>();
    let Some(packet) = query(name, id) else { return Vec::new() };
    let said = if tcp { over_tcp(resolver, &packet, id).await } else { over_udp(resolver, &packet, id).await };
    said.unwrap_or_default()
}

async fn over_udp(resolver: SocketAddr, packet: &[u8], id: u16) -> std::io::Result<Vec<String>> {
    let any: IpAddr = if resolver.is_ipv4() { Ipv4Addr::UNSPECIFIED.into() } else { std::net::Ipv6Addr::UNSPECIFIED.into() };
    let socket = tokio::net::UdpSocket::bind((any, 0)).await?;
    socket.connect(resolver).await?;
    socket.send(packet).await?;
    let mut buffer = [0u8; 2048];
    loop {
        let read = socket.recv(&mut buffer).await?;
        // another answer than this question's: keep listening
        if buffer[..read].starts_with(&id.to_be_bytes()) {
            return Ok(texts(&buffer[..read], id));
        }
    }
}

async fn over_tcp(resolver: SocketAddr, packet: &[u8], id: u16) -> std::io::Result<Vec<String>> {
    let mut stream = tokio::net::TcpStream::connect(resolver).await?;
    let mut framed = (packet.len() as u16).to_be_bytes().to_vec();
    framed.extend_from_slice(packet);
    stream.write_all(&framed).await?;
    let len = stream.read_u16().await? as usize;
    let mut response = vec![0u8; len];
    stream.read_exact(&mut response).await?;
    Ok(texts(&response, id))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::dns_question::{Asked, NOTHING, asked, question_in};
    use crate::turn_logins::{self, Login, open_short_request, seal_short_answer};
    use std::sync::atomic::{AtomicUsize, Ordering};

    fn at(text: &str) -> SocketAddr {
        text.parse().unwrap()
    }

    fn answer() -> Logins {
        let login = Login {
            username: "1798300000:1234567890123456".into(),
            credential: "AbCdEfGhIjKlMnOpQrStUvWxYz0=".into(),
            urls: vec!["turn:95.163.34.156:19302".into()],
            until: crate::server_logins::now_secs() + 3600,
            kind: turn_logins::KIND_TEAMS.into(),
        };
        Logins { version: turn_logins::VERSION, groups: vec![vec![login]], streams: 30, refused: String::new() }
    }

    fn zones() -> [String; 1] {
        [automatic_zone(Ipv4Addr::new(203, 0, 113, 7))]
    }

    /// The network's resolver and the server behind it, in one: what the question `packet` gets.
    fn served(packet: &[u8], ready: bool) -> Vec<u8> {
        let question = question_in(packet).expect("a plain question");
        let Asked::Request(request) = asked(&question.name, &zones()) else { panic!("{}", question.name) };
        let keys = Keys::of("pw");
        let request = open_short_request(&request, &keys.request, crate::server_logins::now_secs()).expect("our request");
        assert_eq!((request.streams, request.device), (30, Some(5)));
        if !ready {
            return question.text(NOTHING).unwrap();
        }
        let sealed = seal_short_answer(&keys, request.ask, &answer()).unwrap();
        question.text(&base64::engine::general_purpose::STANDARD_NO_PAD.encode(sealed)).unwrap()
    }

    fn way(own: SocketAddr) -> Way {
        Way { zone: zones()[0].clone(), own: vec![own], public: Vec::new(), after: Duration::from_millis(50) }
    }

    async fn asks(way: Way) -> Logins {
        let ask_id = turn_logins::new_ask().unwrap();
        tokio::time::timeout(Duration::from_secs(12), ask(way, Arc::new(Keys::of("pw")), ask_id, 30, Some(5))).await.expect("an answer")
    }

    #[tokio::test]
    async fn the_login_comes_with_a_later_question_when_the_first_was_too_early() {
        let resolver = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let there = resolver.local_addr().unwrap();
        let names = tokio::spawn(async move {
            let mut buffer = [0u8; 2048];
            let mut names = std::collections::HashSet::new();
            for n in 0..2 {
                let (read, from) = resolver.recv_from(&mut buffer).await.unwrap();
                names.insert(question_in(&buffer[..read]).unwrap().name);
                // another question's answer before the right one: not taken for it
                resolver.send_to(&[0; 40], from).await.unwrap();
                resolver.send_to(&served(&buffer[..read], n == 1), from).await.unwrap();
            }
            names.len()
        });
        assert_eq!(asks(way(there)).await, answer());
        assert_eq!(names.await.unwrap(), 2, "each round asks a name of its own: a resolver keeps an answer");
    }

    #[tokio::test]
    async fn a_network_that_answers_only_over_tcp_is_asked_so_from_the_third_round() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let there = listener.local_addr().unwrap();
        let silent = tokio::net::UdpSocket::bind(there).await.unwrap();
        let rounds = Arc::new(AtomicUsize::new(0));
        let counted = rounds.clone();
        tokio::spawn(async move {
            let mut buffer = [0u8; 2048];
            while silent.recv(&mut buffer).await.is_ok() {
                counted.fetch_add(1, Ordering::Relaxed);
            }
        });
        let seen = rounds.clone();
        tokio::spawn(async move {
            let (mut stream, _) = listener.accept().await.unwrap();
            assert!(seen.load(Ordering::Relaxed) >= 2, "two rounds over UDP first");
            let len = stream.read_u16().await.unwrap() as usize;
            let mut packet = vec![0u8; len];
            stream.read_exact(&mut packet).await.unwrap();
            let response = served(&packet, true);
            stream.write_u16(response.len() as u16).await.unwrap();
            stream.write_all(&response).await.unwrap();
        });
        assert_eq!(asks(way(there)).await, answer());
        assert!(rounds.load(Ordering::Relaxed) >= 2);
    }

    #[test]
    fn whom_each_round_asks() {
        let own = at("10.0.0.1:53");
        let mut way = Way { zone: String::new(), own: vec![own, PUBLIC[0]], public: PUBLIC.to_vec(), after: AFTER };
        assert_eq!(way.round(0), [(own, false), (PUBLIC[0], false)], "the network's own alone");
        assert_eq!(way.round(1), [(own, false), (PUBLIC[0], false), (PUBLIC[1], false)], "nobody twice");
        assert_eq!(way.round(5)[3..], [(own, true), (PUBLIC[0], true)]);
        way.own.clear();
        assert_eq!(way.round(0), [(PUBLIC[0], false), (PUBLIC[1], false)], "no word of the network's: the public ones at once");
    }

    #[test]
    fn the_way_is_for_a_public_ipv4_address_only() {
        assert_eq!(Way::to(at("203.0.113.7:55261")).unwrap().zone, "_acme-challenge.203-0-113-7.sslip.io");
        for peer in ["127.0.0.1:1", "192.168.1.5:1", "10.1.1.1:1", "169.254.1.1:1", "0.0.0.0:1", "[2001:db8::1]:1"] {
            assert_eq!(Way::to(at(peer)), None, "{peer}");
        }
        assert_eq!(resolvers("10.0.0.1, fe80::1,x,,127.0.0.1,8.8.8.8"), [at("10.0.0.1:53"), at("[fe80::1]:53")], "the first two that are addresses");
        assert!(resolvers("").is_empty());
    }
}
