// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//! Card p3-dns-question: port 53's listener on loopback, with stand-ins for the machine's csqtt servers.

use super::*;
use crate::dns_question::{automatic_zone, name_of, query, texts};

const OWN: Ipv4Addr = Ipv4Addr::LOCALHOST;

fn zone() -> String {
    automatic_zone(Ipv4Addr::new(203, 0, 113, 7))
}

/// A server that answers a request beginning with `its` after `wait`, and is silent to any other, as a password's holder is.
async fn server(its: u8, says: &'static [u8], wait: Duration) -> u16 {
    let socket = UdpSocket::bind((OWN, 0)).await.unwrap();
    let port = socket.local_addr().unwrap().port();
    tokio::spawn(async move {
        let mut buffer = [0u8; 2048];
        loop {
            let (read, from) = socket.recv_from(&mut buffer).await.unwrap();
            assert_eq!(read, SHORT_LEN, "handed on as it was sealed");
            if buffer[0] == its {
                tokio::time::sleep(wait).await;
                socket.send_to(says, from).await.unwrap();
            }
        }
    });
    port
}

async fn listener(tunnel: u16) -> Listening {
    Listening::start(OWN, 0, tunnel, vec![zone()]).await.unwrap()
}

/// The response to `packet`, None when none comes within `wait`.
async fn ask(at: SocketAddr, packet: &[u8], wait: Duration) -> Option<Vec<u8>> {
    let socket = UdpSocket::bind((OWN, 0)).await.unwrap();
    socket.send_to(packet, at).await.unwrap();
    let mut buffer = [0u8; 2048];
    let read = tokio::time::timeout(wait, socket.recv(&mut buffer)).await.ok()?.unwrap();
    Some(buffer[..read].to_vec())
}

async fn text_of(at: SocketAddr, first: u8) -> Vec<String> {
    let name = name_of(&[first; SHORT_LEN], &zone()).unwrap();
    texts(&ask(at, &query(&name, 7).unwrap(), Duration::from_secs(3)).await.unwrap(), 7)
}

fn sealed(text: &str) -> Vec<u8> {
    base64::engine::general_purpose::STANDARD_NO_PAD.decode(text).unwrap()
}

#[tokio::test]
async fn a_question_reaches_the_server_whose_password_it_is_and_its_answer_comes_back() {
    let (mine, other) = (server(1, b"from mine", Duration::ZERO).await, server(2, b"from the other", Duration::ZERO).await);
    let listener = listener(mine).await;
    assert_eq!(sealed(&text_of(listener.at, 1).await[0]), b"from mine");
    assert_eq!(text_of(listener.at, 2).await, [NOTHING], "a server not heard of is not asked");
    let there = Elsewhere::on(OWN, listener.at.port()).await.unwrap();
    assert!(there.say_here(other).await, "the holder is a csqtt server's listener");
    assert_eq!(sealed(&text_of(listener.at, 2).await[0]), b"from the other");
    assert_eq!(text_of(listener.at, 3).await, [NOTHING], "nobody's password");
}

#[tokio::test]
async fn a_login_still_being_made_is_said_as_nothing_in_time() {
    let slow = server(1, b"late", SERVER_ANSWERS_WITHIN * 3).await;
    let listener = listener(slow).await;
    let from = Instant::now();
    assert_eq!(text_of(listener.at, 1).await, [NOTHING]);
    assert!((SERVER_ANSWERS_WITHIN..SERVER_ANSWERS_WITHIN * 2).contains(&from.elapsed()), "{:?}", from.elapsed());
}

#[tokio::test]
async fn only_names_of_the_zone_are_answered() {
    let mine = server(1, b"x", Duration::ZERO).await;
    let listener = listener(mine).await;
    let short = Duration::from_millis(300);
    let name = name_of(&[1; SHORT_LEN], &zone()).unwrap();
    let below = name.split_once('.').unwrap().1.to_owned();
    // the shorter name and another type of the whole one: no record, said by the zone's owner
    let mut address = query(&name, 7).unwrap();
    let kind = address.len() - 3;
    address[kind] = 1;
    for packet in [query(&below, 7).unwrap(), address] {
        let none = ask(listener.at, &packet, short).await.unwrap();
        assert_eq!((none[7], none[9]), (0, 1));
    }
    let foreign = name_of(&[1; SHORT_LEN], &automatic_zone(Ipv4Addr::new(203, 0, 113, 8))).unwrap();
    assert!(ask(listener.at, &query(&foreign, 7).unwrap(), short).await.is_none(), "another server's name");
    assert!(ask(listener.at, &query("example.org", 7).unwrap(), short).await.is_none());
    assert!(ask(listener.at, b"garbage", short).await.is_none());
    assert!(ask(listener.at, &[0; 600], short).await.is_none());
}

#[tokio::test]
async fn a_flood_of_right_names_is_cut_and_the_port_still_answers() {
    let mine = server(1, b"mine", Duration::ZERO).await;
    let listener = listener(mine).await;
    let flood = UdpSocket::bind((OWN, 0)).await.unwrap();
    for n in 0..REQUESTS_A_SECOND * 2 {
        flood.send_to(&query(&name_of(&[1; SHORT_LEN], &zone()).unwrap(), n as u16).unwrap(), listener.at).await.unwrap();
    }
    let (mut handed, mut nothing) = (0, 0);
    let mut buffer = [0u8; 2048];
    while let Ok(Ok(read)) = tokio::time::timeout(Duration::from_millis(500), flood.recv(&mut buffer)).await {
        let id = u16::from_be_bytes([buffer[0], buffer[1]]);
        if texts(&buffer[..read], id) == [NOTHING] { nothing += 1 } else { handed += 1 }
    }
    assert_eq!((handed, nothing), (REQUESTS_A_SECOND, REQUESTS_A_SECOND), "every one is answered, no more than the share is handed on");
    tokio::time::sleep(Duration::from_secs(1)).await;
    assert_eq!(sealed(&text_of(listener.at, 1).await[0]), b"mine", "the next second");
}

#[tokio::test]
async fn servers_say_they_are_here_and_a_listener_gone_is_seen() {
    let listener = listener(1).await;
    let port = listener.at.port();
    let there = Elsewhere::on(OWN, port).await.unwrap();
    assert!(there.say_here(2).await);
    drop(listener);
    // the task lets the port go at its next turn
    for _ in 0..50 {
        if UdpSocket::bind((OWN, port)).await.is_ok() {
            break;
        }
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    assert!(!there.say_here(2).await, "nobody holds the port");
    // another program there does not know the word, whatever it says
    let stranger = UdpSocket::bind((OWN, port)).await.unwrap();
    tokio::spawn(async move {
        let mut buffer = [0u8; 64];
        let (_, from) = stranger.recv_from(&mut buffer).await.unwrap();
        stranger.send_to(b"\x00\x00\x80\x01", from).await.unwrap();
    });
    assert!(!there.say_here(2).await);
    assert_eq!(tunnel_in(&here(55261)), Some(55261));
    for word in [&b"csqtt here"[..], b"csqtt here1", b"csqtt here\0\0", b"csqtt here123", b"csqtt"] {
        assert_eq!(tunnel_in(word), None);
    }
}
