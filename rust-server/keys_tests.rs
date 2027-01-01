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
    let response = web_router(app.clone()).call(request.body(body).unwrap()).await.unwrap();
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
    assert!(note(&ask(&app, "GET", "/sub-old", serde_json::Value::Null).await.1));
    assert!(!note(&ask(&app, "GET", "/sub-on", serde_json::Value::Null).await.1));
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

#[tokio::test]
async fn deleting_the_expired_keys_spares_one_prolonged_since_the_page_was_read() {
    let app = with(vec![key("old", now() - 1), key("prolonged", now() + DAY), key("other", now() - 1), key("never", 0)]).await;
    let body = serde_json::json!({"passwords": ["key-old", "key-prolonged", "key-never", "key-nobody"], "only_expired": true});
    let (status, answer) = ask(&app, "POST", "/api/clients/batch-delete", body).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(serde_json::from_str::<serde_json::Value>(&answer).unwrap()["deleted"], 1);
    let left: Vec<String> = app.db.read().await.passwords.keys().cloned().collect();
    assert_eq!(left, ["key-never", "key-other", "key-prolonged"], "nor one the page did not name");
    let (_, answer) = ask(&app, "POST", "/api/clients/batch-delete", serde_json::json!({"passwords": ["key-never"]})).await;
    assert_eq!(serde_json::from_str::<serde_json::Value>(&answer).unwrap()["deleted"], 1, "without the word, as before");
    gone(app);
}
