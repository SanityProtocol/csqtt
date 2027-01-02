// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//
// Card p3-panel-controls-2: a key whose term is over stays, off, until its owner decides; through the panel's own API.
use super::tests::router_app;
use super::*;
use crate::model::PasswordEntry;

const DAY: i64 = 86_400;

fn key(name: &str, expires_at: i64) -> PasswordEntry {
    PasswordEntry { name: name.into(), sub_uuid: format!("sub-{name}"), expires_at, ..Default::default() }
}

async fn with(keys: Vec<PasswordEntry>) -> Arc<App> {
    let app = router_app("");
    app.db.write().await.passwords = keys.into_iter().map(|entry| (format!("key-{}", entry.name), entry)).collect();
    app
}

async fn ask(app: &Arc<App>, method: &str, path: &str, body: serde_json::Value) -> (StatusCode, String) {
    use tower_service::Service;
    let from = ConnectInfo(SocketAddr::from(([203, 0, 113, 9], 50_000)));
    let mut request = Request::builder().method(method).uri(path).header("content-type", "application/json").extension(from);
    if path.starts_with("/api/") {
        request = request.header("x-api-key", "owner-main-password");
    }
    let body = if body.is_null() { Body::empty() } else { Body::from(body.to_string()) };
    let response = web_router(app).call(request.body(body).unwrap()).await.unwrap();
    let status = response.status();
    (status, String::from_utf8(axum::body::to_bytes(response.into_body(), usize::MAX).await.unwrap().to_vec()).unwrap())
}

async fn told(app: &Arc<App>, path: &str) -> serde_json::Value {
    let (status, body) = ask(app, "GET", path, serde_json::Value::Null).await;
    assert_eq!(status, StatusCode::OK, "{path}: {body}");
    serde_json::from_str(&body).unwrap()
}

async fn term(app: &Arc<App>, name: &str) -> i64 {
    app.db.read().await.passwords[&format!("key-{name}")].expires_at
}

fn gone(app: Arc<App>) {
    let _ = std::fs::remove_dir_all(&app.config_dir);
}

#[tokio::test]
async fn a_key_past_its_term_stays_and_says_so() {
    let app = with(vec![key("old", now() - 40 * DAY), key("on", now() + DAY), PasswordEntry { is_deactivated: true, ..key("off", 0) }]).await;
    // a new key used to clean the expired ones up
    let (status, body) = ask(&app, "POST", "/api/clients", serde_json::json!({"name": "new", "days": 0})).await;
    assert_eq!(status, StatusCode::OK, "{body}");
    let list = told(&app, "/api/clients").await;
    let of = |name: &str| list.as_array().unwrap().iter().find(|client| client["name"] == name).unwrap().clone();
    for (name, active, off) in [("old", false, false), ("on", true, false), ("off", false, true), ("new", true, false)] {
        assert_eq!((of(name)["active"].clone(), of(name)["is_deactivated"].clone(), of(name)["devices_on"].clone()), (active.into(), off.into(), 0.into()), "{name}");
    }
    assert_eq!(ask(&app, "POST", "/api/clients", serde_json::json!({"name": "no days"})).await.0, StatusCode::BAD_REQUEST);
    // its page says so, a key's that is on does not
    let over = "class=\"over\"";
    let note = |page: &str| page.split(over).nth(1).is_some_and(|rest| !rest.starts_with(" hidden"));
    assert!(note(&ask(&app, "GET", "/sub-old/sub", serde_json::Value::Null).await.1));
    assert!(!note(&ask(&app, "GET", "/sub-on/sub", serde_json::Value::Null).await.1));
    gone(app);
}

#[tokio::test]
async fn a_key_past_its_term_is_prolonged_from_now_and_an_untouched_term_is_kept() {
    let app = with(vec![key("old", now() - 40 * DAY), key("on", now() + 5 * DAY)]).await;
    let near = |at: i64, days: i64| (at - now() - days * DAY).abs() < 60;
    let extend = |name: &str, days: i64| {
        let (app, path) = (app.clone(), format!("/api/clients/key-{name}/extend"));
        async move { ask(&app, "POST", &path, serde_json::json!({ "days": days })).await.0 }
    };
    assert_eq!(extend("old", 30).await, StatusCode::OK);
    assert!(near(term(&app, "old").await, 30), "from now, not from the day it ended");
    assert_eq!(extend("on", 30).await, StatusCode::OK);
    assert!(near(term(&app, "on").await, 35), "added to what is left");
    assert_eq!(extend("on", 0).await, StatusCode::OK);
    assert_eq!(term(&app, "on").await, 0, "no end");
    assert_eq!(extend("on", -1).await, StatusCode::BAD_REQUEST);

    let was = now() - 3 * DAY - 7;
    app.db.write().await.passwords.get_mut("key-old").unwrap().expires_at = was;
    let save = |body: serde_json::Value| {
        let app = app.clone();
        async move { ask(&app, "POST", "/api/clients/key-old", body).await }
    };
    assert_eq!(save(serde_json::json!({"name": "renamed"})).await.0, StatusCode::OK);
    assert_eq!(term(&app, "old").await, was);
    assert_eq!(save(serde_json::json!({"name": "renamed", "days": 7})).await.0, StatusCode::OK);
    assert!(near(term(&app, "old").await, 7));
    gone(app);
}

/// «Скрыть» over those whose term is over: nobody is deleted, and the moment is kept with the server's own settings.
#[tokio::test]
async fn hiding_the_expired_keys_keeps_the_moment_and_every_key() {
    let (first, second) = (now() - 2 * DAY, now() - 5);
    let app = with(vec![key("old", first), key("other", second), key("never", 0)]).await;
    let seen = async || told(&app, "/api/settings").await["expired_seen"].as_i64().unwrap();
    let hide = async |until: i64| ask(&app, "POST", "/api/clients/expired-seen", serde_json::json!({ "until": until })).await.0;
    assert_eq!(seen().await, 0);
    assert_eq!(hide(first).await, StatusCode::NO_CONTENT);
    assert_eq!(seen().await, first, "one that ended later is still told");
    assert_eq!(crate::model::load_database(&app.config_dir).unwrap().expired_seen, first, "over a restart too");
    assert_eq!(hide(second).await, StatusCode::NO_CONTENT);
    assert_eq!((seen().await, app.db.read().await.passwords.len()), (second, 3));
    // a page whose clock runs ahead, and a server whose clock did: nobody who is yet to end is hidden
    assert_eq!(hide(now() + 30 * DAY).await, StatusCode::NO_CONTENT);
    let kept = app.db.read().await.expired_seen;
    assert!(kept > second && kept <= now(), "{kept}");
    app.db.write().await.expired_seen = now() + 30 * DAY;
    assert_eq!(seen().await, 0);
    gone(app);
}

fn session(app: &Arc<App>, id: u64, password: &str, up: u64) {
    use std::sync::atomic::AtomicBool;
    let device = crate::protocol::DeviceKey::Id(id.into());
    let at = SocketAddr::from(([198, 51, 100, 1], 10_000 + id as u16));
    let session = crate::protocol::Session::new(id, at, password, device, 1, "salt", false, Arc::new(AtomicBool::new(false)), 0);
    session.up_bytes.store(up, Ordering::Relaxed);
    app.sessions.insert(id, session);
}

#[tokio::test]
async fn a_new_password_takes_all_of_the_key_and_leaves_nothing_to_the_old_one() {
    use crate::model::{Notice, NoticeTo};
    use crate::owner_controls::BoundDevice;
    let masha = PasswordEntry {
        ip: "10.66.67.3".into(),
        extra_ips: vec!["10.66.67.4".into()],
        up_bytes: 100,
        down_bytes: 7,
        group_id: "g1".into(),
        routing_rule_id: "r1".into(),
        vk_hashes: "abcdefghijklmnop".into(),
        vk_hash: "abcdefghijklmnop".into(),
        workers: Some(12),
        device_limit: Some(2),
        bind_devices: Some(true),
        bound: vec![BoundDevice { device: 5, bound_at: 1, last_at: 2 }],
        dtls_port: 46000,
        local_port: 9000,
        ..key("masha", now() + DAY)
    };
    let app = with(vec![masha.clone(), key("oleg", 0)]).await;
    let notice = |id: &str, to, acks: &[&str]| Notice {
        id: id.into(),
        rev: 2,
        text: "Привет".into(),
        created_at: now(),
        expires_at: now() + DAY,
        to,
        acks: acks.iter().map(|key| (*key).to_owned()).collect(),
    };
    {
        let mut db = app.db.write().await;
        db.unbound_at.insert(("key-masha".into(), 9), now());
        db.unbound_at.insert(("key-oleg".into(), 9), now());
        let both = NoticeTo::Passwords(vec!["key-oleg".into(), "key-masha".into()]);
        db.notices.insert("n1".into(), notice("n1", both, &["key-masha"]));
        db.notices.insert("n2".into(), notice("n2", NoticeTo::All, &["key-oleg"]));
    }
    (session(&app, 1, "key-masha", 40), session(&app, 2, "key-masha", 2), session(&app, 3, "key-oleg", 1));
    app.derived_keys.insert("key-masha".into(), [0; 32]);

    let (status, body) = ask(&app, "POST", "/api/clients/key-masha/new-password", serde_json::Value::Null).await;
    assert_eq!(status, StatusCode::OK, "{body}");
    let answer: serde_json::Value = serde_json::from_str(&body).unwrap();
    let new = answer["password"].as_str().unwrap().to_owned();
    assert!(new.len() == 16 && new != "key-masha", "{new}");
    {
        let db = app.db.read().await;
        assert_eq!(db.passwords.keys().collect::<Vec<_>>().len(), 2);
        assert!(!db.passwords.contains_key("key-masha") && !app.derived_keys.contains_key("key-masha"));
        let sub_uuid = db.passwords[&new].sub_uuid.clone();
        assert!(answer["sub_uuid"] == sub_uuid && sub_uuid != "sub-masha" && sub_uuid.len() == 36);
        let same = PasswordEntry { sub_uuid, up_bytes: 142, bound: Vec::new(), ..masha };
        assert_eq!(serde_json::to_value(&db.passwords[&new]).unwrap(), serde_json::to_value(same).unwrap());
        assert_eq!(db.unbound_at.keys().map(|(key, _)| key.as_str()).collect::<Vec<_>>(), ["key-oleg"]);
        assert_eq!(db.notices["n1"].to, NoticeTo::Passwords(vec!["key-oleg".into(), new.clone()]));
        assert_eq!(db.notices["n1"].acks.iter().collect::<Vec<_>>(), [&new], "it is not shown again what it confirmed");
        assert_eq!(db.notices["n2"].acks.iter().collect::<Vec<_>>(), ["key-oleg"]);
    }
    assert_eq!(app.sessions.iter().map(|session| session.id).collect::<Vec<_>>(), [3]);
    // what the disk holds is the same, the confirmation too
    assert!(ask(&app, "GET", "/sub-masha/sub", serde_json::Value::Null).await.1.is_empty(), "the old subscription link opens nothing");
    assert_eq!(ask(&app, "GET", &format!("/{}/sub", answer["sub_uuid"].as_str().unwrap()), serde_json::Value::Null).await.0, StatusCode::OK);
    for _ in 0..100 {
        let db = crate::model::load_database(&app.config_dir).unwrap();
        if db.notices.get("n1").is_some_and(|notice| notice.acks.contains(&new)) && db.passwords.contains_key(&new) {
            assert!(!db.passwords.contains_key("key-masha"));
            let (status, _) = ask(&app, "POST", "/api/clients/key-masha/new-password", serde_json::Value::Null).await;
            assert_eq!(status, StatusCode::NOT_FOUND);
            return gone(app);
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    panic!("not on the disk");
}

#[tokio::test]
async fn the_owner_and_a_key_of_swg_panel_get_no_new_password_here() {
    let app = with(vec![key("masha", 0)]).await;
    assert_eq!(ask(&app, "POST", "/api/clients/owner-main-password/new-password", serde_json::Value::Null).await.0, StatusCode::NOT_FOUND);
    crate::swgpanel::TEST_RUN_BY_SWG.with(|word| word.set(Some(true)));
    assert_eq!(ask(&app, "POST", "/api/clients/key-masha/new-password", serde_json::Value::Null).await.0, StatusCode::CONFLICT);
    assert!(app.db.read().await.passwords.contains_key("key-masha"));
    gone(app);
}

#[tokio::test]
async fn the_rule_for_everyone_and_a_keys_own_through_the_api() {
    let app = with(vec![key("masha", 0)]).await;
    let (ok, bad) = (StatusCode::OK, StatusCode::BAD_REQUEST);
    let send = |method: &'static str, path: &str, body: serde_json::Value| {
        let (app, path) = (app.clone(), path.to_owned());
        async move { ask(&app, method, &path, body).await }
    };
    let rule = serde_json::json!({"name": "Банки", "direct_domains": ["bank.ru"]});
    let (status, body) = send("POST", "/api/routing-rules", rule).await;
    assert_eq!(status, ok, "{body}");
    let id = serde_json::from_str::<serde_json::Value>(&body).unwrap()["id"].as_str().unwrap().to_owned();
    let stored = async || {
        let db = app.db.read().await;
        [db.default_routing_rule_id.clone(), db.groups["g1"].routing_rule_id.clone(), db.passwords["key-masha"].routing_rule_id.clone()]
    };

    assert_eq!(send("POST", "/api/settings", serde_json::json!({"routing_rule_id": "gone", "device_limit": 9})).await.0, bad);
    assert_eq!(send("POST", "/api/settings", serde_json::json!({"routing_rule_id": "none"})).await.0, bad);
    assert_eq!(app.db.read().await.device_limit, None, "nothing of a refused request");
    assert_eq!(send("POST", "/api/settings", serde_json::json!({"routing_rule_id": id})).await.0, ok);
    let settings = told(&app, "/api/settings").await;
    assert_eq!(settings["routing_rule_id"], id);
    assert_eq!(settings["routing_rules"], serde_json::json!([{"id": id, "name": "Банки"}]));
    assert_eq!(send("POST", "/api/settings", serde_json::json!({"device_limit": 5})).await.0, ok);

    for (path, method) in [("/api/clients/key-masha", "POST"), ("/api/groups/g1", "PUT")] {
        assert_eq!(send(method, path, serde_json::json!({"name": "Новая", "routing_rule_id": "gone"})).await.0, bad, "{path}");
        assert_eq!(send(method, path, serde_json::json!({"name": "Новая", "routing_rule_id": "none"})).await.0, ok, "{path}");
        assert_eq!(send(method, path, serde_json::json!({"name": "Новая"})).await.0, ok, "{path}");
    }
    assert_eq!(stored().await, [id.as_str(), "none", "none"], "what a request does not name stays");
    let made = serde_json::json!({"name": "Олег", "days": 0, "password": "key-oleg", "routing_rule_id": id});
    assert_eq!(send("POST", "/api/clients", made).await.0, ok);
    assert_eq!(app.db.read().await.passwords["key-oleg"].routing_rule_id, id);
    assert_eq!(send("POST", "/api/clients", serde_json::json!({"name": "Ева", "days": 0, "routing_rule_id": "gone"})).await.0, bad);

    // on the disk too; and a rule that is deleted is nobody's, «none» stays
    assert_eq!(crate::model::load_database(&app.config_dir).unwrap().default_routing_rule_id, id);
    assert_eq!(send("DELETE", &format!("/api/routing-rules/{id}"), serde_json::Value::Null).await.0, ok);
    assert_eq!(stored().await, ["", "none", "none"]);
    assert_eq!(app.db.read().await.passwords["key-oleg"].routing_rule_id, "");
    gone(app);
}

#[tokio::test]
async fn the_ready_list_of_apps_through_the_api() {
    let app = with(Vec::new()).await;
    let (status, text) = ask(&app, "GET", "/api/template-apps", serde_json::Value::Null).await;
    assert_eq!((status, text.as_str()), (StatusCode::OK, crate::model::TEMPLATE_APPS_TXT));
    let n = crate::model::template_apps().count();
    assert!(PANEL_HTML.contains(&format!("банки, карты, магазины, госуслуги: {n} приложени")), "the switch says how many: {n}");
    let rule = serde_json::json!({"name": "РФ", "template_apps": true, "forced": true});
    let (status, body) = ask(&app, "POST", "/api/routing-rules", rule).await;
    assert_eq!(status, StatusCode::OK, "{body}");
    let id = serde_json::from_str::<serde_json::Value>(&body).unwrap()["id"].as_str().unwrap().to_owned();
    let path = format!("/api/routing-rules/{id}");
    let list = async || told(&app, "/api/routing-rules").await[0]["template_apps"].clone();
    assert_eq!(ask(&app, "PUT", &path, serde_json::json!({"name": "РФ"})).await.0, StatusCode::OK);
    assert_eq!(list().await, true, "what a request does not name stays");
    assert!(crate::model::load_database(&app.config_dir).unwrap().routing_rules[&id].template_apps);
    let whitelist = serde_json::json!({"name": "РФ", "mode": "whitelist", "packages": ["com.example"]});
    assert_eq!(ask(&app, "PUT", &path, whitelist).await.0, StatusCode::OK);
    assert_eq!(list().await, false);
    gone(app);
}
