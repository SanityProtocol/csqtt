use serde::Serialize;
use std::{
    collections::HashSet,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, AtomicUsize, Ordering},
    },
    time::{Duration, Instant},
};

pub const EVENT_PREFIX: &str = "__CSQTT_EVENT__|";
const NETWORK_TIMEOUT_BURST_WINDOW: Duration = Duration::from_secs(15);

#[derive(Clone)]
pub struct Events {
    enabled: bool,
    network_suspect_emitted: Arc<AtomicBool>,
    network_timeouts: Arc<AtomicUsize>,
    network_timeout_window_started: Arc<Mutex<Option<Instant>>>,
    unavailable_hashes: Arc<Mutex<HashSet<String>>>,
    /// tests: every emitted event (kind, JSON), so an end-to-end case can assert what the app would have received
    #[cfg(test)]
    captured: Arc<Mutex<Vec<(String, String)>>>,
}

impl Events {
    pub fn from_env() -> Self {
        Self::new(crate::settings::var("CSQTT_EVENTS").as_deref() == Some("1"))
    }

    pub(crate) fn new(enabled: bool) -> Self {
        Self {
            enabled,
            network_suspect_emitted: Arc::new(AtomicBool::new(false)),
            network_timeouts: Arc::new(AtomicUsize::new(0)),
            network_timeout_window_started: Arc::new(Mutex::new(None)),
            unavailable_hashes: Arc::new(Mutex::new(HashSet::new())),
            #[cfg(test)]
            captured: Arc::new(Mutex::new(Vec::new())),
        }
    }

    pub fn enabled(&self) -> bool {
        self.enabled
    }

    fn emit<T: Serialize>(&self, kind: &str, payload: impl FnOnce() -> T) {
        if !self.enabled {
            return;
        }
        let payload = payload();
        #[cfg(test)]
        if let Ok(json) = serde_json::to_string(&payload) {
            self.captured.lock().unwrap_or_else(|e| e.into_inner()).push((kind.to_owned(), json));
        }
        if let Some(line) = encode_event(kind, &payload) {
            if line.len() > crate::logging::MAX_PROTOCOL_LINE_BYTES {
                return self.unread(kind, "long", line.len());
            }
            crate::log_output!("{line}");
        }
    }

    /// Card p3-core-words: words of the server came and cannot be handed on. `kind`: the event they stand for; `why`: `long`
    /// (the event would pass the line's limit), `broken` (its pieces came and are no text) or `lost` (some never came, asked
    /// for again too; `bytes` 0). The app keeps the rule and the settings it has: silence means "none", this does not.
    pub fn unread(&self, kind: &str, why: &str, bytes: usize) {
        crate::log_error!("[СЕРВЕР] Не прочитано от сервера: {kind} ({why}, {bytes} Б)");
        self.emit("UNREAD", || serde_json::json!({"kind": kind, "why": why, "bytes": bytes}));
    }

    #[cfg(test)]
    pub(crate) fn captured(&self) -> Vec<(String, String)> {
        self.captured.lock().unwrap_or_else(|e| e.into_inner()).clone()
    }

    pub fn ready(&self, worker: usize) {
        self.emit("READY", || serde_json::json!({"worker": worker}));
    }

    /// The session of [`Self::ready`] ended, said of worker ≤ 1 alone: the server says its rule and settings on that stream, so
    /// the app counts its wait for them within one life of it (card p3-controls-app).
    pub fn down(&self, worker: usize) {
        self.emit("DOWN", || serde_json::json!({"worker": worker}));
    }

    pub fn stopped(&self) {
        self.emit("STOPPED", || serde_json::json!({}));
    }

    pub fn process(&self, pid: u32) {
        self.emit("PROCESS", || serde_json::json!({"pid": pid}));
    }

    pub fn config(&self, config: &str) {
        self.emit("CONFIG", || serde_json::json!({"config": config}));
    }

    pub fn routing(&self, routing_json: &str) {
        self.emit("ROUTING", || serde_json::json!({"routing": routing_json}));
    }

    /// S8: the hashes the server sent for this password (JSON `{"version":1,"hashes":[…]}`); the app stores them (B5e)
    pub fn hashes(&self, hashes_json: &str) {
        self.emit("HASHES", || serde_json::json!({"hashes": hashes_json}));
    }

    /// S9 (card p3-b8-notices): the password's whole set of server messages (JSON `{"version":1,"notices":[…]}`, the
    /// empty set too); the app keeps the set as its profile's and shows what is new
    pub fn notices(&self, notices_json: &str) {
        self.emit("NOTICES", || serde_json::json!({"notices": notices_json}));
    }

    /// Card p3-networks: the networks this device carries, as the server wrote it (`{"version":1,"to":[…],"from":"…/24"}`; `to`
    /// empty: none)
    pub fn networks(&self, networks_json: &str) {
        self.emit("NETWORKS", || serde_json::json!({"networks": networks_json}));
    }

    /// «С сервера»: the TURN logins the run took (the server's direct answer, or a push through the tunnel), JSON as the
    /// server wrote it; the app keeps them for its next start (D5b). Never written to «Логи».
    pub fn turn_logins(&self, logins_json: &str) {
        // gzip + base64: seven groups of VK's logins run past one log line's 4096 bytes (the review's F15)
        use std::io::Write;
        let mut gz = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::default());
        let packed = gz.write_all(logins_json.as_bytes()).ok().and_then(|()| gz.finish().ok());
        let Some(packed) = packed else {
            return;
        };
        let encoded = base64::Engine::encode(&base64::engine::general_purpose::STANDARD, packed);
        self.emit("TURN_LOGINS", || serde_json::json!({"logins_gz": encoded}));
    }

    /// «Свой звонок» (card p3-teams-guests): which identity the run is on — `guest` (a VK Teams guest) or `account` (the
    /// phone's VK account); `reason`: why an «Авто» run moved to the account (`closed`, `no_answer`), "" otherwise. The
    /// app's run view and «Логи» read it, never guess it (plan CALL-PROVIDERS §2.2.1).
    pub fn identity(&self, identity: &str, reason: &str) {
        self.emit("VK_IDENTITY", || serde_json::json!({"identity": identity, "reason": reason}));
    }

    /// «По ссылкам» on two providers (card p3-dion, plan CALL-PROVIDERS §17.3 K4): the run went on with `provider` (`vk` |
    /// `dion`), the reserve, because the main one refused — `reason` the main's words. «Логи» says the switch.
    pub fn provider(&self, provider: &str, reason: &str) {
        self.emit("PROVIDER", || serde_json::json!({"provider": provider, "reason": reason}));
    }

    pub fn workers(&self, workers: u32) {
        self.emit("WORKERS", || serde_json::json!({"workers": workers}));
    }

    pub fn error(&self, code: &str, message: &str, fatal: bool) {
        self.emit(
            "ERROR",
            || serde_json::json!({"code": code, "message": message, "fatal": fatal}),
        );
    }

    /// `dormant` (§1.9): the phone slept and nothing has wanted the tunnel since. The app then takes a stream count
    /// of zero for a tunnel at rest, which repairs itself when it is needed, and restarts nothing.
    /// `busy` (card p3-dynamic-streams), under «Динамически» only: whether the run holds its top (something loads) or
    /// its quiet 3; a fixed count's line carries no such field. `held` (card p3-dynamic-old-server-line): the streams a
    /// «Динамически» run holds for good because its server is older than 2.6.0 (it then says no `busy`). `waiting` (card
    /// p3-server-gone), said only while true: the run waits for its server, its streams on their allocations — a stream
    /// count of zero the app then restarts nothing for.
    #[allow(clippy::too_many_arguments)]
    pub fn stats(
        &self,
        active: i32,
        bytes_up: i64,
        bytes_down: i64,
        dormant: bool,
        busy: Option<bool>,
        held: Option<usize>,
        waiting: bool,
    ) {
        self.emit("STATS", || {
            let mut line = serde_json::json!({
                "active": active,
                "bytes_up": bytes_up,
                "bytes_down": bytes_down,
                "dormant": dormant
            });
            if let Some(busy) = busy {
                line["busy"] = serde_json::Value::Bool(busy);
            }
            if let Some(held) = held {
                line["held"] = serde_json::Value::from(held);
            }
            if waiting {
                line["waiting"] = serde_json::Value::Bool(true);
            }
            line
        });
    }

    /// M-32: the diagnostics window (only with `CSQTT_DIAGNOSTICS=1`)
    pub fn traffic(&self, payload: serde_json::Value) {
        self.emit("TRAFFIC", || payload);
    }

    /// M-32: a worker session's stage record (only with `CSQTT_DIAGNOSTICS=1`)
    pub fn stream(&self, payload: serde_json::Value) {
        self.emit("STREAM", || payload);
    }

    /// M-86: a PROBE's answer
    pub fn probe(&self, payload: serde_json::Value) {
        self.emit("PROBE", || payload);
    }

    /// Card p3-ssh-via-vpn: a DIAL's answer
    pub fn dial(&self, payload: serde_json::Value) {
        self.emit("DIAL", || payload);
    }

    /// Card p3-proxy-core: the proxy's port (proxy.rs)
    pub fn proxy(&self, payload: serde_json::Value) {
        self.emit("PROXY", || payload);
    }

    /// Card p3-ping-light: one row's ping (ping.rs `Outcome`)
    pub fn ping(&self, payload: serde_json::Value) {
        self.emit("PING", || payload);
    }

    /// Card p3-create-links: the one VK Teams link a press made, or why there is none (main.rs `run_make_teams_link`). It
    /// holds the link whole: the app never writes this event to «Логи».
    pub fn teams_link(&self, payload: serde_json::Value) {
        self.emit("TEAMS_LINK", || payload);
    }

    /// Card p3-vk-link: the hash of the one VK call a press made, or why there is none (main.rs `run_make_vk_link`); never
    /// written to «Логи», as a `TEAMS_LINK` is not.
    pub fn vk_link(&self, payload: serde_json::Value) {
        self.emit("VK_LINK", || payload);
    }

    /// Card p3-share-pairing: how a job with the phone's Wireless debugging ended (adb.rs). A pairing's holds the key: the
    /// app never writes this event to «Логи».
    pub fn adb(&self, payload: serde_json::Value) {
        self.emit("ADB", || payload);
    }

    pub fn active_zero(&self) {
        self.emit("ACTIVE_ZERO", || serde_json::json!({}));
    }

    pub fn tun_lost(&self) {
        self.emit("TUN_LOST", || serde_json::json!({}));
    }

    pub fn dtls(&self, worker: usize, message: &str) {
        self.emit(
            "DTLS",
            || serde_json::json!({"worker": worker, "message": message}),
        );
    }

    /// D2: what the run found of its server's binding, once each (`session::ServerBinding`): `bound` (the app keeps it
    /// for this server and password), `unbound` (an old server), `refused` (a server that bound before did not answer).
    pub fn bind(&self, state: &str) {
        self.emit("BIND", || serde_json::json!({"state": state}));
    }

    pub fn progress(&self, kind: &str) {
        self.emit("PROGRESS", || serde_json::json!({"kind": kind}));
    }

    pub fn network_timeout(&self) {
        let now = Instant::now();
        let mut window = self
            .network_timeout_window_started
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if window.is_none_or(|started| {
            now.saturating_duration_since(started) > NETWORK_TIMEOUT_BURST_WINDOW
        }) {
            *window = Some(now);
            self.network_timeouts.store(0, Ordering::Release);
            self.network_suspect_emitted.store(false, Ordering::Release);
        }
        let should_emit = self.network_timeouts.fetch_add(1, Ordering::AcqRel) + 1 >= 6
            && !self.network_suspect_emitted.swap(true, Ordering::AcqRel);
        drop(window);
        if should_emit {
            self.emit("NETWORK_SUSPECT", || serde_json::json!({}));
        }
    }

    pub fn network_recovered(&self) {
        self.network_timeouts.store(0, Ordering::Release);
        self.network_suspect_emitted.store(false, Ordering::Release);
        let mut window = self
            .network_timeout_window_started
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        *window = None;
    }

    pub fn call_unavailable(&self, hash: &str, code: i64) {
        const MAX_UNAVAILABLE_HASHES: usize = 512;
        let should_emit = self
            .unavailable_hashes
            .lock()
            .map(|mut hashes| {
                let inserted = hashes.insert(hash.to_owned());
                if hashes.len() > MAX_UNAVAILABLE_HASHES {
                    hashes.clear();
                    hashes.insert(hash.to_owned());
                }
                inserted
            })
            .unwrap_or(false);
        if should_emit {
            self.emit(
                "CALL_UNAVAILABLE",
                || serde_json::json!({"hash": hash, "code": code}),
            );
        }
    }
}

fn encode_event<T: Serialize>(kind: &str, payload: &T) -> Option<String> {
    let json = serde_json::to_string(payload).ok()?;
    Some(format!("{EVENT_PREFIX}{kind}|{json}"))
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Card p3-core-words: the largest message of each kind a server can send goes out whole. A rule: three lists of 4096
    /// (rust-server ROUTING_LIST_MAX), a package of 255, a domain of 253, a range of addresses; a set of messages: 20 of 1000
    /// characters (NOTICES_LIVE_MAX, NOTICE_TEXT_MAX), each escaped twice; the links of the owner's calls: 16 of 128 and the like.
    #[test]
    fn the_largest_message_of_each_kind_is_one_whole_event() {
        let list = |entry: String| vec![entry; 4096];
        let rule = serde_json::json!({
            "version": 2, "name": "я".repeat(200), "packages": list("p".repeat(255)), "domains": list("d".repeat(253)),
            "ips": list("255.255.255.255-255.255.255.255".into()), "forced": true,
        })
        .to_string();
        let notices = serde_json::json!({"version": 1, "notices": vec![
            serde_json::json!({"id": "i".repeat(32), "rev": u32::MAX, "text": "\"\n".repeat(500), "created_at": i64::MAX, "expires_in": i64::MAX});
            20
        ]})
        .to_string();
        let hashes = serde_json::json!({"version": 1, "hashes": vec!["h".repeat(128); 16], "teams": vec!["t".repeat(256); 16], "dion": vec!["d".repeat(256); 16]}).to_string();
        let events = Events::new(true);
        events.routing(&rule);
        events.notices(&notices);
        events.hashes(&hashes);
        let sizes: Vec<(String, usize)> = events.captured().iter().map(|(kind, json)| (kind.clone(), json.len())).collect();
        assert_eq!(sizes.iter().map(|(kind, _)| kind.as_str()).collect::<Vec<_>>(), ["ROUTING", "NOTICES", "HASHES"]);
        assert!((2_200_000..2_400_000).contains(&sizes[0].1), "{sizes:?}");
        assert!(sizes[1].1 < 100_000 && sizes[2].1 < 12_000, "{sizes:?}");
        // the core reads the same rule back from the app in one line
        assert!(sizes[0].1 < crate::logging::MAX_PROTOCOL_LINE_BYTES / 3 * 2);
    }

    #[test]
    fn an_event_too_long_for_a_line_says_so() {
        let events = Events::new(true);
        events.routing(&"r".repeat(crate::logging::MAX_PROTOCOL_LINE_BYTES));
        let said = events.captured();
        assert_eq!(said.last().unwrap().0, "UNREAD");
        let what: serde_json::Value = serde_json::from_str(&said.last().unwrap().1).unwrap();
        assert_eq!((what["kind"].as_str(), what["why"].as_str()), (Some("ROUTING"), Some("long")));
        assert!(what["bytes"].as_u64().unwrap() > crate::logging::MAX_PROTOCOL_LINE_BYTES as u64);
    }

    #[test]
    fn no_payload_lifecycle_events_are_json_objects() {
        assert_eq!(
            encode_event("READY", &serde_json::json!({})).as_deref(),
            Some("__CSQTT_EVENT__|READY|{}")
        );
        assert_eq!(
            encode_event("STOPPED", &serde_json::json!({})).as_deref(),
            Some("__CSQTT_EVENT__|STOPPED|{}")
        );
        assert_eq!(
            encode_event("ACTIVE_ZERO", &serde_json::json!({})).as_deref(),
            Some("__CSQTT_EVENT__|ACTIVE_ZERO|{}")
        );
        assert_eq!(
            encode_event("TUN_LOST", &serde_json::json!({})).as_deref(),
            Some("__CSQTT_EVENT__|TUN_LOST|{}")
        );
    }

    #[test]
    fn fatal_error_event_keeps_the_code_and_message() {
        assert_eq!(
            encode_event(
                "ERROR",
                &serde_json::json!({
                    "code": "authentication_rejected",
                    "message": "FATAL_AUTH: invalid password",
                    "fatal": true
                }),
            )
            .as_deref(),
            Some(
                "__CSQTT_EVENT__|ERROR|{\"code\":\"authentication_rejected\",\"fatal\":true,\"message\":\"FATAL_AUTH: invalid password\"}"
            )
        );
    }

    /// Card p3-dynamic-old-server-line: the STATS line says `held` only for a run that holds (then with no `busy`), and
    /// `busy` only under «Динамически» — a fixed count's line carries neither.
    #[test]
    fn stats_say_held_only_for_a_held_run() {
        let events = Events::new(true);
        events.stats(19, 1, 2, false, None, Some(20), false);
        events.stats(3, 1, 2, false, Some(false), None, false);
        events.stats(10, 1, 2, false, None, None, false);
        let lines: Vec<serde_json::Value> =
            events.captured().iter().map(|(_, json)| serde_json::from_str(json).unwrap()).collect();
        assert_eq!((lines[0]["held"].as_u64(), lines[0].get("busy")), (Some(20), None));
        assert_eq!((lines[1].get("held"), lines[1]["busy"].as_bool()), (None, Some(false)));
        assert_eq!((lines[2].get("held"), lines[2].get("busy")), (None, None));
    }

    /// Card p3-server-gone: the STATS line says `waiting` only while the run waits for its server, so a line from a
    /// run that does not wait reads as it did before the card.
    #[test]
    fn stats_say_waiting_only_while_the_run_waits() {
        let events = Events::new(true);
        events.stats(0, 0, 2, false, None, None, true);
        events.stats(2, 2, 2, false, None, None, false);
        let lines: Vec<serde_json::Value> =
            events.captured().iter().map(|(_, json)| serde_json::from_str(json).unwrap()).collect();
        assert_eq!(lines[0]["waiting"].as_bool(), Some(true));
        assert_eq!(lines[1].get("waiting"), None);
    }

    #[test]
    fn disabled_events_do_not_build_payloads() {
        let events = Events::new(false);
        let built = AtomicBool::new(false);
        events.emit("STATS", || {
            built.store(true, Ordering::Release);
            serde_json::json!({})
        });
        assert!(!built.load(Ordering::Acquire));
    }

    #[test]
    fn network_suspect_requires_a_timeout_burst_and_resets_after_recovery() {
        let events = Events::new(false);
        for _ in 0..5 {
            events.network_timeout();
        }
        assert!(!events.network_suspect_emitted.load(Ordering::Acquire));
        events.network_timeout();
        assert!(events.network_suspect_emitted.load(Ordering::Acquire));
        events.network_recovered();
        assert_eq!(events.network_timeouts.load(Ordering::Acquire), 0);
        assert!(!events.network_suspect_emitted.load(Ordering::Acquire));
    }

    #[test]
    fn sparse_turn_timeouts_do_not_become_a_network_outage() {
        let events = Events::new(false);
        events.network_timeout();
        {
            let mut window = events
                .network_timeout_window_started
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            *window =
                Some(Instant::now() - NETWORK_TIMEOUT_BURST_WINDOW - Duration::from_millis(1));
        }
        for _ in 0..5 {
            events.network_timeout();
        }
        assert_eq!(events.network_timeouts.load(Ordering::Acquire), 5);
        assert!(!events.network_suspect_emitted.load(Ordering::Acquire));
    }

    #[test]
    fn call_unavailable_is_deduplicated_per_hash() {
        let events = Events::new(false);
        events.call_unavailable("dead-call", 951);
        events.call_unavailable("dead-call", 951);
        events.call_unavailable("other-call", 951);
        let hashes = events.unavailable_hashes.lock().unwrap();
        assert_eq!(hashes.len(), 2);
        assert!(hashes.contains("dead-call"));
        assert!(hashes.contains("other-call"));
    }
}
