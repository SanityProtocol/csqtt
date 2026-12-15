//! Card p3-ping-light: a press against a relay of the test's own (Allocate challenged then signed, permissions, Send and
//! Data indications, the release), whose servers answer as a 6a server does, as a server before card 6 does (no check
//! answered, a hello's flight), or not at all.

use super::*;
use crate::turn_core::ping_wire::relay;
use crate::turn_core::{METHOD_ALLOCATE, METHOD_CREATE_PERMISSION, METHOD_REFRESH};
use std::sync::Mutex;

const USER: &str = "1765800000:guest";
const PASS: &str = "relay-secret";
const REALM: &[u8] = b"okcdn.ru";

/// How a server behind the test's relay answers.
#[derive(Clone, Copy, PartialEq, Eq)]
enum Server {
    /// a 6a server: a valid check is answered (after 20 ms), with no session
    Checks,
    /// before card 6: no check answered, a hello's first flight back (after 20 ms)
    Hellos,
    Silent,
    /// a real server at that address (the e2e cases): the relay forwards, as VK's relay does, both ways
    Real,
}

#[derive(Default)]
struct Seen {
    allocates: Vec<bool>,
    permissions: Vec<SocketAddr>,
    checks: HashMap<SocketAddr, usize>,
    hellos: HashMap<SocketAddr, usize>,
    released: usize,
}

struct TestRelay {
    address: SocketAddr,
    seen: Arc<Mutex<Seen>>,
}

/// A relay at 127.0.0.1: `servers` by address (each with the password its checks are keyed by), `refuse` a permission
/// to these addresses (403), `allocate_refused` an Allocate's code after the challenge.
async fn test_relay(servers: Vec<(SocketAddr, &'static str, Server)>, refuse: Vec<SocketAddr>, allocate_refused: Option<u16>) -> TestRelay {
    let real = servers.iter().any(|(_, _, server)| *server == Server::Real);
    let socket = Arc::new(UdpSocket::bind(if real { "0.0.0.0:0" } else { "127.0.0.1:0" }).await.unwrap());
    let address = SocketAddr::from(([127, 0, 0, 1], socket.local_addr().unwrap().port()));
    // the relay's own side toward a real server, and the client its answers go back to
    let relayed_side = Arc::new(UdpSocket::bind("0.0.0.0:0").await.unwrap());
    let last_client = Arc::new(Mutex::new(None::<SocketAddr>));
    if real {
        let (side, back, client) = (relayed_side.clone(), socket.clone(), last_client.clone());
        tokio::spawn(async move {
            let mut buffer = vec![0u8; 2048];
            while let Ok((length, from)) = side.recv_from(&mut buffer).await {
                let Some(to) = *client.lock().unwrap() else { continue };
                let _ = back.send_to(&ice::data_indication(&ping_wire::transaction(), from, &buffer[..length]), to).await;
            }
        });
    }
    let seen = Arc::new(Mutex::new(Seen::default()));
    let auth = Auth::new(USER, PASS, REALM, b"n1");
    let relayed = SocketAddr::from(([198, 51, 100, 7], 50_000));
    let record = seen.clone();
    tokio::spawn(async move {
        let mut buffer = vec![0u8; 2048];
        loop {
            let Ok((length, client)) = socket.recv_from(&mut buffer).await else { return };
            let packet = buffer[..length].to_vec();
            if let Some((method, transaction, signed)) = relay::request_of(&packet) {
                let answer = match method {
                    METHOD_ALLOCATE => {
                        record.lock().unwrap().allocates.push(signed);
                        match (signed, allocate_refused) {
                            (false, _) => relay::challenge(method, transaction, REALM, b"n1"),
                            (true, Some(code)) => relay::refused(method, transaction, code),
                            (true, None) => relay::success(method, transaction, Some(relayed), &auth),
                        }
                    }
                    METHOD_CREATE_PERMISSION => {
                        let peer = relay::peer_of(&packet).unwrap();
                        record.lock().unwrap().permissions.push(peer);
                        if refuse.iter().any(|refused| refused.ip() == peer.ip()) {
                            relay::refused(method, transaction, 403)
                        } else {
                            relay::success(method, transaction, None, &auth)
                        }
                    }
                    METHOD_REFRESH => {
                        record.lock().unwrap().released += 1;
                        relay::success(method, transaction, None, &auth)
                    }
                    _ => continue,
                };
                let _ = socket.send_to(&answer, client).await;
                continue;
            }
            let Some(indication) = ice::Message::parse(&packet) else { continue };
            if indication.kind != ice::SEND_INDICATION {
                continue;
            }
            let (Some(peer), Some(data)) = (indication.xor_peer_address(), indication.data()) else { continue };
            let Some(&(_, password, server)) = servers.iter().find(|(address, _, _)| *address == peer) else { continue };
            if server == Server::Real {
                *last_client.lock().unwrap() = Some(client);
                let _ = relayed_side.send_to(data, peer).await;
                continue;
            }
            let reply = if let Some(check) = ice::Message::parse(data) {
                record.lock().unwrap().checks.entry(peer).and_modify(|n| *n += 1).or_insert(1);
                if server != Server::Checks {
                    continue;
                }
                // as rust-server's handle_stun: the pair the check names, its MESSAGE-INTEGRITY under that password
                let key = ice::IceKey::of(&crate::wrap::derive_wrap_key(password).unwrap());
                let (s, c) = check.ufrags().unwrap();
                let Some(pair) = key.pair_of(c.try_into().unwrap(), s) else { continue };
                if !check.verify(&pair.ps) {
                    continue;
                }
                ice::answer(&check.transaction, relayed, &pair.ps)
            } else if crate::dtls::is_dtls_packet(data) {
                record.lock().unwrap().hellos.entry(peer).and_modify(|n| *n += 1).or_insert(1);
                if server != Server::Hellos {
                    continue;
                }
                vec![22, 254, 253, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 2]
            } else {
                continue;
            };
            let socket = socket.clone();
            tokio::spawn(async move {
                tokio::time::sleep(Duration::from_millis(20)).await;
                let _ = socket.send_to(&ice::data_indication(&ping_wire::transaction(), peer, &reply), client).await;
            });
        }
    });
    TestRelay { address, seen }
}

fn login(relay: &TestRelay) -> TurnCredentials {
    TurnCredentials {
        username: Arc::from(USER),
        password: Arc::from(PASS),
        server_addresses: vec![Arc::<str>::from(format!("turn:{}?transport=udp", relay.address))].into(),
        look: ice::Look::Vk,
    }
}

fn row(id: &str, peer: SocketAddr, password: &str) -> Row {
    Row { id: id.to_owned(), peer, key: ice::IceKey::of(&crate::wrap::derive_wrap_key(password).unwrap()) }
}

fn server(last: u8, port: u16) -> SocketAddr {
    SocketAddr::from(([203, 0, 113, last], port))
}

#[tokio::test]
async fn a_new_server_answers_the_check_and_the_one_allocation_is_released() {
    let new = server(9, 46_400);
    let relay = test_relay(vec![(new, "pw-new-1234567890", Server::Checks)], vec![], None).await;
    let outcomes = ping_group(&login(&relay), vec![row("1", new, "pw-new-1234567890")], &CancellationToken::new()).await;
    match &outcomes[..] {
        [(id, Outcome::Answer { ms, hello: false })] => assert!(id == "1" && *ms >= 20, "{outcomes:?}"),
        other => panic!("{other:?}"),
    }
    let seen = relay.seen.lock().unwrap();
    assert_eq!(seen.allocates, vec![false, true], "one allocation: challenged, then signed");
    assert_eq!(seen.permissions, vec![new]);
    assert_eq!(seen.checks.get(&new), Some(&1), "answered at once: no resend");
    assert!(seen.hellos.is_empty(), "a server that answers checks gets no hello");
    assert_eq!(seen.released, 1);
}

#[tokio::test]
async fn a_server_before_card_6_is_timed_by_its_flight_to_a_hello() {
    let old = server(10, 46_400);
    let relay = test_relay(vec![(old, "pw-old-1234567890", Server::Hellos)], vec![], None).await;
    let outcomes = ping_group(&login(&relay), vec![row("2", old, "pw-old-1234567890")], &CancellationToken::new()).await;
    assert!(matches!(&outcomes[..], [(_, Outcome::Answer { hello: true, ms })] if *ms >= 20), "{outcomes:?}");
    let seen = relay.seen.lock().unwrap();
    assert_eq!(seen.checks.get(&old), Some(&2), "the check, and once more at 0.3 s");
    assert_eq!(seen.hellos.get(&old), Some(&1));
    assert_eq!(seen.released, 1);
}

#[tokio::test]
async fn a_silent_server_has_no_answer_and_the_allocation_is_still_released() {
    let gone = server(11, 46_400);
    let relay = test_relay(vec![(gone, "pw-gone-123456789", Server::Silent)], vec![], None).await;
    let started = Instant::now();
    let outcomes = ping_group(&login(&relay), vec![row("3", gone, "pw-gone-123456789")], &CancellationToken::new()).await;
    assert_eq!(outcomes, vec![("3".to_owned(), Outcome::NoAnswer)]);
    assert!(started.elapsed() < CHECK_WAIT + HELLO_WAIT + Duration::from_secs(1), "{:?}", started.elapsed());
    assert_eq!(relay.seen.lock().unwrap().released, 1);
}

#[tokio::test]
async fn every_server_of_a_press_shares_one_allocation_and_each_address_one_permission() {
    let (a, b, c) = (server(12, 46_400), server(12, 46_500), server(13, 46_400));
    let relay = test_relay(
        vec![(a, "pw-a-12345678901", Server::Checks), (b, "pw-b-12345678901", Server::Checks), (c, "pw-c-12345678901", Server::Hellos)],
        vec![],
        None,
    )
    .await;
    let rows = vec![row("a", a, "pw-a-12345678901"), row("b", b, "pw-b-12345678901"), row("c", c, "pw-c-12345678901")];
    let mut outcomes = ping_group(&login(&relay), rows, &CancellationToken::new()).await;
    outcomes.sort_by(|x, y| x.0.cmp(&y.0));
    assert!(matches!(outcomes[0].1, Outcome::Answer { hello: false, .. }), "{outcomes:?}");
    assert!(matches!(outcomes[1].1, Outcome::Answer { hello: false, .. }), "{outcomes:?}");
    assert!(matches!(outcomes[2].1, Outcome::Answer { hello: true, .. }), "{outcomes:?}");
    let seen = relay.seen.lock().unwrap();
    assert_eq!(seen.allocates, vec![false, true]);
    assert_eq!(seen.permissions.len(), 2, "one a server address: {:?}", seen.permissions);
    assert_eq!(seen.released, 1);
}

#[tokio::test]
async fn a_check_keyed_by_another_password_is_not_taken_for_an_answer() {
    // the server answers only checks under its own password, as rust-server: a row with the wrong one reads no answer
    let new = server(14, 46_400);
    let relay = test_relay(vec![(new, "pw-right-12345678", Server::Checks)], vec![], None).await;
    let outcomes = ping_group(&login(&relay), vec![row("4", new, "pw-wrong-12345678")], &CancellationToken::new()).await;
    assert_eq!(outcomes, vec![("4".to_owned(), Outcome::NoAnswer)]);
}

#[tokio::test]
async fn a_server_the_relay_refuses_is_not_reached_and_the_others_are() {
    let (refused, fine) = (server(15, 46_400), server(16, 46_400));
    let relay = test_relay(
        vec![(refused, "pw-r-12345678901", Server::Checks), (fine, "pw-f-12345678901", Server::Checks)],
        vec![refused],
        None,
    )
    .await;
    let mut outcomes =
        ping_group(&login(&relay), vec![row("r", refused, "pw-r-12345678901"), row("f", fine, "pw-f-12345678901")], &CancellationToken::new()).await;
    outcomes.sort_by(|x, y| x.0.cmp(&y.0));
    assert!(matches!(outcomes[0], (_, Outcome::Answer { .. })), "{outcomes:?}");
    assert_eq!(outcomes[1], ("r".to_owned(), Outcome::NoAnswer));
    assert_eq!(relay.seen.lock().unwrap().checks.get(&refused), None, "no check to a server with no permission");
}

#[tokio::test]
async fn a_refused_allocation_is_no_access_for_every_row() {
    let new = server(17, 46_400);
    let relay = test_relay(vec![(new, "pw-n-12345678901", Server::Checks)], vec![], Some(486)).await;
    let outcomes = ping_group(&login(&relay), vec![row("5", new, "pw-n-12345678901")], &CancellationToken::new()).await;
    assert!(matches!(&outcomes[..], [(_, Outcome::NoAccess { why })] if why.contains("486")), "{outcomes:?}");
}

#[tokio::test]
async fn stop_mid_press_releases_the_allocation_and_says_nothing() {
    let gone = server(18, 46_400);
    let relay = test_relay(vec![(gone, "pw-s-12345678901", Server::Silent)], vec![], None).await;
    let cancel = CancellationToken::new();
    let stop = cancel.clone();
    tokio::spawn(async move {
        tokio::time::sleep(Duration::from_millis(500)).await;
        stop.cancel();
    });
    let started = Instant::now();
    let outcomes = ping_group(&login(&relay), vec![row("6", gone, "pw-s-12345678901")], &cancel).await;
    assert!(outcomes.is_empty(), "{outcomes:?}");
    assert!(started.elapsed() < Duration::from_millis(1_500), "{:?}", started.elapsed());
    assert_eq!(relay.seen.lock().unwrap().released, 1);
}

#[test]
fn a_row_is_read_from_its_line_and_its_outcome_said_as_the_app_reads_it() {
    let target: Target = serde_json::from_str(r#"{"row":"7","peer":"203.0.113.9:46400","password":"pw-1234567890"}"#).unwrap();
    assert!(!target.dion && target.logins.is_none() && target.room.is_empty());
    let dion: Target =
        serde_json::from_str(r#"{"row":"8","peer":"h:1","password":"p","dion":true,"room":"https://dion.vc/event/kqz-mtr-wpa"}"#).unwrap();
    assert!(dion.dion && dion.room.ends_with("kqz-mtr-wpa"));
    assert_eq!(
        Outcome::Answer { ms: 84, hello: false }.event("7"),
        serde_json::json!({"row": "7", "result": "answer", "ms": 84, "by": "check"})
    );
    assert_eq!(Outcome::Answer { ms: 79, hello: true }.event("7")["by"], "hello");
    assert_eq!(Outcome::NoAnswer.event("7")["result"], "no_answer");
    assert_eq!(Outcome::NoAccess { why: "x".into() }.event("7")["result"], "no_access");
    assert_eq!(Outcome::Failed { why: "x".into() }.event("7")["result"], "failed");
}

#[test]
fn a_server_row_pings_through_its_own_unexpired_login() {
    let now = crate::server_logins::now_secs();
    let logins = |until: u64| -> Logins {
        serde_json::from_str(&format!(
            r#"{{"v":1,"groups":[[{{"u":"a","p":"x","a":["turn:192.0.2.1:3478?transport=udp"],"e":{until},"k":"d"}}]]}}"#
        ))
        .unwrap()
    };
    let own = own_login(Some(&logins(now + 600))).unwrap();
    assert_eq!((&*own.username, own.look), ("a", ice::Look::Dion));
    assert!(own_login(Some(&logins(now.saturating_sub(1)))).is_none(), "an expired login is none: the family's guest instead");
    assert!(own_login(None).is_none());
}

/// The e2e server's sessions so far, as its own log says them (ci/e2e-server.sh's LOG): none is made by a press.
fn e2e_sessions() -> Option<usize> {
    let log = std::fs::read_to_string(std::env::var("CSQTT_E2E_SERVER_LOG").ok()?).ok()?;
    Some(log.matches("Created SRTP session").count())
}

/// End to end: a press through a relay that forwards as VK's does reaches ci/e2e-server.sh's server (card 6's, 6a), whose
/// answer to the check times it — and the server makes no session for it (its log, when the run mounts it).
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires ci/e2e-server.sh's server and CSQTT_E2E_PEER"]
async fn e2e_a_press_is_answered_by_the_servers_check_and_makes_no_session() {
    let peer: SocketAddr = std::env::var("CSQTT_E2E_PEER").expect("CSQTT_E2E_PEER is required").parse().unwrap();
    let before = e2e_sessions();
    let relay = test_relay(vec![(peer, "", Server::Real)], vec![], None).await;
    let outcomes = ping_group(&login(&relay), vec![row("e2e", peer, "e2e-local-password-20260830")], &CancellationToken::new()).await;
    assert!(matches!(&outcomes[..], [(_, Outcome::Answer { hello: false, ms })] if *ms < 2_000), "{outcomes:?}");
    tokio::time::sleep(Duration::from_millis(500)).await;
    if let (Some(before), Some(after)) = (before, e2e_sessions()) {
        assert_eq!(after, before, "a press made a session on the server");
    }
    assert_eq!(relay.seen.lock().unwrap().released, 1);
}

/// End to end, a server from before the checks (CSQTT_E2E_OLD_PEER, the run with the shipped 2.5.3): no check answered,
/// its first flight to a hello times it.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires ci/e2e-server.sh started with a server from before the checks and CSQTT_E2E_OLD_PEER"]
async fn e2e_a_server_from_before_the_checks_is_timed_by_its_hello() {
    let Some(peer) = std::env::var("CSQTT_E2E_OLD_PEER").ok().map(|value| value.parse::<SocketAddr>().unwrap()) else {
        eprintln!("skipped: CSQTT_E2E_OLD_PEER (a server from before the checks) is not set");
        return;
    };
    let relay = test_relay(vec![(peer, "", Server::Real)], vec![], None).await;
    let outcomes = ping_group(&login(&relay), vec![row("old", peer, "e2e-local-password-20260830")], &CancellationToken::new()).await;
    assert!(matches!(&outcomes[..], [(_, Outcome::Answer { hello: true, .. })]), "{outcomes:?}");
}
