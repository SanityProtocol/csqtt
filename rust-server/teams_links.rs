//! «По ссылкам» without an account (card p3-teams-links, plan CALL-PROVIDERS §13.4): the server's own VK Teams links,
//! which phones join as guests. While the server's way is «По ссылкам» (D21) one task keeps [KEEP] of them: it joins each
//! with a fresh guest every hour (D20) and replaces one only when no guest can join it any more — never by age (M-T9:
//! joinable ≥ 72 h; a rotation strands every phone that holds only the old link). A link is made by a guest's own call
//! with a join link, its creator hung up at once (M-T2). Every request goes through the server's one guest gate.
//!
//! The links are kept in the store's `meta` row `teams_links` (whole URLs, comma-separated, as `vk_hashes`) — where the
//! swg panel's node reads the store, for card D — and reach a phone in its link (`teams=`) and in the tunnel's push
//! (`HASHES`'s `teams`), never among its VK hashes: an app before this card would take them for VK hashes.

use crate::dion_server::{Dion, Fail};
use crate::vk_calls::NoLink;
use crate::vk_server::{GuestFail, VkServer};
use crate::vk_teams::Refusal;
use std::sync::Arc;
use std::time::Duration;

/// D20 (the operator, 2026-12-11): each link is joined once an hour.
pub const CHECK_EVERY: Duration = Duration::from_secs(3600);
/// Card p3-keeper-again: after a creation that got no answer (or a limit) the next tries; after them the hour again.
const AGAIN: [Duration; 4] = [Duration::from_secs(60), Duration::from_secs(180), Duration::from_secs(600), Duration::from_secs(1800)];
/// How many links the server keeps: one a phone uses, one ready (a backup, D19 / M-T12).
pub const KEEP: usize = 2;
/// The most it holds, the owner's «Создать» included (card p3-links-server): what a phone's link and its core take.
pub const MOST: usize = 6;
/// A press does not wait out a pause of its gate (the guests' or the VK account's) longer than this: it says so instead.
pub(crate) const PRESS_WAITS: Duration = Duration::from_secs(5);

/// The store's links, whole, in order.
pub fn stored(value: &str) -> Vec<String> {
    value.split(',').map(str::trim).filter(|link| crate::vk_teams::link_code(link).is_some()).map(str::to_owned).collect()
}

/// What a phone's link and the tunnel's push carry of the server's calls besides its VK hashes (card p3-dion, plan
/// §17.2 R1): its VK Teams links and its Dion room only under «По ссылкам», the one way whose phone joins them (D21); its
/// main provider under «По ссылкам» and «Свой звонок» (card p3-dion-account, D43: a «Свой звонок» phone signed in to Dion
/// makes its own call there) — never under «С сервера», whose order is the server's alone (P1).
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct LinkCalls {
    pub teams: Vec<String>,
    /// The room as its whole link (`https://dion.vc/event/<slug>`), never the bare slug
    pub dion: Vec<String>,
    /// `dion` when Dion is the main provider; empty for VK, the default a link names by saying nothing
    pub prov: &'static str,
}

pub fn link_calls(db: &crate::model::Database) -> LinkCalls {
    let prov = if db.prov() == crate::model::PROV_DION { crate::model::PROV_DION } else { "" };
    match db.vk_calls() {
        crate::model::VK_CALLS_HASHES => LinkCalls {
            teams: stored(&db.teams_links),
            dion: (!db.dion_room.is_empty()).then(|| crate::dion::link_of(&db.dion_room)).into_iter().collect(),
            prov,
        },
        // «Свой звонок»: the provider alone — no Teams link and no room, which are «По ссылкам»'s
        crate::model::VK_CALLS_OWN => LinkCalls { prov, ..LinkCalls::default() },
        _ => LinkCalls::default(),
    }
}

/// What one pass learned (card p3-links-server): the links no guest can join any more, and the new ones. Never the list to
/// keep: the owner makes and removes links while a pass joins them, so [Pass::over] puts it on the list as it is by then.
#[derive(Debug, Default, PartialEq, Eq)]
pub struct Pass {
    pub dead: Vec<String>,
    pub made: Vec<String>,
    /// One is still lacking, and asking again soon may give it: no answer, or a limit. Not when VK lets no guest in: that keeps
    /// its hour, as the panel says.
    pub again: bool,
}

impl Pass {
    /// The store's `links` less the dead, then the new ones, [MOST] at most.
    pub fn over(&self, links: &str) -> String {
        let mut links = stored(links);
        links.retain(|link| !self.dead.contains(link));
        links.extend(self.made.iter().cloned());
        links.truncate(MOST);
        links.join(",")
    }
}

/// One pass over `kept`: each joined once (`join`; a try between the hours joins none) — kept if it took the guest, or if the check failed for any reason but the
/// link's own (guests closed, a limit, no answer say nothing of it) — then new ones made up to [KEEP], until one cannot
/// be made.
pub async fn pass(vk: &VkServer, kept: &[String], join: bool) -> Pass {
    let mut pass = Pass::default();
    let mut links = kept.len();
    for link in kept.iter().filter(|_| join) {
        match vk.teams_link_joins(link).await {
            Ok(()) => {}
            Err(GuestFail::Refused(Refusal::DeadLink(code, message))) => {
                eprintln!("[VK TEAMS] Ссылка сервера не работает ({code} {message}): её заменит новая");
                pass.dead.push(link.clone());
                links -= 1;
            }
            Err(fail) => {
                eprintln!("[VK TEAMS] Проверка ссылки сервера не прошла ({fail}): ссылка остаётся, следующая проверка через час");
            }
        }
    }
    while links < KEEP {
        match vk.teams_link_made().await {
            Ok(link) => {
                links += 1;
                eprintln!("[VK TEAMS] Новая ссылка сервера: их {links}");
                pass.made.push(link);
            }
            Err(fail) => {
                eprintln!("[VK TEAMS] Ссылка сервера не создана ({fail}): сервер попробует снова");
                pass.again = !matches!(fail, GuestFail::Refused(Refusal::Closed(_) | Refusal::DeadLink(..)));
                break;
            }
        }
    }
    pass
}

/// The Dion pass (card p3-dion, plan CALL-PROVIDERS §15.4 S3): one guest joins the server's room (its check, D20's hour);
/// the room is made when there is none, or when it is gone (404, a status not `active`) — never by age. Any other failure
/// says nothing of the room: it stays. Some(slug): the room to keep now (empty: a gone room with no account to make
/// another). `again`: no room was made for sure, and asking again soon may give one.
pub async fn dion_pass(dion: &Dion, room: &str, again: &mut bool) -> Option<String> {
    let gone = if room.is_empty() {
        false
    } else {
        match dion.login(room).await {
            Ok(_) => return None,
            Err(Fail::Refused(crate::dion::Refusal::RoomGone(why))) => {
                eprintln!("[DION] Комнаты Dion сервера больше нет ({why}): её заменит новая");
                true
            }
            Err(fail) => {
                eprintln!("[DION] Проверка комнаты Dion не прошла ({fail}): комната остаётся, следующая проверка через час");
                return None;
            }
        }
    };
    if !dion.works() {
        return gone.then(String::new);
    }
    match dion.room_made().await {
        Ok(slug) => Some(slug),
        Err(fail) => {
            eprintln!("[DION] Комната Dion не создана ({fail}): сервер попробует снова");
            *again = matches!(fail, Fail::NoAnswer(_) | Fail::Refused(crate::dion::Refusal::Limited(_)));
            gone.then(String::new)
        }
    }
}

/// The keeper's look at the server's VK Teams links, `whole` or only for those it lacks; whether to try again soon.
async fn teams_look(app: &Arc<crate::App>, whole: bool) -> bool {
    let kept = stored(&app.db.read().await.teams_links);
    let pass = pass(&app.vk, &kept, whole).await;
    if !pass.dead.is_empty() || !pass.made.is_empty() {
        let revision = {
            let mut db = app.db.write().await;
            db.teams_links = pass.over(&db.teams_links);
            // the pass had enough and the list has not: the owner took one out meanwhile. Another look, once; never when the
            // pass could not make one, or it would ask again without an end
            if kept.len() - pass.dead.len() + pass.made.len() >= KEEP && stored(&db.teams_links).len() < KEEP {
                app.vk.teams_wake.notify_one();
            }
            app.db_persistence.submit(db.clone())
        };
        if let Err(error) = app.db_persistence.wait(revision).await {
            eprintln!("[VK TEAMS] Ссылки сервера не записаны: {error:#}");
        }
    }
    pass.again
}

/// The keeper's look at the server's Dion room. One hand on the room at a time ([Dion::rooms]): a room the owner makes meanwhile
/// waits for the look, and the look reads the room only once it has its turn. Not `whole`: only if there is no room.
async fn dion_look(app: &Arc<crate::App>, whole: bool) -> bool {
    let _one = app.vk.dion.rooms.lock().await;
    let room = app.db.read().await.dion_room.clone();
    let mut again = false;
    if !whole && !room.is_empty() {
        return again;
    }
    if let Some(room) = dion_pass(&app.vk.dion, &room, &mut again).await
        && let Err(error) = room_kept(app, room).await
    {
        eprintln!("[DION] Комната Dion сервера не записана: {error:#}");
    }
    again
}

async fn room_kept(app: &Arc<crate::App>, room: String) -> anyhow::Result<()> {
    let revision = {
        let mut db = app.db.write().await;
        db.dion_room = room;
        app.db_persistence.submit(db.clone())
    };
    app.db_persistence.wait(revision).await
}

// ------------------------------------------------------------ the owner's presses (card p3-links-server)

/// A link the owner's press asks for (csqttPanel). One press, one link; nothing here repeats by itself.
#[derive(Clone, Debug, PartialEq, Eq, serde::Deserialize)]
#[serde(tag = "kind", rename_all = "lowercase")]
pub enum Wanted {
    Teams,
    /// `instead_of`: the room the page showed (its link, empty for none). Another one is there by now: the keeper or another
    /// page made it, and it is the answer — no second room.
    Dion {
        #[serde(default)]
        instead_of: String,
    },
    /// Card p3-vk-link: a call of the server's VK account, its hash put among the owner's VK links («Ссылки VK»).
    Vk,
}

/// Makes the link and keeps it: its whole URL, or the words of why not.
pub async fn made(app: &Arc<crate::App>, wanted: &Wanted) -> Result<String, String> {
    // the owner's VK links are his under every way, as their field is
    if *wanted != Wanted::Vk && app.db.read().await.vk_calls != crate::model::VK_CALLS_HASHES {
        return Err("Ссылки нужны, только пока «Звонки» — «По ссылкам».".to_owned());
    }
    match wanted {
        Wanted::Teams => teams_made(app).await,
        Wanted::Dion { instead_of } => dion_made(app, instead_of).await,
        Wanted::Vk => vk_made(app).await,
    }
}

async fn teams_made(app: &Arc<crate::App>) -> Result<String, String> {
    teams_asked(app).await.map_err(|why| match why {
        "full" => format!("У сервера уже {MOST} ссылок VK Teams: сначала уберите одну."),
        "no_answer" => "Ссылка не создана: VK Teams не ответил. Попробуйте ещё раз.".to_owned(),
        "wait" => format!("Ссылка не создана: VK Teams просит подождать. Попробуйте через {} мин.", app.vk.guests_wait().as_secs().div_ceil(60).max(1)),
        "no_disk" => NOT_WRITTEN.to_owned(),
        _ => "Ссылка не создана: VK Teams отказал. Попробуйте позже.".to_owned(),
    })
}

/// One more VK Teams link for the server's own; else the reason as one word, for whoever words it himself (the swg panel).
pub(crate) async fn teams_asked(app: &Arc<crate::App>) -> Result<String, &'static str> {
    if stored(&app.db.read().await.teams_links).len() >= MOST {
        return Err("full");
    }
    if app.vk.guests_wait() > PRESS_WAITS {
        return Err("wait");
    }
    let link = app.vk.teams_link_made().await.map_err(|fail| {
        eprintln!("[VK TEAMS] Ссылка по кнопке не создана: {fail}");
        match fail {
            GuestFail::NoAnswer(_) => "no_answer",
            GuestFail::Refused(Refusal::RateLimited(_) | Refusal::Captcha) => "wait",
            GuestFail::Refused(_) => "refused",
        }
    })?;
    let revision = {
        let mut db = app.db.write().await;
        let mut links = stored(&db.teams_links);
        if links.len() >= MOST {
            return Err("full");
        }
        links.push(link.clone());
        db.teams_links = links.join(",");
        app.db_persistence.submit(db.clone())
    };
    written(app.db_persistence.wait(revision).await).map_err(|_| "no_disk")?;
    Ok(link)
}

async fn dion_made(app: &Arc<crate::App>, instead_of: &str) -> Result<String, String> {
    let dion = &app.vk.dion;
    let _one = dion.rooms.lock().await;
    let now = app.db.read().await.dion_room.clone();
    if !now.is_empty() && crate::dion::link_of(&now) != instead_of {
        return Ok(crate::dion::link_of(&now));
    }
    if dion.status().state == "none" {
        return Err("Для комнаты Dion нужен аккаунт Dion сервера.".to_owned());
    }
    let room = dion.room_made().await.map_err(|fail| {
        eprintln!("[DION] Комната по кнопке не создана: {fail}");
        match fail.why() {
            "no_answer" => "Комната не создана: Dion не ответил. Попробуйте ещё раз.",
            "wait" => "Комната не создана: Dion просит подождать. Попробуйте через минуту.",
            "sign_in" => "Комната не создана: вход в Dion закончился. Задайте аккаунт Dion сервера заново.",
            _ => "Комната не создана: Dion отказал. Попробуйте позже.",
        }
        .to_owned()
    })?;
    let link = crate::dion::link_of(&room);
    written(room_kept(app, room).await)?;
    Ok(link)
}

/// The owner's VK links, as `vk_hashes` keeps them.
pub(crate) fn vk_links(value: &str) -> Vec<&str> {
    value.split(',').map(str::trim).filter(|link| !link.is_empty()).collect()
}

/// A VK link as the panels take it.
pub(crate) fn vk_link_of(hash: &str) -> String {
    format!("https://vk.ru/call/join/{hash}")
}

async fn vk_made(app: &Arc<crate::App>) -> Result<String, String> {
    // two presses one after another: the second sees the first's link among the six
    let _one = app.vk.vk_making.lock().await;
    let full = || format!("У сервера уже {MOST} ссылок VK: сначала уберите одну.");
    if vk_links(&app.db.read().await.vk_hashes).len() >= MOST {
        return Err(full());
    }
    let hash = app.vk.vk_link_made().await.map_err(|no| {
        eprintln!("[VK SERVER] Ссылка VK по кнопке не создана: {}", no.detail);
        match no.why {
            "no_answer" => "Ссылка не создана: VK не ответил. Попробуйте ещё раз.",
            "wait" => "Ссылка не создана: VK просит подождать. Попробуйте через несколько минут.",
            "account" => "Ссылка не создана: VK не принял аккаунт сервера. Задайте другой.",
            "confirm" => "Ссылка не создана: VK просит подтвердить аккаунт. Подтвердите его на сайте VK и попробуйте ещё раз.",
            _ => "Ссылка не создана: VK отказал. Попробуйте позже.",
        }
        .to_owned()
    })?;
    let revision = {
        let mut db = app.db.write().await;
        let mut links = vk_links(&db.vk_hashes);
        if links.len() >= MOST {
            return Err(full());
        }
        links.push(&hash);
        db.vk_hashes = links.join(",");
        app.db_persistence.submit(db.clone())
    };
    written(app.db_persistence.wait(revision).await)?;
    Ok(vk_link_of(&hash))
}

/// The owner's press on «Проверить»: their VK links asked one after another, and one VK does not find once more before it is said to
/// be dead; the words of why VK did not say of all of them, or none.
pub async fn vk_checked(app: &Arc<crate::App>) -> Result<(), String> {
    let links: Vec<String> = vk_links(&app.db.read().await.vk_hashes).into_iter().map(str::to_owned).collect();
    let (says, mut cut) = app.vk.vk_links_checked(&links).await;
    let of = |letter: char| links.iter().zip(says.chars()).filter(|(_, said)| *said == letter).map(|(link, _)| link.clone()).collect::<Vec<_>>();
    of('a').iter().for_each(|link| app.vk.vk_link_seen(link, true));
    let lost = of('d');
    let mut unsaid = says.contains('u');
    if cut.is_none() && !lost.is_empty() {
        tokio::time::sleep(crate::vk_server::CHECK_SPACING).await;
        let (again, stopped) = app.vk.vk_links_checked(&lost).await;
        lost.iter().zip(again.chars()).filter(|(_, said)| *said != 'u').for_each(|(link, said)| app.vk.vk_link_seen(link, said == 'a'));
        unsaid |= again.contains('u');
        cut = stopped;
    }
    if cut.is_none() && links.iter().any(|link| crate::vk_calls::link_hash(link).is_none()) {
        return Err("Не проверено: в поле выше — не ссылки VK. Исправьте его и попробуйте ещё раз.".to_owned());
    }
    if unsaid && cut.is_none() {
        cut = Some(NoLink::new("no_answer", "getCallPreview: ни да, ни нет"));
    }
    cut.map_or(Ok(()), |no| {
        eprintln!("[VK SERVER] Ссылки VK проверены не все: {}", no.detail);
        Err(match no.why {
            "wait" => "Проверено не всё: VK просит подождать. Попробуйте через несколько минут.",
            "account" => "Проверено не всё: VK не принял аккаунт сервера. Задайте другой.",
            "confirm" => "Проверено не всё: VK просит подтвердить аккаунт. Подтвердите его на сайте VK и попробуйте ещё раз.",
            _ => "Проверено не всё: VK не ответил. Попробуйте ещё раз.",
        }
        .to_owned())
    })
}

/// «Убрать»: the link is no longer handed out (it works on for a phone that holds it). Below [KEEP] the keeper makes another at
/// once. A link that is not there any more is removed already.
pub async fn removed(app: &Arc<crate::App>, link: &str) -> Result<(), String> {
    let (revision, left) = {
        let mut db = app.db.write().await;
        let mut links = stored(&db.teams_links);
        let before = links.len();
        links.retain(|kept| kept != link);
        if links.len() == before {
            return Ok(());
        }
        db.teams_links = links.join(",");
        (app.db_persistence.submit(db.clone()), links.len())
    };
    if left < KEEP {
        app.vk.teams_wake.notify_one();
    }
    written(app.db_persistence.wait(revision).await)
}

const NOT_WRITTEN: &str = "Не записано на диск сервера: после его перезапуска изменение пропадёт.";

fn written(result: anyhow::Result<()>) -> Result<(), String> {
    result.map_err(|error| {
        eprintln!("[SETTINGS] Ссылки сервера не записаны: {error:#}");
        NOT_WRITTEN.to_owned()
    })
}

/// The keeper: a pass at start, then every hour, or at once when woken (`VkServer::teams_wake`: the way or the provider
/// changed, a Dion account was given). Card p3-dion adds the Dion account's keep-alive (whenever one is set) and the
/// room (while the way is «С сервера» or «По ссылкам», the ways a room serves — either provider is the other's reserve,
/// D37). A creation that failed is tried again after each pause of [AGAIN], for what is lacking alone: a new server whose
/// first guest got no answer is not left without a link for an hour (card p3-keeper-again).
pub async fn keeper(app: Arc<crate::App>) {
    // what the next look is for: None is the whole look, Some the (Teams links, Dion room) lacking after the last one
    let mut lacking: Option<(bool, bool)> = None;
    let mut tries = 0;
    let mut looked = tokio::time::Instant::now();
    loop {
        let whole = lacking.is_none();
        let (teams, room) = lacking.unwrap_or((true, true));
        let mut again = (false, false);
        let (wanted, dion_way) = {
            let db = app.db.read().await;
            let way = db.vk_calls();
            (
                db.vk_calls == crate::model::VK_CALLS_HASHES,
                way == crate::model::VK_CALLS_HASHES || way == crate::model::VK_CALLS_SERVER,
            )
        };
        if whole {
            looked = tokio::time::Instant::now();
        }
        if wanted && teams {
            again.0 = teams_look(&app, whole).await;
        }
        if whole {
            app.vk.dion.keep_alive().await;
        }
        if dion_way && room {
            again.1 = dion_look(&app, whole).await;
        }
        if again == (false, false) {
            tries = 0;
        }
        let hour = CHECK_EVERY.saturating_sub(looked.elapsed());
        let soon = AGAIN.get(tries).copied().filter(|pause| again != (false, false) && *pause < hour);
        app.vk.teams_soon.store(soon.is_some() && again.0, std::sync::atomic::Ordering::Relaxed);
        tokio::select! {
            _ = tokio::time::sleep(soon.unwrap_or(hour)) => {
                lacking = soon.map(|_| again);
                tries += usize::from(soon.is_some());
            }
            _ = app.vk.teams_wake.notified() => (lacking, tries) = (None, 0),
        }
    }
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use crate::vk_server::tests::{Script, dir, given_cookies, guest_server, minted, planned};
    use serde_json::json;

    /// One pass, put on the list it began with: the links then, and whether they changed.
    async fn refresh(vk: &VkServer, kept: Vec<String>) -> (Vec<String>, bool) {
        let pass = pass(vk, &kept, true).await;
        (stored(&pass.over(&kept.join(","))), !pass.dead.is_empty() || !pass.made.is_empty())
    }

    fn joined_codes(script: &Script) -> Vec<String> {
        (0..script.guest_steps("vchat.joinConversationByLink"))
            .filter_map(|n| script.guest_field("vchat.joinConversationByLink", n, "joinLink"))
            .collect()
    }

    async fn with_dion_account(vk: &VkServer) {
        let (access, refresh) = crate::dion_server::tests::tokens(50 * 3600, 600 * 3600);
        vk.dion.give(&format!("vc-access-token={access}; vc-refresh-token={refresh}")).await.unwrap();
    }

    #[tokio::test(start_paused = true)]
    async fn the_dion_pass_makes_a_room_checks_it_and_replaces_only_a_gone_one() {
        let script = Arc::new(Script::default());
        let vk = guest_server(&dir("dion-pass"), &script);
        assert_eq!(dion_pass(&vk.dion, "", &mut false).await, None, "no account, no room");
        with_dion_account(&vk).await;
        let room = dion_pass(&vk.dion, "", &mut false).await.expect("a room");
        assert_eq!(room, "made-slug1");
        assert_eq!(script.dion_steps("/conference/v1/events"), 1);
        // the next hour: one guest joins it, nothing changes
        assert_eq!(dion_pass(&vk.dion, &room, &mut false).await, None);
        assert_eq!(script.dion_join_frames(), 1);
        assert!(vk.dion.checked_at(&room).is_some());
        // a check that fails for any reason but the room keeps it
        script.dion_answer("/platform/v1/users/register/guest", Some((403, json!({"message": "Запрещено"}))));
        assert_eq!(dion_pass(&vk.dion, &room, &mut false).await, None);
        // the room gone: a new one
        script.dion_answer(&format!("/conference/v1/events/slug/{room}"), Some((404, json!({}))));
        assert_eq!(dion_pass(&vk.dion, &room, &mut false).await.as_deref(), Some("made-slug2"));
        // gone with no account to make another: the room is dropped
        vk.dion.remove().await.unwrap();
        script.dion_answer("/conference/v1/events/slug/made-slug2", Some((404, json!({}))));
        assert_eq!(dion_pass(&vk.dion, "made-slug2", &mut false).await.as_deref(), Some(""));
    }

    #[tokio::test(start_paused = true)]
    async fn a_pass_makes_the_links_it_lacks_and_keeps_those_a_guest_joins() {
        let script = Arc::new(Script::default());
        let vk = guest_server(&dir("teams-make"), &script);
        let (links, changed) = refresh(&vk, Vec::new()).await;
        assert!(changed);
        assert_eq!(links.len(), KEEP);
        assert!(links.iter().all(|link| link.starts_with("https://calls.myteam.mail.ru/join/link")), "{links:?}");
        assert_eq!(script.guest_steps("vchat.hangupConversation"), KEEP, "every creator hung up");
        assert!(links.iter().all(|link| vk.teams_checked_at(link).is_some()));
        // the next hour: each joined once by a fresh guest of its scope, who hangs up; nothing changes
        let (again, changed) = refresh(&vk, links.clone()).await;
        assert!(!changed);
        assert_eq!(again, links);
        assert_eq!(joined_codes(&script), links.iter().map(|link| crate::vk_teams::link_code(link).unwrap().to_owned()).collect::<Vec<_>>());
        assert_eq!(script.guest_field("vchat.hangupConversation", KEEP, "conversationId").as_deref(), Some("j"));
    }

    /// The server's app on scripted VK Teams and Dion.
    pub(crate) fn app_on(script: &Arc<Script>) -> Arc<crate::App> {
        let mut app = crate::web_panel::tests::router_app("");
        let dir = app.config_dir.clone();
        Arc::get_mut(&mut app).unwrap().vk = guest_server(&dir, script);
        app
    }

    /// Card p3-links-server: the owner makes one link and removes another while the hourly look joins them (it takes a guest
    /// a link, 400 ms apart): the made one stays, the removed one does not come back, and the dead one goes.
    #[tokio::test(start_paused = true)]
    async fn a_link_made_or_removed_during_the_look_is_as_the_owner_left_it() {
        let link = |n: u8| crate::vk_teams::link_of(&format!("abcdefghijklmnopqrstuvwxyz01234{n}"));
        let script = Arc::new(Script::default());
        let app = app_on(&script);
        app.db.write().await.teams_links = [link(1), link(2), link(3)].join(",");
        // the first one the look joins is dead, so the look has something to write
        script.guest_answer("vchat.joinConversationByLink", Some((200, json!({"error_code": 1107, "error_msg": "EXTERNAL_API_ERROR : 9000:Call not found"}))));
        let owner = async {
            tokio::time::sleep(Duration::from_millis(200)).await;
            app.db.write().await.teams_links = [link(1), link(3), link(4)].join(",");
        };
        tokio::join!(teams_look(&app, true), owner);
        assert_eq!(script.guest_steps("vchat.joinConversationByLink"), 3, "the look joined what it found at its start");
        assert_eq!(stored(&app.db.read().await.teams_links), [link(3), link(4)]);
        let woken = async || tokio::time::timeout(Duration::from_millis(1), app.vk.teams_wake.notified()).await.is_ok();
        assert!(!woken().await, "two are left");
        // one found dead while the owner takes out another of three: one is left, so the keeper looks again at once
        app.db.write().await.teams_links = [link(1), link(2), link(3)].join(",");
        script.guest_answer("vchat.joinConversationByLink", Some((200, json!({"error_code": 1107, "error_msg": "EXTERNAL_API_ERROR : 9000:Call not found"}))));
        let owner = async {
            tokio::time::sleep(Duration::from_millis(600)).await;
            removed(&app, &link(2)).await.unwrap();
        };
        tokio::join!(teams_look(&app, true), owner);
        assert_eq!(stored(&app.db.read().await.teams_links), [link(3)]);
        assert!(woken().await, "one is left");
        // a dead one that no other could be made for: no look again before its hour
        script.guest_answer("vchat.joinConversationByLink", Some((200, json!({"error_code": 1107, "error_msg": "EXTERNAL_API_ERROR : 9000:Call not found"}))));
        script.guest_answer("rapi/auth/guest", Some((200, json!({"status": {"code": 20000}, "results": {"token": "gt", "sn": "g", "ts": 1}}))));
        script.guest_answer("rapi/auth/guest", Some((200, json!({"status": {"code": 40300, "reason": "guests are disabled"}}))));
        teams_look(&app, true).await;
        assert!(!woken().await, "nothing could be made");
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    #[tokio::test(start_paused = true)]
    async fn a_press_makes_one_link_up_to_six_and_a_removal_below_two_wakes_the_keeper() {
        let script = Arc::new(Script::default());
        let app = app_on(&script);
        let started = || script.guest_steps("vchat.startConversation");
        assert!(made(&app, &Wanted::Teams).await.unwrap_err().contains("По ссылкам"), "only while phones get them");
        assert_eq!(started(), 0);
        app.db.write().await.vk_calls = crate::model::VK_CALLS_HASHES.into();
        for n in 1..=MOST {
            let link = made(&app, &Wanted::Teams).await.unwrap();
            assert_eq!(stored(&app.db.read().await.teams_links).last(), Some(&link));
            assert_eq!(started(), n);
        }
        assert!(made(&app, &Wanted::Teams).await.unwrap_err().contains("уже 6"));
        assert_eq!(started(), MOST, "nothing is asked of VK for a seventh");
        let links = stored(&app.db.read().await.teams_links);
        for link in &links[..4] {
            removed(&app, link).await.unwrap();
        }
        assert_eq!(stored(&app.db.read().await.teams_links), links[4..]);
        assert!(tokio::time::timeout(Duration::from_millis(1), app.vk.teams_wake.notified()).await.is_err(), "two are left");
        removed(&app, &links[4]).await.unwrap();
        assert!(tokio::time::timeout(Duration::from_millis(1), app.vk.teams_wake.notified()).await.is_ok(), "one is left");
        removed(&app, &links[4]).await.unwrap();
        assert_eq!(stored(&app.db.read().await.teams_links), links[5..]);
        // VK's limit: said, and the next press asks nothing while the pause lasts
        script.guest_answer("vchat.startConversation", Some((200, json!({"error_code": 9, "error_msg": "flood control"}))));
        assert!(made(&app, &Wanted::Teams).await.unwrap_err().contains("просит подождать"));
        let before = started();
        assert!(made(&app, &Wanted::Teams).await.unwrap_err().contains("Попробуйте через 1 мин"));
        assert_eq!((started(), stored(&app.db.read().await.teams_links).len()), (before, 1));
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    /// Card p3-vk-link: under any way, after the links the owner has, six at most; its words name what VK said.
    #[tokio::test(start_paused = true)]
    async fn a_press_adds_one_vk_link_to_the_owners_up_to_six() {
        let script = Arc::new(Script::default());
        let app = app_on(&script);
        assert!(made(&app, &Wanted::Vk).await.unwrap_err().contains("не принял аккаунт сервера"));
        app.vk.give(given_cookies(&script)).await.unwrap();
        app.db.write().await.vk_hashes = "ownerhash0123456,ownerhash0123457".into();
        for n in 3..=MOST {
            script.answer("web_token", minted(777));
            script.answer("calls.start", planned(&format!("made-hash-012345{n}")));
            assert_eq!(made(&app, &Wanted::Vk).await, Ok(format!("https://vk.ru/call/join/made-hash-012345{n}")));
        }
        let six = "ownerhash0123456,ownerhash0123457,made-hash-0123453,made-hash-0123454,made-hash-0123455,made-hash-0123456";
        assert_eq!(app.db.read().await.vk_hashes, six);
        let sent = script.methods().len();
        assert!(made(&app, &Wanted::Vk).await.unwrap_err().contains("уже 6"));
        assert_eq!(script.methods().len(), sent, "nothing is asked of VK for a seventh");
        app.db.write().await.vk_hashes = String::new();
        script.answer("web_token", minted(777));
        assert!(made(&app, &Wanted::Vk).await.unwrap_err().contains("VK не ответил"));
        assert_eq!(app.db.read().await.vk_hashes, "");
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    /// Card p3-vk-link, «Проверить»: a link is said to be dead once VK did not find it twice.
    #[tokio::test(start_paused = true)]
    async fn a_press_on_check_asks_a_dead_link_once_more() {
        let script = Arc::new(Script::default());
        let app = app_on(&script);
        app.db.write().await.vk_hashes = "alive-0123456789,dead-01234567890,once-01234567890".into();
        assert!(vk_checked(&app).await.unwrap_err().contains("не принял аккаунт сервера"));
        app.vk.give(given_cookies(&script)).await.unwrap();
        let answer = |code: i64| {
            let said = if code == 0 { json!({"response": {}}) } else { json!({"error": {"error_code": code, "error_msg": "m"}}) };
            script.answer("messages.getCallPreview", said);
        };
        let seen = || ["alive-0123456789", "dead-01234567890", "once-01234567890"].map(|link| app.vk.vk_checked_at(link).map(|(alive, _)| alive));
        [0, 951, 951, 951, 0].into_iter().for_each(answer);
        assert_eq!((vk_checked(&app).await, seen()), (Ok(()), [Some(true), Some(false), Some(true)]));
        // the second look says neither: said, and what was known stays
        [0, 951, 0, 1].into_iter().for_each(answer);
        assert!(vk_checked(&app).await.unwrap_err().contains("VK не ответил"));
        assert_eq!(seen(), [Some(true), Some(false), Some(true)]);
        // an entry that is no call's hash is never asked about
        app.db.write().await.vk_hashes = "alive-0123456789,не-ссылка-на-звонок".into();
        answer(0);
        assert!(vk_checked(&app).await.unwrap_err().contains("не ссылки VK"));
        app.db.write().await.vk_hashes = "alive-0123456789,dead-01234567890,once-01234567890".into();
        // cut short before the second look: what was known of the link stays
        [0, 951, 951, 9].into_iter().for_each(answer);
        assert!(vk_checked(&app).await.unwrap_err().contains("просит подождать"));
        assert_eq!(seen(), [Some(true), Some(false), Some(true)]);
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    #[tokio::test(start_paused = true)]
    async fn a_press_makes_one_new_room_and_a_page_that_is_behind_gets_the_one_there_is() {
        let script = Arc::new(Script::default());
        let app = app_on(&script);
        app.db.write().await.vk_calls = crate::model::VK_CALLS_HASHES.into();
        let press = |instead_of: &str| Wanted::Dion { instead_of: instead_of.to_owned() };
        let rooms = || script.dion_steps("/conference/v1/events");
        assert!(made(&app, &press("")).await.unwrap_err().contains("нужен аккаунт Dion"));
        with_dion_account(&app.vk).await;
        // the keeper makes the first room while the owner presses for it: one room, and it is the answer
        let (_, first) = tokio::join!(dion_look(&app, true), async { made(&app, &press("")).await });
        assert_eq!((first.as_deref(), rooms()), (Ok("https://dion.vc/event/made-slug1"), 1));
        // «Новая комната», pressed on two pages at once: one new room
        let (one, two) = (press("https://dion.vc/event/made-slug1"), press("https://dion.vc/event/made-slug1"));
        let (one, two) = tokio::join!(made(&app, &one), made(&app, &two));
        assert_eq!((one.as_deref(), two.as_deref(), rooms()), (Ok("https://dion.vc/event/made-slug2"), Ok("https://dion.vc/event/made-slug2"), 2));
        assert_eq!(app.db.read().await.dion_room, "made-slug2");
        // a lost answer: asked once, the room before it stays
        script.dion_answer("/conference/v1/events", None);
        assert!(made(&app, &press("https://dion.vc/event/made-slug2")).await.unwrap_err().contains("не ответил"));
        assert_eq!((rooms(), app.db.read().await.dion_room.as_str()), (3, "made-slug2"));
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    /// The paused clock at `seconds`, the store's writes until then done and what waited for them. The clock runs on by itself while
    /// the keeper waits for the disk, but not beside a blocking task: one waits for the disk here, however long it takes.
    async fn at(app: &Arc<crate::App>, start: tokio::time::Instant, seconds: u64) {
        for step in (0..4).rev() {
            tokio::time::sleep_until(start + Duration::from_secs(seconds - 2 * step)).await;
            let (app, here) = (app.clone(), tokio::runtime::Handle::current());
            let written = move || {
                here.block_on(async {
                    let revision = app.db_persistence.submit(app.db.read().await.clone());
                    app.db_persistence.wait(revision).await
                })
            };
            tokio::task::spawn_blocking(written).await.unwrap().unwrap();
        }
    }

    /// Card p3-keeper-again: a new server whose guests get no answer tries again after 1, 3, 10 and 30 minutes, then at its hour,
    /// and has its two links as soon as VK answers. A wake and a success begin the pauses anew. `teams_soon` is what the page says
    /// by: it names the hour only once the next try is an hour away. Red with AGAIN empty: the first try is the only one for an hour.
    #[tokio::test(start_paused = true)]
    async fn a_creation_with_no_answer_is_tried_again_soon_and_then_hourly() {
        let script = Arc::new(Script::default());
        let app = app_on(&script);
        app.db.write().await.vk_calls = crate::model::VK_CALLS_HASHES.into();
        let sends = crate::vk_teams::TRANSPORT_TRIES as usize;
        (0..8 * sends).for_each(|_| script.guest_answer("rapi/auth/guest", None));
        let keeper = tokio::spawn(keeper(app.clone()));
        let start = tokio::time::Instant::now();
        let soon = || app.vk.teams_soon.load(std::sync::atomic::Ordering::Relaxed);
        // (when, how many guests asked by then): 1, +1, +3, +10, +30 minutes, and the hour's whole look
        for (at, guests) in [(30, 1), (90, 2), (230, 2), (270, 3), (830, 3), (870, 4), (2630, 4), (2680, 5), (3590, 5), (3610, 6), (3690, 6)] {
            tokio::time::sleep_until(start + Duration::from_secs(at)).await;
            assert_eq!(script.guest_steps("rapi/auth/guest"), guests * sends, "at {at} s");
            assert_eq!((app.vk.status().guests, soon()), ("closed", at < 2640), "at {at} s");
        }
        app.vk.teams_wake.notify_one();
        at(&app, start, 3730).await;
        assert_eq!((script.guest_steps("rapi/auth/guest"), soon()), (7 * sends, true), "woken: at once");
        at(&app, start, 3930).await;
        assert_eq!(script.guest_steps("rapi/auth/guest"), 8 * sends, "…and after the first pause again");
        assert!(app.db.read().await.teams_links.is_empty());
        at(&app, start, 3970).await;
        assert_eq!((stored(&app.db.read().await.teams_links).len(), soon()), (KEEP, false), "VK answers");
        // the next look finds none and gets no answer: the first pause again, not the one after those before
        app.db.write().await.teams_links.clear();
        (0..sends).for_each(|_| script.guest_answer("rapi/auth/guest", None));
        at(&app, start, 7330).await;
        assert!(app.db.read().await.teams_links.is_empty() && soon());
        at(&app, start, 7400).await;
        assert_eq!(stored(&app.db.read().await.teams_links).len(), KEEP);
        keeper.abort();
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    /// What is there is not joined again between the hours; a refusal keeps its hour; and a Dion room whose creation got no answer
    /// may exist, so another is not asked for before the hour.
    #[tokio::test(start_paused = true)]
    async fn a_try_between_the_hours_makes_only_what_is_lacking() {
        let script = Arc::new(Script::default());
        let app = app_on(&script);
        with_dion_account(&app.vk).await;
        {
            let mut db = app.db.write().await;
            db.vk_calls = crate::model::VK_CALLS_HASHES.into();
            db.teams_links = crate::vk_teams::link_of("abcdefghijklmnopqrstuvwxyz012341");
        }
        // the one link is joined; the second cannot be made; Dion gives no slug
        script.guest_answer("rapi/auth/guest", Some((200, json!({"status": {"code": 20000}, "results": {"token": "gt", "sn": "g", "ts": 1}}))));
        (0..crate::vk_teams::TRANSPORT_TRIES).for_each(|_| script.guest_answer("rapi/auth/guest", None));
        (0..crate::dion::TRANSPORT_TRIES).for_each(|_| script.dion_answer("/conference/v1/events/slug/generate", None));
        script.dion_answer("/conference/v1/events", None);
        let keeper = tokio::spawn(keeper(app.clone()));
        let start = tokio::time::Instant::now();
        let at = async |seconds: u64| at(&app, start, seconds).await;
        let rooms = || script.dion_steps("/conference/v1/events");
        at(30).await;
        assert_eq!((stored(&app.db.read().await.teams_links).len(), rooms()), (1, 0));
        at(100).await;
        assert_eq!((stored(&app.db.read().await.teams_links).len(), rooms()), (2, 1), "the link is made, the room's answer is lost");
        assert_eq!(script.guest_steps("vchat.joinConversationByLink"), 1, "joined once, at the start");
        at(3500).await;
        assert_eq!(rooms(), 1, "no second room before the hour");
        at(3700).await;
        assert_eq!((rooms(), app.db.read().await.dion_room.is_empty()), (2, false));
        // VK lets no guest in: asked once, then not before the hour
        app.db.write().await.teams_links.clear();
        script.guest_answer("rapi/auth/guest", Some((200, json!({"status": {"code": 40300, "reason": "guests are disabled"}}))));
        let before = script.guest_steps("rapi/auth/guest");
        app.vk.teams_wake.notify_one();
        at(7100).await;
        assert_eq!(script.guest_steps("rapi/auth/guest"), before + 1);
        assert!(!app.vk.teams_soon.load(std::sync::atomic::Ordering::Relaxed));
        keeper.abort();
        let _ = std::fs::remove_dir_all(&app.config_dir);
    }

    #[test]
    fn a_page_asks_by_kind() {
        let wanted = |value: serde_json::Value| serde_json::from_value::<Wanted>(value).ok();
        assert_eq!(wanted(json!({"kind": "teams"})), Some(Wanted::Teams));
        assert_eq!(wanted(json!({"kind": "vk"})), Some(Wanted::Vk));
        assert_eq!(wanted(json!({"kind": "dion"})), Some(Wanted::Dion { instead_of: String::new() }));
        assert_eq!(wanted(json!({"kind": "dion", "instead_of": "x"})), Some(Wanted::Dion { instead_of: "x".into() }));
        assert_eq!(wanted(json!({"kind": "other"})), None);
    }

    #[tokio::test(start_paused = true)]
    async fn a_link_no_guest_can_join_is_replaced_and_only_that_one() {
        let script = Arc::new(Script::default());
        let vk = guest_server(&dir("teams-dead"), &script);
        let (links, _) = refresh(&vk, Vec::new()).await;
        script.guest_answer("vchat.joinConversationByLink", Some((200, json!({"error_code": 1107, "error_msg": "EXTERNAL_API_ERROR : 9000:Call not found"}))));
        let (again, changed) = refresh(&vk, links.clone()).await;
        assert!(changed);
        assert_eq!(again.len(), KEEP);
        assert_eq!(again[0], links[1], "the live one stays, in its place");
        assert!(!links.contains(&again[1]), "a new one in place of the dead");
    }

    #[tokio::test(start_paused = true)]
    async fn a_check_that_fails_for_any_reason_but_the_link_keeps_it() {
        for refusal in [
            Some((200, json!({"error_code": 9005, "error_msg": "anonymous calls are disabled"}))),
            Some((200, json!({"error_code": 9, "error_msg": "flood control"}))),
            None,
        ] {
            let script = Arc::new(Script::default());
            let vk = guest_server(&dir("teams-keep"), &script);
            let (links, _) = refresh(&vk, Vec::new()).await;
            match &refusal {
                Some(answer) => script.guest_answer("vchat.joinConversationByLink", Some(answer.clone())),
                None => (0..3).for_each(|_| script.guest_answer("vchat.joinConversationByLink", None)),
            }
            let (again, changed) = refresh(&vk, links.clone()).await;
            assert!(!changed, "{refusal:?}");
            assert_eq!(again, links);
        }
    }

    #[tokio::test(start_paused = true)]
    async fn guests_closed_makes_nothing_and_says_it_once_a_pass() {
        let script = Arc::new(Script::default());
        let vk = guest_server(&dir("teams-closed"), &script);
        script.guest_answer("rapi/auth/guest", Some((200, json!({"status": {"code": 40300, "reason": "guests are disabled"}}))));
        let (links, changed) = refresh(&vk, Vec::new()).await;
        assert!(links.is_empty() && !changed);
        assert_eq!(script.guest_steps("rapi/auth/guest"), 1, "one refused guest, no second try this pass");
        // the panel says it (the review's F4): guests closed — and open again once a guest of the keeper gets in
        assert_eq!(vk.status().guests, "closed");
        let (links, _) = refresh(&vk, Vec::new()).await;
        assert_eq!(links.len(), KEEP);
        assert_eq!(vk.status().guests, "ok");
    }

    #[test]
    fn phones_get_the_links_only_under_po_ssylkam_and_only_whole_teams_links() {
        let mut db = crate::model::Database::default();
        let link = crate::vk_teams::link_of("abcdefghijklmnopqrstuvwxyz012345");
        db.teams_links = format!("{link},garbage,https://vk.com/call/join/abcdefghijklmnop");
        // card p3-dion: the room and the provider ride beside them, under «По ссылкам» alone too
        db.dion_room = "kqz-mtr-wpa".to_owned();
        db.prov = crate::model::PROV_DION.to_owned();
        // card p3-dion-account (D43): «Свой звонок» gets the provider alone — no Teams link, no room (D21)
        assert_eq!(link_calls(&db), LinkCalls { prov: "dion", ..LinkCalls::default() }, "«Свой звонок»: the provider alone");
        db.vk_calls = "something-else".to_owned();
        assert_eq!(link_calls(&db).prov, "dion", "a way the store does not know reads «Свой звонок», as the link writes it");
        db.vk_calls = crate::model::VK_CALLS_SERVER.to_owned();
        assert_eq!(link_calls(&db), LinkCalls::default(), "«С сервера»: the order is the server's alone (P1)");
        db.vk_calls = crate::model::VK_CALLS_HASHES.to_owned();
        let calls = link_calls(&db);
        assert_eq!(calls.teams, vec![link]);
        assert_eq!((calls.dion, calls.prov), (vec!["https://dion.vc/event/kqz-mtr-wpa".to_owned()], "dion"));
        db.prov = String::new();
        db.dion_room = String::new();
        assert_eq!((link_calls(&db).dion.len(), link_calls(&db).prov), (0, ""), "VK first and no room: nothing said");
        db.vk_calls = crate::model::VK_CALLS_OWN.to_owned();
        assert_eq!(link_calls(&db), LinkCalls::default(), "«Свой звонок» on VK: nothing said");
    }
}
