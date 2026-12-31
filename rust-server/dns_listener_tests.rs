// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//! Card p3-dns-question: port 53's listener on loopback, with stand-ins for the machine's csqtt servers.

use super::*;
use crate::dns_question::{automatic_zone, name_of, query, texts};

const OWN: Ipv4Addr = Ipv4Addr::LOCALHOST;

fn zone() -> String {
    automatic_zone(Ipv4Addr::new(203, 0, 113, 7))
}

/// A server that answers a request made of `its` alone after `wait`, and is silent to any other, as a password's holder is:
/// the check's random request must not pass for its own.
async fn server(its: u8, says: &'static [u8], wait: Duration) -> u16 {
    let socket = UdpSocket::bind((OWN, 0)).await.unwrap();
    let port = socket.local_addr().unwrap().port();
    tokio::spawn(async move {
        let mut buffer = [0u8; 2048];
        loop {
            let (read, from) = socket.recv_from(&mut buffer).await.unwrap();
            assert_eq!(read, SHORT_LEN, "handed on as it was sealed");
            if buffer[..read] == [its; SHORT_LEN] {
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
    let slow = server(1, b"late", Duration::from_secs(2)).await;
    let listener = listener(slow).await;
    let from = Instant::now();
    assert_eq!(text_of(listener.at, 1).await, [NOTHING]);
    assert!(SERVER_ANSWERS_WITHIN < Duration::from_millis(300), "a public resolver asks again after some 300 ms");
    assert!((SERVER_ANSWERS_WITHIN..Duration::from_secs(1)).contains(&from.elapsed()), "{:?}", from.elapsed());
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

/// A public resolver before the listener at `server`: hands the question on, or responds with the error `code`.
async fn resolver(server: Option<SocketAddr>, code: u8) -> SocketAddr {
    let socket = UdpSocket::bind((OWN, 0)).await.unwrap();
    let at = socket.local_addr().unwrap();
    tokio::spawn(async move {
        let mut buffer = [0u8; 2048];
        loop {
            let (read, from) = socket.recv_from(&mut buffer).await.unwrap();
            let mut response = buffer[..read].to_vec();
            (response[2], response[3]) = (0x81, 0x80 | code);
            let ours = matches!(dns_question::asked(&dns_question::question_in(&buffer[..read]).unwrap().name, &[zone()]), Asked::Request(_));
            if let (true, Some(server)) = (ours, server) {
                response = ask(server, &buffer[..read], Duration::from_secs(3)).await.unwrap();
            } else if ours {
                response[3] = 0x82;
            }
            socket.send_to(&response, from).await.unwrap();
        }
    });
    at
}

#[tokio::test]
async fn the_check_tells_the_causes_apart() {
    let address = Ipv4Addr::new(203, 0, 113, 7);
    let listener = listener(server(1, b"x", Duration::ZERO).await).await;
    let through = resolver(Some(listener.at), 0).await;
    assert_eq!(check(address, &[through]).await, Found::Works);
    let (blocked, down) = (resolver(None, 0).await, resolver(None, 2).await);
    assert_eq!(check(address, &[blocked, through]).await, Found::Works, "one resolver is enough");
    assert_eq!(check(address, &[blocked]).await, Found::NotArriving);
    assert_eq!(check(address, &[down]).await, Found::NoZone);
    assert_eq!(check(address, &[]).await, Found::Unknown);
}

#[test]
fn the_holder_of_the_port_is_named_by_the_one_in_the_way() {
    let resolved = "UNCONN 0 0 127.0.0.53%lo:53 0.0.0.0:* users:((\"systemd-resolve\",pid=9,fd=1))\n";
    let other = "UNCONN 0 0 0.0.0.0:53 0.0.0.0:* users:((\"dnsmasq\",pid=7,fd=4))\n";
    let own = Ipv4Addr::new(203, 0, 113, 7);
    let bridge = "UNCONN 0 0 10.0.3.1:53 0.0.0.0:* users:((\"lxc-dnsmasq\",pid=5,fd=4))\n";
    let here = "UNCONN 0 0 203.0.113.7:53 0.0.0.0:* users:((\"named\",pid=8,fd=4))\n";
    assert_eq!(holder_in(&format!("{resolved}{bridge}{other}"), own), "dnsmasq");
    assert_eq!(holder_in(&format!("{resolved}{bridge}{here}"), own), "named");
    assert_eq!(holder_in(&format!("{resolved}{bridge}"), own), "", "not in the way");
    assert_eq!(holder_in("UNCONN 0 0 0.0.0.0:53 0.0.0.0:*\n", own), "");
    assert_eq!(holder_in("", own), "");
    assert!(Found::Taken("dnsmasq".into()).words().contains("dnsmasq"));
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
    for word in [&b"csqtt here"[..], b"csqtt here1", b"csqtt here123", b"csqtt"] {
        assert_eq!(tunnel_in(word), None);
    }
}

#[tokio::test]
async fn a_server_that_only_asks_is_told_and_gets_no_questions() {
    let (mine, asker) = (server(1, b"mine", Duration::ZERO).await, server(2, b"the asker's", Duration::ZERO).await);
    let listener = listener(mine).await;
    let there = Elsewhere::on(OWN, listener.at.port()).await.unwrap();
    assert!(there.say_here(0).await);
    assert_eq!(text_of(listener.at, 2).await, [NOTHING]);
    assert!(there.say_here(asker).await);
    assert_eq!(sealed(&text_of(listener.at, 2).await[0]), b"the asker's", "one that says its port is asked");
}

#[tokio::test]
async fn what_no_phone_sends_is_not_handed_to_a_server() {
    // 22 opens a DTLS record: the dataplane would count it among the unknown
    let listener = listener(server(22, b"never", Duration::ZERO).await).await;
    assert!(!may_be_short_request(&[22; SHORT_LEN]));
    assert_eq!(text_of(listener.at, 22).await, [NOTHING]);
}

#[test]
fn every_check_asks_a_name_of_its_own_that_is_handed_on() {
    let asked: std::collections::HashSet<_> = (0..500).map(|_| strangers_request()).collect();
    assert_eq!(asked.len(), 500);
    assert!(asked.iter().all(|request| may_be_short_request(request)));
}

#[test]
fn a_name_that_does_not_resolve_now_keeps_its_last_address() {
    let (one, two) = (Ipv4Addr::new(203, 0, 113, 7), Ipv4Addr::new(203, 0, 113, 8));
    let mut last = None;
    assert_eq!(kept(&mut last, "vps.example".into(), None), None);
    assert_eq!(kept(&mut last, "vps.example".into(), Some(one)), Some(one));
    assert_eq!(kept(&mut last, "vps.example".into(), None), Some(one));
    assert_eq!(kept(&mut last, "vps.example".into(), Some(two)), Some(two), "it moved");
    assert_eq!(kept(&mut last, "other.example".into(), None), None, "another name's is not its");
}

/// Card p3-dns-swg: a key of another shape is no key, and never more than that.
#[test]
fn what_the_node_gives_is_read_whole_or_not_at_all() {
    let of = |text: &str| Given::of(&serde_json::from_str(text).unwrap());
    let given = |port, zones: &[[u8; 4]]| Some(Given { at: SocketAddrV4::new(OWN, port), zones: zones.iter().map(|zone| (*zone).into()).collect() });
    assert_eq!(of(r#"{"at": "127.0.0.1:5453", "zones": ["203.0.113.7", "203.0.113.8"], "more": 1}"#), given(5453, &[[203, 0, 113, 7], [203, 0, 113, 8]]));
    assert_eq!(of(r#"{"at": "127.0.0.1:5453", "zones": ["dns.example", 7, "203.0.113.7"]}"#), given(5453, &[[203, 0, 113, 7]]), "a zone it cannot read is left out");
    let many = serde_json::json!({"at": "127.0.0.1:5453", "zones": vec!["203.0.113.7"; 50]});
    assert_eq!(Given::of(&many).unwrap().zones.len(), MOST_ZONES);
    for closed in [
        "null", "true", "1", "{}", "[]", r#""127.0.0.1:5453""#,
        r#"{"at": "127.0.0.1:5453"}"#,
        r#"{"at": "127.0.0.1:5453", "zones": []}"#,
        r#"{"at": "127.0.0.1:5453", "zones": "203.0.113.7"}"#,
        r#"{"at": "127.0.0.1:5453", "zones": ["dns.example"]}"#,
        r#"{"at": "127.0.0.1", "zones": ["203.0.113.7"]}"#,
        r#"{"at": "127.0.0.1:0", "zones": ["203.0.113.7"]}"#,
        r#"{"at": "0.0.0.0:5453", "zones": ["203.0.113.7"]}"#,
        r#"{"at": "[::1]:5453", "zones": ["203.0.113.7"]}"#,
        r#"{"at": 5453, "zones": ["203.0.113.7"]}"#,
    ] {
        assert_eq!(of(closed), None, "{closed}");
    }
}

#[tokio::test]
async fn under_swg_panel_it_listens_where_the_node_says_and_while_the_logins_are_the_servers() {
    let app = crate::web_panel::tests::router_app("");
    let port = UdpSocket::bind((OWN, 0)).await.unwrap().local_addr().unwrap().port();
    let at = SocketAddrV4::new(OWN, port);
    let give = |zones: &[[u8; 4]]| Some(Given { at, zones: zones.iter().map(|zone| (*zone).into()).collect() });
    let answers = |within| async move { ask(at.into(), &query(&name_of(&[3; SHORT_LEN], &zone()).unwrap(), 7).unwrap(), within).await.is_some() };
    let (soon, never) = (Duration::from_secs(5), Duration::from_millis(400));
    let mut held = None;
    app.db.write().await.swg_net_dns = give(&[[203, 0, 113, 7]]);
    assert!(!given_turn(&app, &mut held).await.unwrap(), "the calls are the clients' own");
    assert!(held.is_none());
    app.db.write().await.vk_calls = crate::model::VK_CALLS_SERVER.to_owned();
    assert!(given_turn(&app, &mut held).await.unwrap());
    assert!(answers(soon).await);
    // the addresses change under the listener
    app.db.write().await.swg_net_dns = give(&[[203, 0, 113, 8]]);
    assert!(!given_turn(&app, &mut held).await.unwrap() && held.is_some());
    assert!(!answers(never).await, "a zone no longer its own");
    app.db.write().await.swg_net_dns = give(&[[203, 0, 113, 8], [203, 0, 113, 7]]);
    given_turn(&app, &mut held).await.unwrap();
    assert!(answers(soon).await);
    // a second server of the node leaves the port to the first, and has it when the first is gone
    let second = crate::web_panel::tests::router_app("");
    {
        let mut db = second.db.write().await;
        (db.vk_calls, db.swg_net_dns) = (crate::model::VK_CALLS_SERVER.to_owned(), give(&[[203, 0, 113, 7]]));
    }
    let mut held_too = None;
    assert!(!given_turn(&second, &mut held_too).await.unwrap() && held_too.is_none());
    app.db.write().await.swg_net_dns = None;
    assert!(!given_turn(&app, &mut held).await.unwrap() && held.is_none(), "switched off");
    assert!(given_turn(&second, &mut held_too).await.unwrap());
    assert!(answers(soon).await);
    // another program's port is an error to be said
    second.db.write().await.swg_net_dns = None;
    given_turn(&second, &mut held_too).await.unwrap();
    let mut stranger = UdpSocket::bind((OWN, port)).await;
    for _ in 0..250 {
        if stranger.is_ok() {
            break;
        }
        tokio::time::sleep(Duration::from_millis(20)).await;
        stranger = UdpSocket::bind((OWN, port)).await;
    }
    assert!(stranger.is_ok(), "the port was let go");
    second.db.write().await.swg_net_dns = give(&[[203, 0, 113, 7]]);
    assert!(given_turn(&second, &mut held_too).await.is_err());
    for app in [app, second] {
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }
}
