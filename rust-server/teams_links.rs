//! «По ссылкам» without an account (card p3-teams-links, plan CALL-PROVIDERS §13.4): the server's own VK Teams links,
//! which phones join as guests. While the server's way is «По ссылкам» (D21) one task keeps [KEEP] of them: it joins each
//! with a fresh guest every hour (D20) and replaces one only when no guest can join it any more — never by age (M-T9:
//! joinable ≥ 72 h; a rotation strands every phone that holds only the old link). A link is made by a guest's own call
//! with a join link, its creator hung up at once (M-T2). Every request goes through the server's one guest gate.
//!
//! The links are kept in the store's `meta` row `teams_links` (whole URLs, comma-separated, as `vk_hashes`) — where the
//! swg panel's node reads the store, for card D — and reach a phone in its link (`teams=`) and in the tunnel's push
//! (`HASHES`'s `teams`), never among its VK hashes: an app before this card would take them for VK hashes.

use crate::vk_server::{GuestFail, VkServer};
use crate::vk_teams::Refusal;
use std::sync::Arc;
use std::time::Duration;

/// D20 (the operator, 2026-12-11): each link is joined once an hour.
pub const CHECK_EVERY: Duration = Duration::from_secs(3600);
/// How many links the server keeps: one a phone uses, one ready (a backup, D19 / M-T12).
pub const KEEP: usize = 2;

/// The store's links, whole, in order.
pub fn stored(value: &str) -> Vec<String> {
    value.split(',').map(str::trim).filter(|link| crate::vk_teams::link_code(link).is_some()).map(str::to_owned).collect()
}

/// The links a phone is given: the stored ones while the way is «По ссылкам» (D21), else none.
pub fn given(db: &crate::model::Database) -> Vec<String> {
    if db.vk_calls == crate::model::VK_CALLS_HASHES { stored(&db.teams_links) } else { Vec::new() }
}

/// One pass over `kept`: each joined once — kept if it took the guest, or if the check failed for any reason but the
/// link's own (guests closed, a limit, no answer say nothing of it) — then new ones made up to [KEEP], until one cannot
/// be made. Returns the links to keep and whether they changed.
pub async fn refresh(vk: &VkServer, kept: Vec<String>) -> (Vec<String>, bool) {
    let mut links = Vec::new();
    let mut changed = false;
    for link in kept {
        match vk.teams_link_joins(&link).await {
            Ok(()) => links.push(link),
            Err(GuestFail::Refused(Refusal::DeadLink(code, message))) => {
                eprintln!("[VK TEAMS] Ссылка сервера не работает ({code} {message}): её заменит новая");
                changed = true;
            }
            Err(fail) => {
                eprintln!("[VK TEAMS] Проверка ссылки сервера не прошла ({fail}): ссылка остаётся, следующая проверка через час");
                links.push(link);
            }
        }
    }
    while links.len() < KEEP {
        match vk.teams_link_made().await {
            Ok(link) => {
                eprintln!("[VK TEAMS] Новая ссылка сервера: их {}", links.len() + 1);
                links.push(link);
                changed = true;
            }
            Err(fail) => {
                eprintln!("[VK TEAMS] Ссылка сервера не создана ({fail}): следующая попытка через час");
                break;
            }
        }
    }
    (links, changed)
}

/// The keeper: a pass at start, then every hour, or at once when woken (`VkServer::teams_wake`: the way changed).
pub async fn keeper(app: Arc<crate::App>) {
    loop {
        let (wanted, kept) = {
            let db = app.db.read().await;
            (db.vk_calls == crate::model::VK_CALLS_HASHES, stored(&db.teams_links))
        };
        if wanted {
            let (links, changed) = refresh(&app.vk, kept).await;
            if changed {
                let revision = {
                    let mut db = app.db.write().await;
                    db.teams_links = links.join(",");
                    app.db_persistence.submit(db.clone())
                };
                if let Err(error) = app.db_persistence.wait(revision).await {
                    eprintln!("[VK TEAMS] Ссылки сервера не записаны: {error:#}");
                }
            }
        }
        tokio::select! {
            _ = tokio::time::sleep(CHECK_EVERY) => {}
            _ = app.vk.teams_wake.notified() => {}
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::vk_server::tests::{Script, dir, guest_server};
    use serde_json::json;

    fn joined_codes(script: &Script) -> Vec<String> {
        (0..script.guest_steps("vchat.joinConversationByLink"))
            .filter_map(|n| script.guest_field("vchat.joinConversationByLink", n, "joinLink"))
            .collect()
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
        assert!(given(&db).is_empty(), "«Свой звонок»: none (D21)");
        db.vk_calls = crate::model::VK_CALLS_SERVER.to_owned();
        assert!(given(&db).is_empty());
        db.vk_calls = crate::model::VK_CALLS_HASHES.to_owned();
        assert_eq!(given(&db), vec![link]);
    }
}
