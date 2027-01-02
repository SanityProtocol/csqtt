// Card p3-backup: a copy holds the whole server and says so honestly, a file that is not whole or not ours changes nothing, and a
// restore leaves the old state or the new one, on the disk and in the memory.
use super::*;
use crate::model::{ClientGroup, LocalProxyProfile, Notice, NoticeTo, RoutingRule, load_database};
use crate::owner_controls::BoundDevice;
use crate::web_panel::tests::router_app;

const PASSWORD: &str = "осень-7-синих-лодок";

fn key(name: &str) -> PasswordEntry {
    PasswordEntry { name: name.into(), sub_uuid: format!("sub-{name}"), ..Default::default() }
}

/// A store with something in every part of it (every_part_of_the_store_is_in_the_test_file holds it to that).
fn full() -> Database {
    let mut db = Database {
        main_password: "main-of-the-copy".into(),
        dns: "77.88.8.8,77.88.8.1".into(),
        dns_provider: "yandex".into(),
        auto_restart_interval_hours: Some(6),
        main_up_bytes: 11,
        main_down_bytes: 12,
        vk_hashes: "https://vk.ru/call/join/abc".into(),
        main_sub_uuid: "sub-owner".into(),
        main_vk_hashes: "https://vk.ru/call/join/owner".into(),
        main_routing_rule_id: "r9".into(),
        default_routing_rule_id: "r9".into(),
        main_workers: Some(12),
        device_limit: Some(4),
        strict_apps: true,
        bind_devices: true,
        vk_calls: model::VK_CALLS_HASHES.into(),
        teams_links: "https://teams.vk.com/of-the-copy".into(),
        prov: model::PROV_DION.into(),
        dion_room: "room-of-the-copy".into(),
        link_title: Some("{client} на {server}".into()),
        ice_lock_off: true,
        dtls_only_off: true,
        net_dns_off: true,
        expired_seen: 20,
        ice_count_since: 21,
        ice_count_seen: 22,
        main_old_app_at: Some(23),
        main_clock_off_at: Some(24),
        main_wrap_at: Some(25),
        logging_active: Some(false),
        ..Default::default()
    };
    db.client_set = model_set();
    let bound = BoundDevice { device: 0xA1B2, bound_at: 100, last_at: 200 };
    let anna = PasswordEntry {
        ip: "10.66.67.40".into(),
        expires_at: 4_000_000_000,
        down_bytes: 7,
        up_bytes: 5,
        vk_hash: "https://vk.ru/call/join/one".into(),
        ports: "46000,0,9000".into(),
        name: "Анна".into(),
        vk_hashes: "https://vk.ru/call/join/one".into(),
        dtls_port: 46000,
        local_port: 9000,
        group_id: "g9".into(),
        routing_rule_id: "r9".into(),
        sub_uuid: "sub-Анна".into(),
        workers: Some(15),
        device_limit: Some(2),
        bind_devices: Some(true),
        extra_ips: vec!["10.66.67.41".into()],
        old_app_at: Some(31),
        clock_off_at: Some(32),
        wrap_at: Some(33),
        no_word_at: Some(34),
        no_id_at: Some(35),
        bound: vec![bound],
        ..Default::default()
    };
    db.passwords.insert("key-anna".into(), anna);
    db.passwords.insert("key-boris".into(), PasswordEntry { is_deactivated: true, workers: Some(10), bind_devices: Some(false), ..key("Борис") });
    let group = ClientGroup {
        id: "g9".into(),
        name: "Друзья".into(),
        routing_rule_id: "r9".into(),
        admin_uuid: "admin-group".into(),
        sub_uuid: "sub-group".into(),
        workers: Some(9),
        device_limit: Some(5),
        bind_devices: Some(false),
        vk_token: None,
        vk_hashes: Some("https://vk.ru/call/join/group".into()),
    };
    db.groups.insert("g9".into(), group);
    let rule = RoutingRule {
        id: "r9".into(),
        name: "Банки".into(),
        is_whitelist: true,
        packages: vec!["ru.bank.app".into()],
        template_domains: true,
        direct_domains: vec!["bank.ru".into()],
        domains_is_whitelist: true,
        ip_is_whitelist: true,
        ips: vec!["1.2.3.4".into()],
        forced: true,
        template_apps: true,
    };
    db.routing_rules.insert("r9".into(), rule);
    let notice = Notice { id: "n1".into(), rev: 2, text: "Завтра работы".into(), created_at: 41, expires_at: 4_000_000_000, to: NoticeTo::Group("g9".into()), ..Default::default() };
    db.notices.insert("n1".into(), notice);
    let proxy = LocalProxyProfile { id: "p1".into(), name: "Дом".into(), port: 1080, host: "127.0.0.1".into(), username: "u".into(), password: "p".into(), fail_closed: true };
    db.local_proxy.profiles.push(proxy);
    db.local_proxy.active_profile_id = "p1".into();
    db
}

fn model_set() -> crate::owner_controls::ClientSet {
    crate::owner_controls::ClientSet { calls: true, prov: true, streams: Some(20), dns: true, lan: Some(false) }
}

fn content(store: Database) -> Content {
    let server = Facts { host: "203.0.113.7".into(), port: 46000, web_port: 46002, ..Default::default() };
    Content { made_at: 1_766_000_000, made_by: "2.6.1".into(), server, store, secrets: None, left_out: Vec::new() }
}

fn with_accounts(store: Database) -> Content {
    let cert = Some(("a certificate".to_owned(), "KEY-SECRET".to_owned()));
    let secrets = Secrets { vk: Some(serde_json::json!({ "cookies": "remixsid=SECRET" })), dion: Some(serde_json::json!({ "access": "SECRET" })), cert };
    Content { secrets: Some(secrets), ..content(store) }
}

fn opened(file: &[u8], password: Option<&str>) -> Content {
    match open(file, password) {
        Ok(Opened::New(content)) => *content,
        Ok(Opened::Old(_)) => panic!("an old file"),
        Err(refusal) => panic!("{refusal:?}"),
    }
}

fn refusal(file: &[u8], password: Option<&str>) -> Refusal {
    open(file, password).err().expect("refused")
}

fn json(value: &impl Serialize) -> String {
    serde_json::to_string(value).unwrap()
}

fn pair(name: &str) -> (String, String) {
    let made = rcgen::generate_simple_self_signed(vec![name.to_owned()]).unwrap();
    (made.cert.pem(), made.key_pair.serialize_pem())
}

/// What the page would show of a file.
async fn list_of(app: &Arc<App>, opened: &Opened) -> Plan {
    let detected = app.public_ip.read().await.clone();
    let place = place(app, &detected);
    let bring = to_bring(&place, opened).await;
    plan(&place, &*app.db.read().await, opened, &bring)
}

async fn done(app: &Arc<App>, opened: &Opened) {
    let seen = list_of(app, opened).await.changes.seen();
    assert!(matches!(apply(app, opened, &seen).await.unwrap(), Applied::Done { .. }));
}

fn gone(app: Arc<App>) {
    let _ = std::fs::remove_dir_all(&app.config_dir);
}

/// A part that is empty in the test's store would be lost from a file unseen.
#[test]
fn every_part_of_the_store_is_in_the_test_file() {
    let (store, empty) = (serde_json::to_value(full()).unwrap(), serde_json::to_value(Database::default()).unwrap());
    // of one run, of swgPanel, or dead: [scrub] takes them out of every copy; the count of [plan] starts anew
    let never = ["admin_id", "bot_token", "web_sessions", "swg_vk_account", "swg_dion_account", "swg_made_link", "vk_access_token", "ice_unknown", "words_since", "main_vk_token_enabled"];
    for (part, value) in store.as_object().unwrap() {
        assert!(never.contains(&part.as_str()) || empty.get(part) != Some(value), "{part} is empty");
    }
    let (anna, nobody) = (serde_json::to_value(&full().passwords["key-anna"]).unwrap(), serde_json::to_value(PasswordEntry::default()).unwrap());
    for (part, value) in anna.as_object().unwrap() {
        assert!(part == "wg_port" || nobody.get(part) != Some(value), "a client's {part} is empty");
    }
}

/// What this server tells swgPanel is of this server alone: not in a copy it makes, and not taken from a file that has it.
#[tokio::test]
async fn the_rows_for_swg_panel_are_in_no_copy() {
    let app = router_app("");
    let rows = |db: &Database| [db.swg_vk_account.clone(), db.swg_dion_account.clone(), db.swg_made_link.clone()];
    let row = r#"{"id":"m1"}"#.to_owned();
    let theirs = Database { swg_vk_account: row.clone(), swg_dion_account: row.clone(), swg_made_link: row, ..app.db.read().await.clone() };
    *app.db.write().await = theirs.clone();
    let nothing = [const { String::new() }; 3];
    assert_eq!(rows(&content_now(&app).await.unwrap().store), nothing);
    assert_eq!(rows(&opened(&pack(content(theirs), None).unwrap(), None).store), nothing);
    gone(app);
}

#[test]
fn a_file_brings_back_everything_and_without_a_password_says_what_it_leaves_out() {
    let store = full();
    for password in [None, Some(PASSWORD)] {
        let file = pack(with_accounts(store.clone()), password).unwrap();
        let back = opened(&file, password);
        assert_eq!(json(&back.store), json(&store));
        assert_eq!(back.store.passwords["key-anna"].bound, store.passwords["key-anna"].bound, "the bindings too");
        let text = String::from_utf8(file).unwrap();
        assert!(text.starts_with(r#"{"product":"csqttPanel","backup":2,"#), "{}", &text[..60]);
        assert!(!text.contains("remixsid") && !text.contains("SECRET"), "an account never lies open in a file");
        assert_eq!(back.secrets.is_some(), password.is_some());
        assert_eq!(back.left_out, if password.is_some() { vec![] } else { vec!["vk", "dion"] });
        assert_eq!(text.contains("key-anna"), password.is_none(), "with a password nothing of it can be read");
    }
    // two files of one server share neither salt nor nonce
    let salt = |file: Vec<u8>| serde_json::from_slice::<Envelope>(&file).unwrap().locked.map(|locked| (locked.salt, locked.nonce)).unwrap();
    let (a, b) = (salt(pack(content(full()), Some(PASSWORD)).unwrap()), salt(pack(content(full()), Some(PASSWORD)).unwrap()));
    assert!(a.0 != b.0 && a.1 != b.1);
}

/// [full] with nobody's own binding, as every store before card p3-bind-per-key.
/// [full] as the kept files have it: they are older than the rule for everyone and the ready list of apps.
fn before_the_common_rule() -> Database {
    let mut db = Database { default_routing_rule_id: String::new(), expired_seen: 0, ..full() };
    db.routing_rules.values_mut().for_each(|rule| rule.template_apps = false);
    db
}

fn none_has_its_own() -> Database {
    let mut db = before_the_common_rule();
    db.passwords.values_mut().for_each(|entry| entry.bind_devices = None);
    db.groups.values_mut().for_each(|group| group.bind_devices = None);
    db
}

/// The files 2.6.1 and the version after it write, kept as they were written: whatever comes later must open them. (The keys in
/// them are nobody's.)
#[test]
fn the_kept_files_still_open() {
    // the first two are older than the switch of the way through DNS, which is on where a file says nothing of it
    for (file, password, store) in [
        (&include_bytes!("testdata/backup-1-open.json")[..], None, Database { net_dns_off: false, ..none_has_its_own() }),
        (&include_bytes!("testdata/backup-1-locked.json")[..], Some(PASSWORD), Database { net_dns_off: false, ..none_has_its_own() }),
        (&include_bytes!("testdata/backup-2-open.json")[..], None, before_the_common_rule()),
        (&include_bytes!("testdata/backup-2-locked.json")[..], Some(PASSWORD), before_the_common_rule()),
    ] {
        let back = opened(file, password);
        assert_eq!((back.store.passwords.len(), back.store.groups["g9"].name.as_str(), back.server.port), (2, "Друзья", 46000));
        assert_eq!(json(&back.store), json(&store));
        assert_eq!(back.secrets, password.and(with_accounts(full()).secrets));
    }
}

/// 2.6.1 refuses a file with a number above 1, in words: one it would take and lose something from, unsaid, has 2: somebody's own
/// binding, the rule for everyone, somebody's «Без маршрутизации приложений». Every other file it can still take.
#[test]
fn a_file_is_numbered_2_only_where_2_6_1_would_lose_something() {
    let number = |store: Database| serde_json::from_slice::<Envelope>(&pack(content(store), None).unwrap()).unwrap().backup;
    assert_eq!(number(none_has_its_own()), 1);
    for own in [true, false] {
        let (mut key, mut group) = (none_has_its_own(), none_has_its_own());
        key.passwords.get_mut("key-boris").unwrap().bind_devices = Some(own);
        group.groups.get_mut("g9").unwrap().bind_devices = Some(own);
        assert_eq!((number(key), number(group)), (2, 2));
    }
    let (mut key, mut group, mut all, mut apps) = (none_has_its_own(), none_has_its_own(), none_has_its_own(), none_has_its_own());
    key.passwords.get_mut("key-boris").unwrap().routing_rule_id = model::NO_ROUTING_RULE.into();
    group.groups.get_mut("g9").unwrap().routing_rule_id = model::NO_ROUTING_RULE.into();
    all.default_routing_rule_id = "r9".into();
    apps.routing_rules.get_mut("r9").unwrap().template_apps = true;
    assert_eq!((number(key), number(group), number(all), number(apps)), (2, 2, 2, 2));
}

#[test]
#[ignore = "writes the kept files anew, for a new format number"]
fn write_the_kept_files() {
    for (name, password) in [("open", None), ("locked", Some(PASSWORD))] {
        std::fs::write(format!("testdata/backup-{FORMAT}-{name}.json"), pack(with_accounts(full()), password).unwrap()).unwrap();
    }
}

#[test]
fn a_file_that_is_not_whole_or_not_ours_is_refused_by_its_reason() {
    let plain = pack(content(full()), None).unwrap();
    let locked = pack(content(full()), Some(PASSWORD)).unwrap();
    for file in [&plain, &locked] {
        for cut in (1..file.len()).step_by(97).chain([file.len() - 1]) {
            assert_eq!(refusal(&file[..cut], Some(PASSWORD)), Refusal::Damaged, "cut at {cut} of {}", file.len());
        }
        // one letter changed anywhere in the data
        let start = file.windows(8).position(|part| part == br#""data":""#).unwrap() + 8;
        for at in (start..file.len() - 2).step_by(61) {
            let mut bad = file.clone();
            bad[at] = if bad[at] == b'x' { b'y' } else { b'x' };
            assert_eq!(refusal(&bad, Some(PASSWORD)), Refusal::Damaged, "changed at {at}");
        }
    }
    assert_eq!(refusal(&locked, None), Refusal::NeedsPassword);
    assert_eq!(refusal(&locked, Some("")), Refusal::NeedsPassword);
    assert_eq!(refusal(&locked, Some("осень-7-синих-лодки")), Refusal::WrongPassword);

    let text = String::from_utf8(plain).unwrap();
    let newer = text.replacen(r#""backup":2,"made_by":"2.6.1""#, r#""backup":3,"made_by":"2.9.0<b>""#, 1);
    assert_eq!(refusal(newer.as_bytes(), None), Refusal::Newer("2.9.0b".into()));
    assert_eq!(refusal(newer.as_bytes(), None).text(), "Копия сделана в более новой версии (2.9.0b). Сначала обновите сервер. Ничего не изменилось.");
    for other in [r#"{"product":"swgPanel","backup":1,"data":"x"}"#, "{\"product\":\"swgPanel\",\"backup\":1}\nH4sIAAAA"] {
        assert_eq!(refusal(other.as_bytes(), None), Refusal::OtherPanel("swgPanel".into()));
    }
    for stranger in ["", "hello", "[1,2]", "{}", r#"{"product":"else"}"#, r#"{"a":1}"#, "\u{89}PNG\r\n", r#"{"version":1,"exported_at":1766000000000,"store_schema":9,"tunnel":{}}"#] {
        assert_eq!(refusal(stranger.as_bytes(), None), Refusal::NotOurs, "{stranger}");
    }
    // a content that says no time is none; a server whose main password was emptied has one all the same
    let nothing = pack(Content { made_at: 0, ..content(full()) }, None).unwrap();
    assert_eq!(refusal(&nothing, None), Refusal::Damaged);
    assert!(opened(&pack(content(Database::default()), None).unwrap(), None).store.main_password.is_empty());
    // a key that would take a minute of the core to make
    let slow = String::from_utf8(locked).unwrap().replace(r#""iter":600000"#, r#""iter":4000000000"#);
    assert_eq!(refusal(slow.as_bytes(), Some(PASSWORD)), Refusal::Damaged);
}

#[test]
fn a_copy_that_could_not_be_put_back_is_not_made() {
    let mut store = full();
    store.routing_rules.get_mut("r9").unwrap().direct_domains = vec!["x".repeat(EXPORT_LIMIT_BYTES)];
    for password in [None, Some(PASSWORD)] {
        assert_eq!(pack(content(store.clone()), password).unwrap_err().to_string(), COPY_TOO_BIG);
    }
    // the largest one passes the limit of the route that takes it, quotes and all
    let mut store = full();
    store.routing_rules.get_mut("r9").unwrap().packages = vec![String::new()];
    let rest = EXPORT_LIMIT_BYTES - json(&content(store.clone())).len();
    store.routing_rules.get_mut("r9").unwrap().packages = vec!["x".repeat(rest)];
    assert_eq!(json(&content(store.clone())).len(), EXPORT_LIMIT_BYTES);
    for password in [None, Some(PASSWORD)] {
        let file = pack(content(store.clone()), password).unwrap();
        assert!(file.len() <= FILE_LIMIT_BYTES, "{}", file.len());
        assert_eq!(opened(&file, password).store.routing_rules["r9"].packages[0].len(), rest);
    }
}

#[test]
fn the_list_says_what_goes_comes_and_changes_by_name() {
    let mut here = full();
    here.passwords.remove("key-boris");
    here.passwords.insert("key-new".into(), key("Склад"));
    let anna = here.passwords.get_mut("key-anna").unwrap();
    (anna.expires_at, anna.up_bytes) = (5_000_000_000, 999);
    (here.dns_provider, here.device_limit) = ("cloudflare".into(), Some(6));
    here.dns = "1.1.1.1,1.0.0.1".into();
    here.groups.insert("g2".into(), ClientGroup { id: "g2".into(), name: "Работа".into(), ..Default::default() });
    here.local_proxy = Default::default();
    let facts = Facts { host: "198.51.100.20".into(), port: 41234, web_port: 41235, cert: "mine".into(), ..Default::default() };
    let file = Facts { host: "203.0.113.5".into(), port: 46000, web_port: 46002, cert: "theirs".into(), ..Default::default() };
    let bring = Bring { secrets: Secrets { dion: Some(serde_json::json!({})), ..Default::default() }, other_cert: true };
    let around = Around { here: &facts, file: &file, accounts_missing: vec!["VK"], bring: &bring, old_apps_cut: false, main_password_stays: true, fresh: false, old: false, own: "", panel: "", now: 1_800_000_000 };
    let mut next = full();
    next.passwords.get_mut("key-boris").unwrap().expires_at = 1_700_000_000;
    let list = changes(&here, &next, &around);
    assert_eq!((list.gone.as_slice(), list.back.as_slice(), list.changed.as_slice(), list.same), (&["Склад".to_owned()][..], &["Борис".to_owned()][..], &["Анна: срок".to_owned()][..], 0));
    assert_eq!(list.settings, ["DNS: Yandex DNS", "Подключений одновременно: 4", "Локальный прокси: Дом", "Группы: пропадут Работа", "Вход Dion: вернётся"]);
    let titles = |list: &[Note]| list.iter().map(|note| note.title.clone()).collect::<Vec<_>>();
    // at another IP address no old link leads here, so neither the port nor the certificate is worth a word
    assert_eq!(titles(&list.notes), ["У этого сервера другой адрес", "В копии включён прокси «Дом»", "Входа VK в копии нет", "Главный пароль останется прежним", "Срок уже вышел"]);
    assert!(list.notes[1].text.contains("127.0.0.1:1080") && list.notes[1].text.contains("без интернета"));
    assert!(list.notes[4].text.starts_with("Борис. Они не смогут подключиться"), "{}", list.notes[4].text);

    // a domain is pointed at the new server, and there the ports and the certificate matter; an old file names one port
    let around = |file, bring, old_apps_cut| Around { here: &facts, file, accounts_missing: vec![], bring, old_apps_cut, main_password_stays: false, fresh: false, old: false, own: "", panel: "", now: 0 };
    let domain = Facts { host: "vpn.example.org".into(), ..file.clone() };
    let said = notes(&full(), &full(), &around(&domain, &bring, false));
    assert_eq!(titles(&said), ["У этого сервера другой адрес", "У этого сервера другой порт", "Сертификат панели здесь другой"]);
    assert!(said[0].text.contains("когда домен ведёт на этот сервер") && said[1].text.contains("с портом 46000 и портом панели 46002"), "{said:?}");
    let old = Facts { port: 46000, ..Default::default() };
    let none = Bring::default();
    let said = notes(&full(), &full(), &around(&old, &none, true));
    assert_eq!(titles(&said), ["У этого сервера другой порт", "Старые приложения сюда не подключатся"]);
    assert!(said[0].text.contains("с портом 46000. Порт панели в такой копии не записан."), "{}", said[0].text);
    // a server with nobody: the bindings of the copy and its main password are news; not to one only being made
    let said = notes(&Database::default(), &full(), &around(&facts, &none, false));
    assert_eq!(titles(&said), ["В копии включён прокси «Дом»", "Привязки устройств станут как в копии", "Главный пароль станет как в копии"]);
    let said = notes(&Database::default(), &full(), &Around { fresh: true, ..around(&domain, &bring, false) });
    assert_eq!(titles(&said), ["У этого сервера другой адрес", "У этого сервера другой порт", "Сертификат панели здесь другой", "В копии включён прокси «Дом»"]);
    assert!(said[2].text.starts_with("Если подписка в приложении не обновляется"), "{}", said[2].text);

    // the same server says nothing of itself; traffic alone is no change; an account that comes back is one
    let mut counted = full();
    counted.passwords.get_mut("key-anna").unwrap().up_bytes = 1;
    let list = changes(&counted, &full(), &around(&facts, &none, false));
    assert!(list.nothing() && list.notes.is_empty() && list.same == 2, "{list:?}");
    assert!(!changes(&full(), &full(), &around(&facts, &bring, false)).nothing());
    // the page's names of the DNS are the same ones
    for (id, name) in DNS_NAMES {
        let selected = if id == "yandex" { " selected" } else { "" };
        assert!(PANEL_HTML.contains(&format!("<option value=\"{id}\"{selected}>{name}</option>")), "{id}");
    }
}

#[tokio::test]
async fn a_restore_replaces_all_of_it_and_can_be_taken_back() {
    let app = router_app("");
    {
        let mut db = app.db.write().await;
        db.passwords.insert("key-here".into(), key("Здешний"));
        db.teams_links = "https://teams.vk.com/own".into();
    }
    let before = app.db.read().await.clone();
    done(&app, &Opened::New(Box::new(content(full())))).await;
    let mut wanted = full();
    wanted.teams_links = before.teams_links.clone();
    wanted.repair_stale_password_bindings();
    for state in [app.db.read().await.clone(), load_database(&app.config_dir).unwrap()] {
        let (is, wanted) = (serde_json::to_value(&state).unwrap(), serde_json::to_value(&wanted).unwrap());
        for (part, value) in wanted.as_object().unwrap() {
            assert_eq!(&is[part], value, "{part}: the memory, and what the next start reads");
        }
        assert_eq!(is.as_object().unwrap().len(), wanted.as_object().unwrap().len());
        assert_eq!(state.passwords["key-anna"].bound.len(), 1);
        assert_eq!(state.dion_room, "room-of-the-copy", "of the file, where the server has none");
        assert_eq!(state.restored.as_ref().map(|restored| restored.from), Some(1_766_000_000));
    }
    assert!(!app.config_dir.join(FILES).exists(), "nothing staged where the file brings no account");

    // and back, from the copy the panel kept by itself; then forward again from what that one kept
    let kept = load_copy(&app.config_dir, BEFORE).unwrap();
    assert_eq!(kept.store.passwords.keys().collect::<Vec<_>>(), ["key-here"]);
    done(&app, &Opened::New(Box::new(kept))).await;
    let back = app.db.read().await.clone();
    let here = PasswordEntry { ip: back.passwords["key-here"].ip.clone(), ..before.passwords["key-here"].clone() };
    assert_eq!(json(&back.passwords["key-here"]), json(&here), "as it was, with the address a start gives it");
    assert_eq!((&back.main_password, back.passwords.len(), &back.teams_links), (&before.main_password, 1, &before.teams_links));
    assert!(load_copy(&app.config_dir, BEFORE).unwrap().store.passwords.contains_key("key-anna"));
    gone(app);
}

#[tokio::test]
async fn a_restore_that_cannot_be_written_or_was_not_looked_at_changes_nothing() {
    let app = router_app("");
    app.db.write().await.passwords.insert("key-here".into(), key("Здешний"));
    let before = json(&*app.db.read().await);
    // the server against its own copy: nothing to do, though the owner's link was never asked for and has no id yet
    let mine = opened(&pack(content_now(&app).await.unwrap(), None).unwrap(), None);
    assert!(list_of(&app, &Opened::New(Box::new(mine))).await.changes.nothing());
    // a stale list: the new one comes back
    let file = Opened::New(Box::new(with_accounts(full())));
    match apply(&app, &file, "another list").await.unwrap() {
        Applied::Changed(list, _) => {
            assert_eq!(list.gone, ["Здешний"]);
            assert!(list.settings.contains(&"Запасной путь через DNS: выкл.".to_owned()), "{:?}", list.settings);
        }
        Applied::Done { .. } => panic!("restored unseen"),
    }
    assert!(!app.config_dir.join(copy_file(BEFORE)).exists() && !app.config_dir.join(FILES).exists());

    // the store cannot be written: the memory is as it was, and so are the kept copy and the staged files
    save_copy(&app.config_dir, BEFORE, &content(full())).unwrap();
    let kept = std::fs::read(app.config_dir.join(copy_file(BEFORE))).unwrap();
    std::fs::create_dir(app.config_dir.join("csqtt.db")).unwrap();
    let seen = list_of(&app, &file).await.changes.seen();
    assert!(apply(&app, &file, &seen).await.is_err());
    assert_eq!(json(&*app.db.read().await), before);
    assert!(app.db.read().await.restored.is_none() && !app.config_dir.join(FILES).exists());
    assert_eq!(std::fs::read(app.config_dir.join(copy_file(BEFORE))).unwrap(), kept, "«Вернуть как было» still leads where it did");
    gone(app);
}

/// What a copy lacks or has outlived: the server keeps a main password, a message past its day is no change and does not come.
#[tokio::test]
async fn a_copy_leaves_no_server_without_a_main_password_and_brings_no_ended_message() {
    let app = router_app("");
    let mut store = Database { main_password: String::new(), words_since: 77, ..app.db.read().await.clone() };
    store.notices.insert("n9".into(), Notice { id: "n9".into(), rev: 1, text: "Вчера".into(), expires_at: now() - 5, ..Default::default() });
    let plan = list_of(&app, &Opened::New(Box::new(content(store)))).await;
    assert!(plan.changes.nothing(), "{:?}", plan.changes);
    assert_eq!((plan.next.main_password.as_str(), plan.next.notices.len(), plan.next.words_since), ("owner-main-password", 0, 0));
    gone(app);
}

/// Card p3-panel-controls-2: an export of 2.6.1 knows neither a rule for everyone nor «Без маршрутизации приложений»: what is here stays,
/// but not a rule that does not come back.
#[test]
fn an_export_without_a_rule_for_everyone_keeps_the_one_here_while_it_is_there() {
    let none = || model::NO_ROUTING_RULE.to_owned();
    let mut here = full();
    here.passwords.get_mut("key-boris").unwrap().routing_rule_id = none();
    here.groups.get_mut("g9").unwrap().routing_rule_id = none();
    let mut file = crate::web_panel::export_of(&none_has_its_own(), 1);
    file.clients.iter_mut().for_each(|client| client.routing_rule_id.clear());
    file.groups.values_mut().for_each(|group| group.routing_rule_id.clear());
    let of = |next: &Database| {
        [&next.default_routing_rule_id, &next.passwords["key-anna"].routing_rule_id, &next.passwords["key-boris"].routing_rule_id, &next.groups["g9"].routing_rule_id].map(String::clone)
    };
    // a file of this version says it all itself
    assert_eq!(of(&old_next(&here, &file, false).0), ["", "", "", ""]);
    file.default_routing_rule_id = None;
    assert_eq!(of(&old_next(&here, &file, false).0), ["r9".to_owned(), String::new(), none(), none()]);
    file.routing_rules.clear();
    assert_eq!(of(&old_next(&here, &file, false).0), [String::new(), String::new(), none(), none()]);
}

#[test]
fn a_full_disk_is_said_in_the_owners_words() {
    for text in ["No space left on device (os error 28)", "database or disk is full"] {
        assert_eq!(said(&anyhow::anyhow!("{text}").context("запись")), "на диске сервера нет места");
    }
    assert_eq!(said(&anyhow::anyhow!("другое").context("запись")), "запись: другое");
}

/// A page that is closed, or a link that is cut, after the button: the restore ends whole and the server restarts all the same.
#[tokio::test]
async fn a_restore_whose_page_went_away_goes_on_to_its_end() {
    static RESTARTS: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
    let app = router_app("");
    app.db.write().await.passwords.insert("key-here".into(), key("Здешний"));
    let file = || Opened::New(Box::new(content(full())));
    let seen = list_of(&app, &file()).await.changes.seen();
    let one = IMPORTING.lock().await;
    let request = to_the_end(app.clone(), file(), seen, one, |_| RESTARTS.fetch_add(1, Ordering::AcqRel) == 0);
    assert!(tokio::time::timeout(Duration::ZERO, request).await.is_err(), "the request is gone before the restore is done");
    for _ in 0..6000 {
        if RESTARTS.load(Ordering::Acquire) == 1 {
            break;
        }
        tokio::time::sleep(Duration::from_millis(10)).await;
    }
    assert_eq!(RESTARTS.load(Ordering::Acquire), 1);
    assert!(app.restart_pending.load(Ordering::Acquire), "until the restart");
    assert!(load_database(&app.config_dir).unwrap().passwords.contains_key("key-anna"));

    // while a restart is on its way nothing is restored; one that could not be asked for frees the way again
    let answer = async |seen: &str| {
        let one = IMPORTING.lock().await;
        to_the_end(app.clone(), file(), seen.to_owned(), one, |_| false).await.status()
    };
    let seen = list_of(&app, &file()).await.changes.seen();
    let written = app.db.read().await.restored.clone();
    assert_eq!(answer(&seen).await, StatusCode::CONFLICT);
    assert_eq!(app.db.read().await.restored, written);
    app.restart_pending.store(false, Ordering::Release);
    assert_eq!(answer(&seen).await, StatusCode::OK);
    assert!(!app.restart_pending.load(Ordering::Acquire));
    gone(app);
}

/// The new server has another port: whatever it gives out after a restore must lead to it.
#[tokio::test]
async fn the_links_after_a_restore_name_this_servers_port() {
    let store = || {
        let mut store = full();
        for (name, port) in [("key-anna", 41000), ("key-boris", 41000), ("key-own", 50123)] {
            let entry = PasswordEntry { dtls_port: port, ports: format!("{port},0,9000"), ..key(name) };
            store.passwords.insert(name.into(), entry);
        }
        store
    };
    let mut file = content(store());
    file.server.port = 41000;
    let old = export_of(&store(), 1_760_000_000);
    let ports = async |app: &Arc<App>| {
        let (_, body) = ask(app, "GET", "/api/links", true, Vec::new()).await;
        let links = String::from_utf8(body).unwrap();
        assert!(!links.contains("41000"), "{links}");
        let db = app.db.read().await;
        ["key-anna", "key-own"].map(|name| (db.passwords[name].dtls_port, db.passwords[name].ports.clone()))
    };
    let wanted = [(46000, "46000,0,9000".to_owned()), (50123, "50123,0,9000".to_owned())];
    for file in [Opened::New(Box::new(file.clone())), Opened::Old(Box::new(old))] {
        let app = router_app("");
        let list = list_of(&app, &file).await.changes;
        assert!(list.notes.iter().any(|note| note.title == "У этого сервера другой порт" && note.text.starts_with("В копии 41000, здесь 46000.")), "{:?}", list.notes);
        done(&app, &file).await;
        assert_eq!(ports(&app).await, wanted);
        gone(app);
    }
    // added to those here, the same; the rule for everyone stays this server's, with the settings taken too
    let app = router_app("");
    app.db.write().await.default_routing_rule_id = "here".to_owned();
    for rule in ["", "r9"] {
        file.store.default_routing_rule_id = rule.to_owned();
        let head = serde_json::json!({ "clients": true, "settings": true });
        assert_eq!(ask(&app, "POST", "/api/restore/add", true, sent(head, &pack(file.clone(), None).unwrap())).await.0, StatusCode::OK);
        assert_eq!(app.db.read().await.default_routing_rule_id, "here");
    }
    assert_eq!(ports(&app).await, wanted);
    gone(app);
}

#[tokio::test]
async fn the_accounts_and_the_certificate_take_their_place_at_the_start_or_not_at_all() {
    let app = router_app("");
    let dir = app.config_dir.clone();
    let put = |(cert, key): &(String, String)| {
        std::fs::write(dir.join("web_cert.pem"), cert).unwrap();
        std::fs::write(dir.join("web_key.pem"), key).unwrap();
    };
    let (mine, theirs) = (pair("here"), pair("there"));
    assert!(self_signed(&mine.0) && !self_signed("") && !self_signed("-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----"));
    put(&mine);
    let mut file = with_accounts(full());
    file.secrets.as_mut().unwrap().cert = Some(theirs.clone());
    done(&app, &Opened::New(Box::new(file.clone()))).await;
    // staged beside the store and sealed; the present ones are untouched until the start
    let staged = std::fs::read_to_string(dir.join(FILES)).unwrap();
    assert!(!staged.contains("remixsid") && !dir.join(crate::vk_server::SEALED_FILE).exists());
    assert_eq!(own_certificate(&dir).unwrap(), mine);
    let restored = load_database(&dir).unwrap().restored;
    finish_restore(&dir, restored.as_ref());
    let now = read_secrets(&dir);
    assert_eq!((&now.vk, &now.dion, &now.cert), (&file.secrets.as_ref().unwrap().vk, &file.secrets.as_ref().unwrap().dion, &Some(theirs.clone())));
    assert!(!dir.join(FILES).exists());

    // an account here is the newer one and stays; at another address the certificate stays too; so does one from an authority
    let mut other = file.clone();
    other.secrets.as_mut().unwrap().vk = Some(serde_json::json!({ "cookies": "older" }));
    other.secrets.as_mut().unwrap().cert = Some(mine.clone());
    let bring = async |same| files_to_bring(&dir, other.secrets.as_ref().unwrap(), same).await;
    assert_eq!(bring(true).await, Secrets { cert: Some(mine.clone()), ..Default::default() });
    assert_eq!(bring(false).await, Secrets::default());
    // a pair that does not belong together would keep the panel from starting
    let broken = Secrets { cert: Some((mine.0.clone(), theirs.1.clone())), ..Default::default() };
    assert_eq!(files_to_bring(&dir, &broken, true).await, Secrets::default());
    let authority = rcgen::KeyPair::generate().unwrap();
    let mut issuer = rcgen::CertificateParams::new(Vec::new()).unwrap();
    issuer.distinguished_name.push(rcgen::DnType::CommonName, "An authority");
    let issuer = issuer.self_signed(&authority).unwrap();
    let own = rcgen::KeyPair::generate().unwrap();
    let issued = rcgen::CertificateParams::new(vec!["vpn.example.org".to_owned()]).unwrap().signed_by(&own, &issuer, &authority).unwrap();
    put(&(issued.pem(), own.serialize_pem()));
    assert!(own_certificate(&dir).is_none(), "neither copied nor replaced");
    assert_eq!(bring(true).await, Secrets::default());

    // a copy that differs by an account alone is something to restore, and says so
    put(&mine);
    let mut same = content(app.db.read().await.clone());
    scrub(&mut same.store);
    same.secrets = Some(Secrets { vk: Some(serde_json::json!({ "cookies": "removed" })), cert: Some(theirs.clone()), ..Default::default() });
    std::fs::remove_file(dir.join(crate::vk_server::SEALED_FILE)).unwrap();
    let list = list_of(&app, &Opened::New(Box::new(same.clone()))).await.changes;
    assert_eq!(list.settings, ["Вход VK: вернётся", "Сертификат панели: станет как в копии"]);
    assert!(!list.nothing());
    // the certificate the copy's server had is not in a file without a password, and the one here is another
    same.secrets = None;
    for (cert, said) in [(hex_sha256(theirs.0.as_bytes()), true), (hex_sha256(mine.0.as_bytes()), false), (CERT_ISSUED.to_owned(), true), (String::new(), false)] {
        same.server.cert = cert;
        let file = Opened::New(Box::new(same.clone()));
        assert_eq!(to_bring(&place(&app, ""), &file).await.other_cert, said, "{}", same.server.cert);
        // the app takes one of an authority whatever the copy's server had
        put(&(issued.pem(), own.serialize_pem()));
        assert!(!to_bring(&place(&app, ""), &file).await.other_cert, "{}", same.server.cert);
        put(&mine);
    }

    // an account that came before the staged one was in place is the newer one
    let store = Store::new(dir.clone());
    let newer = serde_json::json!({ "cookies": "newer" });
    store.save_sealed(crate::vk_server::SEALED_FILE, crate::vk_server::VK_AAD, &serde_json::to_vec(&newer).unwrap()).unwrap();
    let files = PendingFiles { id: "one".into(), secrets: Secrets { vk: Some(serde_json::json!({ "cookies": "older" })), ..Default::default() } };
    save_private(&dir, FILES, FILES_AAD, &serde_json::to_vec(&files).unwrap()).unwrap();
    finish_restore(&dir, Some(&Restored { id: "one".into(), ..Default::default() }));
    assert_eq!(read_secrets(&dir).vk, Some(newer));
    assert!(!dir.join(FILES).exists());

    // what could not be written is tried again at the next start
    let files = PendingFiles { id: "one".into(), secrets: Secrets { cert: Some(theirs.clone()), ..Default::default() } };
    save_private(&dir, FILES, FILES_AAD, &serde_json::to_vec(&files).unwrap()).unwrap();
    std::fs::create_dir(dir.join("web_key.pem.new")).unwrap();
    finish_restore(&dir, Some(&Restored { id: "one".into(), ..Default::default() }));
    assert!(dir.join(FILES).exists() && own_certificate(&dir).unwrap() == mine);
    std::fs::remove_dir(dir.join("web_key.pem.new")).unwrap();
    finish_restore(&dir, Some(&Restored { id: "one".into(), ..Default::default() }));
    assert!(!dir.join(FILES).exists() && own_certificate(&dir).unwrap() == theirs);

    // staged files of a restore the store does not know of go, and touch nothing
    put(&mine);
    for restored in [None, Some(Restored { id: "another".into(), ..Default::default() })] {
        let files = PendingFiles { id: "one".into(), secrets: Secrets { cert: Some(theirs.clone()), ..Default::default() } };
        save_private(&dir, FILES, FILES_AAD, &serde_json::to_vec(&files).unwrap()).unwrap();
        std::fs::write(dir.join(format!("{FILES}.tmp")), "half").unwrap();
        finish_restore(&dir, restored.as_ref());
        assert!(!dir.join(FILES).exists() && !dir.join(format!("{FILES}.tmp")).exists());
        assert_eq!(own_certificate(&dir).unwrap(), mine);
    }
    gone(app);
}

const OLD_FILE: &str = r#"{"version":1,"exported_at":1760000000,"main_password":"old-main","dns":"1.1.1.1,1.0.0.1","dns_provider":"cloudflare",
    "auto_restart_interval_hours":12,"vk_access_token":"vk1.a.token","vk_hashes":"h1",
    "groups":{"g9":{"id":"g9","name":"Друзья","vk_token":"vk1.a.group"}},"routing_rules":{},
    "clients":[{"password":"key-anna","name":"Анна","expires_at":0,"down_bytes":1,"up_bytes":2,"group_id":"g9","device_limit":3},
               {"password":"key-old","name":"Старый","expires_at":0,"down_bytes":1,"up_bytes":2,"device_limit":7}]}"#;

#[tokio::test]
async fn a_file_of_2_5_or_2_6_0_restores_what_it_has_and_names_what_it_has_not() {
    let app = router_app("");
    *app.db.write().await = full();
    let file = open(OLD_FILE.as_bytes(), None).unwrap_or_else(|refusal| panic!("{refusal:?}"));
    let plan_of = list_of(&app, &file).await;
    assert_eq!((plan_of.changes.gone.as_slice(), plan_of.changes.back.as_slice()), (&["Борис".to_owned()][..], &["Старый".to_owned()][..]));
    assert_eq!(plan_of.missing, ["звонки и провайдер", "название подключения", "подключений одновременно", "настройки клиентов", "«Только новые приложения»", "«Привязка к устройству»",
        "«Привязка к устройству» у групп и ключей", "запасной путь через DNS", "защита от сканеров", "локальный прокси", "сообщения", "логи", "настройки владельца", "входы VK и Dion", "сертификат панели"]);
    done(&app, &file).await;
    let now = load_database(&app.config_dir).unwrap();
    assert_eq!(now.passwords.keys().collect::<Vec<_>>(), ["key-anna", "key-old"]);
    assert_eq!((now.main_password.as_str(), now.dns_provider.as_str(), now.auto_restart_interval_hours()), ("old-main", "cloudflare", 12));
    // what it lacks stays: the bindings, the switches, the proxy, the messages; a 3 of version 1 is nobody's own number; no VK token
    assert_eq!((now.passwords["key-anna"].bound.len(), now.passwords["key-anna"].device_limit, now.passwords["key-old"].device_limit), (1, None, Some(7)));
    assert_eq!((now.passwords["key-anna"].bind_devices, now.passwords["key-old"].bind_devices, now.groups["g9"].bind_devices), (Some(true), None, Some(false)));
    assert!(now.strict_apps && now.ice_lock_off && now.net_dns_off && now.notices.len() == 1 && now.local_proxy.active_profile().is_some());
    assert!(now.routing_rules.is_empty() && now.vk_access_token.is_empty() && now.groups["g9"].vk_token.is_none());
    assert_eq!(now.passwords["key-anna"].sub_uuid, "sub-Анна", "a subscription link goes on working");

    // on a new server, which answers no older app, that is said; not where the file's clients are here already, nor once both are off
    let new = router_app("");
    let warned = async |app: &Arc<App>| list_of(app, &file).await.changes.notes.iter().any(|note| note.title == "Старые приложения сюда не подключатся");
    assert!(warned(&new).await && !warned(&app).await);
    (new.db.write().await.ice_lock_off, new.db.write().await.dtls_only_off) = (true, true);
    assert!(!warned(&new).await);
    gone(new);

    // a file that names somebody's own binding says it for everybody
    let mut told: serde_json::Value = serde_json::from_str(OLD_FILE).unwrap();
    told["clients"][0]["bind_devices"] = false.into();
    let file = open(told.to_string().as_bytes(), None).unwrap_or_else(|refusal| panic!("{refusal:?}"));
    let plan_of = list_of(&app, &file).await;
    assert!(!plan_of.missing.contains(&"«Привязка к устройству» у групп и ключей"));
    assert_eq!((plan_of.next.passwords["key-anna"].bind_devices, plan_of.next.groups["g9"].bind_devices), (Some(false), None));
    assert!(plan_of.next.passwords["key-anna"].bound.is_empty(), "off: its devices are forgotten");

    // the settings alone would remove every client: such a file can only be added
    let settings = r#"{"version":2,"exported_at":5,"dns":"9.9.9.9"}"#;
    let file = open(settings.as_bytes(), None).unwrap_or_else(|refusal| panic!("{refusal:?}"));
    assert_eq!(shown(&file, &Changes::default(), &[])["restore"], false);
    assert_eq!(refusal(r#"{"version":3,"exported_at":5}"#.as_bytes(), None), Refusal::Newer(String::new()));
    gone(app);
}

#[tokio::test]
async fn a_copy_carries_the_name_the_owner_gave_the_server() {
    let app = router_app("");
    *app.db.write().await = full();
    let plain = serde_json::to_value(content_now(&app).await.unwrap()).unwrap();
    assert!(plain["server"].get("title").is_none(), "a server without a name says nothing of it");
    let path = app.config_dir.join(TITLE_FILE);
    let name = "\"Дом\" $(id)";
    std::fs::write(&path, format!("{}\n", URL_SAFE_NO_PAD.encode(name))).unwrap();
    assert_eq!(content_now(&app).await.unwrap().server.title, name);
    let long = "a".repeat(401);
    for odd in ["Дом", "a b", "_w", long.as_str()] {
        std::fs::write(&path, odd).unwrap();
        assert_eq!(content_now(&app).await.unwrap().server.title, "", "{odd}");
    }
    gone(app);
}

#[tokio::test]
async fn the_server_keeps_a_copy_a_day_for_a_week_and_none_of_an_empty_store() {
    let app = router_app("");
    let today = now();
    assert!(!daily_copy(&app, today).await.unwrap(), "no clients: a store that came up empty pushes no good copy out");
    *app.db.write().await = full();
    assert!(daily_copy(&app, today).await.unwrap());
    assert!(!daily_copy(&app, today).await.unwrap(), "one a day");
    let kept = || kept_names().filter(|name| load_copy(&app.config_dir, name).is_some()).count();
    assert_eq!(kept(), 1);
    let name = format!("copy-{}", today.div_euclid(DAY).rem_euclid(7));
    let text = std::fs::read_to_string(app.config_dir.join(copy_file(&name))).unwrap();
    assert!(!text.contains("key-anna"));
    // a week on, the same name is written over: the file says when it was made
    let path = app.config_dir.join(copy_file(&name));
    std::fs::File::options().write(true).open(&path).unwrap().set_modified(std::time::SystemTime::now() - Duration::from_secs(7 * 86_400)).unwrap();
    app.db.write().await.passwords.remove("key-boris");
    assert!(daily_copy(&app, today).await.unwrap());
    assert_eq!(load_copy(&app.config_dir, &name).unwrap().store.passwords.len(), 1);
    for ahead in 1..10 {
        daily_copy(&app, today + ahead * DAY).await.unwrap();
    }
    assert_eq!(kept(), 7);
    for path in ["../csqtt.db", "copy-7", "", "vk-account"] {
        assert!(load_copy(&app.config_dir, path).is_none(), "{path}");
    }
    gone(app);
}

/// A request as the page sends it, and the answer.
async fn ask(app: &Arc<App>, method: &str, path: &str, login: bool, body: Vec<u8>) -> (StatusCode, Vec<u8>) {
    ask_as(app, method, path, login.then_some("owner-main-password"), body).await
}

async fn ask_as(app: &Arc<App>, method: &str, path: &str, login: Option<&str>, body: Vec<u8>) -> (StatusCode, Vec<u8>) {
    use tower_service::Service;
    let from = ConnectInfo(SocketAddr::from(([203, 0, 113, 9], 50_000)));
    let mut request = Request::builder().method(method).uri(path).header("content-type", "application/json").extension(from);
    if let Some(login) = login {
        request = request.header("x-api-key", login);
    }
    let response = crate::web_panel::web_router(app).call(request.body(Body::from(body)).unwrap()).await.unwrap();
    let status = response.status();
    assert_eq!(response.headers().contains_key(crate::web_panel::STEALTH_ABORT_HEADER), login.is_none(), "{path}: only for who is signed in");
    if login.is_some() && status.is_success() && (path.starts_with("/api/backup") || path.starts_with("/api/restore")) {
        assert_eq!(response.headers()[header::CACHE_CONTROL], "no-store", "{path}");
    }
    (status, axum::body::to_bytes(response.into_body(), usize::MAX).await.unwrap().to_vec())
}

fn sent(head: serde_json::Value, file: &[u8]) -> Vec<u8> {
    [head.to_string().as_bytes(), b"\n", file].concat()
}

#[tokio::test]
async fn the_panel_saves_checks_and_restores_and_asks_its_password_only_there() {
    let app = router_app("");
    let owner = app.db.read().await.main_password.clone();
    *app.db.write().await = Database { main_password: owner, ..full() };
    app.logging_active.store(true, Ordering::Relaxed);

    for (method, path) in [("GET", "/api/backup"), ("POST", "/api/backup"), ("POST", "/api/restore/check"), ("POST", "/api/restore/apply"), ("POST", "/api/restore/add")] {
        let (_, body) = ask(&app, method, path, false, b"{}".to_vec()).await;
        assert_eq!(String::from_utf8(body).unwrap(), "", "{path}");
    }
    let (status, _) = ask(&app, "POST", "/api/backup", true, br#"{"password":"short"}"#.to_vec()).await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    let (status, file) = ask(&app, "POST", "/api/backup", true, serde_json::json!({ "password": PASSWORD }).to_string().into_bytes()).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(json(&opened(&file, Some(PASSWORD)).store), json(&*app.db.read().await));

    app.db.write().await.passwords.insert("key-late".into(), key("Поздний"));
    let before = json(&*app.db.read().await);
    let said = |body: &[u8]| serde_json::from_slice::<serde_json::Value>(body).unwrap();
    let (status, body) = ask(&app, "POST", "/api/restore/check", true, sent(serde_json::json!({}), &file)).await;
    assert_eq!((status, said(&body)), (StatusCode::OK, serde_json::json!({ "locked": true })));
    let head = serde_json::json!({ "password": PASSWORD });
    let (status, body) = ask(&app, "POST", "/api/restore/check", true, sent(head.clone(), &file)).await;
    let list = said(&body);
    assert_eq!((status, &list["changes"]["gone"], &list["restore"]), (StatusCode::OK, &serde_json::json!(["Поздний"]), &true.into()));
    let (status, body) = ask(&app, "POST", "/api/restore/check", true, sent(serde_json::json!({ "password": "wrong-one" }), &file)).await;
    assert_eq!((status, String::from_utf8(body).unwrap()), (StatusCode::UNPROCESSABLE_ENTITY, "Пароль не подошёл. Ничего не изменилось.".to_owned()));
    assert_eq!(ask(&app, "POST", "/api/restore/check", true, vec![b'x'; BODY_LIMIT_BYTES + 1]).await.0, StatusCode::PAYLOAD_TOO_LARGE);

    // the panel's password is asked before a restore, and a guess is counted as at the sign-in
    let mut head = serde_json::json!({ "password": PASSWORD, "seen": list["seen"], "panel_password": "not-it" });
    for wanted in [StatusCode::FORBIDDEN, StatusCode::FORBIDDEN, StatusCode::FORBIDDEN, StatusCode::TOO_MANY_REQUESTS] {
        assert_eq!(ask(&app, "POST", "/api/restore/apply", true, sent(head.clone(), &file)).await.0, wanted);
    }
    app.login_limits.clear();
    // looked at before the server changed: the new list, and nothing done
    head["panel_password"] = "web-password".into();
    head["seen"] = "an older list".into();
    let (status, body) = ask(&app, "POST", "/api/restore/apply", true, sent(head.clone(), &file)).await;
    assert_eq!((status, &said(&body)["changes"]["gone"]), (StatusCode::CONFLICT, &serde_json::json!(["Поздний"])));
    assert!(!app.restart_pending.load(Ordering::Acquire));
    assert_eq!(json(&*app.db.read().await), before);

    // «Добавить»: today's merge, from the new kind of file too
    app.db.write().await.passwords.remove("key-boris");
    let head = serde_json::json!({ "password": PASSWORD, "clients": true, "settings": false });
    let (status, body) = ask(&app, "POST", "/api/restore/add", true, sent(head, &file)).await;
    assert_eq!((status, &said(&body)["added_clients"]), (StatusCode::OK, &1.into()));
    assert!(app.db.read().await.passwords.contains_key("key-late") && app.db.read().await.passwords.contains_key("key-boris"));

    // a copy kept here is given out as a file like any other, without its accounts when it has no password
    let mut kept = with_accounts(full());
    kept.made_at = 77;
    save_copy(&app.config_dir, "copy-3", &kept).unwrap();
    let (_, body) = ask(&app, "GET", "/api/backup", true, Vec::new()).await;
    let info = said(&body);
    assert_eq!((&info["kept"][0]["name"], &info["kept"][0]["vk"], &info["now"]["clients"], &info["now"]["host_is_ip"]), (&"copy-3".into(), &true.into(), &3.into(), &true.into()));
    let (_, file) = ask(&app, "POST", "/api/backup", true, br#"{"kept":"copy-3"}"#.to_vec()).await;
    assert!(opened(&file, None).secrets.is_none() && !String::from_utf8_lossy(&file).contains("remixsid"));
    assert_eq!(ask(&app, "POST", "/api/backup", true, br#"{"kept":"../csqtt"}"#.to_vec()).await.0, StatusCode::NOT_FOUND);

    // the main password, which the owner's phones have, opens the API but takes no account and no key of the certificate out of it
    let body = serde_json::json!({ "kept": "copy-3", "password": PASSWORD }).to_string().into_bytes();
    app.web_sessions.insert(hash_token("a-session"), now() + 60);
    for (login, wanted) in [("owner-main-password", false), ("web-password", true), ("a-session", true)] {
        let (_, file) = ask_as(&app, "POST", "/api/backup", Some(login), body.clone()).await;
        let copy = opened(&file, Some(PASSWORD));
        assert_eq!((copy.secrets.is_some(), copy.left_out.len()), (wanted, if wanted { 0 } else { 2 }), "{login}");
    }
    // a locked file without its password: only the check answers with a question
    let file = pack(content(full()), Some(PASSWORD)).unwrap();
    for path in ["/api/restore/apply", "/api/restore/add"] {
        let (status, body) = ask(&app, "POST", path, true, sent(serde_json::json!({ "clients": true }), &file)).await;
        assert_eq!((status, String::from_utf8(body).unwrap()), (StatusCode::UNPROCESSABLE_ENTITY, "Копия с паролем: введите его. Ничего не изменилось.".to_owned()), "{path}");
    }

    // nothing of a file or a password in the log
    let log = lock_unpoison(&app.logs).iter().cloned().collect::<String>();
    for secret in [PASSWORD, "key-anna", "web-password", "remixsid"] {
        assert!(!log.contains(secret), "{secret}");
    }
    gone(app);
}

/// The app's install of a new server from a copy (`--restore-in`): the store of the first start, by the panel's own rules.
#[tokio::test]
async fn a_new_server_starts_with_everybody_of_the_copy() {
    let dir = std::env::temp_dir().join(format!("csqtt-restore-in-{}", random_token(8)));
    let theirs = pair("203.0.113.7");
    let mut file = with_accounts(full());
    file.secrets.as_mut().unwrap().cert = Some(theirs.clone());
    file.server.cert = hex_sha256(theirs.0.as_bytes());
    let put = |bytes: &[u8]| {
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join(RESTORE_IN), bytes).unwrap();
        std::fs::write(dir.join(RESTORE_KEY), format!("{PASSWORD}\n")).unwrap();
    };
    let sealed = pack(file.clone(), Some(PASSWORD)).unwrap();

    // the same address and ports: everybody, and nothing to say but the proxy
    put(&sealed);
    let said = restore_in(&dir, "203.0.113.7", "", "", 46000, 46002).await.unwrap();
    let lines: Vec<&str> = said.lines().collect();
    assert_eq!(lines.len(), 3, "{said}");
    assert!(lines[0].starts_with("CSQTT_NOTE|В копии включён прокси «Дом»|Пока 127.0.0.1:1080"), "{said}");
    assert_eq!(&lines[1..], ["CSQTT_RESTORED|clients=2|main_password=1", "CSQTT_END|2"]);
    let store = load_database(&dir).unwrap();
    assert_eq!((store.main_password.as_str(), store.passwords.len(), store.passwords["key-anna"].dtls_port), ("main-of-the-copy", 2, 46000));
    let restored = store.restored.clone().unwrap();
    assert_eq!(restored.from, file.made_at);
    // the first start puts the accounts and the certificate in place, the key of the old panel with it
    assert!(own_certificate(&dir).is_none());
    finish_restore(&dir, Some(&restored));
    let placed = read_secrets(&dir);
    assert!(placed.vk.is_some() && placed.dion.is_some());
    assert_eq!(placed.cert, Some(theirs));
    // never over a server that has clients
    let before = json(&load_database(&dir).unwrap());
    assert!(restore_in(&dir, "203.0.113.7", "", "", 46000, 46002).await.unwrap_err().to_string().contains("уже есть сервер"));
    assert_eq!(json(&load_database(&dir).unwrap()), before);

    // another port: the clients of the old one take the new one, and it is said
    put(&sealed);
    let said = restore_in(&dir, "203.0.113.7", "", "", 47000, 47002).await.unwrap();
    assert!(said.contains("CSQTT_NOTE|У этого сервера другой порт|В копии 46000, здесь 47000."), "{said}");
    let anna = load_database(&dir).unwrap().passwords.remove("key-anna").unwrap();
    assert_eq!((anna.dtls_port, anna.ports.as_str()), (47000, "47000,0,9000"));

    // the same server, dialled by a domain now: its links lead here still
    put(&sealed);
    // (or the panel alone is: its certificate is that name's)
    for (host, panel) in [("vpn.example.net", "vpn.example.net"), ("203.0.113.7", "panel.example.net")] {
        let said = restore_in(&dir, host, "203.0.113.7", panel, 46000, 46002).await.unwrap();
        assert!(!said.contains("другой адрес") && !said.contains("Сертификат"), "{said}");
        assert!(said.contains(&format!("CSQTT_NOTE|Подписки могут не обновляться|Адрес панели здесь другой: {panel}.")), "{said}");
        put(&sealed);
    }
    let said = restore_in(&dir, "203.0.113.7", "203.0.113.7", "", 46000, 46002).await.unwrap();
    assert!(!said.contains("другой адрес") && !said.contains("Сертификат") && !said.contains("Подписки"), "{said}");
    put(&sealed);
    let said = restore_in(&dir, "198.51.100.20", "198.51.100.20", "", 46000, 46002).await.unwrap();
    assert!(said.contains("CSQTT_NOTE|У этого сервера другой адрес|") && said.contains("в разделе «Клиенты» веб-панели сервера"), "{said}");

    // an export of a server that gave the calls itself: that stays, and that there is no sign-in is said, as is what else is not there
    let old = serde_json::json!({ "version": 2, "exported_at": 1_766_000_000, "dns": "", "main_password": "old-main", "vk_calls": "server",
        "clients": [{ "password": "old-key", "name": "Вера", "expires_at": 0, "down_bytes": 0, "up_bytes": 0, "dtls_port": 46000 }] });
    put(&seal_text(&old.to_string(), PASSWORD));
    let said = restore_in(&dir, "198.51.100.20", "", "", 46000, 46002).await.unwrap();
    assert!(said.contains("CSQTT_NOTE|Входа VK в копии нет|Такая копия его не хранит.") && said.contains("CSQTT_NOTE|В старой копии есть не всё|"), "{said}");
    assert_eq!(load_database(&dir).unwrap().vk_calls(), "server");

    // an export of 2.6.0 comes sealed the same way; one without a main password leaves it to the install
    for (main, set) in [("old-main", "main_password=1"), ("", "main_password=0")] {
        let old = serde_json::json!({ "version": 2, "exported_at": 1_766_000_000, "dns": "", "main_password": main,
            "clients": [{ "password": "old-key", "name": "Вера", "expires_at": 0, "down_bytes": 0, "up_bytes": 0, "dtls_port": 46000 }] });
        put(&seal_text(&old.to_string(), PASSWORD));
        let said = restore_in(&dir, "198.51.100.20", "", "", 46000, 46002).await.unwrap();
        assert!(said.contains("CSQTT_NOTE|Старые приложения сюда не подключатся|") && said.contains(set), "{said}");
        let store = load_database(&dir).unwrap();
        assert_eq!(store.passwords["old-key"].name, "Вера");
        assert!(if main.is_empty() { !store.main_password.is_empty() } else { store.main_password == main });
    }

    // what cannot be read leaves no store
    let mut cut = sealed.clone();
    cut.truncate(sealed.len() / 2);
    for (bytes, words) in [(cut, "повреждён"), (pack(file.clone(), Some("another password")).unwrap(), "Пароль не подошёл")] {
        put(&bytes);
        assert!(restore_in(&dir, "203.0.113.7", "", "", 46000, 46002).await.unwrap_err().to_string().contains(words));
        assert!(!model::holds_store(&dir));
    }
    let _ = std::fs::remove_dir_all(&dir);
}

/// What the app does for the way to a new server: the text of the copy, whichever kind it is, under a one-time password.
fn seal_text(plain: &str, password: &str) -> Vec<u8> {
    use aws_lc_rs::aead::{Aad, Nonce};
    let (salt, nonce) = ([7u8; 16], [8u8; 12]);
    let mut sealed = plain.as_bytes().to_vec();
    file_key(password, &salt, 1).unwrap().seal_in_place_append_tag(Nonce::assume_unique_for_key(nonce), Aad::from(FILE_AAD), &mut sealed).unwrap();
    let data = STANDARD.encode(sealed);
    let locked = Some(Locked { iter: 1, salt: STANDARD.encode(salt), nonce: STANDARD.encode(nonce) });
    serde_json::to_vec(&Envelope { product: PRODUCT.into(), backup: FORMAT, made_by: String::new(), locked, sha256: hex_sha256(data.as_bytes()), data }).unwrap()
}
