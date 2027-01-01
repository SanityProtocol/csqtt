// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//
// Card p3-limits-server: GETCONFs through the server's own handler, over a store and with the dataplane's commands read
// instead of run — which device of a key is admitted, the address it gets and what the store keeps of it.

use super::*;
use crate::dataplane::{DataplaneHandle, SentCommands};
use crate::model::PasswordEntry;

pub(super) const A: Option<u128> = Some(0xa);
pub(super) const B: Option<u128> = Some(0xb);
pub(super) const C: Option<u128> = Some(0xc);
/// an app that sends no device id
pub(super) const OLD: Option<u128> = None;

pub(super) struct Server {
    pub(super) app: Arc<App>,
    sent: SentCommands<ProtocolCommand>,
    next: u64,
    /// the words of `caps=` an app that sends an id says
    pub(super) says: &'static str,
    /// the last networks the dataplane was told (card p3-networks)
    pub(super) last_table: Option<crate::networks::Table>,
    names: Vec<&'static str>,
}

/// A phone's answer: the line it was sent, and its session.
pub(super) struct Answer {
    pub(super) line: String,
    pub(super) session: Arc<Session>,
    /// what came after the line, whole
    pub(super) after: Vec<String>,
    /// what the dataplane was told up to the line, by name (card p3-networks)
    pub(super) commands: Vec<&'static str>,
}

impl Answer {
    pub(super) fn ip(&self) -> String {
        let ip = self.line.strip_prefix("TUNCONF:").and_then(|rest| rest.split(':').next());
        ip.unwrap_or_else(|| panic!("no address: {}", self.line)).to_owned()
    }

    fn workers(&self) -> u16 {
        let count = self.line.split(":workers=").nth(1).unwrap_or_else(|| panic!("no count: {}", self.line));
        count.chars().take_while(char::is_ascii_digit).collect::<String>().parse().unwrap()
    }
}

impl Server {
    pub(super) fn with(db: Database, by_swg: bool) -> Self {
        Self::with_start(db, by_swg, now())
    }

    fn with_start(db: Database, by_swg: bool, started: i64) -> Self {
        crate::swgpanel::TEST_RUN_BY_SWG.with(|word| word.set(Some(by_swg)));
        let mut app = crate::web_panel::tests::router_app("");
        Arc::get_mut(&mut app).unwrap().started = started;
        let (handle, sent) = DataplaneHandle::unattended();
        assert!(app.dataplane.set(handle).is_ok());
        *app.db.try_write().unwrap() = Database { main_password: "owner-main-password".into(), ..db };
        Self { app, sent, next: 0, says: "h1", last_table: None, names: Vec::new() }
    }

    pub(super) fn new(keys: &[(&str, &str, Option<u32>)], by_swg: bool) -> Self {
        let mut db = Database::default();
        for (password, ip, device_limit) in keys {
            let entry = PasswordEntry { ip: (*ip).into(), device_limit: *device_limit, ..Default::default() };
            db.passwords.insert((*password).into(), entry);
        }
        Self::with(db, by_swg)
    }

    /// One stream of a run of a phone: worker `worker` of a run configured for `count` streams.
    pub(super) async fn stream(&mut self, password: &str, device: Option<u128>, run: u64, worker: u16, count: &str) -> Answer {
        self.next += 1;
        let id = self.next;
        let mut line = format!("GETCONF:9000|{password}|{run}|salt-{run}|{worker}|{count}");
        if let Some(device) = device {
            line.push_str(&format!("|caps={}|dev={device:032x}", self.says));
        } else if self.says.contains("w1") {
            // a core says it only with an id; a server hears it of one without (card p3-networks)
            line.push_str(&format!("|caps={}", self.says));
        }
        let (.., key) = parse_getconf_identity(line.as_bytes()).unwrap();
        let address = SocketAddr::from(([198, 51, 100, 1], 10_000 + id as u16));
        let session =
            Session::new(id, address, password, key, run, &format!("salt-{run}"), false, Arc::new(AtomicBool::new(false)), now() as u64);
        self.app.sessions.insert(id, session.clone());
        self.commands();
        self.names.clear();
        process_control_payload(&self.app, &session, line.as_bytes()).await.unwrap();
        // the sets go out on a task of their own, the rule one pause after the settings (card p3-core-words)
        let mut sent = self.words_for(id).into_iter();
        let line = sent.next().expect("an answer");
        let commands = std::mem::take(&mut self.names);
        let mut after: Vec<_> = sent.collect();
        for _ in 0..8 {
            tokio::task::yield_now().await;
            after.extend(self.words_for(id));
        }
        if after.iter().any(|line| line.starts_with("HASHES:")) {
            tokio::time::sleep(CHUNKS_PAUSE + Duration::from_millis(5)).await;
            // on a busy machine both pauses can end at the same moment, and this side may run first: the sender gets its turn
            for _ in 0..8 {
                tokio::task::yield_now().await;
            }
            after.extend(self.words_for(id));
        }
        Answer { line, session, after, commands }
    }

    /// Every command since the last look; the networks and the order of two of them are kept.
    pub(super) fn commands(&mut self) -> Vec<ProtocolCommand> {
        let commands = self.sent.drain();
        for command in &commands {
            match command {
                ProtocolCommand::SetNetworks(table) => {
                    self.last_table = Some(table.clone());
                    self.names.push("SetNetworks");
                }
                ProtocolCommand::ActivateTunnel { .. } => self.names.push("ActivateTunnel"),
                _ => {}
            }
        }
        commands
    }

    /// The lines queued for a session since the last look.
    pub(super) fn words_for(&mut self, id: u64) -> Vec<String> {
        let words = self.commands().into_iter().filter_map(|command| match command {
            ProtocolCommand::SendPlain { session_id, payload } if session_id == id => Some(String::from_utf8(payload).unwrap()),
            _ => None,
        });
        words.collect()
    }

    pub(super) async fn connect(&mut self, password: &str, device: Option<u128>, run: u64) -> Answer {
        self.stream(password, device, run, 1, "10").await
    }

    pub(super) fn on(&self, answer: &Answer) -> bool {
        self.app.sessions.contains_key(&answer.session.id)
    }

    pub(super) fn stop(&self, answer: &Answer) {
        self.app.sessions.remove(&answer.session.id);
    }

    pub(super) async fn extras(&self, password: &str) -> Vec<String> {
        self.app.db.read().await.passwords[password].extra_ips.clone()
    }

    async fn new_key(&self) -> String {
        get_next_ip(&*self.app.db.read().await, &held_addresses(&self.app)).unwrap_or_default()
    }

    /// An address was last used, or given back, this many seconds ago.
    async fn used(&self, last: u8, ago: i64) {
        self.app.db.write().await.address_used.insert([10, 66, 67, last], now() - ago);
    }

    pub(super) async fn given_back(&self, last: u8, ago: i64) {
        self.app.db.write().await.address_given_back.get_mut(&[10, 66, 67, last]).expect("given back").0 = now() - ago;
    }

    async fn desired(&self, passwords: serde_json::Value) {
        self.desired_file(serde_json::json!({ "passwords": passwords })).await;
    }

    pub(super) async fn desired_file(&self, file: serde_json::Value) {
        let path = self.app.config_dir.join("desired.json");
        std::fs::write(&path, file.to_string()).unwrap();
        assert!(crate::swgpanel_reconcile_desired(&self.app, &path).await.is_some());
    }

    /// No address is recorded twice, and none is in use by two keys or two devices.
    pub(super) async fn every_address_is_one_devices(&self) {
        let mut recorded = std::collections::HashSet::new();
        for (password, entry) in &self.app.db.read().await.passwords {
            for address in entry.addresses() {
                assert!(recorded.insert(address), "{address:?} is recorded twice, {password} the second");
            }
        }
        let mut used: std::collections::HashMap<[u8; 4], (String, DeviceKey)> = Default::default();
        for session in self.app.sessions.iter() {
            let Some(address) = *lock_unpoison(&session.tunnel_ip) else { continue };
            let holder = (session.password.clone(), session.device);
            assert_eq!(*used.entry(address).or_insert_with(|| holder.clone()), holder, "{address:?}");
        }
    }
}

pub(super) fn pool(last: u8) -> String {
    format!("10.66.67.{last}")
}

/// Card p3-panel-controls-2: nobody is put out of the list any more, so a full pool has expired keys in it. The one expired
/// longest gives its address up, only when none is free, never one a phone is on, never under swg-panel; and it is served a
/// new one when it is prolonged.
#[tokio::test]
async fn only_with_no_address_left_an_expired_key_gives_up_its_own() {
    let day = 86_400;
    for by_swg in [false, true] {
        let full = |expired: &[(u8, i64)]| {
            let mut db = Database::default();
            for last in 3..=250u8 {
                let ends = expired.iter().find(|(whose, _)| *whose == last).map_or(0, |(_, days)| now() - days * day);
                db.passwords.insert(format!("k{last}"), PasswordEntry { ip: pool(last), expires_at: ends, ..Default::default() });
            }
            db
        };
        let mut server = Server::with(full(&[(7, 2), (9, 40), (11, 50)]), by_swg);
        // and while there are such addresses to take, no device of a live key loses its own
        let mut idle = full(&(20..40).map(|last| (last, 9)).collect::<Vec<_>>());
        idle.passwords.remove("k250");
        idle.passwords.get_mut("k3").unwrap().extra_ips = vec![pool(250)];
        let back = idle.give_back_idle_extra_ips(&Default::default(), now() - day, now());
        assert_eq!(back, if by_swg { vec![("k3".to_owned(), [10, 66, 67, 250])] } else { Vec::new() });
        let held = std::collections::HashSet::from([[10, 66, 67, 11]]);
        let given = server.app.db.write().await.take_ip(&held);
        if by_swg {
            assert_eq!(given, None);
            continue;
        }
        assert_eq!(given, Some(pool(9)));
        {
            let mut db = server.app.db.write().await;
            assert_eq!(db.passwords["k9"].ip, "");
            db.passwords.insert("new".into(), PasswordEntry { ip: pool(9), ..Default::default() });
            db.passwords.get_mut("k9").unwrap().expires_at = now() + day;
        }
        assert_eq!(server.connect("k9", A, 1).await.ip(), pool(11), "the next expired longest");
        server.every_address_is_one_devices().await;
        let mut free = full(&[(9, 40)]);
        free.passwords.remove("k200");
        assert_eq!((free.take_ip(&held), free.passwords["k9"].ip.clone()), (Some(pool(200)), pool(9)));
    }
}

/// The watch ends what an expired key has open, whoever keeps the list, and takes no key away.
#[tokio::test]
async fn a_key_whose_term_ends_is_cut_and_kept() {
    for by_swg in [false, true] {
        let mut server = Server::new(&[("alice", "10.66.67.3", Some(2)), ("bob", "10.66.67.4", Some(2))], by_swg);
        let (alice, bob) = (server.connect("alice", A, 1).await, server.connect("bob", B, 2).await);
        server.app.db.write().await.passwords.get_mut("alice").unwrap().expires_at = now() - 1;
        cut_expired_password_sessions(&server.app).await;
        assert!(!server.on(&alice) && server.on(&bob));
        assert_eq!(server.connect("alice", A, 3).await.line, "DENIED:expired");
        assert_eq!(server.app.db.read().await.passwords["alice"].ip, pool(3), "with its address");
    }
}

#[tokio::test]
async fn two_devices_of_one_key_are_on_at_once_each_on_its_own_address() {
    for by_swg in [false, true] {
        let mut server = Server::new(&[("alice", "10.66.67.3", Some(2)), ("bob", "10.66.67.4", Some(1))], by_swg);
        let a = server.connect("alice", A, 1).await;
        let b = server.connect("alice", B, 2).await;
        assert_eq!((a.ip(), b.ip()), (pool(3), pool(5)), "by_swg={by_swg}: the key's own, then the lowest nobody has");
        assert!(server.on(&a) && server.on(&b));
        assert_eq!(server.extras("alice").await, [pool(5)], "the second address is the key's from now on");
        // the other streams of a run and the device's next run stay on its address
        assert_eq!(server.stream("alice", B, 2, 2, "10").await.ip(), pool(5));
        assert_eq!(server.connect("alice", B, 3).await.ip(), pool(5));
        // a third device is one too many while both carry
        assert!(server.connect("alice", C, 4).await.line.starts_with("DENIED:device_limit"), "by_swg={by_swg}");
        assert_eq!(server.connect("bob", A, 5).await.ip(), pool(4), "another key's device with the same id");
        server.every_address_is_one_devices().await;
    }
}

#[tokio::test]
async fn a_new_key_never_gets_an_address_of_another_key() {
    let mut server = Server::new(&[("alice", "10.66.67.3", Some(3))], true);
    let a = server.connect("alice", A, 1).await;
    let b = server.connect("alice", B, 2).await;
    assert_eq!(b.ip(), pool(4));
    assert_eq!(server.new_key().await, pool(5));
    // both phones off: the address is still alice's
    server.stop(&a);
    server.stop(&b);
    assert_eq!(server.new_key().await, pool(5));
    server.desired(serde_json::json!([{"password": "alice", "device_limit": 3}, {"password": "bob", "device_limit": 1}])).await;
    assert_eq!(server.app.db.read().await.passwords["bob"].ip, pool(5));
    // and the second phone finds it again, whichever comes first
    assert_eq!(server.connect("alice", B, 3).await.ip(), pool(4));
    assert_eq!(server.connect("alice", A, 4).await.ip(), pool(3));
    assert_eq!(server.connect("bob", A, 5).await.ip(), pool(5));
    server.every_address_is_one_devices().await;
}

#[tokio::test]
async fn a_restart_keeps_a_keys_addresses() {
    let mut server = Server::new(&[("alice", "10.66.67.3", Some(2)), ("bob", "10.66.67.4", Some(2))], true);
    let dir = server.app.config_dir.join("restart");
    std::fs::create_dir_all(&dir).unwrap();
    // the keys are in the store before the second address is given
    crate::model::save_database(&dir, &*server.app.db.read().await).unwrap();
    server.connect("alice", A, 1).await;
    server.connect("alice", B, 2).await;
    crate::model::save_database(&dir, &*server.app.db.read().await).unwrap();
    let mut server = Server::with(crate::model::load_database(&dir).unwrap(), true);
    // the other key's second phone first: it gets an address of neither
    server.connect("bob", A, 1).await;
    assert_eq!(server.connect("bob", B, 2).await.ip(), pool(6));
    // which device is on which address is not kept, whose addresses they are is
    assert_eq!(server.connect("alice", B, 3).await.ip(), pool(3));
    assert_eq!(server.connect("alice", A, 4).await.ip(), pool(5));
    server.every_address_is_one_devices().await;
}

#[tokio::test]
async fn a_lowered_limit_cuts_nobody_and_gives_the_spare_address_back_once_free() {
    let mut server = Server::new(&[("alice", "10.66.67.3", Some(2))], true);
    let one = |limit: u32| serde_json::json!([{"password": "alice", "device_limit": limit}]);
    let a = server.connect("alice", A, 1).await;
    let b = server.connect("alice", B, 2).await;
    server.desired(one(1)).await;
    assert!(server.on(&a) && server.on(&b), "a lower limit holds for the next connection");
    assert_eq!(server.extras("alice").await, [pool(4)], "in use: still the key's");
    assert_eq!(server.new_key().await, pool(5));
    // the next connection is the one device: the other goes, and its address with it
    let again = server.connect("alice", A, 3).await;
    assert_eq!(again.ip(), pool(3));
    assert!(server.on(&again) && !server.on(&b));
    server.desired(one(1)).await;
    assert!(server.extras("alice").await.is_empty());
    assert_eq!(server.new_key().await, pool(5), "it rests: the swg panel may still route it as hers");
    server.given_back(4, 120).await;
    assert_eq!(server.new_key().await, pool(4));
}

/// A phone remembers the address it had; given to another key in between, it is that key's, also while that key is off.
#[tokio::test]
async fn a_phone_never_returns_to_an_address_that_became_another_keys() {
    let mut server = Server::new(&[("alice", "10.66.67.3", Some(2))], true);
    let a = server.connect("alice", A, 1).await;
    let b = server.connect("alice", B, 2).await;
    assert_eq!(b.ip(), pool(4));
    server.stop(&a);
    server.stop(&b);
    // the limit is lowered with both off: the address goes back, and to bob, who has not connected yet
    server.desired(serde_json::json!([{"password": "alice", "device_limit": 1}])).await;
    server.given_back(4, 120).await;
    server.desired(serde_json::json!([{"password": "alice", "device_limit": 2}, {"password": "bob"}])).await;
    assert_eq!(server.app.db.read().await.passwords["bob"].ip, pool(4));
    assert_eq!(server.connect("alice", B, 3).await.ip(), pool(3));
    assert_eq!(server.connect("alice", A, 4).await.ip(), pool(5));
    assert_eq!(server.connect("bob", A, 5).await.ip(), pool(4));
    server.every_address_is_one_devices().await;
}

#[tokio::test]
async fn a_deleted_keys_addresses_are_free_and_its_phones_are_cut() {
    let mut server = Server::new(&[("alice", "10.66.67.3", Some(2)), ("bob", "10.66.67.4", Some(1))], true);
    let a = server.connect("alice", A, 1).await;
    let b = server.connect("alice", B, 2).await;
    server.desired(serde_json::json!([{"password": "bob"}, {"password": "carol"}, {"password": "dave"}])).await;
    assert!(!server.on(&a) && !server.on(&b));
    {
        let db = server.app.db.read().await;
        assert_eq!((db.passwords["carol"].ip.clone(), db.passwords["dave"].ip.clone()), (pool(3), pool(5)));
    }
    assert!(server.connect("alice", B, 3).await.line.starts_with("DENIED:wrong_password"));
    assert_eq!(server.connect("dave", A, 4).await.ip(), pool(5));
    server.every_address_is_one_devices().await;
}

/// Every pool address recorded: alice has .3 and `further` more from .4 on, each other key one of its own.
pub(super) fn full_pool(further: u8) -> Database {
    let mut db = Database::default();
    let alice = PasswordEntry {
        ip: pool(3),
        extra_ips: (4..4 + further).map(pool).collect(),
        device_limit: Some(100),
        ..Default::default()
    };
    db.passwords.insert("alice".into(), alice);
    for last in 4 + further..=250 {
        let entry = PasswordEntry { ip: pool(last), device_limit: Some(2), ..Default::default() };
        db.passwords.insert(format!("key-{last}"), entry);
    }
    db
}

#[tokio::test]
async fn a_further_address_unused_for_an_hour_goes_back_ahead_of_need_and_rests() {
    let mut server = Server::with(full_pool(2), true);
    // alice's first phone stays on; .4 was used 50 minutes ago, .5 an hour ago
    let a = server.connect("alice", A, 1).await;
    server.used(4, 3_000).await;
    server.used(5, 3_600).await;
    crate::model::save_database(&server.app.config_dir, &*server.app.db.read().await).unwrap(); // both in the store
    flush_traffic(&server.app).await;
    assert_eq!(server.extras("alice").await, [pool(4)]);
    assert!(server.on(&a));
    let mut stored = Vec::new();
    for _ in 0..100 {
        let store = crate::model::load_database(&server.app.config_dir).unwrap();
        stored = store.passwords.get("alice").map(|entry| entry.extra_ips.clone()).unwrap_or_default();
        if stored.len() == 1 {
            break;
        }
        tokio::time::sleep(std::time::Duration::from_millis(50)).await;
    }
    assert_eq!(stored, [pool(4)], "the node reads the store");
    // it rests first, the swg panel may still route it as alice's; then it is anyone's
    server.connect("key-9", A, 2).await;
    assert!(server.connect("key-9", B, 3).await.line.starts_with("NOCONF"));
    assert_eq!(server.new_key().await, "");
    assert_eq!(crate::model::import_ip(&mut *server.app.db.write().await, &pool(5), &Default::default()), "");
    server.given_back(5, 119).await;
    assert_eq!(server.new_key().await, "");
    server.given_back(5, 120).await;
    assert_eq!(server.new_key().await, pool(5));
    assert_eq!(server.connect("key-9", B, 4).await.ip(), pool(5));
    server.every_address_is_one_devices().await;
}

#[tokio::test]
async fn only_as_many_go_back_as_are_missing_the_longest_unused_first() {
    let server = Server::with(full_pool(12), true);
    for last in 4..16 {
        server.used(last, 4_000 + i64::from(last)).await;
    }
    for _ in 0..3 {
        flush_traffic(&server.app).await; // the resting ones count as free: no more go on the next passes
        assert_eq!(server.extras("alice").await, [4, 5, 6, 7].map(pool));
    }
    // a free address the owner's further phone holds is not free: with seven others, one goes back
    let mut db = full_pool(12);
    for last in 243..=250 {
        db.passwords.remove(&format!("key-{last}"));
    }
    let mut owners = Server::with(db, false);
    owners.connect("owner-main-password", A, 1).await;
    assert_eq!(owners.connect("owner-main-password", B, 2).await.ip(), pool(243));
    owners.used(4, 1_000_000).await;
    flush_traffic(&owners.app).await;
    assert_eq!(owners.extras("alice").await.len(), 11);
    // with eight addresses free nothing goes back, however long unused
    let mut db = full_pool(12);
    for last in 243..=250 {
        db.passwords.remove(&format!("key-{last}"));
    }
    let server = Server::with(db, true);
    server.used(4, 1_000_000).await;
    flush_traffic(&server.app).await;
    assert_eq!(server.extras("alice").await.len(), 12);
}

/// After a start nothing is stamped: ten minutes without a holder are enough, and what a phone came back to stays.
#[tokio::test]
async fn after_a_restart_a_full_pool_has_addresses_again_in_ten_minutes() {
    let mut server = Server::with_start(full_pool(3), true, now() - 590);
    let a = server.connect("alice", A, 1).await;
    let b = server.connect("alice", B, 2).await;
    assert_eq!((a.ip(), b.ip()), (pool(3), pool(4)));
    flush_traffic(&server.app).await;
    assert_eq!(server.extras("alice").await.len(), 3);
    let db = server.app.db.read().await.clone();
    let mut server = Server::with_start(Database { address_used: Default::default(), ..db }, true, now() - 600);
    let b = server.connect("alice", B, 3).await;
    let a = server.connect("alice", A, 4).await;
    assert_eq!((b.ip(), a.ip()), (pool(3), pool(4)));
    flush_traffic(&server.app).await;
    assert!(server.on(&a) && server.on(&b));
    assert_eq!(server.extras("alice").await, [pool(4)]);
    server.given_back(5, 120).await;
    server.given_back(6, 120).await;
    // a new key and another key's first second phone
    server.app.db.write().await.passwords.insert("new".into(), PasswordEntry { ip: pool(5), ..Default::default() });
    server.connect("key-9", A, 5).await;
    assert_eq!(server.connect("key-9", B, 6).await.ip(), pool(6));
    server.every_address_is_one_devices().await;
}

#[tokio::test]
async fn a_device_silent_for_an_hour_ends_with_its_address_and_a_short_visit_counts_as_use() {
    // started an hour ago: an address with no stamp would go back at once
    let mut server = Server::with_start(full_pool(1), true, now() - 3_600);
    let a = server.connect("alice", A, 1).await;
    let b = server.connect("alice", B, 2).await;
    assert_eq!(b.ip(), pool(4));
    // on and off again between two flushes
    server.stop(&b);
    flush_traffic(&server.app).await;
    assert_eq!(server.extras("alice").await, [pool(4)]);
    // a phone on for longer than an hour, sending all the while: its session's last packet is the use
    let b = server.connect("alice", B, 3).await;
    server.used(4, 3_600).await;
    flush_traffic(&server.app).await;
    assert_eq!(server.extras("alice").await, [pool(4)]);
    assert!(server.on(&b));
    // a phone that vanished: its session is still here, an hour silent
    b.session.last_inbound.store(now() as u64 - 3_600, Ordering::Relaxed);
    server.used(4, 3_600).await;
    flush_traffic(&server.app).await;
    assert!(server.extras("alice").await.is_empty() && !server.on(&b) && server.on(&a));
}

/// desired.json of a panel and node before the card names neither number: one device a key, the newest replacing the other,
/// on the key's own address, with every stream it asks for — also on a store a standalone server left with values of its own.
#[tokio::test]
async fn an_older_panel_gets_the_behaviour_before_the_card() {
    let mut db = Database { main_workers: Some(4), device_limit: Some(9), ..Default::default() };
    db.groups.insert(
        "g".into(),
        crate::model::ClientGroup { id: "g".into(), workers: Some(4), device_limit: Some(9), ..Default::default() },
    );
    let entry = PasswordEntry { ip: pool(3), group_id: "g".into(), workers: Some(5), device_limit: Some(7), ..Default::default() };
    db.passwords.insert("alice".into(), entry);
    let mut server = Server::with(db, true);
    server.desired(serde_json::json!([{"password": "alice"}, {"password": "bob"}])).await;
    {
        let db = server.app.db.read().await;
        for key in ["alice", "bob"] {
            assert_eq!((db.passwords[key].workers, db.passwords[key].device_limit), (None, Some(1)), "{key}: 1 is written");
        }
    }
    for key in ["alice", "bob", "owner-main-password"] {
        let own = match key {
            "alice" => pool(3),
            "bob" => pool(4),
            _ => pool(2),
        };
        // new app, old app and new app in turn: each on the key's own address, the one before it gone
        let mut before: Option<Answer> = None;
        for (run, device) in [(1, A), (2, B), (3, OLD), (4, OLD), (5, A)] {
            let answer = server.stream(key, device, run, 1, "40").await;
            assert_eq!((answer.ip(), answer.workers()), (own.clone(), 40), "{key}, run {run}");
            assert!(before.is_none_or(|before| !server.on(&before)), "{key}, run {run}");
            before = Some(answer);
        }
    }
    let db = server.app.db.read().await;
    assert!(db.passwords.values().all(|entry| entry.extra_ips.is_empty()));
}

#[tokio::test]
async fn desired_json_sets_and_clears_the_two_numbers() {
    let server = Server::new(&[("alice", "10.66.67.3", None)], true);
    for (row, workers, device_limit) in [
        (serde_json::json!({"password": "alice", "workers": 20, "device_limit": 3}), Some(20), Some(3)),
        (serde_json::json!({"password": "alice", "workers": 0, "device_limit": 100}), None, Some(100)),
        (serde_json::json!({"password": "alice", "workers": 2, "device_limit": 0}), None, Some(1)),
        (serde_json::json!({"password": "alice", "workers": 101, "device_limit": 101}), None, Some(1)),
        (serde_json::json!({"password": "alice", "workers": null, "device_limit": null}), None, Some(1)),
    ] {
        server.desired(serde_json::json!([row.clone(), row.as_object().map(|row| {
            let mut other = row.clone();
            other.insert("password".into(), "bob".into());
            other
        })])).await;
        let db = server.app.db.read().await;
        for key in ["alice", "bob"] {
            assert_eq!((db.passwords[key].workers, db.passwords[key].device_limit), (workers, device_limit), "{key}: {row}");
        }
    }
}

#[tokio::test]
async fn the_streams_a_client_is_told_are_the_smaller_of_its_count_and_the_limit() {
    for (limit, asked, told) in [
        (Some(20), "10", 10), // below the limit: the client's own count, not the limit
        (Some(20), "20", 20),
        (Some(20), "50", 20),
        (Some(20), "", 20), // a client that says none: the limit, as before
        (None, "50", 50),
        (None, "", 3),
    ] {
        let mut server = Server::new(&[("alice", "10.66.67.3", None)], false);
        server.app.db.write().await.passwords.get_mut("alice").unwrap().workers = limit;
        let answer = server.stream("alice", A, 1, 1, asked).await;
        assert_eq!(answer.workers(), told, "limit {limit:?}, asked «{asked}»");
        assert_eq!(answer.session.desired_stream_count.load(Ordering::Relaxed), u64::from(told));
    }
    // a stream past the limit is refused, one past the count alone is not
    let mut server = Server::new(&[("alice", "10.66.67.3", None)], false);
    server.app.db.write().await.passwords.get_mut("alice").unwrap().workers = Some(20);
    assert!(server.stream("alice", A, 1, 21, "50").await.line.starts_with("DENIED:invalid_worker_count"));
    assert_eq!(server.stream("alice", A, 1, 20, "50").await.workers(), 20);
}

#[test]
fn the_stream_count_as_a_table() {
    for (limit, asked, agreed, told) in [
        (Some(20), 10, 0, 10),
        (Some(20), 50, 0, 20),
        (Some(20), 0, 0, 20),
        (Some(20), 50, 8, 20), // agreed under an older limit of 8: raised with it
        (Some(20), 0, 8, 8),
        (Some(8), 0, 50, 8),
        (Some(8), 50, 50, 8),
        // no limit: as before the card, the agreed count first
        (None, 10, 0, 10),
        (None, 10, 30, 30),
        (None, 0, 30, 30),
        (None, 0, 0, 3),
    ] {
        assert_eq!(effective_streams(limit, asked, agreed), told, "{limit:?} {asked} {agreed}");
    }
}

/// «С сервера»: at one device a key under swg-panel its logins are one set, whichever device asks, as before the card; from two
/// up each device has its own, and no more of them wait than the limit.
#[tokio::test(start_paused = true)]
async fn the_servers_own_logins_follow_the_limit() {
    use crate::vk_server::tests::{Script, given_cookies, params, server as vk_server, session_answers};
    for limit in [1, 2] {
        crate::swgpanel::TEST_RUN_BY_SWG.with(|word| word.set(Some(true)));
        let mut app = crate::web_panel::tests::router_app("");
        let script = Arc::new(Script::default());
        let dir = app.config_dir.clone();
        Arc::get_mut(&mut app).unwrap().vk = vk_server(&dir, &script);
        app.vk.give(given_cookies(&script)).await.unwrap();
        session_answers(&script);
        script.answer("vchat.startConversation", serde_json::json!({}));
        for host in ["10.0.1.1", "10.0.1.2", "10.0.1.3", "10.0.1.4", "10.0.1.5", "10.0.1.6"] {
            script.answer("vchat.getConversationParams", params(host));
            session_answers(&script);
        }
        {
            let mut db = app.db.write().await;
            db.vk_calls = "server".into();
            let entry = PasswordEntry { ip: pool(3), device_limit: Some(limit), ..Default::default() };
            db.passwords.insert("alice".into(), entry);
        }
        let first = turn_logins_for(&app, "alice", DeviceKey::Id(1), 10, LoginsFor::Direct).await;
        assert_eq!((first.refused.as_str(), first.groups.len()), ("", 1), "limit {limit}");
        assert!(first.no_dns, "the node of this swg-panel hands no questions over");
        let made = script.methods().len();
        let second = turn_logins_for(&app, "alice", DeviceKey::Id(2), 10, LoginsFor::Direct).await;
        assert_eq!(second.refused, "", "limit {limit}");
        let third = turn_logins_for(&app, "alice", DeviceKey::Id(3), 10, LoginsFor::Direct).await;
        if limit == 1 {
            assert_eq!((second.groups.len(), third.refused.as_str()), (1, ""));
            assert_eq!(script.methods().len(), made, "nothing made again");
        } else {
            assert!(script.methods().len() > made, "a set of its own");
            assert_eq!(third.refused, crate::turn_logins::refusal::DEVICES);
            // standalone it is the owner's switch that goes with the logins
            crate::swgpanel::TEST_RUN_BY_SWG.with(|word| word.set(Some(false)));
            for off in [true, false] {
                app.db.write().await.net_dns_off = off;
                let again = turn_logins_for(&app, "alice", DeviceKey::Id(1), 10, LoginsFor::Direct).await;
                assert_eq!((again.refused.as_str(), again.no_dns), ("", off));
            }
        }
    }
}

/// Standalone the number is the key's, else its group's, else the server's; an old app holds no slot and is never refused.
#[tokio::test]
async fn standalone_the_groups_and_the_servers_number_hold_where_a_key_has_none() {
    let mut server = Server::new(&[("own", "10.66.67.3", Some(1)), ("grouped", "10.66.67.4", None), ("plain", "10.66.67.5", None)], false);
    {
        let mut db = server.app.db.write().await;
        db.device_limit = Some(2);
        db.groups.insert("g".into(), crate::model::ClientGroup { id: "g".into(), device_limit: Some(1), ..Default::default() });
        db.passwords.get_mut("grouped").unwrap().group_id = "g".into();
        db.passwords.get_mut("own").unwrap().group_id = "g".into();
    }
    for (key, admitted) in [("own", 1), ("grouped", 1), ("plain", 2)] {
        for (index, device) in [A, B, C].into_iter().enumerate() {
            let line = server.connect(key, device, index as u64 + 1).await.line;
            assert_eq!(line.starts_with("TUNCONF:"), index < admitted, "{key}, device {index}: {line}");
        }
        assert!(server.connect(key, OLD, 9).await.line.starts_with("TUNCONF:"), "{key}: an old app");
    }
    server.every_address_is_one_devices().await;
}

/// The owner's main password has no limit standalone; its further devices hold addresses nothing records, and no key gets one.
#[tokio::test]
async fn the_owners_devices_share_no_address_with_a_key() {
    let mut server = Server::new(&[("alice", "10.66.67.3", Some(2))], false);
    let ips = [
        server.connect("owner-main-password", A, 1).await.ip(),
        server.connect("owner-main-password", B, 2).await.ip(),
        server.connect("alice", A, 3).await.ip(),
        server.connect("alice", B, 4).await.ip(),
        server.connect("owner-main-password", C, 5).await.ip(),
    ];
    assert_eq!(ips, [pool(2), pool(4), pool(3), pool(5), pool(6)]);
    assert_eq!(server.new_key().await, pool(7));
    server.every_address_is_one_devices().await;
}
