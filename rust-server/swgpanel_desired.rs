// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//
// Card p3-swg-server: what a server under the swg panel (`--desired`, `--no-web`) takes from desired.json beside its
// passwords, and what it tells the panel back. Under the swg panel the server has no web panel, so desired.json is the one
// way in, and its store and its config dir the one way back (swg-noded reads both every pass).
//   - The server's VK and Dion accounts: a give (`vk_account` / `dion_account`: `{id, cookies | token | remove}`) is applied
//     once per `id`, as the web panel's «Аккаунт VK/Dion сервера» applies one — checked with VK or Dion first, a refusal
//     keeping the account before it — by one task of its own, never in the reconcile (a check takes seconds).
//   - The accounts' state: one meta row a kind (`vk_account` / `dion_account`), rewritten only when it changes.
//   - The live streams: `<config dir>/streams.json`, `{password: live streams}` (swg's ONLINE-STREAMS-PLAN §2).
// Card p3-address-rest: and what the node says of its rules, `<config dir>/rules-at` (`rules_at`).

use std::collections::BTreeMap;
use std::sync::Arc;
use std::sync::atomic::Ordering;
use std::time::{Duration, Instant};

use crate::App;
use crate::vk_server::VkServer;

/// The longest `id` a give may carry (the panel's are 16 hex): the id is kept in the row.
const ID_MAX: usize = 64;
/// How much of a refusal's words the row keeps.
const GIVEN_ERR_MAX: usize = 200;
/// How often the rows and the streams are looked at.
const EVERY: Duration = Duration::from_secs(5);
/// A stream is live while its last inbound packet (a keepalive at least every 10 s) is under this many seconds old.
const LIVE_SECS: u64 = 30;
/// streams.json is written at least this often while nothing moves: the node believes it for 90 s from its mtime.
const HEARTBEAT: Duration = Duration::from_secs(60);
pub const STREAMS_FILE: &str = "streams.json";
/// Written by swg-noded, at most once a minute and only after every rule that names an address was written: one line, the Unix
/// second just before it read the store those rules were made from.
pub const RULES_AT_FILE: &str = "rules-at";

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    Vk,
    Dion,
}

const KINDS: [Kind; 2] = [Kind::Vk, Kind::Dion];

/// One give of desired.json: a sign-in to take — VK's cookies or token, Dion's cookies — or the account's removal. No
/// `Debug`: it carries the secret, and nothing prints it.
#[derive(Clone, Default, serde::Deserialize)]
pub struct Give {
    pub id: String,
    #[serde(default)]
    pub cookies: String,
    #[serde(default)]
    pub token: String,
    #[serde(default)]
    pub remove: bool,
}

/// What desired.json gives now, a kind each (none: no give is pending on the panel).
#[derive(Clone, Default)]
pub struct Gives {
    pub vk: Option<Give>,
    pub dion: Option<Give>,
}

impl Gives {
    /// desired.json's `vk_account` and `dion_account`, each read on its own: a key of a wrong shape, or with an `id` that is
    /// empty or longer than [ID_MAX], is that key ignored — never the whole file, so a bad give holds back no password.
    pub fn of(vk: Option<&serde_json::Value>, dion: Option<&serde_json::Value>) -> Self {
        Self { vk: give_of("vk_account", vk), dion: give_of("dion_account", dion) }
    }

    fn get(&self, kind: Kind) -> Option<&Give> {
        match kind {
            Kind::Vk => self.vk.as_ref(),
            Kind::Dion => self.dion.as_ref(),
        }
    }
}

fn give_of(key: &str, value: Option<&serde_json::Value>) -> Option<Give> {
    let value = value.filter(|value| !value.is_null())?;
    match serde_json::from_value::<Give>(value.clone()) {
        Ok(give) if !give.id.is_empty() && give.id.chars().count() <= ID_MAX => Some(give),
        _ => {
            eprintln!("[DESIRED] {key}: not a give (an id of 1–{ID_MAX} characters and a sign-in or remove), ignored");
            None
        }
    }
}

/// The last give of a kind the server took: its `id`, and why VK or Dion refused it (empty: taken).
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Taken {
    pub given: String,
    pub given_err: String,
}

impl Taken {
    /// Read back from the kind's row as the store keeps it, so a restart takes no give twice.
    pub fn of_row(row: &str) -> Self {
        let row: serde_json::Value = serde_json::from_str(row).unwrap_or_default();
        let text = |key: &str| row.get(key).and_then(serde_json::Value::as_str).unwrap_or_default().to_owned();
        Self { given: text("given"), given_err: text("given_err") }
    }
}

/// Applies one give as the web panel's «Аккаунт VK/Dion сервера» does (web_panel.rs `vk_account_post`, `dion_account_post`
/// and their «Убрать»). No `via` comes from the panel, so a VK account given here is `paste`. Unlike the web panel's
/// «Убрать», nothing here turns «С сервера» off: under the swg panel the way is the panel's (desired.json's `vk_calls`).
async fn apply(vk: &VkServer, kind: Kind, give: &Give) -> anyhow::Result<()> {
    match (kind, give.remove) {
        (Kind::Vk, true) => vk.remove().await.map(drop),
        (Kind::Vk, false) => vk
            .give(crate::vk_server::Given { cookies: give.cookies.clone(), token: give.token.clone(), via: String::new() })
            .await
            .map(drop),
        (Kind::Dion, true) => vk.dion.remove().await.map(drop),
        (Kind::Dion, false) => vk.dion.give(&give.cookies).await.map(drop),
    }
}

/// Takes one give: applied, and what the row says of it — its id, and the refusal's words (the web panel's 422) when VK or
/// Dion refused it or did not answer; the account before it stays then. A give is never tried again on its own: the
/// operator gives again.
pub async fn take(vk: &VkServer, kind: Kind, give: &Give) -> Taken {
    let given_err = match apply(vk, kind, give).await {
        Ok(()) => String::new(),
        Err(error) => format!("{error:#}").chars().take(GIVEN_ERR_MAX).collect(),
    };
    Taken { given: give.id.clone(), given_err }
}

/// The kind's row for the swg panel: the account's state, whether guests get in, VK's user id, and the last give taken —
/// what the panel's sheet shows. Never a secret, and nothing that moves with each login (VK's `issued`, Dion's `checked`),
/// so the row changes only on an event. Keys in a fixed order (serde_json's map is sorted): equal states, equal text.
/// Card p3-vk-url: VK's also says why VK refused the account (`refused`: its code and words) and when VK last asked it for a
/// captcha (`captcha`, Unix s) — each set once by its event, so neither moves the row between events; swgPanel's sheet words them.
pub fn row(vk: &VkServer, kind: Kind, taken: &Taken) -> String {
    let (state, guests, user_id, refused, captcha) = match kind {
        Kind::Vk => {
            let status = vk.status();
            (status.state, status.guests, status.user_id, status.refused, status.captcha)
        }
        Kind::Dion => {
            let status = vk.dion.status();
            (status.state, status.guests, String::new(), String::new(), None)
        }
    };
    let mut row = serde_json::Map::new();
    row.insert("state".into(), state.into());
    row.insert("guests".into(), guests.into());
    for (key, value) in [("user_id", user_id), ("given", taken.given.clone()), ("given_err", taken.given_err.clone()), ("refused", refused)] {
        if !value.is_empty() {
            row.insert(key.into(), value.into());
        }
    }
    if let Some(at) = captcha {
        row.insert("captcha".into(), at.into());
    }
    serde_json::Value::Object(row).to_string()
}

/// The accounts' task (under `--desired` only): what desired.json gives comes through `wanted` from the reconcile; it
/// looks on each change and every [EVERY].
pub async fn accounts_loop(app: Arc<App>, mut wanted: tokio::sync::watch::Receiver<Gives>) {
    let mut held = Held::of(&app).await;
    let mut tick = tokio::time::interval(EVERY);
    tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    loop {
        let gives = wanted.borrow_and_update().clone();
        held.look(&app, &gives).await;
        tokio::select! {
            changed = wanted.changed() => if changed.is_err() { return },
            _ = tick.tick() => {}
        }
    }
}

/// What the accounts' task holds between looks: the last give taken of each kind, and the rows as last written.
pub struct Held {
    taken: [Taken; 2],
    rows: [String; 2],
}

impl Held {
    pub async fn of(app: &Arc<App>) -> Self {
        let db = app.db.read().await;
        Self {
            taken: [Taken::of_row(&db.swg_vk_account), Taken::of_row(&db.swg_dion_account)],
            rows: [db.swg_vk_account.clone(), db.swg_dion_account.clone()],
        }
    }

    /// One look: each kind in turn (so a give and a removal never race, and the latest one wins) takes a give whose id is
    /// not the last one taken; then the rows go to the store if either changed.
    pub async fn look(&mut self, app: &Arc<App>, gives: &Gives) {
        for (slot, kind) in KINDS.into_iter().enumerate() {
            let Some(give) = gives.get(kind).filter(|give| give.id != self.taken[slot].given) else {
                continue;
            };
            self.taken[slot] = take(&app.vk, kind, give).await;
            let taken = &self.taken[slot];
            let what = match kind {
                Kind::Vk => "Аккаунт VK сервера",
                Kind::Dion => "Аккаунт Dion сервера",
            };
            let module = if kind == Kind::Vk { "VK" } else { "DION" };
            let message = match (give.remove, taken.given_err.is_empty()) {
                (true, true) => format!("{what} убран (swg)"),
                (true, false) => format!("{what} не убран (swg): {}", taken.given_err),
                (false, true) if kind == Kind::Vk => format!("{what} задан (swg): id {}", app.vk.status().user_id),
                (false, true) => format!("{what} задан (swg)"),
                (false, false) => format!("{what} не задан (swg): {}", taken.given_err),
            };
            crate::log_event(app, if taken.given_err.is_empty() { "INFO" } else { "WARNING" }, module, &message);
            // as the web panel's Dion give: the keeper looks at once, so the server's room is made now
            if kind == Kind::Dion && !give.remove && taken.given_err.is_empty() {
                app.vk.teams_wake.notify_one();
            }
        }
        let rows = [row(&app.vk, Kind::Vk, &self.taken[0]), row(&app.vk, Kind::Dion, &self.taken[1])];
        if rows != self.rows {
            let mut db = app.db.write().await;
            db.swg_vk_account.clone_from(&rows[0]);
            db.swg_dion_account.clone_from(&rows[1]);
            app.db_persistence.submit(db.clone());
            self.rows = rows;
        }
    }
}

/// Each password's live streams: its sessions holding an address (a stream whose READY took one) whose last inbound
/// packet is under [LIVE_SECS] old — the dataplane's own stamp, refreshed each second; nothing on the packet path.
pub fn live_streams(sessions: &dashmap::DashMap<u64, Arc<crate::protocol::Session>>, now: u64) -> BTreeMap<String, u32> {
    let mut counts: BTreeMap<String, u32> = BTreeMap::new();
    for entry in sessions.iter() {
        let session = entry.value();
        if crate::lock_unpoison(&session.tunnel_ip).is_none()
            || now.saturating_sub(session.last_inbound.load(Ordering::Relaxed)) >= LIVE_SECS
        {
            continue;
        }
        match counts.get_mut(session.password.as_str()) {
            Some(count) => *count += 1,
            None => {
                counts.insert(session.password.clone(), 1);
            }
        }
    }
    counts
}

/// Whether streams.json is written now: the first time, when a count moved, or once the last write is [HEARTBEAT] old.
fn due(last: Option<&(BTreeMap<String, u32>, Instant)>, counts: &BTreeMap<String, u32>, now: Instant) -> bool {
    last.is_none_or(|(written, at)| written != counts || now.saturating_duration_since(*at) >= HEARTBEAT)
}

/// The streams' task (under `--desired` only): every [EVERY], `<config dir>/streams.json` (0600 — it names passwords, as
/// the store beside it; a temporary file renamed over it) when [due]. A write that fails is said once, then again only
/// after one has worked.
pub async fn streams_loop(app: Arc<App>) {
    let path = app.config_dir.join(STREAMS_FILE);
    let mut last: Option<(BTreeMap<String, u32>, Instant)> = None;
    let mut failing = false;
    let mut tick = tokio::time::interval(EVERY);
    tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    loop {
        tick.tick().await;
        let counts = live_streams(&app.sessions, wall_secs());
        let at = Instant::now();
        if !due(last.as_ref(), &counts, at) {
            continue;
        }
        let written = serde_json::to_vec(&counts)
            .map_err(anyhow::Error::from)
            .and_then(|bytes| crate::vk_server::write_private(&path, &bytes));
        match written {
            Ok(()) => {
                failing = false;
                last = Some((counts, at));
            }
            Err(error) => {
                if !failing {
                    eprintln!("[DESIRED] {} не записан: {error:#}", path.display());
                }
                failing = true;
            }
        }
    }
}

/// Card p3-address-rest: what [RULES_AT_FILE] says. None without the file: a node from before it, or one with no good pass yet.
/// 0 for anything else than a time, so that an address given back goes on resting (`Database::rules_at`).
pub fn rules_at(config_dir: &std::path::Path) -> Option<i64> {
    match std::fs::read_to_string(config_dir.join(RULES_AT_FILE)) {
        Ok(text) => Some(text.trim().parse().unwrap_or(0).max(0)),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => None,
        Err(_) => Some(0),
    }
}

/// Takes [rules_at] over into the store in memory when it moved (once a minute). An address given back at a time the clock has not
/// reached (it was ahead then) counts from here, else it would rest until the clock is there; only here, with the node reading
/// again, for the clock that is wrong may be this one.
pub async fn take_rules_at(app: &Arc<App>) {
    let said = rules_at(&app.config_dir);
    if app.db.read().await.rules_at != said {
        let mut db = app.db.write().await;
        db.rules_at = said;
        let now = crate::model::now();
        for (at, _) in db.address_given_back.values_mut() {
            *at = now.min(*at);
        }
    }
}

fn wall_secs() -> u64 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |since| since.as_secs())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::vk_server::tests::{Script, dir, server};

    fn give(id: &str, cookies: &str) -> Give {
        Give { id: id.into(), cookies: cookies.into(), ..Give::default() }
    }

    fn removal(id: &str) -> Give {
        Give { id: id.into(), remove: true, ..Give::default() }
    }

    fn minted(script: &Script, user: u64) {
        script.answer("web_token", serde_json::json!({"type": "okay", "data": {"access_token": "vk1.a.web", "expires": 1, "user_id": user}}));
    }

    #[test]
    fn a_give_of_a_wrong_shape_is_that_give_ignored() {
        let value = |text: &str| serde_json::from_str::<serde_json::Value>(text).unwrap();
        let gives = Gives::of(Some(&value(r#"{"id": "0123456789abcdef", "cookies": "remixsid=s"}"#)), Some(&value(r#"{"id": "d1", "remove": true}"#)));
        let (vk, dion) = (gives.vk.unwrap(), gives.dion.unwrap());
        assert_eq!((vk.id.as_str(), vk.cookies.as_str(), vk.remove), ("0123456789abcdef", "remixsid=s", false));
        assert!(dion.remove);
        for bad in [r#""remixsid=s""#, r#"{"cookies": "remixsid=s"}"#, r#"{"id": "", "cookies": "x"}"#, r#"{"id": 7}"#, "null"] {
            assert!(Gives::of(Some(&value(bad)), None).vk.is_none(), "{bad}");
        }
        assert!(Gives::of(Some(&value(&format!(r#"{{"id": "{}"}}"#, "a".repeat(65)))), None).vk.is_none(), "an id past 64");
        assert!(Gives::of(None, None).vk.is_none());
    }

    /// Through the real reconcile: «Провайдер» is Dion only when desired.json says so (absent = VK: a panel before card
    /// calls writes none); a give of a wrong shape is ignored while the passwords beside it apply; an unreadable file
    /// hands nothing on, so the gives stay as they were.
    #[tokio::test]
    async fn the_provider_comes_from_desired_json_and_a_bad_give_holds_back_no_password() {
        let app = crate::web_panel::tests::router_app("");
        let path = app.config_dir.join("desired.json");
        for (file, stored) in [
            (r#"{"passwords": [], "prov": "dion"}"#, "dion"),
            (r#"{"passwords": []}"#, ""),
            (r#"{"passwords": [], "prov": "dion"}"#, "dion"),
            (r#"{"passwords": [], "prov": "vk"}"#, ""),
            (r#"{"passwords": [], "prov": "dion"}"#, "dion"),
            (r#"{"passwords": [], "prov": "anything"}"#, ""),
        ] {
            std::fs::write(&path, file).unwrap();
            assert!(crate::swgpanel_reconcile_desired(&app, &path).await.is_some(), "{file}");
            assert_eq!(app.db.read().await.prov, stored, "{file}");
        }
        std::fs::write(&path, r#"{"passwords": [{"password": "p-one"}], "vk_account": "remixsid=s", "dion_account": {"id": "d1", "remove": true}}"#).unwrap();
        let gives = crate::swgpanel_reconcile_desired(&app, &path).await.expect("a file read");
        assert!(app.db.read().await.passwords.contains_key("p-one"), "the password applied beside a bad give");
        assert!(gives.vk.is_none() && gives.dion.is_some_and(|give| give.remove && give.id == "d1"));
        std::fs::write(&path, "{").unwrap();
        assert!(crate::swgpanel_reconcile_desired(&app, &path).await.is_none());
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    #[tokio::test]
    async fn a_vk_give_is_taken_once_a_refusal_keeps_the_account_before_and_the_row_holds_no_secret() {
        let dir = dir("swg-give");
        let script = Arc::new(Script::default());
        let vk = server(&dir, &script);
        minted(&script, 777);
        let taken = take(&vk, Kind::Vk, &give("g1", "remixsid=secret-sid; remixir=old")).await;
        assert_eq!(taken, Taken { given: "g1".into(), given_err: String::new() });
        assert_eq!((vk.status().state, vk.status().user_id.as_str(), vk.status().via.as_str()), ("ok", "777", "paste"));
        let row = row(&vk, Kind::Vk, &taken);
        assert_eq!(row, r#"{"given":"g1","guests":"closed","state":"ok","user_id":"777"}"#);
        assert!(!row.contains("secret") && !row.contains("issued") && !row.contains("via"), "{row}");
        assert_eq!(Taken::of_row(&row), taken, "read back after a restart");
        // VK refuses the next one: its words in the row, the account before it kept
        script.answer("web_token", serde_json::json!({"type": "error", "error_info": "unauthorized"}));
        let refused = take(&vk, Kind::Vk, &give("g2", "remixsid=other")).await;
        assert_eq!(refused.given, "g2");
        assert!(refused.given_err.contains("вход в VK закончился"), "{}", refused.given_err);
        assert_eq!(vk.status().user_id, "777", "the account before it stays");
        let row = super::row(&vk, Kind::Vk, &refused);
        assert!(row.contains(r#""given_err":"VK не принял cookie"#) && !row.contains("other"), "{row}");
        // a token
        script.answer("users.get", serde_json::json!({"response": [{"id": 888}]}));
        let token = Give { id: "g3".into(), token: "vk1.a.0123456789abcdefghij".into(), ..Give::default() };
        assert_eq!(take(&vk, Kind::Vk, &token).await.given_err, "");
        assert_eq!(vk.status().user_id, "888");
        assert!(!super::row(&vk, Kind::Vk, &Taken::default()).contains("vk1.a."));
        // «Убрать»
        assert_eq!(take(&vk, Kind::Vk, &removal("g4")).await.given_err, "");
        assert_eq!(super::row(&vk, Kind::Vk, &Taken::default()), r#"{"guests":"closed","state":"none"}"#);
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// Card p3-vk-url: the VK row carries why VK refused the account and when it asked for a captcha — what swgPanel's sheet
    /// words (js/csqtt-guard.js vkRefused / vkCaptcha) — and nothing more.
    #[tokio::test(start_paused = true)]
    async fn the_vk_row_says_why_vk_refused_the_account_and_when_it_asked_for_a_captcha() {
        use crate::protocol::DeviceKey;
        use crate::vk_server::Asker;
        let dir = dir("swg-refused");
        let script = Arc::new(Script::default());
        let vk = server(&dir, &script);
        script.answer("users.get", serde_json::json!({"response": [{"id": 888}]}));
        let token = Give { id: "g1".into(), token: format!("vk1.a.{}", "0123456789".repeat(3)), ..Give::default() };
        assert_eq!(take(&vk, Kind::Vk, &token).await.given_err, "");
        script.answer("messages.getCallToken", serde_json::json!({"error": {"error_code": 14, "error_msg": "Captcha needed"}}));
        assert!(vk.issue("pw", DeviceKey::Legacy, 10, Asker::Connected).await.is_err());
        let at = vk.status().captcha.expect("VK asked for a captcha");
        let taken = Taken::default();
        assert_eq!(row(&vk, Kind::Vk, &taken), format!(r#"{{"captcha":{at},"guests":"closed","state":"ok","user_id":"888"}}"#));
        assert_eq!(row(&vk, Kind::Vk, &taken), row(&vk, Kind::Vk, &taken), "no move between events");
        script.answer("messages.getCallToken", serde_json::json!({"error": {"error_code": 18, "error_msg": "User was deleted or banned"}}));
        assert!(vk.issue("pw", DeviceKey::Legacy, 10, Asker::Connected).await.is_err());
        let refused = row(&vk, Kind::Vk, &taken);
        assert!(refused.contains(r#""refused":"API 18: User was deleted or banned""#) && refused.contains(r#""state":"broken""#), "{refused}");
        assert!(!refused.contains("vk1.a.") && !refused.contains("issued"), "{refused}");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn a_dion_give_and_its_removal() {
        let dir = dir("swg-dion");
        let script = Arc::new(Script::default());
        let vk = server(&dir, &script);
        let (access, refresh) = crate::dion_server::tests::tokens(50 * 3600, 600 * 3600);
        let taken = take(&vk, Kind::Dion, &give("d1", &format!("vc-access-token={access}; vc-refresh-token={refresh}"))).await;
        assert_eq!(taken.given_err, "");
        let row = row(&vk, Kind::Dion, &taken);
        assert_eq!(row, r#"{"given":"d1","guests":"ok","state":"ok"}"#);
        assert!(!row.contains(&access) && !row.contains(&refresh));
        let refused = take(&vk, Kind::Dion, &give("d2", "nothing-dion-takes")).await;
        assert!(refused.given_err.contains("vc-authentication-token (или vc-access-token)"), "{}", refused.given_err);
        assert_eq!(vk.dion.status().state, "ok", "the account before it stays");
        assert_eq!(take(&vk, Kind::Dion, &removal("d3")).await.given_err, "");
        assert_eq!(super::row(&vk, Kind::Dion, &Taken { given: "d3".into(), given_err: String::new() }), r#"{"given":"d3","guests":"ok","state":"none"}"#);
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// The task's look on the real App (no network: a removal, and a give whose id was taken already): the row goes to the
    /// store with the give's id, the same id again is not applied, and nothing is written while nothing changed.
    #[tokio::test]
    async fn a_look_takes_a_new_id_writes_the_row_and_takes_the_same_id_never_again() {
        let app = crate::web_panel::tests::router_app("");
        let mut held = Held::of(&app).await;
        held.look(&app, &Gives::default()).await;
        assert_eq!(app.db.read().await.swg_vk_account, r#"{"guests":"ok","state":"none"}"#, "the state with no give");
        held.look(&app, &Gives { vk: Some(removal("r1")), dion: None }).await;
        assert_eq!(app.db.read().await.swg_vk_account, r#"{"given":"r1","guests":"ok","state":"none"}"#);
        // the same id with a sign-in now: not taken again (it would reach VK and be refused, and say so in the row)
        held.look(&app, &Gives { vk: Some(give("r1", "remixsid=s")), dion: None }).await;
        assert_eq!(app.db.read().await.swg_vk_account, r#"{"given":"r1","guests":"ok","state":"none"}"#);
        // a restart reads the last id back from the store
        let mut again = Held::of(&app).await;
        again.look(&app, &Gives { vk: Some(give("r1", "remixsid=s")), dion: None }).await;
        assert_eq!(app.db.read().await.swg_vk_account, r#"{"given":"r1","guests":"ok","state":"none"}"#);
        // nothing changed: no store write (the row in memory is the store's)
        app.db.write().await.swg_vk_account = "untouched".into();
        again.look(&app, &Gives::default()).await;
        assert_eq!(app.db.read().await.swg_vk_account, "untouched");
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    fn session(id: u64, password: &str, address: Option<[u8; 4]>, last_inbound: u64) -> Arc<crate::protocol::Session> {
        let session = crate::protocol::Session::new(
            id,
            "203.0.113.9:4000".parse().unwrap(),
            password,
            crate::protocol::DeviceKey::Legacy,
            1,
            "salt",
            false,
            Arc::new(std::sync::atomic::AtomicBool::new(false)),
            last_inbound,
        );
        *crate::lock_unpoison(&session.tunnel_ip) = address;
        session
    }

    #[test]
    fn a_password_s_live_streams_are_its_addressed_sessions_heard_from_in_30_s() {
        let now = 1_800_000_000;
        let sessions = dashmap::DashMap::new();
        for (id, password, address, heard) in [
            (1, "a", Some([10, 0, 0, 2]), now),
            (2, "a", Some([10, 0, 0, 2]), now - 29),
            (3, "b", Some([10, 0, 0, 3]), now - 5),
            (4, "b", None, now),                     // no READY yet: not a stream
            (5, "c", Some([10, 0, 0, 4]), now - 30), // silent 30 s: gone
        ] {
            sessions.insert(id, session(id, password, address, heard));
        }
        let counts = live_streams(&sessions, now);
        assert_eq!(counts, BTreeMap::from([("a".to_owned(), 2), ("b".to_owned(), 1)]));
        assert_eq!(serde_json::to_string(&counts).unwrap(), r#"{"a":2,"b":1}"#);
        assert_eq!(serde_json::to_string(&live_streams(&dashmap::DashMap::new(), now)).unwrap(), "{}");
    }

    #[test]
    fn streams_json_is_written_first_on_a_change_and_once_a_minute() {
        let at = Instant::now();
        let one = BTreeMap::from([("a".to_owned(), 1)]);
        let two = BTreeMap::from([("a".to_owned(), 2)]);
        assert!(due(None, &BTreeMap::new(), at), "the first look writes, {{}} included");
        let last = (one.clone(), at);
        assert!(!due(Some(&last), &one, at + Duration::from_secs(55)));
        assert!(due(Some(&last), &one, at + HEARTBEAT), "the heartbeat");
        assert!(due(Some(&last), &two, at + Duration::from_secs(5)), "a count moved");
        // the node believes streams.json for 90 s from its mtime: an idle server's next write lands before that
        assert!(HEARTBEAT + EVERY < Duration::from_secs(90));
    }

    #[test]
    fn streams_json_is_the_owner_s_alone_and_leaves_no_temporary_file() {
        use std::os::unix::fs::PermissionsExt;
        let dir = dir("swg-streams");
        let path = dir.join(STREAMS_FILE);
        crate::vk_server::write_private(&path, &serde_json::to_vec(&BTreeMap::from([("a".to_owned(), 3u32)])).unwrap()).unwrap();
        assert_eq!(std::fs::read_to_string(&path).unwrap(), r#"{"a":3}"#);
        assert_eq!(std::fs::metadata(&path).unwrap().permissions().mode() & 0o777, 0o600);
        assert!(!dir.join("streams.json.tmp").exists());
        let _ = std::fs::remove_dir_all(&dir);
    }
}
