// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//
// Card p3-swg-server: what a server under the swg panel (`--desired`, `--no-web`) takes from desired.json beside its
// passwords, and what it tells the panel back. Under the swg panel the server has no web panel, so desired.json is the one
// way in, and its store and its config dir the one way back (swg-noded reads both every pass).
//   - The server's VK and Dion accounts: a give (`vk_account` / `dion_account`: `{id, cookies | token | remove}`) is applied
//     once per `id`, as the web panel's «Аккаунт VK/Dion сервера» applies one — checked with VK or Dion first, a refusal
//     keeping the account before it — by one task of its own, never in the reconcile (a check takes seconds).
//   - A link the panel asks for (card p3-links-server): `make_link: {id, kind}`, made once per `id` with the server's own account
//     by the same task; answered in the meta row `made_link` ([Asked]).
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
    pub make: Option<Make>,
}

/// Card p3-links-server: a link the panel asks this server to make with its own account, for the panel to hand out, never the
/// server's own. `kind`: `dion`, a new room; `vk` (card p3-vk-link), a call of its VK account; `vk-check`, no new link but what VK
/// says of each of `links`, [CHECK_MOST] at most. Two are about the server's OWN VK Teams links (card p3-swg-own-links), as
/// csqttPanel's buttons: `teams`, one more of them; `teams-remove`, the one link of `links` taken out, and answered as `url`.
#[derive(Clone, Default, serde::Deserialize)]
pub struct Make {
    pub id: String,
    #[serde(default)]
    pub kind: String,
    #[serde(default)]
    pub links: Vec<String>,
}

const CHECK_MOST: usize = 20;

/// desired.json's `make_link`, a wrong shape ignored as a give's is.
pub fn make_of(value: Option<&serde_json::Value>) -> Option<Make> {
    let value = value.filter(|value| !value.is_null())?;
    match serde_json::from_value::<Make>(value.clone()) {
        Ok(make) if !make.id.is_empty() && make.id.chars().count() <= ID_MAX => Some(make),
        _ => {
            eprintln!("[DESIRED] make_link: not a wish (an id of 1–{ID_MAX} characters and a kind), ignored");
            None
        }
    }
}

/// The row `made_link`: the last wish and its answer. Without `url` and `err` it is asked and not answered yet; it is on the
/// disk before Dion or VK is asked, so a restart in between finds it and answers `restarted` — a room or a call may exist then,
/// and a second one is never asked for by itself. `err` is a word for the panel to put in its own language: `no_answer`, `wait`,
/// `refused`, `restarted`, `no_disk`, `kind` (this server cannot make such a link), `full` (it holds as many VK Teams links as a phone
/// takes) and `way` (it keeps them only under «По ссылкам»); Dion's `sign_in`; VK's `account` (none, or
/// VK did not take it) and `confirm` (VK asks its owner to confirm it). A check's answer is `states`, a letter a link ([VkServer::vk_links_checked]),
/// with `err` beside it when VK cut it short.
#[derive(Clone, Debug, Default, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
pub struct Asked {
    pub id: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub url: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub states: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub err: String,
}

impl Asked {
    fn answered(&self) -> bool {
        !self.url.is_empty() || !self.states.is_empty() || !self.err.is_empty()
    }
}

impl Gives {
    /// desired.json's `vk_account` and `dion_account`, each read on its own: a key of a wrong shape, or with an `id` that is
    /// empty or longer than [ID_MAX], is that key ignored — never the whole file, so a bad give holds back no password.
    pub fn of(vk: Option<&serde_json::Value>, dion: Option<&serde_json::Value>) -> Self {
        Self { vk: give_of("vk_account", vk), dion: give_of("dion_account", dion), make: None }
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
/// Card p3-vk-link: and `makes` and `checks`, that this server can make a VK link and check them by `make_link` (an older one has no such keys).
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
    if kind == Kind::Vk {
        row.insert("makes".into(), 1.into());
        row.insert("checks".into(), 1.into());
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
    asked: Asked,
}

impl Held {
    pub async fn of(app: &Arc<App>) -> Self {
        let db = app.db.read().await;
        Self {
            taken: [Taken::of_row(&db.swg_vk_account), Taken::of_row(&db.swg_dion_account)],
            rows: [db.swg_vk_account.clone(), db.swg_dion_account.clone()],
            asked: serde_json::from_str(&db.swg_made_link).unwrap_or_default(),
        }
    }

    /// Makes the link `make` asks for, unless its id has its answer already. One look at a time runs, so a wish of this id with
    /// no answer is one an earlier run of the server left.
    async fn make(&mut self, app: &Arc<App>, make: &Make) {
        if self.asked.id == make.id {
            if !self.asked.answered() {
                self.answer(app, make, Asked { id: make.id.clone(), err: "restarted".into(), ..Asked::default() }).await;
            }
            return;
        }
        if !matches!(make.kind.as_str(), "dion" | "vk" | "vk-check" | "teams" | "teams-remove") {
            return self.answer(app, make, Asked { id: make.id.clone(), err: "kind".into(), ..Asked::default() }).await;
        }
        // a removal done twice is one removal: a restart in the middle of it does it again, nothing to say on the disk first
        if make.kind == "teams-remove" {
            let (url, err) = match make.links.as_slice() {
                [link] => crate::teams_links::removed(app, link).await.map_or((String::new(), "no_disk"), |()| (link.clone(), "")),
                _ => (String::new(), "refused"),
            };
            return self.answer(app, make, Asked { id: make.id.clone(), url, err: err.into(), ..Asked::default() }).await;
        }
        if !self.keep(app, Asked { id: make.id.clone(), ..Asked::default() }).await {
            return self.answer(app, make, Asked { id: make.id.clone(), err: "no_disk".into(), ..Asked::default() }).await;
        }
        if make.kind == "vk-check" {
            let asked = Asked { id: make.id.clone(), ..Asked::default() };
            if !(1..=CHECK_MOST).contains(&make.links.len()) {
                return self.answer(app, make, Asked { err: "refused".into(), ..asked }).await;
            }
            let (says, cut) = app.vk.vk_links_checked(&make.links).await;
            // nothing asked at all: the reason alone
            let states = if says.contains(['a', 'd']) || cut.is_none() { says } else { String::new() };
            return self.answer(app, make, Asked { states, err: cut.map_or("", |no| no.why).into(), ..asked }).await;
        }
        if make.kind == "teams" {
            let by_links = app.db.read().await.vk_calls == crate::model::VK_CALLS_HASHES;
            let done = if by_links { crate::teams_links::teams_asked(app).await } else { Err("way") };
            let (url, err) = done.map_or_else(|why| (String::new(), why), |url| (url, ""));
            return self.answer(app, make, Asked { id: make.id.clone(), url, err: err.into(), ..Asked::default() }).await;
        }
        let (url, err) = if make.kind == "vk" {
            match app.vk.vk_link_made().await {
                Ok(hash) => (crate::teams_links::vk_link_of(&hash), ""),
                Err(no) => {
                    eprintln!("[VK SERVER] Ссылка VK для swg не создана: {}", no.detail);
                    (String::new(), no.why)
                }
            }
        } else {
            match app.vk.dion.room_made().await {
                Ok(room) => (crate::dion::link_of(&room), ""),
                Err(fail) => {
                    eprintln!("[DION] Комната для swg не создана: {fail}");
                    (String::new(), fail.why())
                }
            }
        };
        self.answer(app, make, Asked { id: make.id.clone(), url, err: err.into(), ..Asked::default() }).await;
    }

    async fn answer(&mut self, app: &Arc<App>, make: &Make, answer: Asked) {
        let (module, made, not) = match make.kind.as_str() {
            "vk-check" => ("VK", "Ссылки VK проверены (swg)", "Ссылки VK проверены не все (swg)"),
            "vk" => ("VK", "Ссылка VK создана (swg)", "Ссылка для swg не создана"),
            "teams" => ("VK", "Ссылка VK Teams сервера создана (swg)", "Ссылка VK Teams сервера не создана (swg)"),
            "teams-remove" => ("VK", "Ссылка VK Teams сервера убрана (swg)", "Ссылка VK Teams сервера не убрана (swg)"),
            _ => ("DION", "Комната Dion создана (swg)", "Ссылка для swg не создана"),
        };
        let (level, message) = if answer.err.is_empty() { ("INFO", made.to_owned()) } else { ("WARNING", format!("{not}: {}", answer.err)) };
        crate::log_event(app, level, module, &message);
        self.keep(app, answer).await;
    }

    /// The row in the store; whether it is on the disk.
    async fn keep(&mut self, app: &Arc<App>, asked: Asked) -> bool {
        let revision = {
            let mut db = app.db.write().await;
            db.swg_made_link = serde_json::to_string(&asked).unwrap_or_default();
            app.db_persistence.submit(db.clone())
        };
        self.asked = asked;
        app.db_persistence.wait(revision).await.is_ok()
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
        // after a give, so that an account given together with the wish makes it
        if let Some(make) = &gives.make {
            self.make(app, make).await;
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
        // card p3-dns-swg: the way through DNS is open only while the file says where; another shape closes it and holds back nothing
        for (n, (net_dns, open)) in [(r#"{"at": "127.0.0.1:5453", "zones": ["203.0.113.7"]}"#, true), ("null", false), (r#"{"at": "127.0.0.1:5453", "zones": ["203.0.113.7"]}"#, true), (r#""on""#, false)].into_iter().enumerate() {
            std::fs::write(&path, format!(r#"{{"passwords": [{{"password": "dns-{n}"}}], "net_dns": {net_dns}}}"#)).unwrap();
            assert!(crate::swgpanel_reconcile_desired(&app, &path).await.is_some(), "{net_dns}");
            let db = app.db.read().await;
            assert_eq!((db.swg_net_dns.is_some(), db.passwords.contains_key(&format!("dns-{n}"))), (open, true), "{net_dns}");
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
        assert_eq!(row, r#"{"checks":1,"given":"g1","guests":"closed","makes":1,"state":"ok","user_id":"777"}"#);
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
        assert_eq!(super::row(&vk, Kind::Vk, &Taken::default()), r#"{"checks":1,"guests":"closed","makes":1,"state":"none"}"#);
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
        assert_eq!(row(&vk, Kind::Vk, &taken), format!(r#"{{"captcha":{at},"checks":1,"guests":"closed","makes":1,"state":"ok","user_id":"888"}}"#));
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
        assert_eq!(app.db.read().await.swg_vk_account, r#"{"checks":1,"guests":"ok","makes":1,"state":"none"}"#, "the state with no give");
        held.look(&app, &Gives { vk: Some(removal("r1")), ..Gives::default() }).await;
        assert_eq!(app.db.read().await.swg_vk_account, r#"{"checks":1,"given":"r1","guests":"ok","makes":1,"state":"none"}"#);
        // the same id with a sign-in now: not taken again (it would reach VK and be refused, and say so in the row)
        held.look(&app, &Gives { vk: Some(give("r1", "remixsid=s")), ..Gives::default() }).await;
        assert_eq!(app.db.read().await.swg_vk_account, r#"{"checks":1,"given":"r1","guests":"ok","makes":1,"state":"none"}"#);
        // a restart reads the last id back from the store
        let mut again = Held::of(&app).await;
        again.look(&app, &Gives { vk: Some(give("r1", "remixsid=s")), ..Gives::default() }).await;
        assert_eq!(app.db.read().await.swg_vk_account, r#"{"checks":1,"given":"r1","guests":"ok","makes":1,"state":"none"}"#);
        // nothing changed: no store write (the row in memory is the store's)
        app.db.write().await.swg_vk_account = "untouched".into();
        again.look(&app, &Gives::default()).await;
        assert_eq!(app.db.read().await.swg_vk_account, "untouched");
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    /// Card p3-links-server: one room per id, whatever comes again; the server's own room is not it; and the wish is on the disk
    /// before Dion is asked, so that a restart in between never asks for a second room.
    #[tokio::test]
    async fn a_wish_for_a_room_is_made_once_and_never_again_after_a_restart() {
        let script = Arc::new(Script::default());
        let app = crate::teams_links::tests::app_on(&script);
        let (access, refresh) = crate::dion_server::tests::tokens(50 * 3600, 600 * 3600);
        let rooms = || script.dion_steps("/conference/v1/events");
        let wish = |id: &str| Gives { make: make_of(Some(&serde_json::json!({"id": id, "kind": "dion"}))), ..Gives::default() };
        let mut held = Held::of(&app).await;
        // no account: said, and not tried again while the panel still holds the wish
        held.look(&app, &wish("m1")).await;
        assert_eq!(app.db.read().await.swg_made_link, r#"{"id":"m1","err":"sign_in"}"#);
        // an account given together with the wish makes it
        let given = Gives { dion: Some(give("d1", &format!("vc-access-token={access}; vc-refresh-token={refresh}"))), ..wish("m2") };
        let on_disk = Arc::new(std::sync::Mutex::new(Vec::new()));
        let (seen, dir) = (on_disk.clone(), app.config_dir.clone());
        *script.dion_watch.lock().unwrap() = Some(Box::new(move |path| {
            if path == "/conference/v1/events" {
                seen.lock().unwrap().push(crate::model::load_database(&dir).unwrap().swg_made_link);
            }
        }));
        held.look(&app, &given).await;
        held.look(&app, &given).await;
        assert_eq!(app.db.read().await.swg_made_link, r#"{"id":"m2","url":"https://dion.vc/event/made-slug1"}"#);
        assert_eq!((rooms(), app.db.read().await.dion_room.as_str()), (1, ""), "one room, and not the server's own");
        assert_eq!(*on_disk.lock().unwrap(), [r#"{"id":"m2"}"#], "the wish is on the disk as Dion is asked");
        *script.dion_watch.lock().unwrap() = None;
        // an answer of Dion's that is lost: said; the same id asks for nothing more, also after a restart
        script.dion_answer("/conference/v1/events", None);
        held.look(&app, &wish("m3")).await;
        assert_eq!(app.db.read().await.swg_made_link, r#"{"id":"m3","err":"no_answer"}"#);
        Held::of(&app).await.look(&app, &wish("m3")).await;
        assert_eq!(rooms(), 2);
        // the server went down between the wish and Dion's answer
        app.db.write().await.swg_made_link = r#"{"id":"m4"}"#.into();
        Held::of(&app).await.look(&app, &wish("m4")).await;
        assert_eq!(app.db.read().await.swg_made_link, r#"{"id":"m4","err":"restarted"}"#);
        assert_eq!(rooms(), 2, "nothing asked again");
        held.look(&app, &Gives { make: make_of(Some(&serde_json::json!({"id": "m5", "kind": "conference"}))), ..Gives::default() }).await;
        assert_eq!(app.db.read().await.swg_made_link, r#"{"id":"m5","err":"kind"}"#);
        for bad in [serde_json::json!("dion"), serde_json::json!({"kind": "dion"}), serde_json::json!({"id": "", "kind": "dion"}), serde_json::Value::Null] {
            assert!(make_of(Some(&bad)).is_none(), "{bad}");
        }
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    /// Card p3-vk-link: a VK link the same way: one planned call an id, never another after a restart, and not among the owner's own.
    #[tokio::test]
    async fn a_wish_for_a_vk_link_is_one_planned_call_and_never_again_after_a_restart() {
        use crate::vk_server::tests::{given_cookies, minted, planned};
        let script = Arc::new(Script::default());
        let app = crate::teams_links::tests::app_on(&script);
        let wish = |id: &str| Gives { make: make_of(Some(&serde_json::json!({"id": id, "kind": "vk"}))), ..Gives::default() };
        let calls = || script.methods().iter().filter(|method| *method == "calls.start").count();
        let mut held = Held::of(&app).await;
        held.look(&app, &wish("v1")).await;
        assert_eq!(app.db.read().await.swg_made_link, r#"{"id":"v1","err":"account"}"#);
        app.vk.give(given_cookies(&script)).await.unwrap();
        script.answer("web_token", minted(777));
        script.answer("calls.start", planned("Vv2Ww3Xx4Yy5Zz6Aa7Bb8-_"));
        held.look(&app, &wish("v2")).await;
        held.look(&app, &wish("v2")).await;
        Held::of(&app).await.look(&app, &wish("v2")).await;
        assert_eq!(app.db.read().await.swg_made_link, r#"{"id":"v2","url":"https://vk.ru/call/join/Vv2Ww3Xx4Yy5Zz6Aa7Bb8-_"}"#);
        assert_eq!((calls(), app.db.read().await.vk_hashes.as_str()), (1, ""));
        // the check: a letter a link, cut short or not; no list or too long a one asks nothing
        let check = |id: &str, links: serde_json::Value| Gives { make: make_of(Some(&serde_json::json!({"id": id, "kind": "vk-check", "links": links}))), ..Gives::default() };
        let row = async || app.db.read().await.swg_made_link.clone();
        let two = serde_json::json!(["https://vk.ru/call/join/alive-0123456789", "https://vk.com/call/join/invented-0123456"]);
        let dead = || serde_json::json!({"error": {"error_code": 951, "error_msg": "Call not found"}});
        script.answer("messages.getCallPreview", serde_json::json!({"response": {}}));
        script.answer("messages.getCallPreview", dead());
        held.look(&app, &check("c1", two.clone())).await;
        assert_eq!(row().await, r#"{"id":"c1","states":"ad"}"#);
        script.answer("messages.getCallPreview", dead());
        script.answer("messages.getCallPreview", serde_json::json!({"error": {"error_code": 6, "error_msg": "Too many requests per second"}}));
        held.look(&app, &check("c2", two.clone())).await;
        assert_eq!(row().await, r#"{"id":"c2","states":"du","err":"wait"}"#);
        held.look(&app, &check("c3", two)).await;
        assert_eq!(row().await, r#"{"id":"c3","err":"wait"}"#, "in VK's pause nothing is asked");
        held.look(&app, &check("c4", serde_json::json!([]))).await;
        assert_eq!(row().await, r#"{"id":"c4","err":"refused"}"#);
        held.look(&app, &check("c5", serde_json::json!(vec!["alive-0123456789"; 21]))).await;
        assert_eq!(row().await, r#"{"id":"c5","err":"refused"}"#);
        // the server went down between the wish and VK's answer: a call may exist
        app.db.write().await.swg_made_link = r#"{"id":"v3"}"#.into();
        Held::of(&app).await.look(&app, &wish("v3")).await;
        assert_eq!(app.db.read().await.swg_made_link, r#"{"id":"v3","err":"restarted"}"#);
        assert_eq!(calls(), 1);
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    /// Card p3-swg-own-links: the server's own VK Teams links at the panel's word, as its owner's buttons in csqttPanel.
    #[tokio::test]
    async fn a_wish_for_one_more_of_the_servers_own_links_and_for_one_less() {
        let script = Arc::new(Script::default());
        let app = crate::teams_links::tests::app_on(&script);
        let wish = |id: &str, kind: &str, links: &[&str]| Gives { make: make_of(Some(&serde_json::json!({"id": id, "kind": kind, "links": links}))), ..Gives::default() };
        let row = async || app.db.read().await.swg_made_link.clone();
        let own = async || crate::teams_links::stored(&app.db.read().await.teams_links);
        let started = || script.guest_steps("vchat.startConversation");
        let mut held = Held::of(&app).await;
        held.look(&app, &wish("t1", "teams", &[])).await;
        assert_eq!((row().await.as_str(), started()), (r#"{"id":"t1","err":"way"}"#, 0), "no such links but under «По ссылкам»");
        app.db.write().await.vk_calls = crate::model::VK_CALLS_HASHES.into();
        // one id, one link, whatever comes again
        held.look(&app, &wish("t2", "teams", &[])).await;
        held.look(&app, &wish("t2", "teams", &[])).await;
        Held::of(&app).await.look(&app, &wish("t2", "teams", &[])).await;
        let links = own().await;
        assert_eq!((links.len(), started()), (1, 1));
        assert_eq!(row().await, format!(r#"{{"id":"t2","url":"{}"}}"#, links[0]));
        // the server went down before VK's answer: a link may have been made, so no other is asked for
        app.db.write().await.swg_made_link = r#"{"id":"t3"}"#.into();
        Held::of(&app).await.look(&app, &wish("t3", "teams", &[])).await;
        assert_eq!((row().await.as_str(), started()), (r#"{"id":"t3","err":"restarted"}"#, 1));
        let mut held = Held::of(&app).await;
        for n in 2..=6 {
            held.look(&app, &wish(&format!("more{n}"), "teams", &[])).await;
        }
        held.look(&app, &wish("t4", "teams", &[])).await;
        assert_eq!((row().await.as_str(), own().await.len(), started()), (r#"{"id":"t4","err":"full"}"#, 6, 6));
        // one less: that one alone, answered by its own link; gone already is done too
        let all = own().await;
        for id in ["r1", "r2"] {
            held.look(&app, &wish(id, "teams-remove", &[&all[2]])).await;
            assert_eq!(row().await, format!(r#"{{"id":"{id}","url":"{}"}}"#, all[2]));
            assert_eq!(own().await, [&all[..2], &all[3..]].concat());
        }
        for (id, links) in [("r3", vec![]), ("r4", vec![all[0].as_str(), all[1].as_str()])] {
            held.look(&app, &wish(id, "teams-remove", &links)).await;
            assert_eq!((row().await, own().await.len()), (format!(r#"{{"id":"{id}","err":"refused"}}"#), 5), "one link at a time");
        }
        // VK's own word for why not
        script.guest_answer("vchat.startConversation", Some((200, serde_json::json!({"error_code": 9, "error_msg": "flood control"}))));
        held.look(&app, &wish("t5", "teams", &[])).await;
        assert_eq!((row().await.as_str(), own().await.len()), (r#"{"id":"t5","err":"wait"}"#, 5));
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
