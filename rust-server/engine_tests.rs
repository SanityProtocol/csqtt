// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//! Card p3-engine-drops: what the dataplane does with a session the server ended, and with the datagram that asked for its tunnel.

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
