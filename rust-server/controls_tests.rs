// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//
// Card p3-controls-server: what a client is told, refused and bound to under the owner's controls — GETCONFs through the
// server's own handler, on limits_tests.rs's server.

use super::limits_tests::{A, B, Answer, C, OLD, Server, full_pool, pool};
use super::*;
use crate::owner_controls::ClientSet;

/// 2.6.0's words, and those of an app that follows the restrictions
const V260: &str = "h1,c1,r1,i1,n1";
const FOLLOWS: &str = "h1,c1,r1,i1,n1,o1";

/// The message of one kind sent after the connect line, put together from its chunks as the client does.
fn message(answer: &Answer, kind: &str) -> Option<serde_json::Value> {
    use base64::Engine;
    use std::io::Read;
    let whole: String = answer
        .after
        .iter()
        .filter_map(|line| line.strip_prefix(kind)?.strip_prefix(':'))
        .filter(|rest| rest.as_bytes()[0].is_ascii_digit())
        .map(|rest| rest.splitn(3, ':').nth(2).unwrap())
        .collect();
    if whole.is_empty() {
        return None;
    }
    let packed = base64::engine::general_purpose::STANDARD.decode(whole).unwrap();
    let mut json = String::new();
    flate2::read::GzDecoder::new(&packed[..]).read_to_string(&mut json).unwrap();
    Some(serde_json::from_str(&json).unwrap())
}

async fn bound(server: &Server, password: &str) -> Vec<(u128, i64)> {
    server.app.db.read().await.passwords[password].bound.iter().map(|bound| (bound.device, bound.bound_at)).collect()
}

async fn desired_with(server: &Server, controls: serde_json::Value, unbind: serde_json::Value) {
    let mut file = controls;
    file["passwords"] = serde_json::json!([{"password": "alice", "device_limit": 1, "unbind": unbind}]);
    server.desired_file(file).await;
}

fn unbind_text(device: Option<u128>, bound_at: i64) -> String {
    format!("{}@{bound_at}", crate::owner_controls::device_hex(device.unwrap()))
}

fn forced_rule() -> crate::model::RoutingRule {
    crate::model::RoutingRule { id: "r".into(), name: "Свои".into(), direct_domains: vec!["ya.ru".into()], forced: true, ..Default::default() }
}

#[tokio::test]
async fn with_nothing_set_every_client_is_answered_as_before_and_nothing_is_bound() {
    for by_swg in [false, true] {
        let mut server = Server::new(&[("alice", "10.66.67.3", Some(1))], by_swg);
        {
            let mut db = server.app.db.write().await;
            db.passwords.get_mut("alice").unwrap().vk_hashes = "abcdefghijklmnop".into();
            let rule = crate::model::RoutingRule { forced: false, ..forced_rule() };
            db.routing_rules.insert("r".into(), rule);
            db.passwords.get_mut("alice").unwrap().routing_rule_id = "r".into();
        }
        for (says, device) in [("h1", OLD), (V260, A)] {
            server.says = says;
            let answer = server.connect("alice", device, 1).await;
            assert_eq!(answer.ip(), pool(3));
            if device.is_some() {
                assert_eq!(message(&answer, "HASHES").unwrap(), serde_json::json!({"version": 1, "hashes": ["abcdefghijklmnop"]}));
            }
            let rule = serde_json::json!({
                "version": 2, "name": "Свои", "mode": "blacklist", "is_whitelist": false, "packages": [], "domains_mode": "blacklist",
                "domains_is_whitelist": false, "domains": ["ya.ru"], "template_domains": false, "ip_mode": "blacklist",
                "ip_is_whitelist": false, "ips": []
            });
            assert_eq!(message(&answer, "ROUTING").unwrap(), rule);
            server.stop(&answer);
        }
        assert!(bound(&server, "alice").await.is_empty());
    }
}

#[tokio::test]
async fn a_forced_rule_and_the_client_settings_reach_only_an_app_that_said_the_word() {
    let mut server = Server::new(&[("alice", "10.66.67.3", Some(1))], true);
    {
        let mut db = server.app.db.write().await;
        db.routing_rules.insert("r".into(), forced_rule());
        db.passwords.get_mut("alice").unwrap().routing_rule_id = "r".into();
        db.client_set = ClientSet { calls: true, streams: Some(0), lan: Some(false), ..Default::default() };
    }
    server.says = V260;
    let old = server.connect("alice", A, 1).await;
    assert!(message(&old, "ROUTING").unwrap().get("forced").is_none(), "2.6.0 is told nothing new");
    assert!(message(&old, "HASHES").is_none(), "no links, so no message, as before");
    let as_before = ":stream-v1:workers=";
    let (address, words) = old.line.split_once(as_before).unwrap();
    assert!(address.starts_with("TUNCONF:10.66.67.3:"), "{address}");
    assert_eq!(words.split_once(':').unwrap().1, "keep-v1:call-v1:rtp-v1:ice-v1", "2.6.0's line to the byte");
    server.stop(&old);

    server.says = FOLLOWS;
    let new = server.connect("alice", A, 2).await;
    assert_eq!(message(&new, "ROUTING").unwrap()["forced"], true);
    // the connect line says both follow, so one lost on the way is no rule taken away (card p3-core-words)
    assert!(new.line.ends_with(":says-set:says-rule"), "{}", new.line);
    assert_eq!(
        message(&new, "HASHES").unwrap(),
        serde_json::json!({"version": 1, "hashes": [], "set": {"calls": true, "streams": 0, "lan": false}, "calls": "own", "no_dns": true}),
        "the way the server is on is said beside the set: the phone's link can name another"
    );
    let second = server.stream("alice", A, 2, 2, "10").await;
    assert!(message(&second, "HASHES").is_none() && !second.line.contains("says"), "once a run, on worker 1");
    server.stop(&new);

    server.app.db.write().await.passwords.get_mut("alice").unwrap().routing_rule_id.clear();
    let gone = server.connect("alice", A, 7).await;
    assert!(gone.line.ends_with(":says-set") && message(&gone, "ROUTING").is_none(), "{}", gone.line);
    server.stop(&gone);

    server.app.db.write().await.vk_calls = crate::model::VK_CALLS_SERVER.to_owned();
    let moved = server.connect("alice", A, 5).await;
    let said = message(&moved, "HASHES").unwrap();
    assert_eq!(said["calls"], "server");
    assert!(said.get("prov").is_none(), "a provider that is not fixed is said with links alone, as before");
    server.stop(&moved);
    {
        let mut db = server.app.db.write().await;
        db.client_set.prov = true;
        db.prov = crate::model::PROV_DION.to_owned();
    }
    let dion = server.connect("alice", A, 6).await;
    assert_eq!(message(&dion, "HASHES").unwrap()["prov"], "dion", "under «С сервера» too, where no link says it");
    server.stop(&dion);

    // nothing fixed any more: said, or the app would hold to the old settings
    server.app.db.write().await.client_set = ClientSet::default();
    let none = server.connect("alice", A, 3).await;
    let message_none = message(&none, "HASHES").unwrap();
    assert_eq!(message_none["set"], serde_json::json!({}));
    assert!(message_none.get("calls").is_none(), "a way that is not fixed is not said");
    // the owner's own key is told them too
    let owner = server.connect("owner-main-password", B, 4).await;
    assert_eq!(message(&owner, "HASHES").unwrap()["set"], serde_json::json!({}));
}

/// Card p3-dns-word: the owner's word on the way through DNS goes with every set, both ways and as the logins say it, whatever the
/// way of calls; 2.6.0 and older are told nothing.
#[tokio::test]
async fn the_word_on_the_dns_way_is_said_with_the_settings_there_and_back() {
    for by_swg in [false, true] {
        let mut server = Server::new(&[("alice", "10.66.67.3", Some(1))], by_swg);
        server.app.db.write().await.passwords.get_mut("alice").unwrap().vk_hashes = "abcdefghijklmnop".into();
        let mut generation = 0;
        for way in [crate::model::VK_CALLS_SERVER, crate::model::VK_CALLS_HASHES, "own"] {
            server.app.db.write().await.vk_calls = way.to_owned();
            for off in [false, true, false] {
                {
                    // under swg-panel the word is the node's (card p3-dns-swg), and the store's own switch has no say
                    let mut db = server.app.db.write().await;
                    db.net_dns_off = off != by_swg;
                    let given = crate::dns_listener::Given { at: "192.0.2.1:5453".parse().unwrap(), zones: vec![[203, 0, 113, 7].into()] };
                    db.swg_net_dns = (by_swg && !off).then_some(given);
                }
                for says in ["h1", V260, FOLLOWS] {
                    server.says = says;
                    generation += 1;
                    let answer = server.connect("alice", A, generation).await;
                    let said = message(&answer, "HASHES").unwrap();
                    let word = (says == FOLLOWS).then(|| serde_json::json!(off));
                    assert_eq!(said.get("no_dns"), word.as_ref(), "{way} {off} {says}: {said}");
                    server.stop(&answer);
                }
            }
        }
    }
}

/// Card p3-core-words: a rule of 500 entries a list goes out a few pieces at a time on its own — the connect line, the settings
/// and the messages are not behind it, the handler does not wait for it, and it ends with its session.
#[tokio::test(start_paused = true)]
async fn a_long_rule_is_paced_behind_the_short_words() {
    let mut server = Server::new(&[("alice", "10.66.67.3", Some(1))], true);
    {
        let mut db = server.app.db.write().await;
        let name = |i: usize| (0..5u8).map(|n| crate::owner_controls::device_hex(rand::random::<u128>() ^ (i as u128 + u128::from(n)))).collect::<Vec<_>>().join(".");
        let rule = crate::model::RoutingRule { direct_domains: (0..500).map(name).collect(), ..forced_rule() };
        db.routing_rules.insert("r".into(), rule);
        db.passwords.get_mut("alice").unwrap().routing_rule_id = "r".into();
        db.client_set = ClientSet { calls: true, ..Default::default() };
    }
    server.says = FOLLOWS;
    let started = tokio::time::Instant::now();
    let mut answer = server.connect("alice", A, 1).await;
    assert!(started.elapsed() < CHUNKS_PAUSE * 2, "the answer waits for no piece: {:?}", started.elapsed());
    assert!(message(&answer, "HASHES").is_some());
    let first = |kind: &str| answer.after.iter().position(|line| line.starts_with(kind)).unwrap();
    assert!(first("HASHES:") < first("ROUTING:"));
    assert!(message(&answer, "NOTICE").is_some(), "nor do the messages wait");
    assert_eq!(answer.after.iter().filter(|line| line.starts_with("ROUTING:")).count(), CHUNKS_AT_ONCE + 1, "START and the first pieces");
    while !answer.after.iter().any(|line| line.starts_with("ROUTING:FINISH")) {
        tokio::time::sleep(CHUNKS_PAUSE).await;
        let next = server.words_for(answer.session.id);
        assert!(next.len() <= CHUNKS_AT_ONCE + 1, "{}", next.len());
        answer.after.extend(next);
        assert!(started.elapsed() < Duration::from_secs(10));
    }
    assert_eq!(message(&answer, "ROUTING").unwrap()["domains"].as_array().unwrap().len(), 500);

    // a session that is gone takes no more of them
    let gone = server.connect("alice", A, 2).await;
    server.app.sessions.remove(&gone.session.id);
    tokio::time::sleep(CHUNKS_PAUSE * 2).await;
    server.words_for(gone.session.id);
    tokio::time::sleep(CHUNKS_PAUSE * 4).await;
    assert!(server.words_for(gone.session.id).is_empty());
}

/// Which refusal each kind of client gets: every word here is one its own core calls `FATAL_AUTH`, on which its app ends the run
/// (shown with the released cores on the card's rig).
#[tokio::test]
async fn each_kind_of_client_gets_a_refusal_it_stops_on() {
    for (strict, bind, says, device, refusal) in [
        (true, false, "h1", OLD, "DENIED:deactivated"),
        (true, false, V260, A, "DENIED:deactivated"),
        (true, false, FOLLOWS, OLD, "DENIED:deactivated"),
        (false, true, "h1", OLD, "DENIED:deactivated"),
        (false, true, V260, A, "DENIED:device_limit"),
        (false, true, FOLLOWS, A, "DENIED:device_bound"),
        (true, true, V260, A, "DENIED:deactivated"),
        (true, true, FOLLOWS, A, "DENIED:device_bound"),
    ] {
        let mut server = Server::new(&[("alice", "10.66.67.3", Some(1))], true);
        {
            let mut db = server.app.db.write().await;
            (db.strict_apps, db.bind_devices) = (strict, bind);
            if bind {
                assert!(db.bind_device("alice", B.unwrap(), true, 1_000));
            }
        }
        server.says = says;
        let answer = server.connect("alice", device, 1).await;
        assert_eq!(answer.line, refusal, "strict={strict} bind={bind} says={says} device={device:?}");
        assert!(!server.on(&answer) && answer.after.is_empty());
        // the owner's main password is exempt from both switches
        assert!(server.connect("owner-main-password", device, 2).await.line.starts_with("TUNCONF:"));
    }
}

#[tokio::test]
async fn an_app_that_follows_is_let_in_and_the_switch_going_on_cuts_only_the_others() {
    let mut server = Server::new(&[("alice", "10.66.67.3", Some(3)), ("bob", "10.66.67.4", Some(1))], true);
    let old = server.connect("bob", A, 1).await;
    let owner = server.connect("owner-main-password", A, 2).await;
    server.says = FOLLOWS;
    let new = server.connect("alice", A, 3).await;
    let second = server.stream("alice", A, 3, 2, "10").await;
    let file = |on: bool| serde_json::json!({"strict_apps": on, "passwords": [{"password": "alice", "device_limit": 3}, {"password": "bob"}]});
    server.desired_file(file(true)).await;
    assert!(!server.on(&old), "admitted without the word");
    assert!(server.on(&new) && server.on(&second) && server.on(&owner));
    assert!(server.connect("alice", B, 4).await.line.starts_with("TUNCONF:"));
    // off again: as before
    server.desired_file(file(false)).await;
    server.says = V260;
    assert_eq!(server.connect("bob", A, 5).await.ip(), pool(4));
}

#[tokio::test]
async fn a_key_is_held_by_the_first_devices_and_a_stranger_never_makes_them_give_way() {
    for by_swg in [false, true] {
        let mut server = Server::new(&[("alice", "10.66.67.3", Some(1)), ("bob", "10.66.67.4", Some(2))], by_swg);
        server.app.db.write().await.bind_devices = true;
        let a = server.connect("alice", A, 1).await;
        assert_eq!(bound(&server, "alice").await.len(), 1);
        // under swg-panel the newest device replaces the one of a key of one: not a bound one
        assert_eq!(server.connect("alice", B, 2).await.line, "DENIED:device_limit", "by_swg={by_swg}");
        assert!(server.on(&a));
        // off for a day, it is still its place
        server.stop(&a);
        assert_eq!(server.connect("alice", B, 3).await.line, "DENIED:device_limit");
        assert_eq!(server.connect("alice", A, 4).await.ip(), pool(3));
        // two places: the first two
        server.connect("bob", A, 5).await;
        let b = server.connect("bob", B, 6).await;
        server.stop(&b);
        assert_eq!(server.connect("bob", C, 7).await.line, "DENIED:device_limit");
        assert_eq!(bound(&server, "bob").await.iter().map(|bound| bound.0).collect::<Vec<_>>(), [0xa, 0xb]);
        // a lowered limit unbinds nobody; how many are on at once is the limit's as before
        server.app.db.write().await.passwords.get_mut("bob").unwrap().device_limit = Some(1);
        assert_eq!(server.connect("bob", C, 8).await.line, "DENIED:device_limit");
        assert_eq!(bound(&server, "bob").await.len(), 2);
        server.every_address_is_one_devices().await;
    }
}

#[tokio::test]
async fn two_newcomers_at_the_same_moment_never_share_a_place() {
    for _ in 0..20 {
        let server = Server::new(&[("alice", "10.66.67.3", Some(1))], true);
        server.app.db.write().await.bind_devices = true;
        let mut tasks = Vec::new();
        for id in 1..=8u64 {
            let app = server.app.clone();
            let line = format!("GETCONF:9000|alice|{id}|salt-{id}|1|10|caps=h1|dev={id:032x}");
            let (.., key) = parse_getconf_identity(line.as_bytes()).unwrap();
            let address = SocketAddr::from(([198, 51, 100, 1], 20_000 + id as u16));
            let session = Session::new(id, address, "alice", key, id, &format!("salt-{id}"), false, Arc::new(AtomicBool::new(false)), now() as u64);
            app.sessions.insert(id, session.clone());
            tasks.push(tokio::spawn(async move { process_control_payload(&app, &session, line.as_bytes()).await.unwrap() }));
        }
        for task in tasks {
            task.await.unwrap();
        }
        let places = bound(&server, "alice").await;
        assert_eq!(places.len(), 1);
        let on: Vec<u64> = server.app.sessions.iter().map(|session| session.id).collect();
        assert_eq!(on, [places[0].0 as u64], "the bound one alone is on");
    }
}

#[tokio::test]
async fn an_unbind_frees_one_exact_place_and_its_device_rests_ten_minutes() {
    let mut server = Server::new(&[("alice", "10.66.67.3", Some(1))], true);
    let on = || serde_json::json!({"bind_devices": true});
    desired_with(&server, on(), serde_json::json!([])).await;
    let a = server.connect("alice", A, 1).await;
    let (_, bound_at) = bound(&server, "alice").await[0];
    // another moment, another device, junk: nothing
    desired_with(&server, on(), serde_json::json!([unbind_text(A, bound_at - 1), unbind_text(B, bound_at), "junk", "x@1", ""])).await;
    assert!(server.on(&a) && bound(&server, "alice").await.len() == 1);

    desired_with(&server, on(), serde_json::json!([unbind_text(A, bound_at)])).await;
    assert!(!server.on(&a), "its sessions end");
    assert!(bound(&server, "alice").await.is_empty());
    assert_eq!(server.connect("alice", A, 1).await.line, "DENIED:device_limit", "its app comes back by itself, first");
    // ten minutes on, the place still free, it may have it again
    let unbound_at = |server: &Server, ago: i64| {
        server.app.db.try_write().unwrap().unbound_at.insert(("alice".into(), A.unwrap()), now() - ago);
    };
    unbound_at(&server, 595);
    assert_eq!(server.connect("alice", A, 1).await.line, "DENIED:device_limit");
    // the panel repeats the unbind until it sees it done: the wait does not start again
    desired_with(&server, on(), serde_json::json!([unbind_text(A, bound_at)])).await;
    unbound_at(&server, 600);
    let again = server.connect("alice", A, 1).await;
    assert_eq!(again.ip(), pool(3));
    // bound anew at another moment: the old unbind, still in the file, does not touch it
    server.app.db.write().await.passwords.get_mut("alice").unwrap().bound[0].bound_at = bound_at + 600;
    desired_with(&server, on(), serde_json::json!([unbind_text(A, bound_at)])).await;
    assert!(server.on(&again) && bound(&server, "alice").await.len() == 1);
    // and a new phone takes a freed place at once
    desired_with(&server, on(), serde_json::json!([unbind_text(A, bound_at + 600)])).await;
    assert_eq!(server.connect("alice", B, 2).await.ip(), pool(3));
    // off: nothing is remembered, nobody is cut
    let b = server.connect("alice", B, 3).await;
    desired_with(&server, serde_json::json!({}), serde_json::json!([])).await;
    assert!(server.on(&b) && bound(&server, "alice").await.is_empty());
    assert!(server.app.db.read().await.unbound_at.is_empty());
    assert_eq!(server.connect("alice", A, 4).await.ip(), pool(3));
}

#[tokio::test]
async fn binding_goes_on_without_cutting_anyone_and_last_at_is_a_runs_start() {
    let mut server = Server::new(&[("alice", "10.66.67.3", Some(1))], true);
    let a = server.connect("alice", A, 1).await;
    desired_with(&server, serde_json::json!({"bind_devices": true}), serde_json::json!([])).await;
    assert!(server.on(&a) && bound(&server, "alice").await.is_empty());
    // its next stream takes the place
    server.stream("alice", A, 1, 2, "10").await;
    assert_eq!(bound(&server, "alice").await.len(), 1);
    let last_at = |server: &Server| server.app.db.try_read().unwrap().passwords["alice"].bound[0].last_at;
    server.app.db.write().await.passwords.get_mut("alice").unwrap().bound[0].last_at = 5;
    server.stream("alice", A, 1, 3, "10").await;
    assert_eq!(last_at(&server), 5, "a further stream of the run writes nothing");
    server.connect("alice", A, 2).await;
    assert!(last_at(&server) > 5);
}

#[tokio::test]
async fn a_deleted_keys_bindings_go_with_it_and_a_restart_keeps_the_rest() {
    let mut server = Server::new(&[("alice", "10.66.67.3", Some(1)), ("bob", "10.66.67.4", Some(1))], true);
    {
        let mut db = server.app.db.write().await;
        (db.strict_apps, db.bind_devices) = (true, true);
        db.client_set = ClientSet { prov: true, streams: Some(16), lan: Some(true), dns: true, calls: false };
        db.words_since = 77;
        db.routing_rules.insert("r".into(), forced_rule());
    }
    server.says = FOLLOWS;
    server.connect("alice", A, 1).await;
    server.connect("bob", B, 2).await;
    let dir = server.app.config_dir.join("restart");
    std::fs::create_dir_all(&dir).unwrap();
    crate::model::save_database(&dir, &*server.app.db.read().await).unwrap();
    let mut db = crate::model::load_database(&dir).unwrap();
    {
        let was = server.app.db.read().await;
        assert!(db.strict_apps && db.bind_devices && db.words_since == 77);
        assert_eq!(db.client_set, was.client_set);
        assert_eq!(db.routing_rules["r"], forced_rule());
        assert_eq!(db.passwords["alice"].bound, was.passwords["alice"].bound);
        assert_eq!(db.passwords["bob"].bound[0].device, 0xb);
    }
    // 2.6.0, run on the store in between, deletes a key and leaves its bindings: at load they are dropped, as is a row of junk
    db.passwords.remove("alice");
    crate::model::save_database(&dir, &db).unwrap();
    let store = rusqlite::Connection::open(dir.join("csqtt.db")).unwrap();
    store.execute("INSERT INTO bound_devices VALUES ('alice', '0000000000000000000000000000000a', 1, 1)", []).unwrap();
    store.execute("INSERT INTO bound_devices VALUES ('bob', 'junk', 1, 1)", []).unwrap();
    drop(store);
    let db = crate::model::load_database(&dir).unwrap();
    assert!(!db.passwords.contains_key("alice") && db.passwords["bob"].bound.len() == 1);
    crate::model::save_database(&dir, &db).unwrap();
    let store = rusqlite::Connection::open(dir.join("csqtt.db")).unwrap();
    assert_eq!(store.query_row("SELECT count(*) FROM bound_devices", [], |row| row.get::<_, i64>(0)).unwrap(), 1);
}

/// A place is in the store as soon as it is taken, not when something else happens to be written.
#[tokio::test]
async fn a_binding_reaches_the_store_by_itself() {
    let mut server = Server::new(&[("alice", "10.66.67.3", Some(1))], true);
    {
        let mut db = server.app.db.write().await;
        db.bind_devices = true;
        // noted a moment ago: this connect writes no stamp of its own
        db.passwords.get_mut("alice").unwrap().no_word_at = Some(now());
        crate::model::save_database(&server.app.config_dir, &db).unwrap();
    }
    server.connect("alice", A, 1).await;
    let mut stored = Vec::new();
    for _ in 0..100 {
        stored = crate::model::load_database(&server.app.config_dir).unwrap().passwords["alice"].bound.clone();
        if !stored.is_empty() {
            break;
        }
        tokio::time::sleep(std::time::Duration::from_millis(50)).await;
    }
    assert_eq!(stored.iter().map(|bound| bound.device).collect::<Vec<_>>(), [0xa]);
}

#[tokio::test]
async fn the_keys_a_switch_would_cut_are_noted_once_an_hour() {
    let mut server = Server::new(&[("alice", "10.66.67.3", Some(1)), ("bob", "10.66.67.4", Some(1)), ("carol", "10.66.67.5", Some(1))], true);
    server.connect("alice", OLD, 1).await;
    server.says = V260;
    server.connect("bob", A, 2).await;
    server.says = FOLLOWS;
    server.connect("carol", A, 3).await;
    let seen = |server: &Server, key: &str| {
        let db = server.app.db.try_read().unwrap();
        (db.passwords[key].no_word_at.is_some(), db.passwords[key].no_id_at.is_some())
    };
    assert_eq!([seen(&server, "alice"), seen(&server, "bob"), seen(&server, "carol")], [(true, true), (true, false), (false, false)]);
    let mut db = server.app.db.write().await;
    let at = db.passwords["bob"].no_word_at.unwrap();
    assert!(!db.note_unfollowing("bob", A, false, at + 3_599));
    assert!(db.note_unfollowing("bob", A, false, at + 3_600));
    assert_eq!(db.passwords["bob"].no_word_at, Some(at + 3_600));
}

/// O1's left-over: every pool address recorded, and a phone whose own further address went back less than two minutes ago.
#[tokio::test]
async fn an_address_that_rests_is_still_its_own_keys() {
    let mut server = Server::with(full_pool(2), true);
    server.connect("alice", A, 1).await;
    server.connect("alice", B, 2).await;
    {
        let mut db = server.app.db.write().await;
        db.passwords.get_mut("alice").unwrap().extra_ips.pop();
        db.address_given_back.insert([10, 66, 67, 5], (now(), "alice".into()));
    }
    server.connect("key-9", A, 3).await;
    assert!(server.connect("key-9", B, 4).await.line.starts_with("NOCONF"), "it rests for every other key");
    assert_eq!(server.connect("alice", C, 5).await.ip(), pool(5));
    assert_eq!(server.extras("alice").await, [pool(4), pool(5)]);
    assert!(server.app.db.read().await.address_given_back.is_empty());
    server.every_address_is_one_devices().await;
}

/// «С сервера»: a stranger's direct request is refused before it takes the waiting place of the bound phone.
#[tokio::test]
async fn a_direct_request_for_logins_is_judged_by_the_switches_too() {
    let server = Server::new(&[("alice", "10.66.67.3", Some(1))], true);
    {
        let mut db = server.app.db.write().await;
        db.vk_calls = crate::model::VK_CALLS_SERVER.into();
        db.bind_devices = true;
        assert!(db.bind_device("alice", 0xa, true, 1_000));
    }
    let ask = |device: DeviceKey| {
        let app = server.app.clone();
        async move { turn_logins_for(&app, "alice", device, 10, LoginsFor::Direct).await.refused }
    };
    use crate::turn_logins::refusal;
    assert_eq!(ask(DeviceKey::Id(0xb)).await, refusal::DEVICES);
    assert_eq!(ask(DeviceKey::Legacy).await, refusal::DENIED);
    let own = ask(DeviceKey::Id(0xa)).await;
    assert!(own != refusal::DEVICES && own != refusal::DENIED, "{own}");
    {
        let mut db = server.app.db.write().await;
        db.set_bind_devices(false);
        db.strict_apps = true;
    }
    assert_eq!(ask(DeviceKey::Legacy).await, refusal::DENIED);
    let other = ask(DeviceKey::Id(0xb)).await;
    assert!(other != refusal::DEVICES && other != refusal::DENIED, "an id is judged at its GETCONF: {other}");
}

/// Card p3-bind-per-key: a key's own choice, else its group's, else the server's switch.
#[test]
fn a_keys_own_choice_counts_first_then_its_groups_then_the_servers() {
    use crate::model::{ClientGroup, Database, PasswordEntry};
    let any = [None, Some(true), Some(false)];
    for (by_swg, server) in [(false, false), (false, true), (true, false), (true, true)] {
        crate::swgpanel::TEST_RUN_BY_SWG.with(|word| word.set(Some(by_swg)));
        for group in [None, Some(None), Some(Some(true)), Some(Some(false))] {
            for own in any {
                let mut db = Database { bind_devices: server, ..Default::default() };
                if let Some(bind_devices) = group {
                    db.groups.insert("g".into(), ClientGroup { id: "g".into(), bind_devices, ..Default::default() });
                }
                // a key whose group is not there any more is a key without one; under swg-panel a group left from before is none
                let entry = PasswordEntry { group_id: "g".into(), bind_devices: own, ..Default::default() };
                let wanted = match (own, group.flatten().filter(|_| !by_swg)) {
                    (Some(own), _) => own,
                    (None, Some(group)) => group,
                    (None, None) => server,
                };
                assert_eq!(db.binds(&entry), wanted, "key {own:?}, group {group:?}, server {server}, swg {by_swg}");
                db.passwords.insert("alice".into(), entry);
                assert_eq!(db.bind_device("alice", 0xa, true, 1_000), wanted);
                // what is asked at a connect, and what is kept
                let stranger = db.passwords["alice"].bound.len() == 1;
                db.passwords.get_mut("alice").unwrap().device_limit = Some(1);
                assert_eq!(db.turns_away("alice", Some(0xb), true, 2_000), stranger.then_some(crate::owner_controls::DENIED_DEVICE_BOUND));
                assert_eq!(db.turns_away("alice", None, false, 2_000), wanted.then_some(crate::owner_controls::DENIED_DEACTIVATED));
                assert!(!db.forget_unbound() && db.passwords["alice"].bound.len() == usize::from(wanted));
            }
        }
    }
}

/// Card p3-panel-controls-2: the rule a phone gets: the key's own, else its group's, else the one for everyone; «none» anywhere on the
/// way ends it. Under swg-panel the key's own alone. The owner's main password never has the one for everyone.
#[tokio::test]
async fn a_key_gets_its_own_rule_then_its_groups_then_everyones() {
    use crate::model::{ClientGroup, NO_ROUTING_RULE, RoutingRule};
    let named = |id: &str| RoutingRule { id: id.into(), name: id.into(), ips: vec!["1.2.3.4".into()], ..Default::default() };
    for by_swg in [false, true] {
        let mut server = Server::new(&[("alice", "10.66.67.3", Some(1))], by_swg);
        server.says = V260;
        {
            let mut db = server.app.db.write().await;
            for id in ["own", "group", "all"] {
                db.routing_rules.insert(id.into(), named(id));
            }
            db.passwords.get_mut("alice").unwrap().group_id = "g".into();
            db.groups.insert("g".into(), ClientGroup { id: "g".into(), ..Default::default() });
        }
        let mut run = 0;
        // "gone" is a rule that is not there any more: it says nothing
        for (own, group, all, wanted) in [
            ("", "", "", None),
            ("", "", "all", Some("all")),
            ("", "group", "all", Some("group")),
            ("own", "group", "all", Some("own")),
            (NO_ROUTING_RULE, "group", "all", None),
            ("", NO_ROUTING_RULE, "all", None),
            ("own", NO_ROUTING_RULE, "", Some("own")),
            ("gone", "gone", "all", Some("all")),
            ("gone", "", "gone", None),
        ] {
            {
                let mut db = server.app.db.write().await;
                db.passwords.get_mut("alice").unwrap().routing_rule_id = own.into();
                db.groups.get_mut("g").unwrap().routing_rule_id = group.into();
                db.default_routing_rule_id = all.into();
            }
            run += 1;
            let answer = server.connect("alice", A, run).await;
            let told = message(&answer, "ROUTING").map(|rule| rule["name"].as_str().unwrap().to_owned());
            let wanted = if by_swg { wanted.filter(|rule| *rule == "own") } else { wanted };
            assert_eq!(told.as_deref(), wanted, "key {own:?}, group {group:?}, all {all:?}, swg {by_swg}");
            server.stop(&answer);
        }
        server.app.db.write().await.default_routing_rule_id = "all".into();
        let owner = server.connect("owner-main-password", B, 100).await;
        assert!(message(&owner, "ROUTING").is_none());
        server.stop(&owner);
        server.app.db.write().await.main_routing_rule_id = "own".into();
        let owner = server.connect("owner-main-password", B, 101).await;
        assert_eq!(message(&owner, "ROUTING").unwrap()["name"], "own");
    }
}

/// The server's switch going off forgets the keys that follow it, and no other; the same rule where a group or a key changes.
#[tokio::test]
async fn a_switch_going_off_forgets_only_the_keys_it_decides() {
    use crate::model::ClientGroup;
    let keys = [("follows", ""), ("own-on", ""), ("group-on", "on"), ("own-on-in-off", "off"), ("own-off-in-on", "on")];
    let server = Server::new(&keys.map(|(key, _)| (key, "10.66.67.3", Some(1))), false);
    let places = async |server: &Server| {
        let db = server.app.db.read().await;
        keys.map(|(key, _)| (db.passwords[key].bound.len(), db.unbound_at.keys().filter(|(whose, _)| whose == key).count()))
    };
    {
        let mut db = server.app.db.write().await;
        for (id, bind_devices) in [("on", Some(true)), ("off", Some(false))] {
            db.groups.insert(id.into(), ClientGroup { id: id.into(), bind_devices, ..Default::default() });
        }
        for (key, group) in keys {
            db.passwords.get_mut(key).unwrap().group_id = group.into();
        }
        for (key, own) in [("own-on", true), ("own-on-in-off", true), ("own-off-in-on", false)] {
            db.passwords.get_mut(key).unwrap().bind_devices = Some(own);
        }
        db.set_bind_devices(true);
        for (key, _) in keys {
            db.bind_device(key, 0xa, true, 1_000);
            db.unbound_at.insert((key.into(), 0xb), 1_000);
        }
        db.forget_unbound();
    }
    assert_eq!(places(&server).await, [(1, 1), (1, 1), (1, 1), (1, 1), (0, 0)]);
    assert!(server.app.db.write().await.set_bind_devices(false));
    assert_eq!(places(&server).await, [(0, 0), (1, 1), (1, 1), (1, 1), (0, 0)]);
    assert!(!server.app.db.write().await.set_bind_devices(false), "off again changes nothing");
    // a bound key still turns a stranger away with the server's switch off; the one that follows it lets anybody in
    let mut server = server;
    server.says = FOLLOWS;
    assert_eq!(server.connect("own-on", C, 1).await.line, "DENIED:device_bound");
    assert!(server.connect("follows", C, 2).await.line.starts_with("TUNCONF:"));
    // the group goes off: its keys, but for the one that set its own
    {
        let mut db = server.app.db.write().await;
        db.groups.get_mut("on").unwrap().bind_devices = None;
        assert!(db.forget_unbound());
    }
    assert_eq!(places(&server).await, [(0, 0), (1, 1), (0, 0), (1, 1), (0, 0)]);
}

/// Under swg-panel the password's own word stands over the server's, both ways; without it the password follows the server's.
#[tokio::test]
async fn a_desired_password_has_its_own_binding() {
    let mut server = Server::new(&[("alice", "10.66.67.3", Some(1)), ("bob", "10.66.67.4", Some(1))], true);
    let file = |server: bool, alice: Option<bool>| {
        let mut file = serde_json::json!({"bind_devices": server, "passwords": [{"password": "alice", "device_limit": 1}, {"password": "bob", "device_limit": 1}]});
        if let Some(own) = alice {
            file["passwords"][0]["bind_devices"] = own.into();
        }
        file
    };
    server.says = FOLLOWS;
    server.desired_file(file(false, Some(true))).await;
    let a = server.connect("alice", A, 1).await;
    server.connect("bob", A, 2).await;
    assert_eq!((bound(&server, "alice").await.len(), bound(&server, "bob").await.len()), (1, 0));
    assert_eq!(server.connect("alice", B, 3).await.line, "DENIED:device_bound");
    // the server's switch on and off again: hers stays
    server.desired_file(file(true, Some(true))).await;
    server.desired_file(file(false, Some(true))).await;
    assert_eq!(bound(&server, "alice").await.len(), 1);
    // off for her alone: forgotten, nobody is cut
    server.desired_file(file(true, Some(false))).await;
    assert!(bound(&server, "alice").await.is_empty() && server.on(&a));
    assert!(server.connect("alice", B, 4).await.line.starts_with("TUNCONF:"));
    assert!(bound(&server, "alice").await.is_empty());
    // a file that says nothing of it, as an older panel's: the server's switch
    server.desired_file(file(true, None)).await;
    server.connect("alice", C, 5).await;
    assert_eq!(bound(&server, "alice").await.iter().map(|bound| bound.0).collect::<Vec<_>>(), [0xc]);
    // a new password comes with it
    server.desired_file(serde_json::json!({"passwords": [{"password": "carol", "bind_devices": true}]})).await;
    assert_eq!(server.app.db.read().await.passwords["carol"].bind_devices, Some(true));
}

/// The choices are in the store, and a server of 2.6.1 that runs on it in between leaves them (it writes the columns it names).
/// What it bound for a key that is off here goes at the start.
#[test]
fn a_store_keeps_the_choices_also_through_2_6_1() {
    use crate::model::{ClientGroup, Database, PasswordEntry};
    let dir = std::env::temp_dir().join(format!("csqtt-bind-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    let choices = [("none", None), ("on", Some(true)), ("off", Some(false))];
    let mut db = Database::default();
    for (name, bind_devices) in choices {
        db.passwords.insert(name.into(), PasswordEntry { bind_devices, ip: "10.66.67.3".into(), ..Default::default() });
        db.groups.insert(name.into(), ClientGroup { id: name.into(), name: name.into(), bind_devices, ..Default::default() });
    }
    crate::model::save_database(&dir, &db).unwrap();
    let store = rusqlite::Connection::open(dir.join("csqtt.db")).unwrap();
    store
        .execute_batch(
            "INSERT INTO passwords (password, ip, expires_at, down_bytes, up_bytes, vk_hash, ports, is_deactivated, name, vk_hashes, vk_token_enabled)
             VALUES ('off', '10.66.67.3', 0, 7, 7, '', '', 0, 'seen', '', 0) ON CONFLICT(password) DO UPDATE SET name = excluded.name;
             INSERT INTO client_groups (id, name) VALUES ('on', 'seen') ON CONFLICT(id) DO UPDATE SET name = excluded.name;
             INSERT INTO bound_devices (password, device, bound_at, last_at) VALUES
                ('off', '0000000000000000000000000000000a', 5, 5), ('on', '0000000000000000000000000000000b', 5, 5);",
        )
        .unwrap();
    drop(store);
    let mut back = crate::model::load_database(&dir).unwrap();
    assert!(back.passwords["off"].name == "seen" && back.groups["on"].name == "seen");
    for (name, own) in choices {
        assert_eq!((back.passwords[name].bind_devices, back.groups[name].bind_devices), (own, own));
    }
    assert!(back.forget_unbound());
    assert_eq!((back.passwords["off"].bound.len(), back.passwords["on"].bound.len()), (0, 1));
    let _ = std::fs::remove_dir_all(dir);
}
