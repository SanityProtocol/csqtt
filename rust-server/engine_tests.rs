// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//! Card p3-engine-drops: what the dataplane does with a session the server ended, and with the datagram that asked for its tunnel.

use super::limits_tests::Server;
use super::networks_tests::{Kept, packet};
use super::*;

/// An engine with two sessions in the tunnel, at 10.66.67.3 and .4: their slots and ids.
fn two() -> (ProtocolEngine, [(usize, u64); 2]) {
    let (mut engine, _events) = super::tests::fixture_engine("wire-password");
    let slots = [(1u16, 3u8), (2, 4)].map(|(n, last)| {
        let peer = SocketAddr::from(([198, 51, 100, 30], 47100 + n));
        engine.setup_budget = 10;
        engine.handle_unknown_legacy(peer, None, &super::tests::fixture_wire());
        let (slot, id) = engine.sessions.iter().find(|(_, session)| session.peer == peer).map(|(slot, session)| (slot, session.id)).unwrap();
        assert!(engine.activate_tunnel(id, [10, 66, 67, last], u64::from(n), n, 20));
        (slot, id)
    });
    (engine, slots)
}

#[tokio::test]
async fn a_session_the_server_ended_goes_though_the_word_of_it_was_lost() {
    let (mut engine, [(cut, cut_id), (_, kept_id)]) = two();
    // as drop_password_sessions leaves it when the command queue is full: gone from the server's list and cancelled, no DropPassword
    engine.sessions[cut].cold.public.cancel_token.cancel();
    engine.started -= Duration::from_secs(5);
    engine.on_tick(&mut Kept::default());
    assert!(!engine.by_id.contains_key(&cut_id) && engine.by_id.contains_key(&kept_id));
}

#[tokio::test]
async fn the_datagram_that_asked_for_the_tunnel_arrives_whole_and_nothing_forged_in_it() {
    let (mut engine, [(_, id), _]) = two();
    let (own, other) = (packet([10, 66, 67, 3], [8, 8, 8, 8]), packet([10, 66, 67, 4], [8, 8, 8, 8]));
    let mut sink = Kept::default();
    engine.on_command(ProtocolCommand::InjectTun { session_id: id, payload: [own.clone(), other, own.clone()].concat() }, &mut sink);
    assert_eq!(sink.tun, [own.clone(), own]);
    assert_eq!(engine.uplink_source_drops, 1);
}

/// The end of a session, by the engine's hand, whoever wanted it: its last bytes are in the password's total after the next flush, once.
#[tokio::test]
async fn the_last_bytes_of_a_session_are_counted_once() {
    let (mut engine, [(slot, id), (other, other_id)]) = two();
    let password = engine.sessions[slot].cold.public.password.clone();
    let server = Server::new(&[(&password, "10.66.67.3", None)], false);
    engine.ended_traffic = server.app.ended_traffic.clone();
    let total = async || {
        flush_traffic(&server.app).await;
        let db = server.app.db.read().await;
        (db.passwords[&password].up_bytes, db.passwords[&password].down_bytes)
    };
    let public = engine.sessions[slot].cold.public.clone();
    server.app.sessions.insert(id, public.clone());
    // 100 were seen by the regular pass and are saved while it lives; 7 and 5 came after it
    public.up_bytes.fetch_add(100, Ordering::Relaxed);
    assert_eq!(total().await, (100, 0));
    (engine.sessions[slot].up_total, engine.sessions[slot].down_total) = (7, 5);
    // the server takes it off its list first, as every cut does; the engine hears of it later
    server.app.sessions.remove(&id);
    assert_eq!(total().await, (100, 0));
    engine.on_command(ProtocolCommand::DropSession { session_id: id }, &mut Kept::default());
    assert_eq!(total().await, (107, 5));
    assert_eq!(total().await, (107, 5));
    // a phone that connects anew: the engine ends the session first, while it is on the server's list
    let live = engine.sessions[other].cold.public.clone();
    server.app.sessions.insert(other_id, live.clone());
    engine.sessions[other].up_total = 9;
    engine.remove_slot_with_reason(other, "test");
    assert_eq!(total().await, (116, 5));
    assert_eq!(total().await, (116, 5));
    // the counters set to zero: what an ended session left goes with them, and what a live one has not saved yet
    live.up_bytes.fetch_add(4, Ordering::Relaxed);
    engine.ended_traffic.add(&live);
    live.up_bytes.fetch_add(4, Ordering::Relaxed);
    zero_unsaved_traffic(&server.app, &password);
    assert_eq!(total().await, (116, 5));
}

/// A clean stop, or an engine made anew: what was carried after the last pass is in the total, though its session has left the server's list.
#[tokio::test]
async fn an_engine_that_ends_leaves_its_sessions_bytes() {
    let (mut engine, [(slot, _), (other, _)]) = two();
    let password = engine.sessions[slot].cold.public.password.clone();
    let server = Server::new(&[(&password, "10.66.67.3", None)], false);
    engine.ended_traffic = server.app.ended_traffic.clone();
    (engine.sessions[slot].up_total, engine.sessions[other].down_total) = (7, 5);
    drop(engine);
    flush_traffic(&server.app).await;
    let db = server.app.db.read().await;
    assert_eq!((db.passwords[&password].up_bytes, db.passwords[&password].down_bytes), (7, 5));
}
