// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//
// Card p3-address-rest: a further address a key gave back goes to another key only once the node says that its rules were made
// from a reading of the store after that — on limits_tests.rs's server.

use super::limits_tests::{A, B, C, Server, full_pool, pool};
use super::*;
use crate::swgpanel_desired::{RULES_AT_FILE, rules_at, take_rules_at};

const FIVE: [u8; 4] = [10, 66, 67, 5];

impl Server {
    /// The node wrote its rules from a reading of the store `ago` seconds ago.
    async fn node_read(&self, ago: i64) {
        self.node_says(format!("{}\n", now() - ago).as_bytes()).await;
    }

    async fn node_says(&self, text: &[u8]) {
        std::fs::write(self.app.config_dir.join(RULES_AT_FILE), text).unwrap();
        take_rules_at(&self.app).await;
    }

    /// What a new key would get: nothing while the only address nobody has rests.
    async fn free(&self) -> Option<String> {
        get_next_ip(&*self.app.db.read().await, &held_addresses(&self.app))
    }
}

/// A directory of the test's own: the server's writer thread writes its snapshots into `config_dir` when it gets to them.
fn own_dir(server: &Server) -> std::path::PathBuf {
    let dir = server.app.config_dir.join("restart");
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

fn rows_given_back(dir: &std::path::Path) -> i64 {
    let store = rusqlite::Connection::open(dir.join("csqtt.db")).unwrap();
    store.query_row("SELECT count(*) FROM meta WHERE key = 'given_back'", [], |row| row.get(0)).unwrap()
}

/// Every address recorded but .5, which was alice's and went back `ago` seconds ago; her first two phones are on.
async fn one_given_back(by_swg: bool, ago: i64) -> Server {
    let mut server = Server::with(full_pool(2), by_swg);
    server.connect("alice", A, 1).await;
    server.connect("alice", B, 2).await;
    let mut db = server.app.db.write().await;
    db.passwords.get_mut("alice").unwrap().extra_ips.pop();
    db.address_given_back.insert(FIVE, (now() - ago, "alice".into()));
    drop(db);
    server
}

#[tokio::test]
async fn with_the_panel_away_a_freed_address_goes_to_no_other_key_however_long() {
    let mut server = one_given_back(true, 90_000).await;
    server.connect("key-9", A, 3).await;
    // the node's last reading: before it went back, right after, and one second short of the 2 minutes
    for after in [-5, 0, 1, 119] {
        server.node_read(90_000 - after).await;
        flush_traffic(&server.app).await;
        assert_eq!(server.free().await, None, "read {after} s after");
        assert_eq!(crate::model::import_ip(&mut *server.app.db.write().await, &pool(5), &Default::default()), "", "read {after} s after");
        assert!(server.connect("key-9", B, 4).await.line.starts_with("NOCONF"), "read {after} s after");
    }
    // the panel is back
    server.node_read(90_000 - 120).await;
    assert_eq!(server.free().await, Some(pool(5)));
    assert_eq!(server.connect("key-9", B, 5).await.ip(), pool(5));
    server.every_address_is_one_devices().await;
}

#[tokio::test]
async fn the_key_that_gave_it_back_has_it_again_with_the_panel_away() {
    let mut server = one_given_back(true, 90_000).await;
    server.node_read(100_000).await;
    flush_traffic(&server.app).await;
    assert_eq!(server.connect("alice", C, 3).await.ip(), pool(5));
    assert_eq!(server.extras("alice").await, [pool(4), pool(5)]);
    server.every_address_is_one_devices().await;
}

/// The newest reading counts, not the time that passed: given back a moment ago, an address waits though the node reads on.
#[tokio::test]
async fn the_two_minutes_hold_beside_a_node_that_reads_on() {
    for (ago, free) in [(0, false), (119, false), (120, true)] {
        let server = one_given_back(true, ago).await;
        server.node_read(0).await;
        assert_eq!(server.free().await.is_some(), free, "given back {ago} s ago");
    }
}

#[tokio::test]
async fn without_the_file_the_two_minutes_alone_and_never_the_file_without_desired() {
    for (ago, free) in [(119, false), (120, true)] {
        let server = one_given_back(true, ago).await;
        take_rules_at(&server.app).await;
        assert_eq!(server.free().await.is_some(), free, "given back {ago} s ago");
    }
    // csqttPanel: a file left there by an earlier owner of the directory is not read
    let server = one_given_back(false, 120).await;
    let dir = own_dir(&server);
    std::fs::write(dir.join(RULES_AT_FILE), "1\n").unwrap();
    crate::model::save_database(&dir, &*server.app.db.read().await).unwrap();
    assert_eq!(crate::model::load_database(&dir).unwrap().rules_at, None);
    assert_eq!(rows_given_back(&dir), 0, "and its store gets no row");
}

#[tokio::test]
async fn odd_content_is_an_address_still_resting() {
    let server = one_given_back(true, 90_000).await;
    for odd in ["", "\n", "soon", "-1", "-9223372036854775808", "1.5", "1800000000 x", "99999999999999999999", &(now() + 600).to_string()] {
        server.node_says(odd.as_bytes()).await;
        assert_eq!(server.free().await, None, "{odd:?}");
    }
    server.node_says(b"\xff\xfe").await;
    assert_eq!(server.free().await, None, "no text");
    let path = server.app.config_dir.join(RULES_AT_FILE);
    std::fs::remove_file(&path).unwrap();
    std::fs::create_dir(&path).unwrap();
    take_rules_at(&server.app).await;
    assert_eq!((rules_at(&server.app.config_dir), server.free().await), (Some(0), None), "unreadable");
    std::fs::remove_dir(&path).unwrap();
    server.node_read(0).await;
    assert_eq!(server.free().await, Some(pool(5)));
}

#[tokio::test]
async fn a_restart_does_not_free_an_address_the_nodes_rules_still_name() {
    let server = one_given_back(true, 90_000).await;
    server.node_read(100_000).await;
    let dir = own_dir(&server);
    std::fs::copy(server.app.config_dir.join(RULES_AT_FILE), dir.join(RULES_AT_FILE)).unwrap();
    {
        // a key the pool had no address for: the load gives it one if it can
        let mut db = server.app.db.write().await;
        db.passwords.insert("late".into(), crate::model::PasswordEntry::default());
        crate::model::save_database(&dir, &db).unwrap();
    }
    let db = crate::model::load_database(&dir).unwrap();
    assert_eq!(db.passwords["late"].ip, "", "at the load");
    assert_eq!(db.address_given_back[&FIVE], (server.app.db.read().await.address_given_back[&FIVE].0, "alice".to_owned()));
    let mut again = Server::with(db.clone(), true);
    again.connect("alice", A, 1).await;
    again.connect("alice", B, 2).await;
    assert_eq!(again.free().await, None);
    assert_eq!(again.connect("alice", C, 3).await.ip(), pool(5), "her own again");
    // the row goes with the last address that rests
    assert_eq!(rows_given_back(&dir), 1);
    crate::model::save_database(&dir, &*again.app.db.read().await).unwrap();
    assert_eq!(rows_given_back(&dir), 0);
    // the node read on while the server was down: free at the load
    crate::model::save_database(&dir, &db).unwrap();
    std::fs::write(dir.join(RULES_AT_FILE), now().to_string()).unwrap();
    assert_eq!(crate::model::load_database(&dir).unwrap().passwords["late"].ip, pool(5));
}

/// Given back at a time the clock has not reached. A start changes nothing, for its own clock may be the wrong one; once the node
/// reads again, the 2 minutes count from then.
#[tokio::test]
async fn a_time_ahead_of_the_clock_counts_from_the_nodes_next_reading() {
    let server = one_given_back(true, -1_000_000).await;
    let ahead = server.app.db.read().await.address_given_back[&FIVE].0;
    server.app.db.write().await.rules_at = Some(ahead - 5);
    std::fs::write(server.app.config_dir.join(RULES_AT_FILE), (ahead - 5).to_string()).unwrap();
    take_rules_at(&server.app).await;
    let dir = own_dir(&server);
    crate::model::save_database(&dir, &*server.app.db.read().await).unwrap();
    assert_eq!(crate::model::load_database(&dir).unwrap().address_given_back[&FIVE].0, ahead);
    server.node_read(0).await;
    assert_eq!(server.free().await, None);
    let at = server.app.db.read().await.address_given_back[&FIVE].0;
    assert!((now() - 60..=now()).contains(&at), "{at}");
}

/// 2.6.0, run on the store in between, knows no rest: the address may be another key's by now.
#[tokio::test]
async fn a_resting_address_another_key_has_by_now_is_that_keys() {
    let mut server = one_given_back(true, 90_000).await;
    server.node_read(100_000).await;
    server.app.db.write().await.passwords.insert("new".into(), crate::model::PasswordEntry { ip: pool(5), ..Default::default() });
    assert!(server.connect("alice", C, 3).await.line.starts_with("NOCONF"));
    server.every_address_is_one_devices().await;
}

/// The pool fills up while the panel is away: eight go back, and no more after them however often the server looks.
#[tokio::test]
async fn no_more_than_eight_go_back_while_the_panel_is_away() {
    let server = Server::with(full_pool(20), true);
    for last in 4..24 {
        server.app.db.write().await.address_used.insert([10, 66, 67, last], now() - 100_000);
    }
    server.node_read(50_000).await;
    flush_traffic(&server.app).await;
    let rest: Vec<[u8; 4]> = server.app.db.read().await.address_given_back.keys().copied().collect();
    assert_eq!(rest.len(), 8);
    for address in rest {
        server.given_back(address[3], 40_000).await;
    }
    flush_traffic(&server.app).await;
    let db = server.app.db.read().await;
    assert_eq!((db.address_given_back.len(), db.passwords["alice"].extra_ips.len()), (8, 12));
}

/// The loop that watches desired.json takes the node's word over, with desired.json itself untouched.
#[tokio::test(start_paused = true)]
async fn the_server_looks_at_the_file_by_itself() {
    let server = one_given_back(true, 90_000).await;
    let desired = server.app.config_dir.join("desired.json"); // none there: nothing to reconcile
    let watching = tokio::spawn(crate::swgpanel_desired_loop(server.app.clone(), desired));
    let path = server.app.config_dir.join(RULES_AT_FILE);
    for (ago, free) in [(100_000, false), (0, true), (100_000, false)] {
        std::fs::write(&path, (now() - ago).to_string()).unwrap();
        tokio::time::sleep(std::time::Duration::from_secs(4)).await;
        assert_eq!(server.free().await.is_some(), free, "read {ago} s ago");
    }
    watching.abort();
}
