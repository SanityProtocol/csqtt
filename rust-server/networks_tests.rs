// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//
// Card p3-networks: desired.json's networks through the server's own reconcile and GETCONFs, and the packets of a home behind a
// router through the dataplane's own two functions.

use super::limits_tests::{A, B, C, OLD, Server};
use super::*;

const ROUTER: &str = "h1,o1,w1";

fn one(nets: serde_json::Value) -> serde_json::Value {
    serde_json::json!({ "passwords": [{ "password": "home", "device_limit": 5, "nets": nets }, { "password": "other", "device_limit": 5 }] })
}

fn server() -> Server {
    Server::new(&[("home", "10.66.67.3", Some(5)), ("other", "10.66.67.4", Some(5))], true)
}

/// The networks a stream was told, of every NETWORKS among its lines.
fn told(lines: &[String]) -> Vec<Vec<String>> {
    let read = |line: &String| {
        let message: serde_json::Value = serde_json::from_str(line.strip_prefix("NETWORKS:")?).unwrap();
        assert_eq!((message["version"].as_u64(), message["from"].as_str()), (Some(1), Some("10.66.67.0/24")));
        Some(message["to"].as_array().unwrap().iter().map(|net| net.as_str().unwrap().to_owned()).collect())
    };
    lines.iter().filter_map(read).collect()
}

/// What the server's task tells a router now.
fn tells(server: &mut Server, session: &Arc<Session>, now: Instant) -> Vec<Vec<String>> {
    crate::networks::tell(&server.app, session, now, crate::networks::TELL_AGAIN);
    told(&server.words_for(session.id))
}

pub(super) fn packet(from: [u8; 4], to: [u8; 4]) -> Vec<u8> {
    let mut packet = vec![0u8; 28];
    (packet[0], packet[3], packet[8], packet[9]) = (0x45, 28, 64, 17);
    packet[12..16].copy_from_slice(&from);
    packet[16..20].copy_from_slice(&to);
    packet
}

/// The table as the dataplane was last given it.
fn table(server: &mut Server) -> Option<crate::networks::Table> {
    server.commands().into_iter().filter_map(|command| if let ProtocolCommand::SetNetworks(table) = command { Some(table) } else { None }).last()
}

fn file(server: &Server) -> serde_json::Value {
    crate::networks::report_of(&server.app)
}

#[tokio::test]
async fn a_router_that_may_carries_and_is_told_and_a_phone_is_told_nothing() {
    let mut server = server();
    server.desired_file(one(serde_json::json!(["192.168.10.0/24", "192.168.20.0/24"]))).await;
    assert_eq!(file(&server), serde_json::json!({"home": {"held": ["192.168.10.0/24", "192.168.20.0/24"], "by": ""}}));
    // a phone and an old app: they never say w1
    for device in [A, OLD] {
        let phone = server.connect("home", device, 1).await;
        assert!(phone.line.starts_with("TUNCONF:") && told(&phone.after).is_empty(), "{:?}", phone.after);
    }
    assert_eq!(file(&server)["home"]["by"], "");
    server.says = ROUTER;
    let router = server.connect("home", B, 2).await;
    assert_eq!(told(&router.after), [["192.168.10.0/24", "192.168.20.0/24"]]);
    assert_eq!(file(&server)["home"]["by"], router.ip().as_str());
    // its other streams are told nothing, another password's router that it carries nothing
    assert!(told(&server.stream("home", B, 2, 2, "10").await.after).is_empty());
    assert_eq!(told(&server.connect("other", C, 3).await.after), [Vec::<String>::new()]);
    // w1 without a device id counts for nothing
    let legacy = server.connect("home", OLD, 4).await;
    assert!(legacy.line.starts_with("TUNCONF:") && told(&legacy.after).is_empty());
    assert_eq!(file(&server)["home"]["by"], router.ip().as_str());
}

#[tokio::test]
async fn of_two_routers_the_first_carries_until_it_is_gone() {
    let mut server = server();
    server.says = ROUTER;
    server.desired_file(one(serde_json::json!(["192.168.10.0/24"]))).await;
    let first = server.connect("home", A, 1).await;
    let second = server.connect("home", B, 2).await;
    assert_eq!((told(&first.after), told(&second.after)), (vec![vec!["192.168.10.0/24".to_owned()]], vec![vec![]]));
    // a new stream of the second, or its reconnect, changes nothing
    let second = server.connect("home", B, 3).await;
    assert_eq!(file(&server)["home"]["by"], first.ip().as_str(), "{}", second.line);
    // silent for 30 s, it gives way to the one that is on
    first.session.last_inbound.store((now() - 31) as u64, Ordering::Relaxed);
    crate::networks::settle(&server.app);
    assert_eq!(file(&server)["home"]["by"], second.ip().as_str());
    assert_eq!(tells(&mut server, &second.session, Instant::now()), [["192.168.10.0/24"]]);
    // back again, the first is told that it does not carry
    first.session.last_inbound.store(now() as u64, Ordering::Relaxed);
    crate::networks::settle(&server.app);
    assert_eq!(tells(&mut server, &first.session, Instant::now()), [Vec::<String>::new()]);
    assert_eq!(file(&server)["home"]["by"], second.ip().as_str());
    // both silent, as in a tunnel: the table stays as it is, only «by» is empty
    server.commands();
    for session in [&first.session, &second.session] {
        session.last_inbound.store((now() - 31) as u64, Ordering::Relaxed);
    }
    crate::networks::settle(&server.app);
    assert!(server.commands().is_empty());
    assert_eq!(file(&server), serde_json::json!({"home": {"held": ["192.168.10.0/24"], "by": ""}}));
}

#[tokio::test]
async fn a_router_hears_the_same_again_each_minute_and_whenever_it_asks_anew() {
    let mut server = server();
    server.says = ROUTER;
    server.desired_file(one(serde_json::json!(["192.168.10.0/24"]))).await;
    let router = server.connect("home", A, 1).await;
    let (start, networks) = (Instant::now(), vec![vec!["192.168.10.0/24".to_owned()]]);
    assert_eq!(told(&router.after), networks);
    assert!(tells(&mut server, &router.session, start + Duration::from_secs(58)).is_empty());
    assert_eq!(tells(&mut server, &router.session, start + Duration::from_secs(61)), networks);
    assert!(tells(&mut server, &router.session, start + Duration::from_secs(62)).is_empty());
    // its GETCONF again in the same session: the answer was lost, and the networks with it
    let line = format!("GETCONF:9000|home|1|salt-1|1|10|caps={ROUTER}|dev={:032x}", A.unwrap());
    process_control_payload(&server.app, &router.session, line.as_bytes()).await.unwrap();
    assert_eq!(told(&server.words_for(router.session.id)), networks);
}

#[tokio::test]
async fn the_nodes_file_is_put_right_and_an_old_one_never_speaks_for_a_new_server() {
    let server = server();
    let path = server.app.config_dir.join(crate::networks::FILE);
    let there = || serde_json::from_slice::<serde_json::Value>(&std::fs::read(&path).unwrap()).unwrap();
    std::fs::write(&path, "of the server before").unwrap();
    crate::networks::forget_file(&server.app.config_dir);
    assert!(!path.exists());
    crate::networks::keep_file(&server.app).unwrap();
    assert_eq!(there(), serde_json::json!({}), "without networks too: it says that the server can");
    server.desired_file(one(serde_json::json!(["192.168.10.0/24"]))).await;
    crate::networks::keep_file(&server.app).unwrap();
    let networks = serde_json::json!({"home": {"held": ["192.168.10.0/24"], "by": ""}});
    assert_eq!(there(), networks);
    // deleted or written over by hand
    std::fs::remove_file(&path).unwrap();
    crate::networks::keep_file(&server.app).unwrap();
    assert_eq!(there(), networks);
    std::fs::write(&path, "{").unwrap();
    crate::networks::keep_file(&server.app).unwrap();
    assert_eq!(there(), networks);
    // right, it is not written again: the directory of a write that must fail is not even looked at
    let blocked = path.with_file_name("networks.json.tmp");
    std::fs::create_dir(&blocked).unwrap();
    crate::networks::keep_file(&server.app).unwrap();
    server.desired_file(one(serde_json::json!([]))).await;
    assert!(crate::networks::keep_file(&server.app).is_err());
    std::fs::remove_dir(&blocked).unwrap();
    crate::networks::keep_file(&server.app).unwrap();
    assert_eq!(there(), serde_json::json!({}));
}

#[tokio::test]
async fn a_change_reaches_the_dataplane_and_the_router_and_the_same_file_does_not() {
    let mut server = server();
    server.says = ROUTER;
    let router = server.connect("home", A, 1).await;
    assert_eq!(told(&router.after), [Vec::<String>::new()], "a router with nothing to carry is told so");
    server.commands();
    server.desired_file(one(serde_json::json!(["192.168.10.0/24"]))).await;
    let ip = *lock_unpoison(&router.session.tunnel_ip);
    let now = table(&mut server).expect("the dataplane is told");
    assert!(now.passes(&packet([192, 168, 10, 7], [10, 66, 67, 9]), ip));
    assert_eq!(tells(&mut server, &router.session, Instant::now()), [["192.168.10.0/24"]]);
    server.desired_file(one(serde_json::json!(["192.168.10.0/24"]))).await;
    crate::networks::tell(&server.app, &router.session, Instant::now(), crate::networks::TELL_AGAIN);
    assert!(server.commands().is_empty(), "nothing changed, nothing is sent");
    // taken away, or the password switched off: nothing is held any more
    server.desired_file(one(serde_json::json!([]))).await;
    assert_eq!((table(&mut server), file(&server)), (Some(Default::default()), serde_json::json!({})));
    server.desired_file(one(serde_json::json!(["192.168.10.0/24"]))).await;
    assert!(table(&mut server).is_some());
    server.desired_file(serde_json::json!({"passwords": [{"password": "home", "is_deactivated": true, "nets": ["192.168.10.0/24"]}]})).await;
    assert_eq!((table(&mut server), file(&server)), (Some(Default::default()), serde_json::json!({})));
}

#[tokio::test]
async fn an_address_that_goes_to_another_password_takes_no_network_along() {
    let mut server = server();
    server.says = ROUTER;
    server.desired_file(one(serde_json::json!(["192.168.10.0/24"]))).await;
    let router = server.connect("home", A, 1).await;
    let ip = *lock_unpoison(&router.session.tunnel_ip);
    assert!(server.last_table.clone().unwrap().passes(&packet([192, 168, 10, 7], [10, 66, 67, 9]), ip));
    server.stop(&router);
    // the panel gives the address to another password
    {
        let mut db = server.app.db.write().await;
        db.passwords.get_mut("home").unwrap().ip = "10.66.67.9".into();
        db.passwords.get_mut("other").unwrap().ip = router.ip();
    }
    let other = server.connect("other", B, 2).await;
    assert_eq!(other.ip(), router.ip());
    assert!(!server.last_table.clone().unwrap().passes(&packet([192, 168, 10, 7], [10, 66, 67, 9]), ip));
    // the table that no longer names the first router's address went out ahead of the newcomer's tunnel
    let sent = other.commands;
    let (cleared, opened) = (
        sent.iter().position(|command| *command == "SetNetworks").expect("the table is settled"),
        sent.iter().position(|command| *command == "ActivateTunnel").expect("the tunnel opens"),
    );
    assert!(cleared < opened, "{sent:?}");
    assert_eq!(file(&server)["home"]["by"], "");
}

#[tokio::test]
async fn what_is_no_network_is_not_held_and_holds_back_no_password() {
    let server = server();
    for nets in [
        serde_json::json!("192.168.10.0/24"),
        serde_json::json!({"a": 1}),
        serde_json::json!([7, "", "192.168.10.0", "192.168.10.1/24", "0.0.0.0/0", "192.168.10.0/33", "fd00::/64", "10.66.67.0/24", "10.66.0.0/16", "10.66.67.5/32"]),
    ] {
        server.desired_file(one(nets.clone())).await;
        assert_eq!(file(&server), serde_json::json!({}), "{nets}");
        assert!(server.app.db.read().await.passwords.contains_key("home"));
    }
    // of two that overlap the first is held, in one password and between two; no more than 8 are read
    let many: Vec<String> = (0..9).map(|n| format!("172.16.{n}.0/24")).collect();
    let both = serde_json::json!({"passwords": [
        {"password": "home", "nets": ["192.168.0.0/16", "192.168.10.0/24", "10.1.2.3/32"]},
        {"password": "other", "nets": ["10.1.0.0/16", "10.2.0.0/16"]},
        {"password": "many", "nets": many},
    ]});
    server.desired_file(both).await;
    let held = file(&server);
    assert_eq!(held["home"]["held"], serde_json::json!(["192.168.0.0/16", "10.1.2.3/32"]));
    assert_eq!(held["other"]["held"], serde_json::json!(["10.2.0.0/16"]));
    assert_eq!(held["many"]["held"].as_array().unwrap().len(), 8);
}

#[tokio::test]
async fn a_dataplane_made_anew_starts_with_the_networks_the_server_has() {
    let mut server = server();
    server.says = ROUTER;
    server.desired_file(one(serde_json::json!(["192.168.10.0/24"]))).await;
    let router = server.connect("home", A, 1).await;
    let shared = EngineShared {
        global_up: Default::default(),
        global_down: Default::default(),
        ended_traffic: Default::default(),
        ice_lock: Default::default(),
        dtls_only: Default::default(),
        ice_unknown: Default::default(),
        networks: server.app.networks.clone(),
    };
    let engine = ProtocolEngine::new(Default::default(), HashMap::new(), mpsc::channel(1).0, Default::default(), shared);
    assert_eq!(Some(&engine.networks), server.last_table.as_ref());
    assert!(engine.networks.passes(&packet([192, 168, 10, 7], [10, 66, 67, 9]), *lock_unpoison(&router.session.tunnel_ip)));
}

/// Keeps what is written to the TUN and which device's packets were asked to go down.
#[derive(Default)]
pub(super) struct Kept {
    pub(super) tun: Vec<Vec<u8>>,
    down: std::cell::RefCell<Vec<usize>>,
}

impl PacketOutput for Kept {
    fn client_data_headroom(&self, key: usize, _: usize, _: usize) -> usize {
        self.down.borrow_mut().push(key);
        0
    }

    fn send_udp_prioritized<F>(&mut self, _: SocketAddr, _: Option<IpAddr>, _: bool, _: bool, _: F) -> bool
    where
        F: FnOnce(&mut crate::packet::PacketBuf) -> bool,
    {
        false
    }

    fn send_udp_client_with_headroom<F>(&mut self, _: usize, _: SocketAddr, _: Option<IpAddr>, _: bool, _: bool, _: usize, _: F) -> bool
    where
        F: FnOnce(&mut crate::packet::PacketBuf) -> bool,
    {
        false
    }

    fn request_udp_flush(&mut self) {}

    fn write_tun(&mut self, packet: &[u8]) -> bool {
        self.tun.push(packet.to_vec());
        true
    }
}

#[tokio::test]
async fn a_home_packet_passes_only_from_its_router_and_only_towards_the_tunnel() {
    let mut server = server();
    server.says = ROUTER;
    server.desired_file(one(serde_json::json!(["192.168.10.0/24", "172.20.0.0/16"]))).await;
    server.connect("home", A, 1).await;
    let table = server.last_table.clone().expect("the router's connection settles the table");
    let (mut engine, _events) = super::tests::fixture_engine("wire-password");
    let mut slots = Vec::new();
    for (n, last) in [(1u16, 3u8), (2, 4)] {
        let peer = SocketAddr::from(([198, 51, 100, 30], 47000 + n));
        engine.setup_budget = 10;
        engine.handle_unknown_legacy(peer, None, &super::tests::fixture_wire());
        let (slot, id) = engine.sessions.iter().find(|(_, session)| session.peer == peer).map(|(slot, session)| (slot, session.id)).unwrap();
        // the test's two sessions are one password's: each keeps the address it is given
        assert!(engine.activate_tunnel(id, [10, 66, 67, last], u64::from(n), n, 20));
        slots.push(slot);
    }
    let (router, phone) = (slots[0], slots[1]);
    let (home, client) = ([192, 168, 10, 7], [10, 66, 67, 4]);
    let up = |engine: &mut ProtocolEngine, slot: usize, packet: &[u8]| {
        let mut sink = Kept::default();
        engine.write_ingress_packet(slot, packet, &mut sink);
        sink.tun.len()
    };
    let down = |engine: &mut ProtocolEngine, to: [u8; 4]| {
        let mut sink = Kept::default();
        engine.handle_tun_packet(&mut packet([10, 66, 67, 1], to), &mut sink);
        sink.down.into_inner()
    };
    assert_eq!((up(&mut engine, router, &packet(home, client)), down(&mut engine, home)), (0, vec![]), "before the table nothing is a home's");
    engine.on_command(ProtocolCommand::SetNetworks(table), &mut Kept::default());
    for (slot, from, to, passes) in [
        (router, [10, 66, 67, 3], [8, 8, 8, 8], 1), // its own address: anywhere, as before
        (router, home, client, 1),
        (router, home, [10, 66, 67, 1], 1), // the node's tunnel address: everybody of other interfaces
        (router, [172, 20, 255, 255], client, 1),
        (router, home, [8, 8, 8, 8], 0),       // a home address past the node's rules
        (router, home, [10, 66, 68, 4], 0),    // another tunnel
        (router, [192, 168, 11, 7], client, 0), // no network of its
        (router, client, [8, 8, 8, 8], 0),     // another client's address
        (phone, home, [10, 66, 67, 3], 0),     // the network is another device's
        (phone, client, [8, 8, 8, 8], 1),
    ] {
        let (before, dropped) = (engine.sessions[slot].up_total, engine.uplink_source_drops);
        assert_eq!(up(&mut engine, slot, &packet(from, to)), passes, "{from:?} to {to:?}");
        assert_eq!(engine.sessions[slot].up_total - before, 28 * passes as u64, "a home's traffic counts as its router's");
        assert_eq!(engine.uplink_source_drops - dropped, 1 - passes as u64, "a refused one is counted");
    }
    // one datagram with a forged packet between two good ones: only the forged one goes
    let mixed = [packet(home, client), packet([192, 168, 11, 7], client), packet([10, 66, 67, 3], client)].concat();
    assert_eq!(up(&mut engine, router, &mixed), 2);
    // a packet too long for one datagram comes in pieces and is judged whole
    for (id, (from, passes)) in [(home, 1), ([192, 168, 11, 7], 0)].into_iter().enumerate() {
        let mut long = packet(from, client);
        long.resize(1300, 7);
        long[2..4].copy_from_slice(&1300u16.to_be_bytes());
        let mut pieces = Vec::new();
        crate::wire_protocol::fragment_packet(id as u16, &long, |piece| pieces.push(piece.to_vec()));
        assert!(pieces.len() > 1);
        assert_eq!(pieces.iter().map(|piece| up(&mut engine, router, piece)).sum::<usize>(), passes, "{from:?}");
    }
    assert_eq!(down(&mut engine, home), [3]);
    assert_eq!(down(&mut engine, [172, 20, 0, 0]), [3]);
    assert_eq!(down(&mut engine, client), [4]);
    for stranger in [[192, 168, 9, 255], [192, 168, 11, 0], [172, 19, 255, 255], [172, 21, 0, 0], [8, 8, 8, 8]] {
        assert!(down(&mut engine, stranger).is_empty(), "{stranger:?}");
    }
}

#[tokio::test]
async fn a_stream_without_a_getconf_opens_no_home_of_an_address_a_router_had() {
    let mut server = server();
    server.says = ROUTER;
    server.desired_file(one(serde_json::json!(["192.168.10.0/24"]))).await;
    let router = server.connect("home", A, 1).await;
    let other = server.connect("other", B, 2).await;
    server.commands();
    // a tunnel packet is the first thing the other password's stream brings, and its address is the one the router had
    server.stop(&router);
    let ip = *lock_unpoison(&router.session.tunnel_ip);
    *lock_unpoison(&other.session.tunnel_ip) = ip;
    other.session.has_tunnel.store(false, Ordering::Release);
    ensure_control_tunnel(&server.app, &other.session).await.unwrap();
    let told = server.commands();
    let place = |wanted: fn(&ProtocolCommand) -> bool| told.iter().position(wanted).expect("told");
    assert!(place(|command| matches!(command, ProtocolCommand::SetNetworks(_))) < place(|command| matches!(command, ProtocolCommand::ActivateTunnel { .. })));
    assert!(!server.last_table.clone().unwrap().passes(&packet([192, 168, 10, 7], [10, 66, 67, 9]), ip));
}
