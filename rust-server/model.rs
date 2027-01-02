use anyhow::{Context, Result, bail};
use base64::Engine;
use hkdf::Hkdf;
use rand::{RngCore, rngs::OsRng};
use rusqlite::Connection;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{
    collections::{BTreeMap, BTreeSet, VecDeque},
    fs,
    path::{Path, PathBuf},
    sync::{Arc, Condvar, LazyLock, Mutex},
    time::{SystemTime, UNIX_EPOCH},
};
use subtle::ConstantTimeEq;

pub const PASSWORD_LEN: usize = 16;
pub const PASS_CHARS: &[u8] = b"0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
pub const DEFAULT_AUTO_RESTART_INTERVAL_HOURS: u8 = 0;
static DATABASE_SAVE_LOCK: LazyLock<Mutex<()>> = LazyLock::new(|| Mutex::new(()));

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct ClientGroup {
    pub id: String,
    pub name: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub routing_rule_id: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub admin_uuid: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub sub_uuid: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub workers: Option<u32>,
    /// Card p3-limits-server: «Подключений одновременно» of the group's keys that set none of their own; none: the server's
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub device_limit: Option<u32>,
    /// Card p3-bind-per-key: «Привязка к устройству» of the group's keys that set none of their own; none: the server's
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub bind_devices: Option<bool>,
    /// Read from older stores and exports only, and dropped at load (M-169); never written out again.
    #[serde(default, skip_serializing)]
    pub vk_token: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub vk_hashes: Option<String>,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct RoutingRule {
    pub id: String,
    pub name: String,
    pub is_whitelist: bool,
    pub packages: Vec<String>,
    pub template_domains: bool,
    pub direct_domains: Vec<String>,
    pub domains_is_whitelist: bool,
    pub ip_is_whitelist: bool,
    pub ips: Vec<String>,
    /// Card p3-controls-server: in force whatever the user chose (an app that said `o1` holds to it). Out of the JSON while false,
    /// so an existing rule keeps its `swgpanel_rule_id` and its line in an export
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub forced: bool,
    /// Card p3-panel-controls-2: «Готовый список приложений РФ» goes with `packages` ([template_apps]); only with «Всё, кроме списка». An
    /// app is sent the names, never this word. Out of the JSON while false, as `forced`
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub template_apps: bool,
}

pub const TEMPLATE_APPS_TXT: &str = include_str!("../app/src/main/res/raw/app_presets_direct.txt");

/// The ready list of Russian apps, the one the app's own screen offers.
pub fn template_apps() -> impl Iterator<Item = &'static str> {
    TEMPLATE_APPS_TXT.lines().map(str::trim).filter(|line| !line.is_empty() && !line.starts_with('#'))
}

/// «Без маршрутизации приложений» in the `routing_rule_id` of a key or a group (card p3-panel-controls-2). No rule has this id: the
/// panel makes them `rule_…`, swg-panel `swg…`.
pub const NO_ROUTING_RULE: &str = "none";

/// The most entries one list of a rule may carry: the client refuses a longer one, and with it the whole rule
/// (ServerRoutingRule.kt `parseServerRoutingRule`).
pub const ROUTING_LIST_MAX: usize = 4096;

/// The client's test of an app package name, ported (ServerRoutingRule.kt `isRoutingPackageName`): one bad name makes
/// it refuse the whole rule and stop the tunnel (M-56).
pub fn is_routing_package_name(value: &str) -> bool {
    (1..=255).contains(&value.len())
        && value.split('.').all(|part| {
            part.chars().next().is_some_and(|c| c.is_ascii_alphabetic() || c == '_')
                && part.chars().all(|c| c.is_ascii_alphanumeric() || c == '_')
        })
}

/// Trims every entry and drops blanks and repeats, keeping the order, as the client reads a list.
fn tidy_routing_list(list: &mut Vec<String>) {
    let mut seen = std::collections::HashSet::new();
    list.retain_mut(|entry| {
        let trimmed = entry.trim();
        if trimmed.len() != entry.len() {
            *entry = trimmed.to_owned();
        }
        !entry.is_empty() && seen.insert(entry.clone())
    });
}

/// What `cleaned_for_client` did to a stored rule.
#[derive(Debug, PartialEq, Eq)]
pub enum RuleCleaning {
    /// sent as stored (blanks and repeats aside, which the client drops itself)
    None,
    /// this many entries the client would refuse were left out
    Dropped(usize),
    /// an apps whitelist with no valid name: sent as stored, so the client refuses it rather than widen it to every app
    WhitelistAllInvalid,
}

impl RoutingRule {
    fn tidy(&mut self) {
        tidy_routing_list(&mut self.packages);
        tidy_routing_list(&mut self.direct_domains);
        tidy_routing_list(&mut self.ips);
    }

    fn entries(&self) -> usize {
        self.packages.len() + self.direct_domains.len() + self.ips.len()
    }

    /// M-56 / D23 at save: the lists tidied as the client tidies them, then refused, naming the entry, where the
    /// client would refuse the rule.
    pub fn check_for_save(&mut self) -> Result<(), String> {
        self.tidy();
        self.template_apps &= !self.is_whitelist;
        if let Some(bad) = self.packages.iter().find(|name| !is_routing_package_name(name)) {
            return Err(format!("Недопустимое имя пакета приложения: «{bad}»"));
        }
        for (list, what) in [(&self.packages, "приложений"), (&self.direct_domains, "доменов"), (&self.ips, "адресов")] {
            if list.len() > ROUTING_LIST_MAX {
                return Err(format!("В списке {what} {} записей; не больше {ROUTING_LIST_MAX}", list.len()));
            }
        }
        if self.template_apps && self.packages.len() + template_apps().count() > ROUTING_LIST_MAX {
            return Err(format!("Вместе с готовым списком приложений больше {ROUTING_LIST_MAX}; сократите свой список или выключите готовый"));
        }
        // card p3-controls-server: «everything through the VPN, no exceptions» is not offered as a forced rule
        if self.forced && self.entries() == 0 && !self.template_domains && !self.template_apps {
            return Err("Обязательное правило пустое: добавьте приложения, домены или адреса".to_owned());
        }
        Ok(())
    }

    /// M-56 at send: a rule stored before 2.6.0, imported, or set by swg-panel's --desired may still hold what the
    /// client refuses. It goes out without those entries, so a 2.5 client does not stop on it. Returns the rule to
    /// send and what was done to it.
    ///
    /// One exception: an apps whitelist whose every name is invalid is sent as stored. The client reads an EMPTY
    /// whitelist as "the rule covers every app" (TunVpnService), so dropping the names would send every app through the
    /// VPN where the owner meant a few; the client refuses the rule instead and stops, as 2.5.3 did.
    pub fn cleaned_for_client(&self) -> (RoutingRule, RuleCleaning) {
        let mut rule = self.clone();
        rule.tidy();
        let tidy = rule.entries();
        let named_apps = !rule.packages.is_empty();
        let mut packages = std::mem::take(&mut rule.packages);
        let stored_packages = packages.clone();
        packages.retain(|name| is_routing_package_name(name));
        let kept_invalid = rule.is_whitelist && named_apps && packages.is_empty();
        rule.packages = if kept_invalid { stored_packages } else { packages };
        for list in [&mut rule.packages, &mut rule.direct_domains, &mut rule.ips] {
            list.truncate(ROUTING_LIST_MAX);
        }
        let dropped = tidy - rule.entries();
        let cleaning = if kept_invalid {
            RuleCleaning::WhitelistAllInvalid
        } else if dropped > 0 {
            RuleCleaning::Dropped(dropped)
        } else {
            RuleCleaning::None
        };
        if rule.template_apps && !rule.is_whitelist {
            let own: std::collections::HashSet<String> = rule.packages.iter().cloned().collect();
            rule.packages.extend(template_apps().filter(|name| !own.contains(*name)).map(str::to_owned));
            rule.packages.truncate(ROUTING_LIST_MAX);
        }
        (rule, cleaning)
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(default)]
pub struct PasswordEntry {
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub ip: String,
    pub expires_at: i64,
    pub down_bytes: i64,
    pub up_bytes: i64,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub vk_hash: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub ports: String,
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub is_deactivated: bool,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub name: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub vk_hashes: String,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub vk_token_enabled: bool,
    pub dtls_port: u16,
    pub wg_port: u16,
    pub local_port: u16,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub group_id: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub routing_rule_id: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub sub_uuid: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub workers: Option<u32>,
    /// B6b: how many of the password's devices may be connected at once (1–100), its own number; none: its group's, else the
    /// server's (`Database::device_limit_of`). Under `--desired` always written, 1 where desired.json names none
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub device_limit: Option<u32>,
    /// Card p3-bind-per-key: the key's own «Привязка к устройству»; none: its group's, else the server's (`Database::binds`).
    /// Under `--desired` what desired.json names on the key
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub bind_devices: Option<bool>,
    /// Card p3-limits-server: the key's further tunnel addresses, beside `ip` — one more the first time two of its devices are
    /// on at once, kept across restarts (`settle_extra_ips` and `give_back_idle_extra_ips` give them back). The column is
    /// comma-separated; swg-noded reads it beside `ip`
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub extra_ips: Vec<String>,
    /// Card p3-ice-in-channel (plan §3b.2): the last time (Unix s) a DTLS session of the key was made by a client that
    /// sends no ICE checks (no `i1` in its GETCONF) — a key the lock would cut; written at most once an hour
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub old_app_at: Option<i64>,
    /// Card p3-ice-in-channel: the last time (Unix s) a valid opening check of the key came with a stale minute — a phone
    /// whose clock is more than 10 minutes off, which the lock refuses; written at most once an hour
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub clock_off_at: Option<i64>,
    /// Card p3-server-panel-fixes: the last time (Unix s) a WRAP-SRTP GETCONF of the key came — a session made, or refused
    /// by «Без WRAP» — the key that switch cuts; written at most once an hour
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub wrap_at: Option<i64>,
    /// Card p3-controls-server: the last time (Unix s) a client of the key came without the word `o1`, and without a device id —
    /// the keys «only apps that follow the restrictions» and «bind to device» would cut; each written at most once an hour
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub no_word_at: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub no_id_at: Option<i64>,
    /// Card p3-controls-server: the devices that hold the key's places while it is bound (table `bound_devices`)
    #[serde(default, skip_serializing_if = "Vec::is_empty", with = "crate::owner_controls::bound_json")]
    pub bound: Vec<crate::owner_controls::BoundDevice>,
}

/// B6b: the server's connections number until its owner sets one (the operator, 2026-11-23: a new peer starts at 3).
pub const DEFAULT_DEVICE_LIMIT: u32 = 3;
/// B6b: the range an owner may set.
pub const DEVICE_LIMIT_RANGE: std::ops::RangeInclusive<u32> = 1..=100;

/// The limit under `--desired` where desired.json names none: only an older panel or node leaves it out, and today's one
/// device per password is what it expects.
pub const DESIRED_DEVICE_LIMIT: u32 = 1;

/// Card p3-limits-server: the pool addresses kept free ahead of need, so that a phone does not meet a pool that idle further
/// addresses fill: its app stops on NOCONF.
pub const FREE_ADDRESSES_KEPT: usize = 8;
/// How long no device has used a further address before it may go back to the pool.
pub const EXTRA_ADDRESS_IDLE_SECS: i64 = 3_600;
/// The same for one not used since the server's start: a phone that was on has connected again by then.
pub const EXTRA_ADDRESS_IDLE_AFTER_START_SECS: i64 = 600;
/// How long a further address given back is nobody's: the swg panel routes by address and hears of a change at the node's next
/// sync or two, and until then a new holder would get the first one's networks and route. A node that says when it read this
/// store for its rules (`Database::rules_at`) ends the rest itself (`still_rests`).
pub const EXTRA_ADDRESS_REST_SECS: i64 = 120;

/// Card p3-address-rest: whether an address given back at `given_back` is still nobody's. Where the node says from which reading
/// of the store its rules are, that reading must be 2 minutes younger: the store is written a moment after the address went
/// back. With the panel away the number stands still, and in a full pool a further phone waits for an address until it is back.
fn still_rests(given_back: i64, now: i64, rules_at: Option<i64>) -> bool {
    match rules_at {
        Some(read) => read > now || read - given_back < EXTRA_ADDRESS_REST_SECS,
        None => (0..EXTRA_ADDRESS_REST_SECS).contains(&(now - given_back)),
    }
}

/// A stored or received connections number, none when out of range.
pub fn device_limit_in_range(limit: Option<u32>) -> Option<u32> {
    limit.filter(|limit| DEVICE_LIMIT_RANGE.contains(limit))
}

impl PasswordEntry {
    /// The key's own address and its further ones.
    pub fn addresses(&self) -> impl Iterator<Item = [u8; 4]> + '_ {
        std::iter::once(&self.ip).chain(&self.extra_ips).filter_map(|ip| crate::tun_device::parse_ipv4(ip))
    }
}

pub const DEFAULT_LOCAL_PROXY_PORT: u16 = 45000;

fn is_zero(value: &i64) -> bool {
    *value == 0
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct LocalProxyProfile {
    pub id: String,
    pub name: String,
    pub port: u16,
    /// M-19: the SOCKS5 server's IPv4 address (amurcanov #23: Docker on ipvlan next to 3x-ui). Older profiles and
    /// stores have none and mean the loopback, as before.
    #[serde(default = "default_proxy_host")]
    pub host: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub username: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub password: String,
    /// D7 / M-179: while this exit is configured but not up, the clients' traffic is blocked (true, the default) instead
    /// of leaving from the VPS's own address.
    #[serde(default = "default_fail_closed")]
    pub fail_closed: bool,
}

fn default_fail_closed() -> bool {
    true
}

pub const DEFAULT_PROXY_HOST: &str = "127.0.0.1";

fn default_proxy_host() -> String {
    DEFAULT_PROXY_HOST.to_owned()
}

impl LocalProxyProfile {
    /// The SOCKS5 server's address. `host` is checked at save (proxy_route::validate_config) and at load; anything
    /// unreadable means the loopback, the only address before M-19.
    pub fn socks_addr(&self) -> std::net::SocketAddr {
        let ip = self.host.trim().parse::<std::net::Ipv4Addr>().unwrap_or(std::net::Ipv4Addr::LOCALHOST);
        std::net::SocketAddr::from((ip, self.port))
    }

    pub fn new_id() -> String {
        use rand::RngCore;
        let mut bytes = [0u8; 6];
        rand::rngs::OsRng.fill_bytes(&mut bytes);
        base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(bytes)
    }
}

#[derive(Debug, Clone, Default, Serialize)]
pub struct LocalProxyState {
    pub active_profile_id: String,
    pub profiles: Vec<LocalProxyProfile>,
}

impl LocalProxyState {
    pub fn normalize(&mut self) {
        for profile in &mut self.profiles {
            if profile.port == 0 {
                profile.port = DEFAULT_LOCAL_PROXY_PORT;
            }
        }
        if !self.active_profile_id.is_empty()
            && !self.profiles.iter().any(|p| p.id == self.active_profile_id)
        {
            self.active_profile_id.clear();
        }
    }

    pub fn active_profile(&self) -> Option<&LocalProxyProfile> {
        if self.active_profile_id.is_empty() {
            return None;
        }
        self.profiles
            .iter()
            .find(|p| p.id == self.active_profile_id)
    }

    pub fn find_profile(&self, id: &str) -> Option<&LocalProxyProfile> {
        self.profiles.iter().find(|p| p.id == id)
    }

    pub fn find_profile_mut(&mut self, id: &str) -> Option<&mut LocalProxyProfile> {
        self.profiles.iter_mut().find(|p| p.id == id)
    }

    pub fn remove_profile(&mut self, id: &str) -> bool {
        let before = self.profiles.len();
        self.profiles.retain(|p| p.id != id);
        if self.active_profile_id == id {
            self.active_profile_id.clear();
        }
        self.profiles.len() < before
    }
}

impl<'de> serde::Deserialize<'de> for LocalProxyState {
    fn deserialize<D: serde::Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        let value = serde_json::Value::deserialize(deserializer)?;
        if let Some(profiles) = value.get("profiles") {
            let active_profile_id = value
                .get("active_profile_id")
                .and_then(|v| v.as_str())
                .unwrap_or_default()
                .to_owned();
            let profiles: Vec<LocalProxyProfile> =
                serde_json::from_value(profiles.clone()).unwrap_or_default();
            Ok(Self {
                active_profile_id,
                profiles,
            })
        } else if value.is_object() && value.get("port").is_some() {
            let enabled = value
                .get("enabled")
                .and_then(|v| v.as_bool())
                .unwrap_or(false);
            let port = value
                .get("port")
                .and_then(|v| v.as_u64())
                .unwrap_or(DEFAULT_LOCAL_PROXY_PORT as u64) as u16;
            let username = value
                .get("username")
                .and_then(|v| v.as_str())
                .unwrap_or_default()
                .to_owned();
            let password = value
                .get("password")
                .and_then(|v| v.as_str())
                .unwrap_or_default()
                .to_owned();
            let id = LocalProxyProfile::new_id();
            let profile = LocalProxyProfile {
                id: id.clone(),
                name: format!("SOCKS5 :{port}"),
                port: if port == 0 {
                    DEFAULT_LOCAL_PROXY_PORT
                } else {
                    port
                },
                host: default_proxy_host(),
                username,
                password,
                fail_closed: true,
            };
            Ok(Self {
                active_profile_id: if enabled { id } else { String::new() },
                profiles: vec![profile],
            })
        } else {
            Ok(Self::default())
        }
    }
}

pub const VK_CALLS_OWN: &str = "own";
pub const VK_CALLS_HASHES: &str = "hashes";
/// «С сервера» (card p3-vk-server-calls): the server hands out TURN logins under its own VK account
pub const VK_CALLS_SERVER: &str = "server";
/// The server's main call provider (card p3-dion, D37): `vk` (the default, stored empty) or `dion`; the other is the
/// reserve whenever it can make a login
pub const PROV_VK: &str = "vk";
pub const PROV_DION: &str = "dion";

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(default)]
pub struct Database {
    pub main_password: String,
    pub dns: String,
    #[serde(default)]
    pub dns_provider: String,
    #[serde(default)]
    pub auto_restart_interval_hours: Option<u8>,
    pub main_up_bytes: i64,
    pub main_down_bytes: i64,
    pub admin_id: String,
    pub bot_token: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub vk_access_token: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub vk_hashes: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub main_sub_uuid: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub main_vk_hashes: String,
    #[serde(default)]
    pub main_vk_token_enabled: bool,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub main_routing_rule_id: String,
    /// Card p3-panel-controls-2: the rule of every key that has none of its own and none of its group ([Database::rule_of]); never
    /// the owner's main password's
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub default_routing_rule_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub main_workers: Option<u32>,
    /// Card p3-limits-server: «Подключений одновременно» of the keys that set none of their own and whose group sets none.
    /// Always written (meta row `device_limit`, the default too): a store without the row is one no 2.6.1 has started on
    /// (`read_stored_default_limits_once`)
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub device_limit: Option<u32>,
    /// Card p3-limits-server, in memory only: when (Unix s) a device last used each address, stamped when it gets it and by the
    /// traffic flush; none: not since the server's start
    #[serde(skip)]
    pub address_used: std::collections::HashMap<[u8; 4], i64>,
    /// Card p3-limits-server: when a key's further address was given back (`still_rests`), and whose it was: that key may have it
    /// again at once (`take_back_resting`). Meta row `given_back`, only while `rules_at` says something: a restart must not free
    /// an address the node's rules still name
    #[serde(skip)]
    pub address_given_back: std::collections::HashMap<[u8; 4], (i64, String)>,
    /// Card p3-address-rest, under `--desired` only: when (Unix s) the node read this store for the rules now in force there
    /// (`swgpanel_desired::rules_at`); 0 where its file cannot be read, none without one
    #[serde(skip)]
    pub rules_at: Option<i64>,
    /// Card p3-controls-server: «only apps that follow the restrictions»; off by default. Meta row `strict_apps` ("1", only while
    /// on), under `--desired` desired.json's `strict_apps`
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub strict_apps: bool,
    /// Card p3-controls-server: «bind to device»; off by default. Meta row `bind_devices`, desired.json's `bind_devices`
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub bind_devices: bool,
    /// Card p3-controls-server: the client settings the owner fixed. Meta row `client_set` (JSON), desired.json's `client_set`
    #[serde(default)]
    pub client_set: crate::owner_controls::ClientSet,
    /// Card p3-controls-server: when (Unix s) this server started noting `no_word_at` / `no_id_at`, at the first start of a build
    /// that does: the panel says so while that is under 7 days old
    #[serde(default, skip_serializing_if = "is_zero")]
    pub words_since: i64,
    /// csqttPanel: of the keys whose term is over the owner has seen those that ended by this second and hid the note (meta row
    /// `expired_seen`); 0 = never. Of the page alone: no key is touched by it.
    #[serde(default, skip_serializing_if = "is_zero")]
    pub expired_seen: i64,
    /// Card p3-controls-server, in memory only: when a (key, device) was unbound (`UNBOUND_REST_SECS`)
    #[serde(skip)]
    pub unbound_at: std::collections::HashMap<(String, u128), i64>,
    /// «Звонки VK» of the server (plan VK-ACCOUNT-ENTRY §4a, §4c): "hashes" = «По хешам», "server" = «С сервера», anything
    /// else (empty) = «Свой звонок», the default; written into its links only when it is not the default (`calls=…`)
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub vk_calls: String,
    /// The server's own VK Teams links, whole, comma-separated (card p3-teams-links, teams_links.rs): made and checked by
    /// the server while its way is «По ссылкам»; never exported, never set by hand
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub teams_links: String,
    /// The main call provider (card p3-dion, D37): `dion`, or empty for VK — the other is the reserve; in the links only
    /// under «По ссылкам» (`prov=dion`), the one way whose phone reads it
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub prov: String,
    /// The slug of the server's Dion room (card p3-dion, dion_server.rs): made and checked by the keeper, its only writer;
    /// never exported, never set by hand
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub dion_room: String,
    /// «Название подключения» (card p3-link-titles, S11): the template every link's title is made from, each time a link,
    /// QR or feed is made — `{client}`, `{group}`, `{server}` and the owner's own words. None = «Имя клиента»
    /// (`LINK_TITLE_DEFAULT`), the default; an empty one = no titles (links as before the card). Meta row `link_title`,
    /// only while it is not the default
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub link_title: Option<String>,
    /// Card p3-swg-server: the server's VK account as the swg panel reads it — meta row `vk_account`, a JSON object (`state`,
    /// `guests`, `user_id`, and `given` / `given_err`: the last give of desired.json taken and its refusal), never a secret.
    /// Written only under `--desired`, by swgpanel_desired.rs, when it changes; empty = no row
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub swg_vk_account: String,
    /// Card p3-swg-server: the same for the Dion account — meta row `dion_account`
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub swg_dion_account: String,
    /// Card p3-links-server: the last link the swg panel asked this server for — meta row `made_link`, a JSON object
    /// (swgpanel_desired.rs `Asked`); written only under `--desired`
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub swg_made_link: String,
    /// Card p3-ice-in-channel (plan §3b): «Только приложения с проверкой» of «Защита от сканеров» — a DTLS hello is answered only from
    /// an address a fresh ICE check opened. Card p3-server-panel-fixes: ON unless switched off (the operator, 2026-12-13:
    /// «Everywhere, swg too») — so the field says «off», and a store, a legacy JSON or a `Database::default()` with nothing
    /// in it reads ON. Standalone the panel writes it (meta row `ice_lock`, "1" / "0", missing = on), under `--desired`
    /// desired.json's `ice_lock` (missing = on)
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub ice_lock_off: bool,
    /// Card p3-server-panel-fixes: «Без WRAP» — a WRAP-SRTP GETCONF (no handshake behind it) makes no session and gets
    /// no answer. ON unless switched off, as `ice_lock_off`: meta row `dtls_only`, desired.json's `dtls_only`
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub dtls_only_off: bool,
    /// Card p3-dns-question: «С сервера» through the network's DNS. ON unless switched off, as `ice_lock_off`: meta row
    /// `net_dns`. Off, port 53 is let go and the clients are told with their logins to ask no name of this server
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub net_dns_off: bool,
    /// Card p3-dns-swg: the same way under swg-panel, desired.json's `net_dns`. In memory alone, as the file is read at each
    /// start; `net_dns_off` has no say there
    #[serde(skip)]
    pub swg_net_dns: Option<crate::dns_listener::Given>,
    /// Card p3-ice-in-channel: when (Unix s) this server started counting the keys the lock would cut — at the first
    /// start of a build with the card, and again at a start after no such build ran for over a day (`ice_count_seen`, the
    /// review's F2: an older build counts nothing); the panel says counting started then while it is under 7 days old
    #[serde(default, skip_serializing_if = "is_zero")]
    pub ice_count_since: i64,
    /// Card p3-ice-in-channel: the last time (Unix s) a build that counts was running — written at each start and once
    /// an hour
    #[serde(default, skip_serializing_if = "is_zero")]
    pub ice_count_seen: i64,
    /// Card p3-ice-in-channel: `<count> <server start, Unix s>` — the addresses no key could be tied to since that start,
    /// for a reader of the store alone (the swg panel)
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub ice_unknown: String,
    /// Card p3-ice-in-channel: the owner's key's `old_app_at` / `clock_off_at` (it has no `passwords` row)
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub main_old_app_at: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub main_clock_off_at: Option<i64>,
    /// Card p3-server-panel-fixes: the owner's key's `wrap_at`
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub main_wrap_at: Option<i64>,
    #[serde(default, alias = "slots")]
    pub passwords: BTreeMap<String, PasswordEntry>,
    pub web_sessions: BTreeMap<String, i64>,
    pub logging_active: Option<bool>,
    #[serde(default)]
    pub local_proxy: LocalProxyState,
    #[serde(default)]
    pub groups: BTreeMap<String, ClientGroup>,
    #[serde(default)]
    pub routing_rules: BTreeMap<String, RoutingRule>,
    /// S9 (card p3-b8-notices): the messages to the clients, by id — the owner's (csqttPanel's «Сообщения») or, under
    /// `--desired`, swg-panel's (desired.json `notices`); tables `notices` and `notice_acks`
    #[serde(default)]
    pub notices: BTreeMap<String, Notice>,
    /// Card p3-backup: the last restore from a copy (meta row `restored`), written with the state it brought; never in a copy
    #[serde(skip)]
    pub restored: Option<Restored>,
}

/// Card p3-backup: a restore that reached the store. `id` names the files staged beside it (backup.rs, `finish_restore`).
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct Restored {
    pub id: String,
    pub at: i64,
    /// when the copy was made
    pub from: i64,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct TrafficCounters {
    pub up_bytes: i64,
    pub down_bytes: i64,
}

#[derive(Debug, Default)]
pub struct TrafficSnapshot {
    pub main: Option<TrafficCounters>,
    pub passwords: BTreeMap<String, TrafficCounters>,
}

impl TrafficSnapshot {
    fn merge_from(&mut self, mut newer: Self) {
        if newer.main.is_some() {
            self.main = newer.main;
        }
        self.passwords.append(&mut newer.passwords);
    }

    fn is_empty(&self) -> bool {
        self.main.is_none() && self.passwords.is_empty()
    }
}

/// «Имя клиента», the title setting's default (card p3-link-titles): the password's name
pub const LINK_TITLE_DEFAULT: &str = "{client}";
/// A title is cut to this many characters (code points) — the app cuts a link's `name` the same way (S11, agreed with
/// swg-panel's titles)
pub const LINK_TITLE_MAX: usize = 40;
/// The longest template the panel takes, in characters (its field's `maxlength`)
pub const LINK_TITLE_TEMPLATE_MAX: usize = 200;

/// A connection's title from the template (card p3-link-titles, S11): each `{client}`, `{group}`, `{server}` replaced in
/// one pass (a name that holds a token's text stays as it is), any other text kept; then cleaned as `clean_link_title`.
/// Empty = no title.
pub fn make_link_title(template: &str, client: &str, group: &str, server: &str) -> String {
    let mut made = String::with_capacity(template.len() + client.len() + group.len() + server.len());
    let mut rest = template;
    while let Some(at) = rest.find('{') {
        made.push_str(&rest[..at]);
        let tail = &rest[at..];
        let (value, taken) = [("{client}", client), ("{group}", group), ("{server}", server)]
            .iter()
            .find(|(token, _)| tail.starts_with(token))
            .map_or(("{", 1), |(token, value)| (*value, token.len()));
        made.push_str(value);
        rest = &tail[taken..];
    }
    made.push_str(rest);
    clean_link_title(&made)
}

/// The one clean-up of a title, swg-panel's and the app's too: whitespace runs (line breaks included) become one space
/// first, then the control characters left go; spaces and the separators `· - – — | / , :` come off both ends; the rest is
/// cut to `LINK_TITLE_MAX` characters and its end trimmed again.
pub fn clean_link_title(raw: &str) -> String {
    const ENDS: &[char] = &[' ', '·', '-', '–', '—', '|', '/', ',', ':'];
    let squeezed = raw.split_whitespace().collect::<Vec<_>>().join(" ");
    let kept: String = squeezed.chars().filter(|c| !c.is_control()).collect();
    let cut: String = kept.trim_matches(ENDS).chars().take(LINK_TITLE_MAX).collect();
    cut.trim_matches(ENDS).to_owned()
}

/// The hashes a participant's link carries, and S8 sends over its connection: its own, else, in token mode, the owner's
/// (`owner`: its group's, else the server's default). Never a token (M-169). One function for both, so they never differ.
pub fn link_hashes(own: &str, token_mode: bool, owner: &str) -> Vec<String> {
    let split = |list: &str| -> Vec<String> {
        list.split(',').map(str::trim).filter(|s| !s.is_empty()).map(str::to_owned).collect()
    };
    let hashes = split(own);
    if hashes.is_empty() && token_mode { split(owner) } else { hashes }
}

impl Database {
    /// The owner's hashes a token-mode participant of `group_id` gets: the group's own, else the server's default.
    pub fn owner_hashes(&self, group_id: &str) -> &str {
        self.groups
            .get(group_id)
            .and_then(|g| g.vk_hashes.as_deref())
            .filter(|h| !h.trim().is_empty())
            .unwrap_or(&self.vk_hashes)
    }

    /// «Звонки VK» as the links and the read-back say it: `hashes`, `server` or `own`.
    pub fn vk_calls(&self) -> &'static str {
        match self.vk_calls.as_str() {
            VK_CALLS_HASHES => VK_CALLS_HASHES,
            VK_CALLS_SERVER => VK_CALLS_SERVER,
            _ => VK_CALLS_OWN,
        }
    }

    /// The main call provider: `dion` or `vk` (card p3-dion).
    pub fn prov(&self) -> &'static str {
        if self.prov == PROV_DION { PROV_DION } else { PROV_VK }
    }

    /// The order «С сервера»'s logins are made in (card p3-dion): the main provider and the room.
    pub fn call_order(&self) -> crate::vk_server::Order {
        crate::vk_server::Order { dion_first: self.prov() == PROV_DION, room: self.dion_room.clone() }
    }

    /// The template of «Название подключения» in force (card p3-link-titles): the stored one, else «Имя клиента».
    pub fn link_title_template(&self) -> &str {
        self.link_title.as_deref().unwrap_or(LINK_TITLE_DEFAULT)
    }

    /// Stores `template` as «Название подключения»: the default is stored as nothing (no meta row).
    pub fn set_link_title(&mut self, template: String) {
        self.link_title = (template != LINK_TITLE_DEFAULT).then_some(template);
    }

    /// `link_hashes`'s inputs for the main password: its own hashes, else the server's default.
    pub fn main_link_inputs(&self) -> (&str, bool, &str) {
        let own = if self.main_vk_hashes.is_empty() { &self.vk_hashes } else { &self.main_vk_hashes };
        (own, self.main_vk_token_enabled, &self.vk_hashes)
    }

    /// `link_hashes`'s inputs for a participant's entry.
    pub fn entry_link_inputs<'a>(&'a self, entry: &'a PasswordEntry) -> (&'a str, bool, &'a str) {
        (&entry.vk_hashes, entry.vk_token_enabled, self.owner_hashes(&entry.group_id))
    }

    pub fn auto_restart_interval_hours(&self) -> u8 {
        self.auto_restart_interval_hours
            .unwrap_or(DEFAULT_AUTO_RESTART_INTERVAL_HOURS)
    }

    pub fn set_auto_restart_interval_hours(&mut self, hours: u8) {
        self.auto_restart_interval_hours = Some(hours);
    }

    pub fn repair_stale_password_bindings(&mut self) -> Vec<String> {
        let mut repairs = Vec::new();
        if self.main_password.trim().is_empty() {
            self.main_password = random_password();
            repairs.push("main_password regenerated".to_owned());
        }
        if self.main_sub_uuid.trim().is_empty() {
            self.main_sub_uuid = random_uuid_v4();
            repairs.push("main_sub_uuid regenerated".to_owned());
        }
        let mut old_keys: Vec<String> = self.passwords.keys().cloned().collect();
        old_keys.sort_by(|a, b| b.len().cmp(&a.len()).then_with(|| a.cmp(b)));
        for key in old_keys {
            let tag = secret_tag(&key);
            let needs_new_key = key.trim().is_empty();
            let mut entry = self.passwords.remove(&key).unwrap();
            let new_key = if needs_new_key {
                let mut candidate = random_password();
                while secret_eq(&candidate, &self.main_password)
                    || self.passwords.contains_key(&candidate)
                {
                    candidate = random_password();
                }
                repairs.push(format!("password tag={tag} rekeyed"));
                candidate
            } else {
                key.clone()
            };
            if !ip_in_pool(&entry.ip) {
                let foreign = !entry.ip.is_empty();
                entry.ip.clear();
                // at load: no session is live yet
                if let Some(next_ip) = get_next_ip(self, &std::collections::HashSet::new()) {
                    entry.ip = next_ip;
                    repairs.push(if foreign {
                        format!("password tag={tag} ip outside this server's subnet reassigned")
                    } else {
                        format!("password tag={tag} ip assigned")
                    });
                }
            }
            if entry.sub_uuid.trim().is_empty() {
                entry.sub_uuid = random_uuid_v4();
                repairs.push(format!("password tag={tag} sub_uuid regenerated"));
            }
            self.passwords.insert(new_key, entry);
        }
        for tag in self.drop_bad_extra_ips() {
            repairs.push(format!("password tag={tag} further address dropped"));
        }
        repairs
    }

    /// Card p3-limits-server: at load, a further address stays only while it is this server's and nobody else's. A row's own
    /// address wins over another's further one: 2.6.0, run on the store in between, knows no further addresses and may have
    /// given one to a new key. Returns the tags of the keys that lost one.
    fn drop_bad_extra_ips(&mut self) -> Vec<String> {
        let mut taken: std::collections::HashSet<String> = self.passwords.values().map(|entry| entry.ip.clone()).collect();
        let mut dropped = Vec::new();
        for (password, entry) in &mut self.passwords {
            let before = entry.extra_ips.len();
            entry.extra_ips.retain(|ip| ip_in_pool(ip) && taken.insert(ip.clone()));
            if entry.extra_ips.len() != before {
                dropped.push(secret_tag(password));
            }
        }
        dropped
    }

    /// Card p3-limits-server: the connections number in force for a key — its own, else its group's, else the server's.
    /// `desired`: under swg-panel only what desired.json wrote on the key counts, and nothing written is 1, never the 3 an
    /// empty value means standalone.
    pub fn device_limit_of(&self, entry: &PasswordEntry, desired: bool) -> u32 {
        let own = device_limit_in_range(entry.device_limit);
        if desired {
            return own.unwrap_or(DESIRED_DEVICE_LIMIT);
        }
        own.or_else(|| self.groups.get(&entry.group_id).and_then(|group| device_limit_in_range(group.device_limit)))
            .unwrap_or_else(|| self.server_device_limit())
    }

    /// The server's own connections number.
    pub fn server_device_limit(&self) -> u32 {
        device_limit_in_range(self.device_limit).unwrap_or(DEFAULT_DEVICE_LIMIT)
    }

    /// Card p3-limits-server: once, at the first start of a build that has the server's number. 2.6.0's dialogs wrote 3 into
    /// every key on create and on edit, so the server's number would reach almost nobody: a stored 3 is read as «no own
    /// number», the same limit until the owner changes a default. The row the save then writes keeps it from running again.
    pub fn read_stored_default_limits_once(&mut self) {
        if self.device_limit.is_some() {
            return;
        }
        for entry in self.passwords.values_mut() {
            if entry.device_limit == Some(DEFAULT_DEVICE_LIMIT) {
                entry.device_limit = None;
            }
        }
        self.device_limit = Some(DEFAULT_DEVICE_LIMIT);
    }

    /// Card p3-limits-server: whether an address was given back too short a time ago to be given again.
    fn address_rests(&self, address: &[u8; 4], now: i64) -> bool {
        self.address_given_back.get(address).is_some_and(|(at, _)| still_rests(*at, now, self.rules_at))
    }

    /// Card p3-controls-server: a further address `password` gave back a moment ago, which rests for every other key, is its own
    /// again: with every other address recorded its phone would get none, and stop. Never one a row records: 2.6.0, run on the
    /// store in between, knows no rest. The caller records it.
    pub fn take_back_resting(&mut self, password: &str, held: &std::collections::HashSet<[u8; 4]>, now: i64) -> Option<[u8; 4]> {
        let address = pool_addresses().find(|address| {
            !held.contains(address)
                && self.address_rests(address, now)
                && self.address_given_back.get(address).is_some_and(|(_, whose)| whose == password)
                && !self.passwords.values().any(|entry| entry.addresses().any(|taken| taken == *address))
        })?;
        self.address_given_back.remove(&address);
        Some(address)
    }

    /// Card p3-limits-server: with fewer than [FREE_ADDRESSES_KEPT] pool addresses free (a resting one counts: it is on its
    /// way; so does one an expired key keeps, where [Database::take_ip] may give it to another), as many further addresses as are missing go back, the longest unused first, each unused for
    /// [EXTRA_ADDRESS_IDLE_SECS], also while another device of its key is on. `held` may hold one of them: a device silent for
    /// that long, whose sessions the caller ends. Returns the keys and their addresses.
    pub fn give_back_idle_extra_ips(
        &mut self,
        held: &std::collections::HashSet<[u8; 4]>,
        started: i64,
        now: i64,
    ) -> Vec<(String, [u8; 4])> {
        let rules_at = self.rules_at;
        self.address_given_back.retain(|_, (at, _)| still_rests(*at, now, rules_at));
        let by_swg = crate::swgpanel::run_by_swg();
        let recorded: std::collections::HashSet<[u8; 4]> =
            self.passwords.values().filter(|entry| by_swg || !is_expired(entry)).flat_map(PasswordEntry::addresses).collect();
        let free = pool_addresses().filter(|address| !held.contains(address) && !recorded.contains(address)).count();
        let mut idle: Vec<(Option<i64>, [u8; 4], String)> = self
            .passwords
            .iter()
            .flat_map(|(password, entry)| entry.extra_ips.iter().map(move |ip| (password, ip)))
            .filter_map(|(password, ip)| Some((password, crate::tun_device::parse_ipv4(ip)?)))
            .map(|(password, address)| (self.address_used.get(&address).copied(), address, password.clone()))
            .filter(|(used, ..)| match used {
                Some(used) => now - used >= EXTRA_ADDRESS_IDLE_SECS,
                None => now - started >= EXTRA_ADDRESS_IDLE_AFTER_START_SECS,
            })
            .collect();
        idle.sort();
        idle.truncate(FREE_ADDRESSES_KEPT.saturating_sub(free));
        for (_, address, password) in &idle {
            if let Some(entry) = self.passwords.get_mut(password) {
                entry.extra_ips.retain(|ip| crate::tun_device::parse_ipv4(ip) != Some(*address));
            }
            self.address_given_back.insert(*address, (now, password.clone()));
        }
        idle.into_iter().map(|(_, address, password)| (password, address)).collect()
    }

    /// Card p3-limits-server: the further addresses beyond each key's limit go back to the pool, but for those a session
    /// holds (`held`): such a one stays the key's until it is free. `desired` at limit 1 keeps none, the newest device replaces
    /// the other there; from 2 up (and standalone) a limit of n is n devices and the one connection of apps without an id.
    /// Returns whether any went.
    pub fn settle_extra_ips(&mut self, held: &std::collections::HashSet<[u8; 4]>, desired: bool) -> bool {
        let over: Vec<(String, usize)> = self
            .passwords
            .iter()
            .filter(|(_, entry)| !entry.extra_ips.is_empty())
            .filter_map(|(password, entry)| {
                let limit = self.device_limit_of(entry, desired) as usize;
                let keep = if desired && limit == 1 { 0 } else { limit };
                (entry.extra_ips.len() > keep).then(|| (password.clone(), entry.extra_ips.len() - keep))
            })
            .collect();
        let mut changed = false;
        for (password, mut excess) in over {
            let Some(entry) = self.passwords.get_mut(&password) else {
                continue;
            };
            // the last given go first
            for index in (0..entry.extra_ips.len()).rev() {
                if excess == 0 {
                    break;
                }
                let address = crate::tun_device::parse_ipv4(&entry.extra_ips[index]);
                if address.is_some_and(|ip| held.contains(&ip)) {
                    continue;
                }
                entry.extra_ips.remove(index);
                self.address_given_back.extend(address.map(|address| (address, (now(), password.clone()))));
                excess -= 1;
                changed = true;
            }
        }
        changed
    }

    /// Card p3-panel-controls-2: the rule a key gets: its own, else its group's, else the one for everyone. [NO_ROUTING_RULE] in
    /// one of these places says none, whatever the next ones say; a rule that is gone says nothing. Under swg-panel the key's own
    /// is all there is: it is swg-panel's word.
    pub fn rule_of(&self, entry: &PasswordEntry) -> Option<&RoutingRule> {
        let says = |id: &str| match id {
            NO_ROUTING_RULE => Some(None),
            id => self.routing_rules.get(id).map(Some),
        };
        if crate::swgpanel::run_by_swg() {
            return says(&entry.routing_rule_id).flatten();
        }
        says(&entry.routing_rule_id)
            .or_else(|| says(&self.groups.get(&entry.group_id)?.routing_rule_id))
            .or_else(|| says(&self.default_routing_rule_id))
            .flatten()
    }

    /// Whether a key or a group may have this as its rule: none of its own, no rule at all, or one that is there.
    pub fn is_rule_choice(&self, id: &str) -> bool {
        id.is_empty() || id == NO_ROUTING_RULE || self.routing_rules.contains_key(id)
    }

    pub fn resolve_worker_limit(&self, password: &str) -> Option<u32> {
        if secret_eq(password, &self.main_password) {
            return self.main_workers.filter(|&w| (3..=100).contains(&w));
        }
        if let Some(entry) = self.passwords.get(password) {
            if let Some(w) = entry.workers
                && (3..=100).contains(&w)
            {
                return Some(w);
            }
            if !entry.group_id.is_empty()
                && let Some(group) = self.groups.get(&entry.group_id)
                && let Some(w) = group.workers
                && (3..=100).contains(&w)
            {
                return Some(w);
            }
        }
        None
    }
}

#[derive(Clone)]
pub struct DatabasePersistence {
    inner: Arc<DatabasePersistenceInner>,
}

struct DatabasePersistenceInner {
    config_dir: PathBuf,
    state: Mutex<DatabasePersistenceState>,
    queue_ready: Condvar,
    notify: tokio::sync::Notify,
}

#[derive(Default)]
struct DatabasePersistenceState {
    queue: PersistenceQueue,
    last_error: Option<String>,
}

#[derive(Debug)]
enum PersistenceUpdate {
    Snapshot(Box<Database>),
    Traffic(TrafficSnapshot),
    /// S9: acks to write; a snapshot never writes ack rows, so these are never dropped for one (`submit_snapshot`)
    NoticeAcks(Vec<NoticeAckRow>),
}

#[derive(Default)]
struct PersistenceQueue {
    next_revision: u64,
    processed_revision: u64,
    successful_revision: u64,
    pending: VecDeque<(u64, PersistenceUpdate)>,
    worker_running: bool,
}

impl PersistenceQueue {
    fn next_revision(&mut self) -> u64 {
        self.next_revision = self.next_revision.saturating_add(1);
        self.next_revision
    }

    fn submit_snapshot(&mut self, snapshot: Database) -> (u64, bool) {
        let revision = self.next_revision();
        // a snapshot holds every row but the acks (S9): pending acks stay, ahead of it, so its delete of the acks of a
        // changed or removed message runs after them
        self.pending.retain(|(_, update)| matches!(update, PersistenceUpdate::NoticeAcks(_)));
        self.pending
            .push_back((revision, PersistenceUpdate::Snapshot(Box::new(snapshot))));
        let start_worker = !self.worker_running;
        self.worker_running = true;
        (revision, start_worker)
    }

    fn submit_traffic(&mut self, traffic: TrafficSnapshot) -> (u64, bool) {
        let revision = self.next_revision();
        if let Some((pending_revision, PersistenceUpdate::Traffic(pending))) =
            self.pending.back_mut()
        {
            pending.merge_from(traffic);
            *pending_revision = revision;
        } else {
            self.pending
                .push_back((revision, PersistenceUpdate::Traffic(traffic)));
        }
        let start_worker = !self.worker_running;
        self.worker_running = true;
        (revision, start_worker)
    }

    fn submit_notice_acks(&mut self, mut acks: Vec<NoticeAckRow>) -> (u64, bool) {
        let revision = self.next_revision();
        if let Some((pending_revision, PersistenceUpdate::NoticeAcks(pending))) = self.pending.back_mut() {
            pending.append(&mut acks);
            *pending_revision = revision;
        } else {
            self.pending.push_back((revision, PersistenceUpdate::NoticeAcks(acks)));
        }
        let start_worker = !self.worker_running;
        self.worker_running = true;
        (revision, start_worker)
    }

    fn take_pending(&mut self) -> Option<(u64, PersistenceUpdate)> {
        self.pending.pop_front()
    }

    /// An update written (or failed). A waiter is told by a snapshot or traffic only: an ack delta (S9) may stand ahead of a
    /// snapshot that dropped earlier updates with lower revisions than its own, and its completion would tell their
    /// waiters that a change is on disk which the snapshot behind it has not written yet (B8's review, F1). False for an
    /// ack: its error is the worker's to log, never a waiter's.
    fn finish(&mut self, revision: u64, acks: bool, successful: bool) -> bool {
        if acks {
            return false;
        }
        self.complete(revision, successful);
        true
    }

    fn complete(&mut self, revision: u64, successful: bool) {
        if revision >= self.processed_revision {
            self.processed_revision = revision;
        }
        if successful && revision >= self.successful_revision {
            self.successful_revision = revision;
        }
    }
}

impl DatabasePersistence {
    pub fn new(config_dir: PathBuf) -> Result<Self> {
        let inner = Arc::new(DatabasePersistenceInner {
            config_dir,
            state: Mutex::new(DatabasePersistenceState::default()),
            queue_ready: Condvar::new(),
            notify: tokio::sync::Notify::new(),
        });
        let worker = inner.clone();
        std::thread::Builder::new()
            .name("csqtt-db-writer".to_owned())
            .spawn(move || database_persistence_worker(worker))
            .context("start database persistence worker")?;
        Ok(Self { inner })
    }

    pub fn submit(&self, snapshot: Database) -> u64 {
        let (revision, _) = {
            let mut state = self
                .inner
                .state
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            state.queue.submit_snapshot(snapshot)
        };
        self.inner.queue_ready.notify_one();
        revision
    }

    pub fn submit_traffic(&self, traffic: TrafficSnapshot) -> u64 {
        if traffic.is_empty() {
            return 0;
        }
        let (revision, _) = {
            let mut state = self
                .inner
                .state
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            state.queue.submit_traffic(traffic)
        };
        self.inner.queue_ready.notify_one();
        revision
    }

    /// S9: acks are written as they come, never through a snapshot (it would clone the whole store for each)
    pub fn submit_notice_acks(&self, acks: Vec<NoticeAckRow>) -> u64 {
        if acks.is_empty() {
            return 0;
        }
        let (revision, _) = {
            let mut state = self
                .inner
                .state
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            state.queue.submit_notice_acks(acks)
        };
        self.inner.queue_ready.notify_one();
        revision
    }

    pub async fn wait(&self, revision: u64) -> Result<()> {
        loop {
            let notified = self.inner.notify.notified();
            let outcome = {
                let state = self
                    .inner
                    .state
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                if state.queue.successful_revision >= revision {
                    Some(Ok(()))
                } else if state.queue.processed_revision >= revision {
                    Some(Err(anyhow::anyhow!(
                        "{}",
                        state
                            .last_error
                            .as_deref()
                            .unwrap_or("database persistence failed")
                    )))
                } else {
                    None
                }
            };
            if let Some(outcome) = outcome {
                return outcome;
            }
            notified.await;
        }
    }
}

fn database_persistence_worker(inner: Arc<DatabasePersistenceInner>) {
    let mut connection = None;
    loop {
        let (revision, update) = {
            let mut state = inner
                .state
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            while state.queue.pending.is_empty() {
                state = inner
                    .queue_ready
                    .wait(state)
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
            }
            state.queue.take_pending().expect("pending database update")
        };
        let acks = matches!(update, PersistenceUpdate::NoticeAcks(_));
        let result = persist_database_update(&inner.config_dir, &mut connection, update);
        let error = result.err().map(|error| format!("{error:#}"));
        if error.is_some() {
            connection = None;
        }
        {
            let mut state = inner
                .state
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            if !state.queue.finish(revision, acks, error.is_none()) {
                // S9: a lost ack comes again with the phone's next connection
                if let Some(error) = error {
                    eprintln!("[DB] message acks not written: {error}");
                }
            } else if let Some(error) = error {
                state.last_error = Some(error);
            } else if state.queue.successful_revision >= revision {
                state.last_error = None;
            }
        }
        inner.notify.notify_waiters();
    }
}

pub fn now() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs() as i64
}

static CACHED_NOW: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

#[inline(always)]
pub fn cached_now() -> u64 {
    let cached = CACHED_NOW.load(std::sync::atomic::Ordering::Relaxed);
    if cached != 0 {
        return cached;
    }
    refresh_cached_now()
}

pub fn refresh_cached_now() -> u64 {
    let ts = now() as u64;
    CACHED_NOW.store(ts, std::sync::atomic::Ordering::Relaxed);
    ts
}

pub fn random_password() -> String {
    let mut out = String::with_capacity(PASSWORD_LEN);
    let mut byte = [0u8; 1];
    while out.len() < PASSWORD_LEN {
        OsRng.fill_bytes(&mut byte);
        let value = usize::from(byte[0]);
        if value < 256 - 256 % PASS_CHARS.len() {
            out.push(PASS_CHARS[value % PASS_CHARS.len()] as char);
        }
    }
    out
}

pub fn secret_eq(left: &str, right: &str) -> bool {
    bool::from(left.as_bytes().ct_eq(right.as_bytes()))
}

pub fn secret_tag(secret: &str) -> String {
    Sha256::digest(secret.as_bytes())[..4]
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect()
}

pub fn random_token(size: usize) -> String {
    let mut data = vec![0u8; size];
    OsRng.fill_bytes(&mut data);
    base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(data)
}

pub fn random_uuid_v4() -> String {
    let mut bytes = [0u8; 16];
    OsRng.fill_bytes(&mut bytes);
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    format!(
        "{:02x}{:02x}{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}{:02x}{:02x}{:02x}{:02x}",
        bytes[0],
        bytes[1],
        bytes[2],
        bytes[3],
        bytes[4],
        bytes[5],
        bytes[6],
        bytes[7],
        bytes[8],
        bytes[9],
        bytes[10],
        bytes[11],
        bytes[12],
        bytes[13],
        bytes[14],
        bytes[15]
    )
}

pub fn generate_unique_client_name<I, S>(existing_names: I) -> String
where
    I: IntoIterator<Item = S>,
    S: AsRef<str>,
{
    let set: std::collections::HashSet<String> = existing_names
        .into_iter()
        .map(|s| s.as_ref().trim().to_lowercase())
        .collect();
    for _ in 0..1000 {
        let mut b = [0u8; 2];
        OsRng.fill_bytes(&mut b);
        let num = 100 + (u16::from_le_bytes(b) % 900);
        let candidate = format!("Клиент{num}");
        if !set.contains(&candidate.to_lowercase()) {
            return candidate;
        }
    }
    let mut b = [0u8; 4];
    OsRng.fill_bytes(&mut b);
    let num = 1000 + (u32::from_le_bytes(b) % 900000);
    format!("Клиент{num}")
}

pub fn is_client_name_taken<I, S>(existing_names: I, new_name: &str) -> bool
where
    I: IntoIterator<Item = S>,
    S: AsRef<str>,
{
    let norm = new_name.trim().to_lowercase();
    if norm.is_empty() {
        return false;
    }
    existing_names
        .into_iter()
        .any(|s| s.as_ref().trim().to_lowercase() == norm)
}

pub fn existing_client_names_in_scope(
    db: &Database,
    group_id: &str,
    exclude_password: Option<&str>,
) -> Vec<String> {
    let gid = group_id.trim();
    db.passwords
        .iter()
        .filter_map(|(pass, entry)| {
            if Some(pass.as_str()) == exclude_password {
                return None;
            }
            if entry.group_id.trim() == gid {
                Some(entry.name.clone())
            } else {
                None
            }
        })
        .collect()
}

pub fn derive_wrap_key(password: &str) -> Result<[u8; 32]> {
    if password.is_empty() {
        bail!("empty password");
    }
    let hk = Hkdf::<Sha256>::new(Some(b"CSQTT-WRAP-v1"), password.as_bytes());
    let mut key = [0u8; 32];
    hk.expand(b"rtp-obfs/chacha20poly1305", &mut key)
        .map_err(|_| anyhow::anyhow!("HKDF expansion failed"))?;
    Ok(key)
}

pub fn is_expired(entry: &PasswordEntry) -> bool {
    entry.expires_at != 0 && now() > entry.expires_at
}

/// S9 (card p3-b8-notices): a message's text, at most this many characters (code points)
pub const NOTICE_TEXT_MAX: usize = 1000;
/// S9: at most this many live messages a server; a password gets at most these
pub const NOTICES_LIVE_MAX: usize = 20;
/// S9: a message is shown at most this many days (7 by default, the panel's first choice)
pub const NOTICE_DAYS_MAX: i64 = 90;
/// S9: an id swg-panel gives, `[A-Za-z0-9_-]`, at most this long (a standalone server's are 16 hex)
pub const NOTICE_ID_MAX: usize = 32;

/// S9 (card p3-b8-notices): one message to the clients. `rev` rises when the text changes, only then; `acks` are the
/// passwords that confirmed this rev (`NOTICEACK:<id>:<rev>`) — never in a snapshot: written to `notice_acks` as deltas
/// ([`DatabasePersistence::submit_notice_acks`]) and read back at load.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct Notice {
    pub id: String,
    pub rev: u32,
    pub text: String,
    pub created_at: i64,
    pub expires_at: i64,
    pub to: NoticeTo,
    #[serde(skip)]
    pub acks: BTreeSet<String>,
}

/// S9: whom a message is for. `All`: every password row, and standalone the owner's key too (under `--desired` the owner's
/// key is the instance's, no user's).
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", content = "value", rename_all = "lowercase")]
pub enum NoticeTo {
    #[default]
    All,
    Group(String),
    Passwords(Vec<String>),
}

/// S9: an `NOTICEACK` to write — the password confirmed the message's rev
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct NoticeAckRow {
    pub notice_id: String,
    pub password: String,
    pub rev: u32,
}

/// S9: a message's text as the server keeps and sends it: line ends made `\n`, the end's whitespace trimmed; refused
/// when empty, over [`NOTICE_TEXT_MAX`] characters, or holding a control character other than a line break (the app
/// shows plain text, so nothing in it may steer a terminal or hide a line).
pub fn clean_notice_text(raw: &str) -> std::result::Result<String, &'static str> {
    let text = raw.replace("\r\n", "\n").replace('\r', "\n");
    let text = text.trim_end();
    if text.trim().is_empty() {
        return Err("Текст пуст");
    }
    if text.chars().count() > NOTICE_TEXT_MAX {
        return Err("Текст длиннее 1000 символов");
    }
    if text.chars().any(|c| c.is_control() && c != '\n') {
        return Err("В тексте есть управляющие символы");
    }
    Ok(text.to_owned())
}

/// S9: an id swg-panel may give a message
pub fn valid_notice_id(id: &str) -> bool {
    !id.is_empty() && id.len() <= NOTICE_ID_MAX && id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

/// S9: a new standalone message's id, 16 hex
pub fn new_notice_id() -> String {
    let mut bytes = [0u8; 8];
    OsRng.fill_bytes(&mut bytes);
    hex::encode(bytes)
}

impl Database {
    /// S9: whether `notice` is aimed at `password` (the owner's key or a row). Standalone the owner's key is a client as any:
    /// in «Всем», and «Выбранным» when chosen; under `--desired` it is the instance's, no user's, and nothing reaches it.
    pub fn notice_aims_at(&self, notice: &Notice, password: &str, standalone: bool) -> bool {
        if password.is_empty() {
            return false;
        }
        if password == self.main_password {
            return standalone
                && match &notice.to {
                    NoticeTo::All => true,
                    NoticeTo::Group(_) => false,
                    NoticeTo::Passwords(list) => list.iter().any(|p| p == password),
                };
        }
        let Some(entry) = self.passwords.get(password) else {
            return false;
        };
        match &notice.to {
            NoticeTo::All => true,
            NoticeTo::Group(group) => !group.is_empty() && entry.group_id == *group,
            NoticeTo::Passwords(list) => list.iter().any(|p| p == password),
        }
    }

    /// S9: the live messages aimed at `password`, newest first, at most [`NOTICES_LIVE_MAX`]
    pub fn notices_for(&self, password: &str, now: i64, standalone: bool) -> Vec<&Notice> {
        let mut out: Vec<&Notice> = self
            .notices
            .values()
            .filter(|n| n.expires_at > now && self.notice_aims_at(n, password, standalone))
            .collect();
        out.sort_by(|a, b| b.created_at.cmp(&a.created_at).then_with(|| a.id.cmp(&b.id)));
        out.truncate(NOTICES_LIVE_MAX);
        out
    }

    /// S9: «доставлено N из M» — M the live keys the message is aimed at (not switched off, not expired; the owner's
    /// standalone), N those of them whose ack holds the current rev
    pub fn notice_counts(&self, notice: &Notice, now: i64, standalone: bool) -> (usize, usize) {
        let live = |pw: &str| {
            pw == self.main_password
                || self.passwords.get(pw).is_some_and(|e| !e.is_deactivated && (e.expires_at == 0 || e.expires_at >= now))
        };
        let mut targeted = 0;
        let mut delivered = 0;
        let owner = std::iter::once(self.main_password.as_str()).filter(|pw| !pw.is_empty());
        for pw in owner.chain(self.passwords.keys().map(String::as_str)) {
            if self.notice_aims_at(notice, pw, standalone) && live(pw) {
                targeted += 1;
                if notice.acks.contains(pw) {
                    delivered += 1;
                }
            }
        }
        (delivered, targeted)
    }

    /// S9: whether an `NOTICEACK:<id>:<rev>` from a session of `password` would add an ack: the message exists, is live,
    /// is aimed at that password and holds that rev, and the ack is not held yet (read under the read lock first, so an
    /// ack every connection repeats costs no write).
    pub fn notice_ack_is_new(&self, id: &str, rev: u32, password: &str, now: i64, standalone: bool) -> bool {
        self.notices.get(id).is_some_and(|n| {
            n.rev == rev && n.expires_at > now && !n.acks.contains(password) && self.notice_aims_at(n, password, standalone)
        })
    }

    /// S9: records the ack ([`Self::notice_ack_is_new`] checked again under the write lock); the row to write, if any
    pub fn record_notice_ack(&mut self, id: &str, rev: u32, password: &str, now: i64, standalone: bool) -> Option<NoticeAckRow> {
        if !self.notice_ack_is_new(id, rev, password, now, standalone) {
            return None;
        }
        self.notices.get_mut(id)?.acks.insert(password.to_owned());
        Some(NoticeAckRow { notice_id: id.to_owned(), password: password.to_owned(), rev })
    }

    /// S9: a standalone server's expired messages go (at start, and before the panel lists or writes); true if any went
    pub fn drop_expired_notices(&mut self, now: i64) -> bool {
        let before = self.notices.len();
        self.notices.retain(|_, n| n.expires_at > now);
        self.notices.len() != before
    }

    /// S9: the live messages of the server (the limit counts these)
    pub fn live_notice_count(&self, now: i64) -> usize {
        self.notices.values().filter(|n| n.expires_at > now).count()
    }
}

// swg-panel: .2 of the instance's --tun-addr /24 (stock: 10.66.67.2).
pub fn owner_tunnel_ip() -> String {
    crate::swgpanel::subnet_addr(2)
}

// Is `ip` an address of THIS server's client pool (.3–.250 of its --tun-addr /24)? An address from elsewhere — a 2.1.9
// export imported into a second server on 10.66.68, a store copied between servers — was handed out as is: the client
// got TUNCONF 10.66.67.x, the downlink index refused it and the return path led to the other server's TUN.
pub fn ip_in_pool(ip: &str) -> bool {
    let Some(o) = crate::tun_device::parse_ipv4(ip) else {
        return false;
    };
    [o[0], o[1], o[2]] == crate::swgpanel::subnet_prefix() && (3..=250).contains(&o[3])
}

// The address an IMPORTED client gets: its own only when it is in this server's pool and no client already has it —
// an export merged into a server with clients (or two clients of one export on one address) gave two clients one
// tunnel address, and each broke the other's traffic. Clients are inserted one by one, so earlier ones in the same
// import count as taken. `held`: the addresses live sessions hold (B6: the owner's further devices hold pool addresses no
// row records).
pub fn import_ip(db: &mut Database, ip: &str, held: &std::collections::HashSet<[u8; 4]>) -> String {
    if ip_in_pool(ip)
        && crate::tun_device::parse_ipv4(ip)
            .is_some_and(|addr| !held.contains(&addr) && !db.address_rests(&addr, now()) && !db.passwords.values().any(|entry| entry.addresses().any(|taken| taken == addr)))
    {
        return ip.to_owned();
    }
    db.take_ip(held).unwrap_or_default()
}

/// The addresses keys get: .3–.250 of this server's /24 (swg-panel: the instance's --tun-addr; stock: 10.66.67).
fn pool_addresses() -> impl Iterator<Item = [u8; 4]> {
    let p = crate::swgpanel::subnet_prefix();
    (3..=250u8).map(move |last| [p[0], p[1], p[2], last])
}

/// The lowest pool address no row has, neither as its own nor as a further one (card p3-limits-server), none of `held`
/// (the live sessions' addresses, B6) and none given back a moment ago.
pub fn get_next_ip(db: &Database, held: &std::collections::HashSet<[u8; 4]>) -> Option<String> {
    let now = now();
    let recorded: std::collections::HashSet<[u8; 4]> = db.passwords.values().flat_map(PasswordEntry::addresses).collect();
    pool_addresses()
        .find(|address| !held.contains(address) && !recorded.contains(address) && !db.address_rests(address, now))
        .map(|address| std::net::Ipv4Addr::from(address).to_string())
}

impl Database {
    /// Card p3-panel-controls-2: the key under a new password. All it has goes with it, and the messages for it; not what the old
    /// password let in: the subscription link and the devices it is bound to. Returns the new password and the messages it had
    /// confirmed; none: no such key.
    pub fn renew_password(&mut self, old: &str) -> Option<(String, Vec<NoticeAckRow>)> {
        let mut entry = self.passwords.remove(old)?;
        entry.sub_uuid = random_uuid_v4();
        entry.bound.clear();
        self.unbound_at.retain(|(password, _), _| password != old);
        let new = loop {
            let new = random_password();
            if new != self.main_password && !self.passwords.contains_key(&new) {
                break new;
            }
        };
        let mut confirmed = Vec::new();
        for notice in self.notices.values_mut() {
            if let NoticeTo::Passwords(list) = &mut notice.to {
                list.iter_mut().filter(|password| *password == old).for_each(|password| *password = new.clone());
            }
            if notice.acks.remove(old) {
                notice.acks.insert(new.clone());
                confirmed.push(NoticeAckRow { notice_id: notice.id.clone(), password: new.clone(), rev: notice.rev });
            }
        }
        self.passwords.insert(new.clone(), entry);
        Some((new, confirmed))
    }

    /// Card p3-panel-controls-2: an address for a key. Keys whose term is over stay, and each keeps its address; only with none left
    /// does the one expired longest give its own up (none a session holds). It gets another when it connects again.
    pub fn take_ip(&mut self, held: &std::collections::HashSet<[u8; 4]>) -> Option<String> {
        if let Some(free) = get_next_ip(self, held) {
            return Some(free);
        }
        // swg-panel routes by address and hears of a change later
        if crate::swgpanel::run_by_swg() {
            return None;
        }
        let gives = self
            .passwords
            .iter()
            .filter(|(_, entry)| is_expired(entry) && entry.addresses().next().is_some() && !entry.addresses().any(|address| held.contains(&address)))
            .min_by_key(|(_, entry)| entry.expires_at)
            .map(|(key, _)| key.clone())?;
        let entry = self.passwords.get_mut(&gives)?;
        entry.ip.clear();
        entry.extra_ips.clear();
        get_next_ip(self, held)
    }
}

pub fn resolve_session_ip(db: &Database, session_password: &str) -> Option<String> {
    if secret_eq(session_password, &db.main_password) {
        return Some(owner_tunnel_ip());
    }
    db.passwords.get(session_password).and_then(|entry| {
        if !entry.ip.is_empty() {
            Some(entry.ip.clone())
        } else {
            None
        }
    })
}

const DATABASE_FILE: &str = "csqtt.db";
/// The count of clients the store holds, beside it: one line, a number (card p3-inspect-facts). The app's inspection of
/// a VPS reads it (deploy-bundle/inspect.sh, the store's `clients`) to say how many clients a server has — it cannot
/// read the database on a box with no sqlite3, and it installs nothing. A count and no more: no name, no password.
const CLIENT_COUNT_FILE: &str = "clients.count";
const LEGACY_DATABASE_FILE: &str = "passwords.json";
const LEGACY_DATABASE_IMPORTED_FILE: &str = "passwords.json.imported";
const LEGACY_DATABASE_FILES: [&str; 2] = [LEGACY_DATABASE_FILE, LEGACY_DATABASE_IMPORTED_FILE];

const DATABASE_SCHEMA: &str = "
CREATE TABLE IF NOT EXISTS meta (
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS counters (
    id              INTEGER PRIMARY KEY CHECK (id = 1),
    main_up_bytes   INTEGER NOT NULL DEFAULT 0,
    main_down_bytes INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS passwords (
    password       TEXT PRIMARY KEY,
    ip             TEXT    NOT NULL DEFAULT '',
    expires_at     INTEGER NOT NULL DEFAULT 0,
    down_bytes     INTEGER NOT NULL DEFAULT 0,
    up_bytes       INTEGER NOT NULL DEFAULT 0,
    vk_hash        TEXT    NOT NULL DEFAULT '',
    ports          TEXT    NOT NULL DEFAULT '',
    is_deactivated INTEGER NOT NULL DEFAULT 0,
    name           TEXT    NOT NULL DEFAULT '',
    vk_hashes      TEXT    NOT NULL DEFAULT '',
    vk_token_enabled INTEGER NOT NULL DEFAULT 0,
    dtls_port      INTEGER NOT NULL DEFAULT 0,
    wg_port        INTEGER NOT NULL DEFAULT 0,
    local_port     INTEGER NOT NULL DEFAULT 0,
    group_id       TEXT    NOT NULL DEFAULT '',
    routing_rule_id TEXT   NOT NULL DEFAULT '',
    sub_uuid       TEXT    NOT NULL DEFAULT '',
    workers        INTEGER,
    device_limit   INTEGER,
    extra_ips      TEXT    NOT NULL DEFAULT '',
    old_app_at     INTEGER,
    clock_off_at   INTEGER,
    wrap_at        INTEGER,
    no_word_at     INTEGER,
    no_id_at       INTEGER,
    bind_devices   INTEGER
);
CREATE TABLE IF NOT EXISTS bound_devices (
    password TEXT    NOT NULL,
    device   TEXT    NOT NULL,
    bound_at INTEGER NOT NULL,
    last_at  INTEGER NOT NULL,
    PRIMARY KEY (password, device)
);
CREATE TABLE IF NOT EXISTS local_proxy_profiles (
    id         TEXT PRIMARY KEY,
    sort_order INTEGER NOT NULL,
    name       TEXT    NOT NULL,
    port       INTEGER NOT NULL,
    username   TEXT    NOT NULL DEFAULT '',
    password   TEXT    NOT NULL DEFAULT '',
    fail_closed INTEGER NOT NULL DEFAULT 1,
    host       TEXT    NOT NULL DEFAULT '127.0.0.1'
);
CREATE TABLE IF NOT EXISTS local_proxy_state (
    id                INTEGER PRIMARY KEY CHECK (id = 1),
    active_profile_id TEXT NOT NULL DEFAULT ''
);
CREATE TABLE IF NOT EXISTS client_groups (
    id              TEXT PRIMARY KEY,
    name            TEXT NOT NULL,
    routing_rule_id TEXT NOT NULL DEFAULT '',
    admin_uuid      TEXT NOT NULL DEFAULT '',
    sub_uuid        TEXT NOT NULL DEFAULT '',
    workers         INTEGER,
    device_limit    INTEGER,
    bind_devices    INTEGER,
    vk_token        TEXT,
    vk_hashes       TEXT
);
CREATE TABLE IF NOT EXISTS routing_rules (
    id                   TEXT PRIMARY KEY,
    name                 TEXT NOT NULL,
    is_whitelist         INTEGER NOT NULL DEFAULT 0,
    packages_json        TEXT NOT NULL DEFAULT '[]',
    template_domains     INTEGER NOT NULL DEFAULT 0,
    direct_domains       TEXT NOT NULL DEFAULT '[]',
    domains_is_whitelist INTEGER NOT NULL DEFAULT 0,
    ip_is_whitelist      INTEGER NOT NULL DEFAULT 0,
    ips_json             TEXT NOT NULL DEFAULT '[]',
    forced               INTEGER NOT NULL DEFAULT 0,
    template_apps        INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS notices (
    id         TEXT PRIMARY KEY,
    rev        INTEGER NOT NULL,
    text       TEXT    NOT NULL,
    created_at INTEGER NOT NULL,
    expires_at INTEGER NOT NULL,
    to_kind    TEXT    NOT NULL DEFAULT 'all',
    to_value   TEXT    NOT NULL DEFAULT ''
);
CREATE TABLE IF NOT EXISTS notice_acks (
    notice_id TEXT    NOT NULL,
    password  TEXT    NOT NULL,
    rev       INTEGER NOT NULL,
    PRIMARY KEY (notice_id, password)
);
";

/// M-176: the database and its WAL files hold every client password; they are the owner's alone (0600), also when an
/// older version created them with the default mode. The process umask (main) covers files created later.
fn restrict_database_files(config_dir: &Path) {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        for suffix in ["", "-wal", "-shm"] {
            let file = config_dir.join(format!("{DATABASE_FILE}{suffix}"));
            if file.exists() {
                let _ = fs::set_permissions(&file, fs::Permissions::from_mode(0o600));
            }
        }
    }
    #[cfg(not(unix))]
    let _ = config_dir;
}

fn open_database_connection(config_dir: &Path) -> Result<Connection> {
    fs::create_dir_all(config_dir)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(config_dir, fs::Permissions::from_mode(0o700))?;
    }
    let path = config_dir.join(DATABASE_FILE);
    let connection = Connection::open(&path).with_context(|| format!("open {}", path.display()))?;
    connection
        .pragma_update(None, "journal_mode", "WAL")
        .context("enable WAL journal mode")?;
    restrict_database_files(config_dir);
    connection
        .pragma_update(None, "synchronous", "FULL")
        .context("set synchronous FULL")?;
    connection
        .execute_batch(DATABASE_SCHEMA)
        .with_context(|| format!("schema {}", path.display()))?;
    ensure_password_columns(&connection)?;
    ensure_local_proxy_columns(&connection)?;
    ensure_routing_rule_columns(&connection)?;
    ensure_client_group_columns(&connection)?;
    Ok(connection)
}

fn ensure_client_group_columns(connection: &Connection) -> Result<()> {
    let mut statement = connection
        .prepare("PRAGMA table_info(client_groups)")
        .context("prepare client_groups schema check")?;
    let columns = statement
        .query_map([], |row| row.get::<_, String>(1))
        .context("read client_groups schema")?
        .collect::<std::result::Result<Vec<_>, _>>()
        .context("collect client_groups schema")?;
    if !columns.iter().any(|column| column == "admin_uuid") {
        connection
            .execute(
                "ALTER TABLE client_groups ADD COLUMN admin_uuid TEXT NOT NULL DEFAULT ''",
                [],
            )
            .context("add admin_uuid column")?;
    }
    if !columns.iter().any(|column| column == "sub_uuid") {
        connection
            .execute(
                "ALTER TABLE client_groups ADD COLUMN sub_uuid TEXT NOT NULL DEFAULT ''",
                [],
            )
            .context("add sub_uuid column")?;
    }
    if !columns.iter().any(|column| column == "workers") {
        connection
            .execute("ALTER TABLE client_groups ADD COLUMN workers INTEGER", [])
            .context("add workers column")?;
    }
    // card p3-limits-server: NULL = the server's number
    if !columns.iter().any(|column| column == "device_limit") {
        connection
            .execute("ALTER TABLE client_groups ADD COLUMN device_limit INTEGER", [])
            .context("add group device_limit column")?;
    }
    // card p3-bind-per-key: NULL = the server's switch
    if !columns.iter().any(|column| column == "bind_devices") {
        connection
            .execute("ALTER TABLE client_groups ADD COLUMN bind_devices INTEGER", [])
            .context("add group bind_devices column")?;
    }
    if !columns.iter().any(|column| column == "vk_token") {
        connection
            .execute("ALTER TABLE client_groups ADD COLUMN vk_token TEXT", [])
            .context("add vk_token column")?;
    }
    if !columns.iter().any(|column| column == "vk_hashes") {
        connection
            .execute("ALTER TABLE client_groups ADD COLUMN vk_hashes TEXT", [])
            .context("add vk_hashes column")?;
    }
    Ok(())
}

fn ensure_routing_rule_columns(connection: &Connection) -> Result<()> {
    let mut statement = connection
        .prepare("PRAGMA table_info(routing_rules)")
        .context("prepare routing_rules schema check")?;
    let columns = statement
        .query_map([], |row| row.get::<_, String>(1))
        .context("read routing_rules schema")?
        .collect::<std::result::Result<Vec<_>, _>>()
        .context("collect routing_rules schema")?;
    if !columns
        .iter()
        .any(|column| column == "domains_is_whitelist")
    {
        connection
            .execute(
                "ALTER TABLE routing_rules ADD COLUMN domains_is_whitelist INTEGER NOT NULL DEFAULT 0",
                [],
            )
            .context("add domains_is_whitelist column")?;
    }
    if !columns.iter().any(|column| column == "ip_is_whitelist") {
        connection
            .execute(
                "ALTER TABLE routing_rules ADD COLUMN ip_is_whitelist INTEGER NOT NULL DEFAULT 0",
                [],
            )
            .context("add ip_is_whitelist column")?;
    }
    if !columns.iter().any(|column| column == "ips_json") {
        connection
            .execute(
                "ALTER TABLE routing_rules ADD COLUMN ips_json TEXT NOT NULL DEFAULT '[]'",
                [],
            )
            .context("add ips_json column")?;
    }
    if !columns.iter().any(|column| column == "forced") {
        connection
            .execute("ALTER TABLE routing_rules ADD COLUMN forced INTEGER NOT NULL DEFAULT 0", [])
            .context("add forced column")?;
    }
    if !columns.iter().any(|column| column == "template_apps") {
        connection
            .execute("ALTER TABLE routing_rules ADD COLUMN template_apps INTEGER NOT NULL DEFAULT 0", [])
            .context("add template_apps column")?;
    }
    Ok(())
}

/// 2.6.0: `fail_closed` (D7), on for every existing profile; `host` (M-19), the loopback for every existing profile.
fn ensure_local_proxy_columns(connection: &Connection) -> Result<()> {
    let mut statement = connection
        .prepare("PRAGMA table_info(local_proxy_profiles)")
        .context("prepare local proxy schema check")?;
    let columns = statement
        .query_map([], |row| row.get::<_, String>(1))
        .context("read local proxy schema")?
        .collect::<std::result::Result<Vec<_>, _>>()
        .context("collect local proxy schema")?;
    if !columns.iter().any(|column| column == "fail_closed") {
        connection
            .execute(
                "ALTER TABLE local_proxy_profiles ADD COLUMN fail_closed INTEGER NOT NULL DEFAULT 1",
                [],
            )
            .context("add fail_closed column")?;
    }
    if !columns.iter().any(|column| column == "host") {
        connection
            .execute(
                "ALTER TABLE local_proxy_profiles ADD COLUMN host TEXT NOT NULL DEFAULT '127.0.0.1'",
                [],
            )
            .context("add host column")?;
    }
    Ok(())
}

fn ensure_password_columns(connection: &Connection) -> Result<()> {
    let mut statement = connection
        .prepare("PRAGMA table_info(passwords)")
        .context("prepare password schema check")?;
    let columns = statement
        .query_map([], |row| row.get::<_, String>(1))
        .context("read password schema")?
        .collect::<std::result::Result<Vec<_>, _>>()
        .context("collect password schema")?;
    if !columns.iter().any(|column| column == "ip") {
        connection
            .execute(
                "ALTER TABLE passwords ADD COLUMN ip TEXT NOT NULL DEFAULT ''",
                [],
            )
            .context("add ip column")?;
    }
    if !columns.iter().any(|column| column == "vk_token_enabled") {
        connection
            .execute(
                "ALTER TABLE passwords ADD COLUMN vk_token_enabled INTEGER NOT NULL DEFAULT 0",
                [],
            )
            .context("add vk_token_enabled column")?;
    }
    if !columns.iter().any(|column| column == "group_id") {
        connection
            .execute(
                "ALTER TABLE passwords ADD COLUMN group_id TEXT NOT NULL DEFAULT ''",
                [],
            )
            .context("add group_id column")?;
    }
    if !columns.iter().any(|column| column == "routing_rule_id") {
        connection
            .execute(
                "ALTER TABLE passwords ADD COLUMN routing_rule_id TEXT NOT NULL DEFAULT ''",
                [],
            )
            .context("add routing_rule_id column")?;
    }
    if !columns.iter().any(|column| column == "sub_uuid") {
        connection
            .execute(
                "ALTER TABLE passwords ADD COLUMN sub_uuid TEXT NOT NULL DEFAULT ''",
                [],
            )
            .context("add sub_uuid column")?;
    }
    if !columns.iter().any(|column| column == "workers") {
        connection
            .execute("ALTER TABLE passwords ADD COLUMN workers INTEGER", [])
            .context("add workers column")?;
    }
    // B6b: NULL = the default limit, so a store from before B6 gives its passwords 3 (never named device_id: swg-noded
    // takes a store with that column for 2.1's)
    if !columns.iter().any(|column| column == "device_limit") {
        connection
            .execute("ALTER TABLE passwords ADD COLUMN device_limit INTEGER", [])
            .context("add device_limit column")?;
    }
    // card p3-limits-server: with a default, so that 2.6.0, which writes named columns, still adds rows to this store
    if !columns.iter().any(|column| column == "extra_ips") {
        connection
            .execute("ALTER TABLE passwords ADD COLUMN extra_ips TEXT NOT NULL DEFAULT ''", [])
            .context("add extra_ips column")?;
    }
    // card p3-ice-in-channel (and p3-server-panel-fixes' wrap_at): NULL = never seen; swg-noded reads the store by named
    // columns, so new ones are invisible to it; bind_devices (card p3-bind-per-key): NULL = the group's or the server's
    for column in ["old_app_at", "clock_off_at", "wrap_at", "no_word_at", "no_id_at", "bind_devices"] {
        if !columns.iter().any(|existing| existing == column) {
            connection
                .execute(&format!("ALTER TABLE passwords ADD COLUMN {column} INTEGER"), [])
                .with_context(|| format!("add {column} column"))?;
        }
    }
    // card p3-server-panel-fixes (the max review B's F2): the WRAP names start with the first start of a build that keeps
    // them, so the count's date starts again there — a store card 6 counted in for a week would otherwise say «no WRAP» for
    // days nobody counted (the panel says from when it counts while that is under 7 days old)
    if !columns.iter().any(|existing| existing == "wrap_at") {
        connection
            .execute("DELETE FROM meta WHERE key = 'ice_count_since'", [])
            .context("start the count again")?;
    }
    Ok(())
}

fn existing_row_keys(transaction: &rusqlite::Transaction<'_>, select: &str) -> Result<Vec<String>> {
    let mut statement = transaction
        .prepare(select)
        .with_context(|| format!("prepare {select}"))?;
    let rows = statement
        .query_map([], |row| row.get::<_, String>(0))
        .with_context(|| format!("query {select}"))?;
    rows.collect::<std::result::Result<Vec<_>, _>>()
        .with_context(|| format!("read {select}"))
}

fn write_database_snapshot(connection: &mut Connection, db: &Database) -> Result<()> {
    let transaction = connection
        .transaction()
        .context("begin database transaction")?;
    let auto_restart_interval_hours = db.auto_restart_interval_hours().to_string();
    for (key, value) in [
        ("main_password", db.main_password.as_str()),
        ("main_sub_uuid", db.main_sub_uuid.as_str()),
        ("main_vk_hashes", db.main_vk_hashes.as_str()),
        (
            "main_vk_token_enabled",
            if db.main_vk_token_enabled { "1" } else { "0" },
        ),
        ("dns", db.dns.as_str()),
        ("dns_provider", db.dns_provider.as_str()),
        (
            "auto_restart_interval_hours",
            auto_restart_interval_hours.as_str(),
        ),
        ("admin_id", db.admin_id.as_str()),
        ("bot_token", db.bot_token.as_str()),
        ("vk_access_token", db.vk_access_token.as_str()),
        ("vk_hashes", db.vk_hashes.as_str()),
        ("main_routing_rule_id", db.main_routing_rule_id.as_str()),
        ("default_routing_rule_id", db.default_routing_rule_id.as_str()),
        ("vk_calls", db.vk_calls.as_str()),
        ("teams_links", db.teams_links.as_str()),
        ("prov", db.prov.as_str()),
        ("dion_room", db.dion_room.as_str()),
    ] {
        transaction
            .execute(
                "INSERT INTO meta (key, value) VALUES (?1, ?2)
                 ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                rusqlite::params![key, value],
            )
            .context("write meta")?;
    }
    if let Some(w) = db.main_workers {
        transaction
            .execute(
                "INSERT INTO meta (key, value) VALUES ('main_workers', ?1)
                 ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                rusqlite::params![w.to_string()],
            )
            .context("write main_workers")?;
    } else {
        transaction
            .execute("DELETE FROM meta WHERE key = 'main_workers'", [])
            .context("clear main_workers")?;
    }
    if let Some(active) = db.logging_active {
        transaction
            .execute(
                "INSERT INTO meta (key, value) VALUES ('logging_active', ?1)
                 ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                rusqlite::params![if active { "1" } else { "0" }],
            )
            .context("write logging_active")?;
    } else {
        transaction
            .execute("DELETE FROM meta WHERE key = 'logging_active'", [])
            .context("clear logging_active")?;
    }
    // card p3-ice-in-channel: each row only while it says something (absent = never). The two switches always (card
    // p3-server-panel-fixes): "1" / "0", a missing row read as on — and "1" written, not left out, so a rollback to card
    // 6's build (which reads a missing `ice_lock` as off) still reads what the owner chose
    let optional_time = |time: Option<i64>| time.map(|at| at.to_string());
    let switch = |off: bool| Some(if off { "0" } else { "1" }.to_owned());
    for (key, value) in [
        ("ice_lock", switch(db.ice_lock_off)),
        ("dtls_only", switch(db.dtls_only_off)),
        ("net_dns", switch(db.net_dns_off)),
        ("ice_count_since", (db.ice_count_since != 0).then(|| db.ice_count_since.to_string())),
        ("ice_count_seen", (db.ice_count_seen != 0).then(|| db.ice_count_seen.to_string())),
        ("ice_unknown", (!db.ice_unknown.is_empty()).then(|| db.ice_unknown.clone())),
        ("main_old_app_at", optional_time(db.main_old_app_at)),
        ("main_clock_off_at", optional_time(db.main_clock_off_at)),
        ("main_wrap_at", optional_time(db.main_wrap_at)),
        ("device_limit", db.device_limit.map(|limit| limit.to_string())),
        // card p3-controls-server: a row only while something is on or set (none: off, as in a store from before)
        ("strict_apps", db.strict_apps.then(|| "1".to_owned())),
        ("bind_devices", db.bind_devices.then(|| "1".to_owned())),
        ("client_set", db.client_set.stored()),
        ("expired_seen", (db.expired_seen != 0).then(|| db.expired_seen.to_string())),
        ("words_since", (db.words_since != 0).then(|| db.words_since.to_string())),
        // card p3-address-rest: only where the node says from when its rules are; else the rest is 2 minutes, in memory
        (
            "given_back",
            (db.rules_at.is_some() && !db.address_given_back.is_empty())
                .then(|| serde_json::to_string(&db.address_given_back.iter().collect::<Vec<_>>()).unwrap_or_default()),
        ),
        // card p3-link-titles: only while not the default; an empty template is a row of its own (no titles)
        ("link_title", db.link_title.clone()),
        // card p3-swg-server: the accounts' state for the swg panel, only under --desired (empty otherwise: no row)
        ("vk_account", (!db.swg_vk_account.is_empty()).then(|| db.swg_vk_account.clone())),
        ("dion_account", (!db.swg_dion_account.is_empty()).then(|| db.swg_dion_account.clone())),
        ("made_link", (!db.swg_made_link.is_empty()).then(|| db.swg_made_link.clone())),
        ("restored", db.restored.as_ref().and_then(|restored| serde_json::to_string(restored).ok())),
    ] {
        match value {
            Some(value) => transaction
                .execute(
                    "INSERT INTO meta (key, value) VALUES (?1, ?2)
                     ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                    rusqlite::params![key, value],
                )
                .with_context(|| format!("write {key}"))?,
            None => transaction
                .execute("DELETE FROM meta WHERE key = ?1", rusqlite::params![key])
                .with_context(|| format!("clear {key}"))?,
        };
    }
    transaction
        .execute(
            "INSERT INTO counters (id, main_up_bytes, main_down_bytes) VALUES (1, ?1, ?2)
             ON CONFLICT(id) DO UPDATE SET
                main_up_bytes = excluded.main_up_bytes,
                main_down_bytes = excluded.main_down_bytes",
            rusqlite::params![db.main_up_bytes, db.main_down_bytes],
        )
        .context("write counters")?;
    for password in existing_row_keys(&transaction, "SELECT password FROM passwords")? {
        if !db.passwords.contains_key(&password) {
            transaction
                .execute(
                    "DELETE FROM passwords WHERE password = ?1",
                    rusqlite::params![password],
                )
                .with_context(|| format!("remove password {}", secret_tag(&password)))?;
        }
    }
    for group_id in existing_row_keys(&transaction, "SELECT id FROM client_groups")? {
        if !db.groups.contains_key(&group_id) {
            transaction
                .execute(
                    "DELETE FROM client_groups WHERE id = ?1",
                    rusqlite::params![group_id],
                )
                .with_context(|| format!("remove group {group_id}"))?;
        }
    }
    {
        let mut insert = transaction
            .prepare(
                "INSERT INTO client_groups (id, name, routing_rule_id, admin_uuid, sub_uuid, workers, vk_token, vk_hashes, device_limit, bind_devices)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10)
                 ON CONFLICT(id) DO UPDATE SET
                    name = excluded.name,
                    routing_rule_id = excluded.routing_rule_id,
                    admin_uuid = excluded.admin_uuid,
                    sub_uuid = excluded.sub_uuid,
                    workers = excluded.workers,
                    vk_token = excluded.vk_token,
                    vk_hashes = excluded.vk_hashes,
                    device_limit = excluded.device_limit,
                    bind_devices = excluded.bind_devices",
            )
            .context("prepare client_groups insert")?;
        for group in db.groups.values() {
            insert
                .execute(rusqlite::params![
                    group.id,
                    group.name,
                    group.routing_rule_id,
                    group.admin_uuid,
                    group.sub_uuid,
                    group.workers.map(|w| w as i64),
                    group.vk_token.as_deref(),
                    group.vk_hashes.as_deref(),
                    group.device_limit.map(i64::from),
                    group.bind_devices.map(i64::from),
                ])
                .with_context(|| format!("write group {}", group.id))?;
        }
    }
    for notice_id in existing_row_keys(&transaction, "SELECT id FROM notices")? {
        if !db.notices.contains_key(&notice_id) {
            transaction
                .execute("DELETE FROM notices WHERE id = ?1", rusqlite::params![notice_id])
                .with_context(|| format!("remove message {notice_id}"))?;
        }
    }
    {
        let mut insert = transaction
            .prepare(
                "INSERT INTO notices (id, rev, text, created_at, expires_at, to_kind, to_value)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)
                 ON CONFLICT(id) DO UPDATE SET
                    rev = excluded.rev,
                    text = excluded.text,
                    created_at = excluded.created_at,
                    expires_at = excluded.expires_at,
                    to_kind = excluded.to_kind,
                    to_value = excluded.to_value",
            )
            .context("prepare notices insert")?;
        for notice in db.notices.values() {
            let (kind, value) = match &notice.to {
                NoticeTo::All => ("all", String::new()),
                NoticeTo::Group(group) => ("group", group.clone()),
                NoticeTo::Passwords(list) => ("passwords", serde_json::to_string(list).unwrap_or_else(|_| "[]".to_owned())),
            };
            insert
                .execute(rusqlite::params![
                    notice.id,
                    i64::from(notice.rev),
                    notice.text,
                    notice.created_at,
                    notice.expires_at,
                    kind,
                    value,
                ])
                .with_context(|| format!("write message {}", notice.id))?;
        }
    }
    // S9: the acks themselves are written as they come (write_notice_acks); here only those of a message gone or edited go
    transaction
        .execute(
            "DELETE FROM notice_acks WHERE NOT EXISTS
                (SELECT 1 FROM notices n WHERE n.id = notice_acks.notice_id AND n.rev = notice_acks.rev)",
            [],
        )
        .context("drop the acks of messages gone or edited")?;
    for rule_id in existing_row_keys(&transaction, "SELECT id FROM routing_rules")? {
        if !db.routing_rules.contains_key(&rule_id) {
            transaction
                .execute(
                    "DELETE FROM routing_rules WHERE id = ?1",
                    rusqlite::params![rule_id],
                )
                .with_context(|| format!("remove routing rule {rule_id}"))?;
        }
    }
    {
        let mut insert = transaction
            .prepare(
                "INSERT INTO routing_rules (
                    id, name, is_whitelist, packages_json, template_domains, direct_domains,
                    domains_is_whitelist, ip_is_whitelist, ips_json, forced, template_apps
                 ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)
                 ON CONFLICT(id) DO UPDATE SET
                    name = excluded.name,
                    is_whitelist = excluded.is_whitelist,
                    packages_json = excluded.packages_json,
                    template_domains = excluded.template_domains,
                    direct_domains = excluded.direct_domains,
                    domains_is_whitelist = excluded.domains_is_whitelist,
                    ip_is_whitelist = excluded.ip_is_whitelist,
                    ips_json = excluded.ips_json,
                    forced = excluded.forced,
                    template_apps = excluded.template_apps",
            )
            .context("prepare routing_rules insert")?;
        for rule in db.routing_rules.values() {
            let pkgs = serde_json::to_string(&rule.packages).unwrap_or_else(|_| "[]".to_string());
            let domains =
                serde_json::to_string(&rule.direct_domains).unwrap_or_else(|_| "[]".to_string());
            let ips = serde_json::to_string(&rule.ips).unwrap_or_else(|_| "[]".to_string());
            insert
                .execute(rusqlite::params![
                    rule.id,
                    rule.name,
                    i64::from(rule.is_whitelist),
                    pkgs,
                    i64::from(rule.template_domains),
                    domains,
                    i64::from(rule.domains_is_whitelist),
                    i64::from(rule.ip_is_whitelist),
                    ips,
                    i64::from(rule.forced),
                    i64::from(rule.template_apps),
                ])
                .with_context(|| format!("write routing rule {}", rule.id))?;
        }
    }
    {
        let mut insert = transaction
            .prepare(
                "INSERT INTO passwords (
                    password, ip, expires_at, down_bytes, up_bytes,
                    vk_hash, ports, is_deactivated, name, vk_hashes, vk_token_enabled,
                    dtls_port, wg_port, local_port, group_id, routing_rule_id, sub_uuid, workers, device_limit,
                    old_app_at, clock_off_at, wrap_at, extra_ips, no_word_at, no_id_at, bind_devices
                ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15, ?16, ?17, ?18, ?19, ?20, ?21, ?22, ?23, ?24, ?25, ?26)
                ON CONFLICT(password) DO UPDATE SET
                    ip = excluded.ip,
                    expires_at = excluded.expires_at,
                    down_bytes = excluded.down_bytes,
                    up_bytes = excluded.up_bytes,
                    vk_hash = excluded.vk_hash,
                    ports = excluded.ports,
                    is_deactivated = excluded.is_deactivated,
                    name = excluded.name,
                    vk_hashes = excluded.vk_hashes,
                    vk_token_enabled = excluded.vk_token_enabled,
                    dtls_port = excluded.dtls_port,
                    wg_port = excluded.wg_port,
                    local_port = excluded.local_port,
                    group_id = excluded.group_id,
                    routing_rule_id = excluded.routing_rule_id,
                    sub_uuid = excluded.sub_uuid,
                    workers = excluded.workers,
                    device_limit = excluded.device_limit,
                    old_app_at = excluded.old_app_at,
                    clock_off_at = excluded.clock_off_at,
                    wrap_at = excluded.wrap_at,
                    extra_ips = excluded.extra_ips,
                    no_word_at = excluded.no_word_at,
                    no_id_at = excluded.no_id_at,
                    bind_devices = excluded.bind_devices",
            )
            .context("prepare passwords insert")?;
        for (password, entry) in &db.passwords {
            insert
                .execute(rusqlite::params![
                    password,
                    entry.ip,
                    entry.expires_at,
                    entry.down_bytes,
                    entry.up_bytes,
                    entry.vk_hash,
                    entry.ports,
                    i64::from(entry.is_deactivated),
                    entry.name,
                    entry.vk_hashes,
                    i64::from(entry.vk_token_enabled),
                    entry.dtls_port,
                    entry.wg_port,
                    entry.local_port,
                    entry.group_id,
                    entry.routing_rule_id,
                    entry.sub_uuid,
                    entry.workers.map(|w| w as i64),
                    entry.device_limit.map(i64::from),
                    entry.old_app_at,
                    entry.clock_off_at,
                    entry.wrap_at,
                    entry.extra_ips.join(","),
                    entry.no_word_at,
                    entry.no_id_at,
                    entry.bind_devices.map(i64::from),
                ])
                .with_context(|| format!("write password {}", secret_tag(password)))?;
        }
    }
    // card p3-controls-server: the bindings are few and only of keys that are bound: written anew, in the same transaction
    transaction.execute("DELETE FROM bound_devices", []).context("clear bound devices")?;
    {
        let mut insert = transaction
            .prepare("INSERT INTO bound_devices (password, device, bound_at, last_at) VALUES (?1, ?2, ?3, ?4)")
            .context("prepare bound_devices insert")?;
        for (password, entry) in &db.passwords {
            for bound in &entry.bound {
                insert
                    .execute(rusqlite::params![password, crate::owner_controls::device_hex(bound.device), bound.bound_at, bound.last_at])
                    .with_context(|| format!("write a bound device of {}", secret_tag(password)))?;
            }
        }
    }
    for profile_id in existing_row_keys(&transaction, "SELECT id FROM local_proxy_profiles")? {
        if !db
            .local_proxy
            .profiles
            .iter()
            .any(|profile| profile.id == profile_id)
        {
            transaction
                .execute(
                    "DELETE FROM local_proxy_profiles WHERE id = ?1",
                    rusqlite::params![profile_id],
                )
                .with_context(|| format!("remove local proxy profile {profile_id}"))?;
        }
    }
    {
        let mut insert = transaction
            .prepare(
                "INSERT INTO local_proxy_profiles (id, sort_order, name, port, username, password, fail_closed, host)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
                 ON CONFLICT(id) DO UPDATE SET
                    sort_order = excluded.sort_order,
                    name = excluded.name,
                    port = excluded.port,
                    username = excluded.username,
                    password = excluded.password,
                    fail_closed = excluded.fail_closed,
                    host = excluded.host",
            )
            .context("prepare local proxy profiles insert")?;
        for (sort_order, profile) in db.local_proxy.profiles.iter().enumerate() {
            insert
                .execute(rusqlite::params![
                    profile.id,
                    sort_order as i64,
                    profile.name,
                    profile.port,
                    profile.username,
                    profile.password,
                    i64::from(profile.fail_closed),
                    profile.host,
                ])
                .context("write local proxy profile")?;
        }
    }
    transaction
        .execute(
            "INSERT INTO local_proxy_state (id, active_profile_id) VALUES (1, ?1)
             ON CONFLICT(id) DO UPDATE SET active_profile_id = excluded.active_profile_id",
            rusqlite::params![db.local_proxy.active_profile_id],
        )
        .context("write local proxy state")?;
    transaction
        .commit()
        .context("commit database transaction")?;
    Ok(())
}

fn read_database_snapshot(config_dir: &Path) -> Result<Database> {
    let connection = open_database_connection(config_dir)?;
    let mut db = Database::default();
    {
        let mut meta = connection
            .prepare("SELECT key, value FROM meta")
            .context("prepare meta select")?;
        let mut rows = meta.query([]).context("read meta")?;
        while let Some(row) = rows.next()? {
            let key: String = row.get(0).context("read meta key")?;
            let value: String = row.get(1).context("read meta value")?;
            match key.as_str() {
                "main_password" => db.main_password = value,
                "main_sub_uuid" => db.main_sub_uuid = value,
                "main_vk_hashes" => db.main_vk_hashes = value,
                "main_vk_token_enabled" => db.main_vk_token_enabled = value == "1",
                "dns" => db.dns = value,
                "dns_provider" => db.dns_provider = value,
                "auto_restart_interval_hours" => {
                    if let Ok(hours) = value.parse::<u8>() {
                        db.auto_restart_interval_hours = Some(hours);
                    }
                }
                "admin_id" => db.admin_id = value,
                "bot_token" => db.bot_token = value,
                "vk_access_token" => db.vk_access_token = value,
                "vk_hashes" => db.vk_hashes = value,
                "main_routing_rule_id" => db.main_routing_rule_id = value,
                "default_routing_rule_id" => db.default_routing_rule_id = value,
                "vk_calls" => db.vk_calls = value,
                "teams_links" => db.teams_links = value,
                "prov" => db.prov = value,
                "dion_room" => db.dion_room = value,
                "vk_account" => db.swg_vk_account = value,
                "dion_account" => db.swg_dion_account = value,
                "made_link" => db.swg_made_link = value,
                "main_workers" => {
                    db.main_workers = value
                        .parse::<u32>()
                        .ok()
                        .and_then(|w| (3..=100).contains(&w).then_some(w));
                }
                "logging_active" => db.logging_active = Some(value == "1"),
                "ice_lock" => db.ice_lock_off = value == "0",
                "dtls_only" => db.dtls_only_off = value == "0",
                "net_dns" => db.net_dns_off = value == "0",
                "ice_count_since" => db.ice_count_since = value.parse().unwrap_or_default(),
                "ice_count_seen" => db.ice_count_seen = value.parse().unwrap_or_default(),
                "ice_unknown" => db.ice_unknown = value,
                "main_old_app_at" => db.main_old_app_at = value.parse().ok(),
                "main_clock_off_at" => db.main_clock_off_at = value.parse().ok(),
                "main_wrap_at" => db.main_wrap_at = value.parse().ok(),
                // a row that is no number is still a row: the one-time reading has been done
                "device_limit" => db.device_limit = Some(value.parse().unwrap_or(DEFAULT_DEVICE_LIMIT)),
                "strict_apps" => db.strict_apps = value == "1",
                "bind_devices" => db.bind_devices = value == "1",
                "client_set" => db.client_set = crate::owner_controls::ClientSet::from_stored(&value),
                "expired_seen" => db.expired_seen = value.parse().unwrap_or(0),
                "words_since" => db.words_since = value.parse().unwrap_or(0),
                "given_back" => {
                    let rows: Vec<([u8; 4], (i64, String))> = serde_json::from_str(&value).unwrap_or_default();
                    db.address_given_back = rows.into_iter().collect();
                }
                "link_title" => db.set_link_title(value),
                "restored" => db.restored = serde_json::from_str(&value).ok(),
                _ => {}
            }
        }
    }
    if let Ok((up_bytes, down_bytes)) = connection.query_row(
        "SELECT main_up_bytes, main_down_bytes FROM counters WHERE id = 1",
        [],
        |row| Ok((row.get::<_, i64>(0)?, row.get::<_, i64>(1)?)),
    ) {
        db.main_up_bytes = up_bytes;
        db.main_down_bytes = down_bytes;
    }
    {
        let mut select = connection
            .prepare(
                "SELECT password, ip, expires_at, down_bytes, up_bytes,
                        vk_hash, ports, is_deactivated, name, vk_hashes, vk_token_enabled,
                        dtls_port, wg_port, local_port, group_id, routing_rule_id, sub_uuid, workers, device_limit,
                        old_app_at, clock_off_at, wrap_at, extra_ips, no_word_at, no_id_at, bind_devices
                 FROM passwords",
            )
            .context("prepare passwords select")?;
        let mut rows = select.query([]).context("read passwords")?;
        while let Some(row) = rows.next()? {
            let password: String = row.get(0).context("read password key")?;
            let ip: String = row.get(1).unwrap_or_default();
            let sub_uuid: String = row.get(16).unwrap_or_default();
            let workers: Option<u32> = row
                .get::<_, Option<i64>>(17)
                .ok()
                .flatten()
                .and_then(|w| (3..=100).contains(&w).then_some(w as u32));
            let device_limit: Option<u32> = row
                .get::<_, Option<i64>>(18)
                .ok()
                .flatten()
                .and_then(|limit| u32::try_from(limit).ok())
                .filter(|limit| DEVICE_LIMIT_RANGE.contains(limit));
            let entry = PasswordEntry {
                ip,
                expires_at: row.get(2).context("read password expires_at")?,
                down_bytes: row.get(3).context("read password down_bytes")?,
                up_bytes: row.get(4).context("read password up_bytes")?,
                vk_hash: row.get(5).context("read password vk_hash")?,
                ports: row.get(6).context("read password ports")?,
                is_deactivated: row
                    .get::<_, i64>(7)
                    .context("read password is_deactivated")?
                    != 0,
                name: row.get(8).context("read password name")?,
                vk_hashes: row.get(9).context("read password vk_hashes")?,
                vk_token_enabled: row
                    .get::<_, i64>(10)
                    .context("read password vk_token_enabled")?
                    != 0,
                dtls_port: row.get(11).context("read password dtls_port")?,
                wg_port: row.get(12).context("read password wg_port")?,
                local_port: row.get(13).context("read password local_port")?,
                group_id: row.get(14).unwrap_or_default(),
                routing_rule_id: row.get(15).unwrap_or_default(),
                sub_uuid,
                workers,
                device_limit,
                old_app_at: row.get::<_, Option<i64>>(19).ok().flatten(),
                clock_off_at: row.get::<_, Option<i64>>(20).ok().flatten(),
                wrap_at: row.get::<_, Option<i64>>(21).ok().flatten(),
                extra_ips: row
                    .get::<_, String>(22)
                    .unwrap_or_default()
                    .split(',')
                    .map(str::trim)
                    .filter(|ip| !ip.is_empty())
                    .map(str::to_owned)
                    .collect(),
                no_word_at: row.get::<_, Option<i64>>(23).ok().flatten(),
                no_id_at: row.get::<_, Option<i64>>(24).ok().flatten(),
                bind_devices: row.get::<_, Option<i64>>(25).ok().flatten().map(|on| on != 0),
                bound: Vec::new(),
            };
            db.passwords.insert(password, entry);
        }
        // card p3-controls-server: a row whose key is gone (2.6.0, run on the store in between, deletes keys only) is dropped
        let mut select = connection
            .prepare("SELECT password, device, bound_at, last_at FROM bound_devices ORDER BY bound_at, device")
            .context("prepare bound_devices select")?;
        let mut rows = select.query([]).context("read bound_devices")?;
        while let Some(row) = rows.next()? {
            let password: String = row.get(0).context("read bound password")?;
            let device: String = row.get(1).context("read bound device")?;
            if let (Some(entry), Some(device)) = (db.passwords.get_mut(&password), crate::owner_controls::device_from_hex(&device)) {
                entry.bound.push(crate::owner_controls::BoundDevice {
                    device,
                    bound_at: row.get(2).context("read bound_at")?,
                    last_at: row.get(3).context("read bound last_at")?,
                });
            }
        }
        let mut names_by_group: std::collections::HashMap<
            String,
            std::collections::HashSet<String>,
        > = std::collections::HashMap::new();
        for (pass, entry) in db.passwords.iter_mut() {
            if pass == &db.main_password {
                if entry.name.trim().is_empty() || entry.name == "Главный пароль" {
                    entry.name = "Владелец".to_string();
                }
                continue;
            }
            let group_key = entry.group_id.trim().to_string();
            let group_names = names_by_group.entry(group_key).or_default();
            let trimmed = entry.name.trim();
            if trimmed.is_empty() || group_names.contains(&trimmed.to_lowercase()) {
                let new_name = generate_unique_client_name(group_names.iter().map(|s| s.as_str()));
                group_names.insert(new_name.to_lowercase());
                entry.name = new_name;
            } else {
                group_names.insert(trimmed.to_lowercase());
                entry.name = trimmed.to_string();
            }
        }
    }
    {
        let mut select = connection
            .prepare("SELECT id, name, routing_rule_id, admin_uuid, sub_uuid, workers, vk_token, vk_hashes, device_limit, bind_devices FROM client_groups")
            .context("prepare client_groups select")?;
        let mut rows = select.query([]).context("read client_groups")?;
        while let Some(row) = rows.next()? {
            let id: String = row.get(0).context("read group id")?;
            let name: String = row.get(1).context("read group name")?;
            let routing_rule_id: String = row.get(2).unwrap_or_default();
            let admin_uuid: String = row.get(3).unwrap_or_default();
            let mut sub_uuid: String = row.get(4).unwrap_or_default();
            if sub_uuid.trim().is_empty() {
                sub_uuid = random_uuid_v4();
            }
            let workers: Option<u32> = row
                .get::<_, Option<i64>>(5)
                .ok()
                .flatten()
                .and_then(|w| (3..=100).contains(&w).then_some(w as u32));
            let vk_token: Option<String> = row.get(6).ok().flatten();
            let vk_hashes: Option<String> = row.get(7).ok().flatten();
            let device_limit = row.get::<_, Option<i64>>(8).ok().flatten().and_then(|limit| u32::try_from(limit).ok());
            db.groups.insert(
                id.clone(),
                ClientGroup {
                    id,
                    name,
                    routing_rule_id,
                    admin_uuid,
                    sub_uuid,
                    workers,
                    device_limit: device_limit_in_range(device_limit),
                    bind_devices: row.get::<_, Option<i64>>(9).ok().flatten().map(|on| on != 0),
                    vk_token,
                    vk_hashes,
                },
            );
        }
    }
    {
        let mut select = connection
            .prepare(
                "SELECT id, name, is_whitelist, packages_json, template_domains, direct_domains,
                        domains_is_whitelist, ip_is_whitelist, ips_json, forced, template_apps
                 FROM routing_rules",
            )
            .context("prepare routing_rules select")?;
        let mut rows = select.query([]).context("read routing_rules")?;
        while let Some(row) = rows.next()? {
            let id: String = row.get(0).context("read rule id")?;
            let name: String = row.get(1).context("read rule name")?;
            let is_whitelist: bool = row.get::<_, i64>(2).context("read rule is_whitelist")? != 0;
            let pkgs_str: String = row.get(3).unwrap_or_default();
            let template_domains: bool = row.get::<_, i64>(4).unwrap_or(0) != 0;
            let domains_str: String = row.get(5).unwrap_or_default();
            let domains_is_whitelist: bool = row.get::<_, i64>(6).unwrap_or(0) != 0;
            let ip_is_whitelist: bool = row.get::<_, i64>(7).unwrap_or(0) != 0;
            let ips_str: String = row.get(8).unwrap_or_default();
            let packages: Vec<String> = serde_json::from_str(&pkgs_str).unwrap_or_default();
            let direct_domains: Vec<String> =
                serde_json::from_str(&domains_str).unwrap_or_default();
            let ips: Vec<String> = serde_json::from_str(&ips_str).unwrap_or_default();
            db.routing_rules.insert(
                id.clone(),
                RoutingRule {
                    id,
                    name,
                    is_whitelist,
                    packages,
                    template_domains,
                    direct_domains,
                    domains_is_whitelist,
                    ip_is_whitelist,
                    ips,
                    forced: row.get::<_, i64>(9).unwrap_or(0) != 0,
                    template_apps: row.get::<_, i64>(10).unwrap_or(0) != 0,
                },
            );
        }
    }
    {
        let mut select = connection
            .prepare("SELECT id, rev, text, created_at, expires_at, to_kind, to_value FROM notices")
            .context("prepare notices select")?;
        let mut rows = select.query([]).context("read notices")?;
        while let Some(row) = rows.next()? {
            let id: String = row.get(0).context("read message id")?;
            let kind: String = row.get(5).unwrap_or_default();
            let value: String = row.get(6).unwrap_or_default();
            let to = match kind.as_str() {
                "group" => NoticeTo::Group(value),
                "passwords" => NoticeTo::Passwords(serde_json::from_str(&value).unwrap_or_default()),
                _ => NoticeTo::All,
            };
            let notice = Notice {
                id: id.clone(),
                rev: u32::try_from(row.get::<_, i64>(1).unwrap_or(1)).unwrap_or(1),
                text: row.get(2).unwrap_or_default(),
                created_at: row.get(3).unwrap_or_default(),
                expires_at: row.get(4).unwrap_or_default(),
                to,
                acks: BTreeSet::new(),
            };
            db.notices.insert(id, notice);
        }
        // the acks of the rev each message holds; a row of another rev (one that slipped past an edit) is no ack
        let mut acks = connection
            .prepare(
                "SELECT a.notice_id, a.password FROM notice_acks a
                 JOIN notices n ON n.id = a.notice_id AND n.rev = a.rev",
            )
            .context("prepare notice_acks select")?;
        let mut rows = acks.query([]).context("read notice_acks")?;
        while let Some(row) = rows.next()? {
            let id: String = row.get(0).context("read ack message")?;
            let password: String = row.get(1).context("read ack password")?;
            if let Some(notice) = db.notices.get_mut(&id) {
                notice.acks.insert(password);
            }
        }
    }
    {
        let mut select = connection
            .prepare(
                "SELECT id, name, port, username, password, fail_closed, host
                 FROM local_proxy_profiles ORDER BY sort_order",
            )
            .context("prepare local proxy profiles select")?;
        let mut rows = select.query([]).context("read local proxy profiles")?;
        while let Some(row) = rows.next()? {
            db.local_proxy.profiles.push(LocalProxyProfile {
                id: row.get(0).context("read profile id")?,
                name: row.get(1).context("read profile name")?,
                port: row.get(2).context("read profile port")?,
                username: row.get(3).context("read profile username")?,
                password: row.get(4).context("read profile password")?,
                fail_closed: row.get::<_, i64>(5).context("read profile fail_closed")? != 0,
                host: row.get(6).context("read profile host")?,
            });
        }
    }
    if let Ok(active_profile_id) = connection.query_row(
        "SELECT active_profile_id FROM local_proxy_state WHERE id = 1",
        [],
        |row| row.get::<_, String>(0),
    ) {
        db.local_proxy.active_profile_id = active_profile_id;
    }
    db.local_proxy.normalize();
    db.bot_token.clear();
    db.admin_id.clear();
    if crate::swgpanel::run_by_swg() {
        db.rules_at = crate::swgpanel_desired::rules_at(config_dir);
    }
    Ok(db)
}

/// Whether a server's store is in this directory: the SQLite file, or a 2.0.0 or 2.1 JSON one load_database imports. Without
/// one, load_database starts an empty store, which `--read-store` must never report as a server's (P2 Bsrv).
pub fn holds_store(config_dir: &Path) -> bool {
    std::iter::once(DATABASE_FILE).chain(LEGACY_DATABASE_FILES).any(|name| config_dir.join(name).is_file())
}

pub fn load_database(config_dir: &Path) -> Result<Database> {
    let _guard = DATABASE_SAVE_LOCK
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    let database_exists = config_dir.join(DATABASE_FILE).exists();
    let legacy_paths: Vec<PathBuf> = LEGACY_DATABASE_FILES
        .iter()
        .map(|name| config_dir.join(name))
        .filter(|path| path.exists())
        .collect();
    if database_exists {
        let mut db = read_database_snapshot(config_dir)?;
        repair_loaded_database(config_dir, &mut db)?;
        if !legacy_paths.is_empty() {
            eprintln!(
                "[DB] Ignoring {} retired JSON database file(s); {DATABASE_FILE} is authoritative",
                legacy_paths.len()
            );
        }
        return Ok(db);
    }
    if legacy_paths.is_empty() {
        return Ok(Database::default());
    }

    let mut legacy_databases = Vec::with_capacity(legacy_paths.len());
    for legacy_path in &legacy_paths {
        let data =
            fs::read(legacy_path).with_context(|| format!("read {}", legacy_path.display()))?;
        let mut legacy: Database = serde_json::from_slice(&data)
            .with_context(|| format!("parse {}", legacy_path.display()))?;
        legacy.bot_token.clear();
        legacy.admin_id.clear();
        legacy.web_sessions.clear();
        legacy.local_proxy.normalize();
        legacy_databases.push(legacy);
    }

    let mut connection = open_database_connection(config_dir)?;
    for legacy in &legacy_databases {
        import_legacy_database_rows(&mut connection, legacy)
            .context("commit legacy JSON rows into SQLite")?;
    }
    drop(connection);

    let mut db = read_database_snapshot(config_dir)?;
    for legacy in &legacy_databases {
        verify_legacy_database_rows(&db, legacy)
            .context("verify legacy JSON import into SQLite")?;
    }
    repair_loaded_database(config_dir, &mut db)?;

    for legacy_path in &legacy_paths {
        fs::remove_file(legacy_path)
            .with_context(|| format!("remove retired legacy database {}", legacy_path.display()))?;
    }
    eprintln!(
        "[DB] Imported {} retired JSON database file(s) into {DATABASE_FILE} and removed them",
        legacy_paths.len()
    );
    Ok(db)
}

impl Database {
    /// M-169: a VK token stored by an older server (the server's own and any group's) is dropped. Links used to carry it
    /// to participants; since 2.6.0 they carry the owner's hashes instead. Returns how many were dropped.
    pub fn forget_vk_tokens(&mut self) -> usize {
        let mut forgotten = 0;
        if !self.vk_access_token.is_empty() {
            self.vk_access_token.clear();
            forgotten += 1;
        }
        for group in self.groups.values_mut() {
            if group.vk_token.take().is_some_and(|token| !token.is_empty()) {
                forgotten += 1;
            }
        }
        forgotten
    }
}

fn repair_loaded_database(config_dir: &Path, db: &mut Database) -> Result<()> {
    let repairs = db.repair_stale_password_bindings();
    let forgotten = db.forget_vk_tokens();
    if repairs.is_empty() && forgotten == 0 {
        return Ok(());
    }
    let mut connection = open_database_connection(config_dir)?;
    write_database_snapshot(&mut connection, db)?;
    if forgotten > 0 {
        eprintln!(
            "[DB] removed {forgotten} stored VK token(s): since 2.6.0 the server never stores or hands out a VK token; \
             token-mode participants get the owner's VK hashes"
        );
    }
    if repairs.is_empty() {
        return Ok(());
    }
    const LOG_LIMIT: usize = 16;
    let shown = repairs
        .iter()
        .take(LOG_LIMIT)
        .map(String::as_str)
        .collect::<Vec<_>>()
        .join("; ");
    let hidden = repairs.len().saturating_sub(LOG_LIMIT);
    let suffix = if hidden > 0 {
        format!(" (+{hidden} more)")
    } else {
        String::new()
    };
    eprintln!(
        "[DB] WARN repaired {} stale password binding change(s) in {DATABASE_FILE}: {shown}{suffix}",
        repairs.len()
    );
    Ok(())
}

fn import_legacy_database_rows(connection: &mut Connection, legacy: &Database) -> Result<()> {
    let transaction = connection
        .transaction()
        .context("begin legacy JSON import transaction")?;

    for (key, value) in [
        ("main_password", legacy.main_password.as_str()),
        ("dns", legacy.dns.as_str()),
        ("vk_access_token", legacy.vk_access_token.as_str()),
        ("vk_hashes", legacy.vk_hashes.as_str()),
        ("main_routing_rule_id", legacy.main_routing_rule_id.as_str()),
    ] {
        transaction
            .execute(
                "INSERT INTO meta (key, value) VALUES (?1, ?2)
                 ON CONFLICT(key) DO UPDATE SET value =
                    CASE WHEN meta.value = '' THEN excluded.value ELSE meta.value END",
                rusqlite::params![key, value],
            )
            .with_context(|| format!("merge legacy meta {key}"))?;
    }
    if let Some(active) = legacy.logging_active {
        transaction
            .execute(
                "INSERT INTO meta (key, value) VALUES ('logging_active', ?1)
                 ON CONFLICT(key) DO NOTHING",
                rusqlite::params![if active { "1" } else { "0" }],
            )
            .context("merge legacy logging_active")?;
    }
    transaction
        .execute(
            "INSERT INTO counters (id, main_up_bytes, main_down_bytes) VALUES (1, ?1, ?2)
             ON CONFLICT(id) DO UPDATE SET
                main_up_bytes = MAX(counters.main_up_bytes, excluded.main_up_bytes),
                main_down_bytes = MAX(counters.main_down_bytes, excluded.main_down_bytes)",
            rusqlite::params![legacy.main_up_bytes, legacy.main_down_bytes],
        )
        .context("merge legacy main traffic counters")?;

    {
        let mut insert = transaction
            .prepare(
                "INSERT INTO passwords (
                    password, ip, expires_at, down_bytes, up_bytes,
                    vk_hash, ports, is_deactivated, name, vk_hashes, vk_token_enabled,
                    dtls_port, wg_port, local_port
                ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14)
                ON CONFLICT(password) DO NOTHING",
            )
            .context("prepare legacy passwords import")?;
        for (password, entry) in &legacy.passwords {
            insert
                .execute(rusqlite::params![
                    password,
                    entry.ip,
                    entry.expires_at,
                    entry.down_bytes,
                    entry.up_bytes,
                    entry.vk_hash,
                    entry.ports,
                    i64::from(entry.is_deactivated),
                    entry.name,
                    entry.vk_hashes,
                    i64::from(entry.vk_token_enabled),
                    entry.dtls_port,
                    entry.wg_port,
                    entry.local_port,
                ])
                .with_context(|| format!("merge legacy password {}", secret_tag(password)))?;
        }
    }
    {
        let mut insert = transaction
            .prepare(
                "INSERT INTO local_proxy_profiles (id, sort_order, name, port, username, password)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6)
                 ON CONFLICT(id) DO NOTHING",
            )
            .context("prepare legacy proxy profiles import")?;
        for (sort_order, profile) in legacy.local_proxy.profiles.iter().enumerate() {
            insert
                .execute(rusqlite::params![
                    profile.id,
                    sort_order as i64,
                    profile.name,
                    profile.port,
                    profile.username,
                    profile.password,
                ])
                .with_context(|| format!("merge legacy proxy profile {}", profile.id))?;
        }
    }
    if !legacy.local_proxy.active_profile_id.is_empty() {
        transaction
            .execute(
                "INSERT INTO local_proxy_state (id, active_profile_id) VALUES (1, ?1)
                 ON CONFLICT(id) DO UPDATE SET active_profile_id =
                    CASE WHEN local_proxy_state.active_profile_id = ''
                         THEN excluded.active_profile_id
                         ELSE local_proxy_state.active_profile_id END",
                rusqlite::params![legacy.local_proxy.active_profile_id],
            )
            .context("merge legacy active proxy profile")?;
    }
    transaction
        .commit()
        .context("commit legacy JSON import transaction")?;
    Ok(())
}

fn verify_legacy_database_rows(sqlite: &Database, legacy: &Database) -> Result<()> {
    if !legacy.main_password.is_empty()
        && !sqlite.main_password.is_empty()
        && sqlite.main_password != legacy.main_password
    {
        bail!("legacy main password conflicts with existing SQLite state");
    }
    for (password, legacy_entry) in &legacy.passwords {
        let Some(sqlite_entry) = sqlite.passwords.get(password) else {
            bail!(
                "legacy password {} is missing after import",
                secret_tag(password)
            );
        };
        if !legacy_password_matches(sqlite_entry, legacy_entry) {
            bail!(
                "legacy password {} conflicts with existing SQLite state",
                secret_tag(password)
            );
        }
    }
    Ok(())
}

fn legacy_password_matches(sqlite: &PasswordEntry, legacy: &PasswordEntry) -> bool {
    sqlite.ip == legacy.ip
        && sqlite.expires_at == legacy.expires_at
        && sqlite.vk_hash == legacy.vk_hash
        && sqlite.ports == legacy.ports
        && sqlite.is_deactivated == legacy.is_deactivated
        && (sqlite.name == legacy.name || legacy.name.trim().is_empty())
        && sqlite.vk_hashes == legacy.vk_hashes
        && sqlite.vk_token_enabled == legacy.vk_token_enabled
        && sqlite.dtls_port == legacy.dtls_port
        && sqlite.wg_port == legacy.wg_port
        && sqlite.local_port == legacy.local_port
}

/// Writes [CLIENT_COUNT_FILE] when the count it holds is another: at every start (`save_database`) and with every
/// snapshot of the store, under `DATABASE_SAVE_LOCK` as they are. A failure is said and nothing more: the store itself
/// is written, and the inspection shows no count for a server whose file it cannot read.
fn write_client_count(config_dir: &Path, clients: usize) {
    let path = config_dir.join(CLIENT_COUNT_FILE);
    let text = format!("{clients}\n");
    if fs::read_to_string(&path).is_ok_and(|current| current == text) {
        return;
    }
    let temporary = config_dir.join(format!("{CLIENT_COUNT_FILE}.tmp"));
    if let Err(error) = fs::write(&temporary, &text).and_then(|()| fs::rename(&temporary, &path)) {
        eprintln!("[DB] {CLIENT_COUNT_FILE}: {error}");
    }
}

fn persist_database_update(
    config_dir: &Path,
    connection: &mut Option<Connection>,
    update: PersistenceUpdate,
) -> Result<()> {
    let _guard = DATABASE_SAVE_LOCK
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    if connection.is_none() {
        *connection = Some(open_database_connection(config_dir)?);
    }
    let connection = connection
        .as_mut()
        .expect("database connection initialized");
    match update {
        PersistenceUpdate::Snapshot(snapshot) => {
            write_database_snapshot(connection, &snapshot)?;
            write_client_count(config_dir, snapshot.passwords.len());
            Ok(())
        }
        PersistenceUpdate::Traffic(traffic) => write_traffic(connection, &traffic),
        PersistenceUpdate::NoticeAcks(acks) => write_notice_acks(connection, &acks),
    }
}

/// S9: an ack row per password and message, its rev the one it confirmed
fn write_notice_acks(connection: &mut Connection, acks: &[NoticeAckRow]) -> Result<()> {
    let transaction = connection.transaction().context("begin notice ack transaction")?;
    {
        let mut insert = transaction
            .prepare(
                "INSERT INTO notice_acks (notice_id, password, rev) VALUES (?1, ?2, ?3)
                 ON CONFLICT(notice_id, password) DO UPDATE SET rev = excluded.rev",
            )
            .context("prepare notice_acks insert")?;
        for ack in acks {
            insert
                .execute(rusqlite::params![ack.notice_id, ack.password, i64::from(ack.rev)])
                .with_context(|| format!("write the ack of message {}", ack.notice_id))?;
        }
    }
    transaction.commit().context("commit notice acks")
}

pub fn save_database(config_dir: &Path, db: &Database) -> Result<()> {
    let _guard = DATABASE_SAVE_LOCK
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    let mut connection = open_database_connection(config_dir)?;
    write_database_snapshot(&mut connection, db)?;
    write_client_count(config_dir, db.passwords.len());
    Ok(())
}

fn write_traffic(connection: &mut Connection, traffic: &TrafficSnapshot) -> Result<()> {
    if traffic.is_empty() {
        return Ok(());
    }
    let transaction = connection
        .transaction()
        .context("begin traffic persistence transaction")?;

    if let Some(main) = traffic.main {
        transaction
            .execute(
                "INSERT INTO counters (id, main_up_bytes, main_down_bytes) VALUES (1, ?1, ?2)
                 ON CONFLICT(id) DO UPDATE SET
                    main_up_bytes = excluded.main_up_bytes,
                    main_down_bytes = excluded.main_down_bytes",
                rusqlite::params![main.up_bytes, main.down_bytes],
            )
            .context("write main traffic counters")?;
    }
    for (password, counters) in &traffic.passwords {
        transaction
            .execute(
                "UPDATE passwords SET up_bytes = ?2, down_bytes = ?3 WHERE password = ?1",
                rusqlite::params![password, counters.up_bytes, counters.down_bytes],
            )
            .with_context(|| format!("write traffic for password {}", secret_tag(password)))?;
    }
    transaction
        .commit()
        .context("commit traffic persistence transaction")?;
    Ok(())
}

#[cfg(test)]
mod tests {
    #[test]
    fn import_never_hands_out_a_taken_address() {
        let mut db = Database::default();
        let entry = |ip: &str| PasswordEntry { ip: ip.to_owned(), ..Default::default() };
        db.passwords.insert("existing".into(), entry("10.66.67.3"));
        let none = std::collections::HashSet::new();
        // a free in-pool address is kept
        assert_eq!(super::import_ip(&mut db, "10.66.67.40", &none), "10.66.67.40");
        // a taken one, or one from another subnet, gets the next free address
        assert_eq!(super::import_ip(&mut db, "10.66.67.3", &none), "10.66.67.4");
        assert_eq!(super::import_ip(&mut db, "10.66.68.9", &none), "10.66.67.4");
        // an earlier client of the same import counts as taken
        db.passwords.insert("imported-1".into(), entry("10.66.67.4"));
        assert_eq!(super::import_ip(&mut db, "10.66.67.4", &none), "10.66.67.5");
        // B6: so does an address a live session holds — a password's second device holds one no row records
        let held = std::collections::HashSet::from([[10, 66, 67, 5], [10, 66, 67, 40]]);
        assert_eq!(super::import_ip(&mut db, "10.66.67.40", &held), "10.66.67.6");
        assert_eq!(super::get_next_ip(&db, &held).as_deref(), Some("10.66.67.6"));
        assert_eq!(super::get_next_ip(&db, &none).as_deref(), Some("10.66.67.5"));
    }

    #[test]
    fn ip_in_pool_is_this_servers_pool_only() {
        // stock config (no --tun-addr): 10.66.67.3–.250
        assert!(super::ip_in_pool("10.66.67.3") && super::ip_in_pool("10.66.67.250"));
        for bad in ["", "10.66.67.1", "10.66.67.2", "10.66.67.251", "10.66.68.3", "fd66:67::3", "junk"] {
            assert!(!super::ip_in_pool(bad), "{bad}");
        }
    }

    use super::{
        Database, DatabasePersistence, NOTICE_ID_MAX, NOTICE_TEXT_MAX, NOTICES_LIVE_MAX, Notice, NoticeAckRow, NoticeTo,
        PasswordEntry, PersistenceQueue, PersistenceUpdate, TrafficCounters, TrafficSnapshot, clean_notice_text,
        load_database, new_notice_id, now, save_database, valid_notice_id,
    };
    use std::collections::{BTreeMap, BTreeSet};

    #[test]
    fn dns_survives_database_restart() {
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-dns-test-{unique}"));
        let database = Database {
            dns: "9.9.9.9,149.112.112.112".to_owned(),
            dns_provider: "custom".to_owned(),
            ..Database::default()
        };

        save_database(&directory, &database).expect("save database");
        let restored = load_database(&directory).expect("load database");

        assert_eq!(restored.dns, database.dns);
        assert_eq!(restored.dns_provider, database.dns_provider);
        let _ = std::fs::remove_dir_all(directory);
    }

    fn rule(packages: &[&str]) -> super::RoutingRule {
        super::RoutingRule {
            id: "rule_x".to_owned(),
            name: "x".to_owned(),
            packages: packages.iter().map(|p| (*p).to_owned()).collect(),
            ..Default::default()
        }
    }

    #[test]
    fn routing_rule_save_rejects_bad_package() {
        // the client's own cases (ServerRoutingRule.kt isRoutingPackageName)
        for good in ["org.telegram.messenger", "com.example", "_x.y_1", "A.b"] {
            assert!(super::is_routing_package_name(good), "{good}");
        }
        for bad in ["com.example.", ".com", "com..x", "1com.x", "com.ex-ample", "com.пример", "com x", ""] {
            assert!(!super::is_routing_package_name(bad), "{bad}");
        }
        assert!(!super::is_routing_package_name(&"a".repeat(256)));
        // at save: tidied as the client reads it, then the first bad name named
        let mut tidy = rule(&["  org.telegram.messenger ", "", "org.telegram.messenger", "com.vk"]);
        tidy.check_for_save().unwrap();
        assert_eq!(tidy.packages, ["org.telegram.messenger", "com.vk"]);
        let mut typo = rule(&["org.telegram.messenger", "com.example."]);
        let message = typo.check_for_save().unwrap_err();
        assert!(message.contains("«com.example.»"), "{message}");
    }

    #[test]
    fn routing_rule_save_caps_count() {
        let mut big = rule(&[]);
        big.ips = (0..=super::ROUTING_LIST_MAX).map(|i| format!("10.{}.{}.0/24", i / 256, i % 256)).collect();
        let message = big.check_for_save().unwrap_err();
        assert!(message.contains("адресов") && message.contains("4097"), "{message}");
        // 4096 after tidying is fine: repeats do not count
        let mut repeats = rule(&[]);
        repeats.direct_domains = (0..super::ROUTING_LIST_MAX).map(|i| format!("d{i}.ru")).collect();
        repeats.direct_domains.extend(["d0.ru".to_owned(), " d1.ru".to_owned(), String::new()]);
        repeats.check_for_save().unwrap();
        assert_eq!(repeats.direct_domains.len(), super::ROUTING_LIST_MAX);
    }

    #[test]
    fn stored_bad_rule_is_cleaned_on_send() {
        // a rule stored before 2.6.0 (or from --desired, or an import) with a typo and an oversized list
        let mut stored = rule(&["org.telegram.messenger", "com.example.", "com.vk", " com.vk "]);
        stored.ips = (0..super::ROUTING_LIST_MAX + 10).map(|i| format!("10.{}.{}.1", i / 256, i % 256)).collect();
        let (sent, cleaning) = stored.cleaned_for_client();
        assert_eq!(sent.packages, ["org.telegram.messenger", "com.vk"]);
        assert_eq!(sent.ips.len(), super::ROUTING_LIST_MAX);
        assert_eq!(cleaning, super::RuleCleaning::Dropped(1 + 10), "the bad name and the ten over the cap; the repeat is the client's to drop");
        // what is sent is what the client accepts
        let mut check = sent.clone();
        check.check_for_save().unwrap();
        // a clean rule goes out as stored
        let clean = rule(&["com.vk"]);
        assert_eq!(clean.cleaned_for_client(), (clean.clone(), super::RuleCleaning::None));
        // an apps whitelist with no valid name is never sent empty: the client would widen it to every app (review F1)
        let mut only_bad = rule(&["https://play.google.com/store/apps/details?id=org.telegram.messenger"]);
        only_bad.is_whitelist = true;
        let (sent, cleaning) = only_bad.cleaned_for_client();
        assert_eq!(cleaning, super::RuleCleaning::WhitelistAllInvalid);
        assert_eq!(sent.packages, only_bad.packages, "sent as stored, so the client refuses it, as 2.5.3 did");
        // a blacklist may lose all its names: an empty blacklist excludes nothing, as invalid names excluded nothing
        let mut bad_blacklist = rule(&["com.ex-ample"]);
        bad_blacklist.is_whitelist = false;
        assert_eq!(bad_blacklist.cleaned_for_client().1, super::RuleCleaning::Dropped(1));
        // an empty whitelist stays as the owner saved it (the client's device-wide rule)
        let mut empty_white = rule(&[]);
        empty_white.is_whitelist = true;
        assert_eq!(empty_white.cleaned_for_client(), (empty_white.clone(), super::RuleCleaning::None));
    }

    /// Card p3-panel-controls-2: the ready list goes out with the rule's own apps, and only where the named apps go past the VPN.
    #[test]
    fn the_ready_list_of_apps_is_sent_with_the_rule() {
        let list: Vec<&str> = super::template_apps().collect();
        assert!(list.len() > 50 && list.iter().all(|name| super::is_routing_package_name(name)), "{list:?}");
        assert_eq!(list.iter().collect::<std::collections::HashSet<_>>().len(), list.len());
        let mut own = rule(&["com.example", list[0]]);
        let before = serde_json::to_string(&own).unwrap();
        assert!(!before.contains("template_apps"), "an older rule reads as it was");
        own.template_apps = true;
        let (sent, cleaning) = own.cleaned_for_client();
        assert_eq!(cleaning, super::RuleCleaning::None);
        assert_eq!(sent.packages, [&["com.example", list[0]], &list[1..]].concat());
        // nothing but the list is a rule; «Только список» has none
        let mut only = super::RoutingRule { template_apps: true, forced: true, ..rule(&[]) };
        only.check_for_save().unwrap();
        assert!(only.template_apps);
        only.is_whitelist = true;
        assert!(only.check_for_save().is_err() && !only.template_apps);
        let stored = super::RoutingRule { template_apps: true, is_whitelist: true, ..rule(&["com.example"]) };
        assert_eq!(stored.cleaned_for_client().0.packages, ["com.example"]);
        let mut long = super::RoutingRule { template_apps: true, ..rule(&[]) };
        long.packages = (0..super::ROUTING_LIST_MAX).map(|i| format!("com.a{i}")).collect();
        assert!(long.check_for_save().is_err());
        assert_eq!(long.cleaned_for_client().0.packages.len(), super::ROUTING_LIST_MAX);
    }

    #[test]
    fn proxy_host_defaults_to_loopback() {
        // a profile from before M-19 (its JSON, the TPROXY child's bootstrap, has no host) dials the loopback
        let old: super::LocalProxyProfile = serde_json::from_str(r#"{"id":"x","name":"x","port":1080}"#).unwrap();
        assert_eq!(old.host, "127.0.0.1");
        assert_eq!(old.socks_addr(), "127.0.0.1:1080".parse().unwrap());
    }

    #[test]
    fn the_servers_teams_links_round_trip_through_the_store() {
        let unique = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default().as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-teams-links-test-{unique}"));
        let mut database = Database::default();
        database.teams_links = "https://calls.myteam.mail.ru/join/abcdefghijklmnop1,https://calls.myteam.mail.ru/join/abcdefghijklmnop2".to_owned();
        save_database(&directory, &database).expect("save database");
        assert_eq!(load_database(&directory).expect("load database").teams_links, database.teams_links);
        let _ = std::fs::remove_dir_all(&directory);
    }

    /// Card p3-link-titles (S11, D2): the one rule of a title — tokens in one pass, whitespace squeezed before the control
    /// characters go, the separators off both ends, 40 characters, the end trimmed again; empty = none.
    #[test]
    fn a_title_is_made_by_one_rule() {
        use super::{clean_link_title, make_link_title};
        let make = |template: &str| make_link_title(template, "Маша", "Друзья", "vpn.example.net");
        assert_eq!(make("{client}"), "Маша");
        assert_eq!(make("{client} · {group}"), "Маша · Друзья");
        assert_eq!(make("{group}/{client} — {server}"), "Друзья/Маша — vpn.example.net");
        assert_eq!(make("Дом {client}"), "Дом Маша", "the owner's own words stay");
        assert_eq!(make("{Client} {nope} {client"), "{Client} {nope} {client", "only the three tokens, exactly");
        assert_eq!(make(""), "", "an empty template: no title");
        assert_eq!(make_link_title("{client} · {group}", "{group}", "x", "h"), "{group} · x", "a name holding a token stays as it is");
        // an empty token: its separator goes at an end, stays in the middle (the stated trade-off)
        let groupless = |template: &str| make_link_title(template, "Ноутбук", "", "1.2.3.4");
        assert_eq!(groupless("{client} · {group}"), "Ноутбук");
        assert_eq!(groupless("{group} / {client}"), "Ноутбук");
        assert_eq!(groupless("{client} · {group} · {server}"), "Ноутбук · · 1.2.3.4");
        assert_eq!(make_link_title("{client}", "", "", "h"), "", "a client with no name gives no title by default");
        assert_eq!(make_link_title("{group} · ", "Маша", "", "h"), "", "only separators left: no title");
        // whitespace (line breaks too) squeezed first, then the control characters go: «a\nb» stays two words
        assert_eq!(clean_link_title("  Маша\n\tи\r\nДаша  "), "Маша и Даша");
        assert_eq!(clean_link_title("Ма\u{0}ша\u{7f}"), "Маша");
        assert_eq!(clean_link_title("— Маша | ,:"), "Маша");
        // 40 characters (code points), never a pair split; a cut that ends on a separator is trimmed again
        let long = "Ж".repeat(45);
        assert_eq!(clean_link_title(&long).chars().count(), 40);
        let emoji = "😀".repeat(41);
        assert_eq!(clean_link_title(&emoji), "😀".repeat(40));
        assert_eq!(clean_link_title(&format!("{} · хвост", "а".repeat(38))), "а".repeat(38), "the cut ends on « ·», which comes off");
    }

    /// Card p3-link-titles (D3): «Имя клиента» is stored as nothing, any other template (an empty one too) as a row of its
    /// own, read back as it was written.
    #[test]
    fn the_link_title_round_trips_through_the_store() {
        let unique = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default().as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-link-title-test-{unique}"));
        let mut database = Database::default();
        assert_eq!(database.link_title_template(), super::LINK_TITLE_DEFAULT);
        for template in ["{client} · {group}", "", "{client}"] {
            database.set_link_title(template.to_owned());
            assert_eq!(database.link_title.is_none(), template == super::LINK_TITLE_DEFAULT, "{template:?}");
            save_database(&directory, &database).expect("save database");
            let loaded = load_database(&directory).expect("load database");
            assert_eq!((loaded.link_title.as_deref(), loaded.link_title_template()), (database.link_title.as_deref(), template));
        }
        let _ = std::fs::remove_dir_all(&directory);
    }

    #[test]
    fn the_provider_and_the_dion_room_round_trip_through_the_store() {
        let unique = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default().as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-dion-store-test-{unique}"));
        let mut database = Database::default();
        assert_eq!((database.prov(), database.call_order()), (super::PROV_VK, crate::vk_server::Order::default()));
        database.prov = super::PROV_DION.to_owned();
        database.dion_room = "kqz-mtr-wpa".to_owned();
        save_database(&directory, &database).expect("save database");
        let loaded = load_database(&directory).expect("load database");
        assert_eq!((loaded.prov.as_str(), loaded.dion_room.as_str()), (super::PROV_DION, "kqz-mtr-wpa"));
        assert_eq!(loaded.call_order(), crate::vk_server::Order { dion_first: true, room: "kqz-mtr-wpa".to_owned() });
        database.prov = "anything".to_owned();
        assert_eq!(database.prov(), super::PROV_VK, "an unknown value is VK");
        let _ = std::fs::remove_dir_all(&directory);
    }

    /// Card p3-swg-server: the accounts' rows for the swg panel round-trip under the names swg-noded reads, and a store
    /// with none (every stand-alone server's) gains no row.
    #[test]
    fn the_swg_account_rows_round_trip_and_an_empty_one_is_no_row() {
        let unique = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default().as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-swg-rows-test-{unique}"));
        let rows = |directory: &std::path::Path| -> Vec<(String, String)> {
            rusqlite::Connection::open(directory.join(super::DATABASE_FILE))
                .unwrap()
                .prepare("SELECT key, value FROM meta WHERE key IN ('vk_account', 'dion_account', 'made_link') ORDER BY key")
                .unwrap()
                .query_map([], |row| Ok((row.get(0)?, row.get(1)?)))
                .unwrap()
                .collect::<std::result::Result<_, _>>()
                .unwrap()
        };
        let mut database = Database::default();
        save_database(&directory, &database).expect("save database");
        assert!(rows(&directory).is_empty(), "a stand-alone store gains no row");
        database.swg_vk_account = r#"{"guests":"ok","state":"none"}"#.to_owned();
        database.swg_dion_account = r#"{"given":"a1","guests":"ok","state":"ok"}"#.to_owned();
        database.swg_made_link = r#"{"id":"m1"}"#.to_owned();
        save_database(&directory, &database).expect("save database");
        let loaded = load_database(&directory).expect("load database");
        assert_eq!((loaded.swg_vk_account.as_str(), loaded.swg_dion_account.as_str()), (database.swg_vk_account.as_str(), database.swg_dion_account.as_str()));
        assert_eq!(loaded.swg_made_link, database.swg_made_link);
        assert_eq!(rows(&directory).iter().map(|(key, _)| key.as_str()).collect::<Vec<_>>(), ["dion_account", "made_link", "vk_account"]);
        database.swg_vk_account.clear();
        save_database(&directory, &database).expect("save database");
        assert_eq!(rows(&directory).len(), 2, "an emptied row goes");
        let _ = std::fs::remove_dir_all(&directory);
    }

    #[test]
    fn proxy_host_round_trips() {
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-proxyhost-test-{unique}"));
        let mut database = Database::default();
        database.local_proxy.profiles.push(super::LocalProxyProfile {
            id: "ipvlan".to_owned(),
            name: "3x-ui".to_owned(),
            port: 10808,
            host: "172.20.0.7".to_owned(),
            username: String::new(),
            password: String::new(),
            fail_closed: true,
        });
        save_database(&directory, &database).expect("save database");
        let restored = load_database(&directory).expect("load database");
        let profile = &restored.local_proxy.profiles[0];
        assert_eq!(profile.socks_addr(), "172.20.0.7:10808".parse().unwrap());
        // the TPROXY child gets the profile as JSON on stdin
        let child: super::LocalProxyProfile = serde_json::from_str(&serde_json::to_string(profile).unwrap()).unwrap();
        assert_eq!(child, *profile);
        // a store from before M-19 (no host column) is upgraded in place, and its profiles dial the loopback
        {
            let conn = rusqlite::Connection::open(directory.join("csqtt.db")).unwrap();
            conn.execute("ALTER TABLE local_proxy_profiles DROP COLUMN host", []).unwrap();
        }
        let upgraded = load_database(&directory).expect("load an older store");
        assert_eq!(upgraded.local_proxy.profiles[0].host, "127.0.0.1");
        let _ = std::fs::remove_dir_all(directory);
    }

    #[test]
    fn proxy_fail_closed_persists_and_defaults_on() {
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-failclosed-test-{unique}"));
        let mut database = Database::default();
        for (id, fail_closed) in [("a", true), ("b", false)] {
            database.local_proxy.profiles.push(super::LocalProxyProfile {
                id: id.to_owned(),
                name: id.to_owned(),
                port: 45000,
                username: String::new(),
                password: String::new(),
                fail_closed,
                host: if id == "b" { "10.0.0.5".to_owned() } else { super::default_proxy_host() },
            });
        }
        save_database(&directory, &database).expect("save database");
        let restored = load_database(&directory).expect("load database");
        let by_id = |id: &str| restored.local_proxy.profiles.iter().find(|p| p.id == id).unwrap().fail_closed;
        assert!(by_id("a"));
        assert!(!by_id("b"));
        // an older profile (no field in its JSON) comes in fail-closed
        let old: super::LocalProxyProfile = serde_json::from_str(r#"{"id":"x","name":"x","port":1}"#).unwrap();
        assert!(old.fail_closed);
        assert_eq!(old.host, "127.0.0.1");
        let _ = std::fs::remove_dir_all(directory);
    }

    #[test]
    #[cfg(unix)]
    fn state_files_are_0600() {
        use std::os::unix::fs::PermissionsExt;
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-mode-test-{unique}"));
        save_database(&directory, &Database::default()).expect("save database");
        // as an older server left them: world-readable
        for suffix in ["", "-wal", "-shm"] {
            let _ = std::fs::set_permissions(
                directory.join(format!("{}{suffix}", super::DATABASE_FILE)),
                std::fs::Permissions::from_mode(0o644),
            );
        }
        save_database(&directory, &Database::default()).expect("save database again");
        for suffix in ["", "-wal", "-shm"] {
            let file = directory.join(format!("{}{suffix}", super::DATABASE_FILE));
            if let Ok(meta) = std::fs::metadata(&file) {
                assert_eq!(meta.permissions().mode() & 0o777, 0o600, "{}", file.display());
            }
        }
        let _ = std::fs::remove_dir_all(directory);
    }

    #[test]
    fn stored_vk_tokens_are_forgotten_at_load_and_the_access_flag_survives() {
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-vk-token-test-{unique}"));
        let mut database = Database {
            vk_access_token: "vk1.shared-token".to_owned(),
            ..Database::default()
        };
        database.passwords.insert(
            "client-password1".to_owned(),
            PasswordEntry {
                vk_token_enabled: true,
                ..PasswordEntry::default()
            },
        );

        save_database(&directory, &database).expect("save database");
        let restored = load_database(&directory).expect("load database");

        // M-169: the token is gone from memory and from the store, the client keeps its token-mode flag
        assert_eq!(restored.vk_access_token, "");
        assert!(restored.passwords["client-password1"].vk_token_enabled);
        let reloaded = load_database(&directory).expect("load database again");
        assert_eq!(reloaded.vk_access_token, "");
        let _ = std::fs::remove_dir_all(directory);
    }

    #[test]
    fn auto_restart_interval_defaults_to_disabled_and_persists_disabled() {
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-auto-restart-test-{unique}"));

        let database = Database::default();
        assert_eq!(database.auto_restart_interval_hours(), 0);
        save_database(&directory, &database).expect("save default interval");

        let connection = rusqlite::Connection::open(directory.join(super::DATABASE_FILE)).unwrap();
        connection
            .execute(
                "DELETE FROM meta WHERE key = 'auto_restart_interval_hours'",
                [],
            )
            .unwrap();
        drop(connection);
        let mut restored = load_database(&directory).expect("load old sqlite database");
        assert_eq!(restored.auto_restart_interval_hours(), 0);

        restored.set_auto_restart_interval_hours(0);
        save_database(&directory, &restored).expect("save disabled interval");
        let disabled = load_database(&directory).expect("load disabled interval");
        assert_eq!(disabled.auto_restart_interval_hours(), 0);
        let _ = std::fs::remove_dir_all(directory);
    }

    #[test]
    fn legacy_json_is_imported_into_sqlite_and_removed() {
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-json-import-test-{unique}"));
        std::fs::create_dir_all(&directory).unwrap();
        let mut legacy = Database {
            main_password: "legacy-main-pass".to_owned(),
            dns: "9.9.9.9".to_owned(),
            main_up_bytes: 11,
            main_down_bytes: 12,
            ..Database::default()
        };
        legacy.passwords.insert(
            "legacy-client-pw".to_owned(),
            PasswordEntry {
                ip: "10.66.67.3".to_owned(),
                up_bytes: 13,
                down_bytes: 14,
                ..PasswordEntry::default()
            },
        );
        let legacy_path = directory.join(super::LEGACY_DATABASE_FILE);
        std::fs::write(&legacy_path, serde_json::to_vec(&legacy).unwrap()).unwrap();

        let restored = load_database(&directory).unwrap();
        assert_eq!(restored.main_password, "legacy-main-pass");
        assert_eq!(restored.main_up_bytes, 11);
        assert!(restored.passwords.contains_key("legacy-client-pw"));
        assert_eq!(restored.passwords["legacy-client-pw"].ip, "10.66.67.3");
        assert!(directory.join(super::DATABASE_FILE).exists());
        assert!(!legacy_path.exists());
        assert!(
            !directory
                .join(super::LEGACY_DATABASE_IMPORTED_FILE)
                .exists()
        );
        let _ = std::fs::remove_dir_all(directory);
    }

    #[test]
    fn legacy_json_import_preserves_passwords_and_ip() {
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-json-full-import-{unique}"));
        std::fs::create_dir_all(&directory).unwrap();

        let mut legacy = Database {
            main_password: "old-main-pass-16".to_owned(),
            dns: "77.88.8.8,77.88.8.1".to_owned(),
            main_up_bytes: 900,
            main_down_bytes: 1_800,
            ..Database::default()
        };
        legacy.passwords.insert(
            "client-pass-16-1".to_owned(),
            PasswordEntry {
                ip: "10.66.67.3".to_owned(),
                expires_at: 1_900_000_000,
                name: "first legacy user".to_owned(),
                vk_hashes: "hash-a\nhash-b".to_owned(),
                up_bytes: 11,
                down_bytes: 22,
                dtls_port: 46000,
                wg_port: 51820,
                local_port: 1080,
                ..PasswordEntry::default()
            },
        );
        legacy.passwords.insert(
            "client-pass-16-2".to_owned(),
            PasswordEntry {
                ip: "10.66.67.4".to_owned(),
                is_deactivated: true,
                name: "disabled legacy user".to_owned(),
                up_bytes: 33,
                down_bytes: 44,
                ..PasswordEntry::default()
            },
        );

        let legacy_path = directory.join(super::LEGACY_DATABASE_FILE);
        std::fs::write(&legacy_path, serde_json::to_vec_pretty(&legacy).unwrap()).unwrap();

        let restored = load_database(&directory).unwrap();
        assert_eq!(restored.main_password, "old-main-pass-16");
        assert_eq!(restored.dns, "77.88.8.8,77.88.8.1");
        assert_eq!(
            (restored.main_up_bytes, restored.main_down_bytes),
            (900, 1_800)
        );

        let first = restored.passwords.get("client-pass-16-1").unwrap();
        assert_eq!(first.ip, "10.66.67.3");
        assert_eq!(first.name, "first legacy user");
        assert_eq!(first.vk_hashes, "hash-a\nhash-b");
        assert_eq!(
            (first.dtls_port, first.wg_port, first.local_port),
            (46000, 51820, 1080)
        );

        let second = restored.passwords.get("client-pass-16-2").unwrap();
        assert!(second.is_deactivated);
        assert_eq!(second.ip, "10.66.67.4");

        assert!(directory.join(super::DATABASE_FILE).exists());
        assert!(!legacy_path.exists());

        let reloaded = load_database(&directory).unwrap();
        assert_eq!(reloaded.passwords.len(), 2);
        let _ = std::fs::remove_dir_all(directory);
    }

    #[test]
    fn load_repairs_stale_passwords_and_assigns_ip() {
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-binding-repair-{unique}"));
        let mut database = Database {
            main_password: "short".to_owned(),
            ..Database::default()
        };
        database.passwords.insert(
            "old8pass".to_owned(),
            PasswordEntry {
                ip: "".to_owned(),
                ..PasswordEntry::default()
            },
        );
        save_database(&directory, &database).unwrap();

        let restored = load_database(&directory).unwrap();
        assert_eq!(restored.main_password, "short");
        assert!(restored.passwords.contains_key("old8pass"));
        let entry = &restored.passwords["old8pass"];
        assert_eq!(entry.ip, "10.66.67.3");

        let reloaded = load_database(&directory).unwrap();
        assert_eq!(reloaded.main_password, restored.main_password);
        assert_eq!(reloaded.passwords["old8pass"].ip, "10.66.67.3");
        let _ = std::fs::remove_dir_all(directory);
    }

    #[test]
    fn existing_sqlite_ignores_legacy_json() {
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-json-merge-test-{unique}"));
        let mut sqlite = Database {
            main_password: "sqlite-main-16ch".to_owned(),
            main_up_bytes: 50,
            ..Database::default()
        };
        sqlite.passwords.insert(
            "sqlite-client-16".to_owned(),
            PasswordEntry {
                name: "current".to_owned(),
                ip: "10.66.67.10".to_owned(),
                ..PasswordEntry::default()
            },
        );
        save_database(&directory, &sqlite).unwrap();

        let mut legacy = Database {
            main_password: "sqlite-main-16ch".to_owned(),
            main_up_bytes: 10,
            ..Database::default()
        };
        legacy.passwords.insert(
            "legacy-client-16".to_owned(),
            PasswordEntry {
                name: "imported".to_owned(),
                ip: "10.66.67.11".to_owned(),
                ..PasswordEntry::default()
            },
        );
        legacy.passwords.insert(
            "sqlite-client-16".to_owned(),
            PasswordEntry {
                name: "current".to_owned(),
                ip: "10.66.67.10".to_owned(),
                up_bytes: 1,
                ..PasswordEntry::default()
            },
        );
        let legacy_path = directory.join(super::LEGACY_DATABASE_FILE);
        std::fs::write(&legacy_path, serde_json::to_vec(&legacy).unwrap()).unwrap();

        let restored = load_database(&directory).unwrap();
        assert_eq!(restored.main_password, "sqlite-main-16ch");
        assert_eq!(restored.main_up_bytes, 50);
        assert_eq!(restored.passwords.len(), 1);
        assert_eq!(restored.passwords["sqlite-client-16"].name, "current");
        assert_eq!(restored.passwords["sqlite-client-16"].ip, "10.66.67.10");
        assert!(legacy_path.exists());
        let _ = std::fs::remove_dir_all(directory);
    }

    #[test]
    fn existing_sqlite_ignores_conflicting_legacy_password() {
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-json-password-conflict-{unique}"));
        let mut sqlite = Database::default();
        sqlite.passwords.insert(
            "shared-password-".to_owned(),
            PasswordEntry {
                ip: "10.66.67.3".to_owned(),
                ..PasswordEntry::default()
            },
        );
        save_database(&directory, &sqlite).unwrap();

        let mut legacy = Database::default();
        legacy.passwords.insert(
            "shared-password-".to_owned(),
            PasswordEntry {
                ip: "10.66.67.4".to_owned(),
                ..PasswordEntry::default()
            },
        );
        let legacy_path = directory.join(super::LEGACY_DATABASE_FILE);
        std::fs::write(&legacy_path, serde_json::to_vec(&legacy).unwrap()).unwrap();

        let restored = load_database(&directory).unwrap();
        assert_eq!(restored.passwords["shared-password-"].ip, "10.66.67.3");
        assert!(legacy_path.exists());
        let _ = std::fs::remove_dir_all(directory);
    }

    #[test]
    fn persistence_queue_coalesces_traffic_and_ignores_late_completion() {
        let mut queue = PersistenceQueue::default();
        let mut first = TrafficSnapshot::default();
        first.passwords.insert(
            "first".to_owned(),
            TrafficCounters {
                up_bytes: 1,
                down_bytes: 2,
            },
        );
        let (first_revision, start_first) = queue.submit_traffic(first);
        assert!(start_first);
        let mut second = TrafficSnapshot::default();
        second.passwords.insert(
            "second".to_owned(),
            TrafficCounters {
                up_bytes: 3,
                down_bytes: 4,
            },
        );
        let (second_revision, start_second) = queue.submit_traffic(second);
        assert!(!start_second);
        assert!(second_revision > first_revision);
        let Some((pending_revision, PersistenceUpdate::Traffic(pending))) = queue.take_pending()
        else {
            panic!("expected a merged traffic operation");
        };
        assert_eq!(pending_revision, second_revision);
        assert_eq!(pending.passwords["first"].up_bytes, 1);
        assert_eq!(pending.passwords["second"].down_bytes, 4);

        queue.complete(second_revision, true);
        queue.complete(first_revision, false);
        assert_eq!(queue.processed_revision, second_revision);
        assert_eq!(queue.successful_revision, second_revision);
    }

    #[test]
    fn persistence_snapshot_supersedes_queued_traffic() {
        let mut queue = PersistenceQueue::default();
        let (traffic_revision, _) = queue.submit_traffic(TrafficSnapshot::default());
        let (snapshot_revision, _) = queue.submit_snapshot(Database {
            main_up_bytes: 42,
            ..Database::default()
        });
        assert!(snapshot_revision > traffic_revision);
        let Some((revision, PersistenceUpdate::Snapshot(snapshot))) = queue.take_pending() else {
            panic!("expected latest database snapshot");
        };
        assert_eq!(revision, snapshot_revision);
        assert_eq!(snapshot.main_up_bytes, 42);
    }

    #[tokio::test]
    async fn database_persistence_finishes_with_latest_coalesced_snapshot() {
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-persistence-test-{unique}"));
        let persistence = DatabasePersistence::new(directory.clone()).unwrap();
        let mut final_revision = 0;
        for mutation in 1..=512 {
            final_revision = persistence.submit(Database {
                main_up_bytes: mutation,
                ..Database::default()
            });
        }
        persistence.wait(final_revision).await.unwrap();
        let restored = load_database(&directory).unwrap();
        assert_eq!(restored.main_up_bytes, 512);
        let _ = std::fs::remove_dir_all(directory);
    }

    #[tokio::test]
    async fn traffic_persistence_updates_only_changed_counter_rows() {
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-traffic-test-{unique}"));
        let mut database = Database {
            main_up_bytes: 1,
            main_down_bytes: 2,
            ..Database::default()
        };
        database.passwords.insert(
            "client-password1".to_owned(),
            PasswordEntry {
                ip: "10.66.67.3".to_owned(),
                up_bytes: 3,
                down_bytes: 4,
                ..PasswordEntry::default()
            },
        );
        save_database(&directory, &database).unwrap();

        let persistence = DatabasePersistence::new(directory.clone()).unwrap();
        let mut traffic = TrafficSnapshot {
            main: Some(TrafficCounters {
                up_bytes: 101,
                down_bytes: 102,
            }),
            ..TrafficSnapshot::default()
        };
        traffic.passwords.insert(
            "client-password1".to_owned(),
            TrafficCounters {
                up_bytes: 103,
                down_bytes: 104,
            },
        );
        let revision = persistence.submit_traffic(traffic);
        persistence.wait(revision).await.unwrap();

        let restored = load_database(&directory).unwrap();
        assert_eq!(
            (restored.main_up_bytes, restored.main_down_bytes),
            (101, 102)
        );
        let password = restored.passwords.get("client-password1").unwrap();
        assert_eq!((password.up_bytes, password.down_bytes), (103, 104));
        let _ = std::fs::remove_dir_all(directory);
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn concurrent_database_mutations_persist_the_highest_revision() {
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory =
            std::env::temp_dir().join(format!("csqtt-persistence-stress-test-{unique}"));
        let persistence = DatabasePersistence::new(directory.clone()).unwrap();
        let database = std::sync::Arc::new(tokio::sync::Mutex::new(Database::default()));
        let final_revision = std::sync::Arc::new(std::sync::atomic::AtomicU64::new(0));
        let mut tasks = tokio::task::JoinSet::new();
        for _ in 0..16 {
            let database = database.clone();
            let persistence = persistence.clone();
            let final_revision = final_revision.clone();
            tasks.spawn(async move {
                for _ in 0..256 {
                    let mut database = database.lock().await;
                    database.main_up_bytes = database.main_up_bytes.saturating_add(1);
                    let revision = persistence.submit(database.clone());
                    final_revision.fetch_max(revision, std::sync::atomic::Ordering::AcqRel);
                }
            });
        }
        while let Some(result) = tasks.join_next().await {
            result.unwrap();
        }
        let final_revision = final_revision.load(std::sync::atomic::Ordering::Acquire);
        persistence.wait(final_revision).await.unwrap();
        let restored = load_database(&directory).unwrap();
        assert_eq!(restored.main_up_bytes, 4096);
        let _ = std::fs::remove_dir_all(directory);
    }

    /// Card p3-ice-in-channel: the lock's counts and a key's times survive a restart; a time's row is stored only while it
    /// says something (absent = never). Card p3-server-panel-fixes: the two switches are stored always, "1" / "0", and
    /// read ON where no row says otherwise.
    #[tokio::test]
    async fn the_lock_and_its_counts_survive_a_restart() {
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-ice-lock-test-{unique}"));
        let persistence = DatabasePersistence::new(directory.clone()).unwrap();
        let mut db = Database {
            ice_count_since: 1_800_000_000,
            ice_count_seen: 1_800_000_050,
            ice_unknown: "37 1800000100".into(),
            main_old_app_at: Some(1_800_000_200),
            main_wrap_at: Some(1_800_000_250),
            ..Database::default()
        };
        db.passwords.insert(
            "seen".into(),
            PasswordEntry {
                old_app_at: Some(1_800_000_300),
                clock_off_at: Some(1_800_000_400),
                wrap_at: Some(1_800_000_500),
                ..PasswordEntry::default()
            },
        );
        db.passwords.insert("never".into(), PasswordEntry::default());
        let revision = persistence.submit(db.clone());
        persistence.wait(revision).await.unwrap();
        let restored = load_database(&directory).unwrap();
        assert!(!restored.ice_lock_off && !restored.dtls_only_off);
        assert_eq!((restored.ice_count_since, restored.ice_unknown.as_str()), (1_800_000_000, "37 1800000100"));
        assert_eq!(restored.ice_count_seen, 1_800_000_050);
        assert_eq!((restored.main_old_app_at, restored.main_clock_off_at), (Some(1_800_000_200), None));
        assert_eq!(restored.main_wrap_at, Some(1_800_000_250));
        assert_eq!(restored.passwords["seen"].old_app_at, Some(1_800_000_300));
        assert_eq!(restored.passwords["seen"].clock_off_at, Some(1_800_000_400));
        assert_eq!(restored.passwords["seen"].wrap_at, Some(1_800_000_500));
        let never = &restored.passwords["never"];
        assert_eq!((never.old_app_at, never.clock_off_at, never.wrap_at), (None, None, None));
        // the times gone: their rows go; the switches' rows stay, and say what they say
        db.main_old_app_at = None;
        db.main_wrap_at = None;
        let revision = persistence.submit(db);
        persistence.wait(revision).await.unwrap();
        let rows: Vec<(String, String)> = rusqlite::Connection::open(directory.join(super::DATABASE_FILE))
            .unwrap()
            .prepare(
                "SELECT key, value FROM meta WHERE key IN ('ice_lock', 'dtls_only', 'main_old_app_at', 'main_wrap_at', 'ice_count_since')
                 ORDER BY key",
            )
            .unwrap()
            .query_map([], |row| Ok((row.get(0)?, row.get(1)?)))
            .unwrap()
            .collect::<std::result::Result<_, _>>()
            .unwrap();
        let rows: Vec<(&str, &str)> = rows.iter().map(|(key, value)| (key.as_str(), value.as_str())).collect();
        assert_eq!(rows, [("dtls_only", "1"), ("ice_count_since", "1800000000"), ("ice_lock", "1")]);
        let _ = std::fs::remove_dir_all(directory);
    }

    /// Card p3-server-panel-fixes (the operator, 2026-12-13: «Make it ON by default upon installation or update»): both
    /// switches read ON where nothing says otherwise — a new server (no store), a legacy JSON store, a store of 2.5.x or of
    /// card 6 with the lock off (no row), card 6's «on» row; an owner's explicit off survives a restart and another save.
    #[tokio::test]
    async fn both_switches_read_on_unless_switched_off_and_an_off_survives() {
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-switches-test-{unique}"));
        let on = |db: &Database| !db.ice_lock_off && !db.dtls_only_off;
        // a new server: no store at all
        assert!(on(&load_database(&directory).unwrap()));
        // a legacy JSON store (serde): the fields are not written while on, and missing reads on
        let legacy: Database = serde_json::from_value(serde_json::to_value(Database::default()).unwrap()).unwrap();
        assert!(on(&legacy));
        // a store whose meta has neither row (2.5.x; card 6 with its lock off deleted the row), and card 6's "1"
        let persistence = DatabasePersistence::new(directory.clone()).unwrap();
        let revision = persistence.submit(Database { main_password: "owner-password-0001".into(), ..Database::default() });
        persistence.wait(revision).await.unwrap();
        let store = || rusqlite::Connection::open(directory.join(super::DATABASE_FILE)).unwrap();
        store().execute("DELETE FROM meta WHERE key IN ('ice_lock', 'dtls_only')", []).unwrap();
        let mut db = load_database(&directory).unwrap();
        assert!(on(&db) && db.main_password == "owner-password-0001");
        // (a load saves again, writing both rows: card 6's own «on» row put back over it)
        store().execute("INSERT OR REPLACE INTO meta (key, value) VALUES ('ice_lock', '1')", []).unwrap();
        assert!(on(&load_database(&directory).unwrap()));
        // the owner switches each off: "0" stored, read back after a restart, and kept by the next save of anything else
        db.ice_lock_off = true;
        let revision = persistence.submit(db.clone());
        persistence.wait(revision).await.unwrap();
        let restored = load_database(&directory).unwrap();
        assert!(restored.ice_lock_off && !restored.dtls_only_off);
        db.dtls_only_off = true;
        db.dns = "1.1.1.1".into();
        let revision = persistence.submit(db);
        persistence.wait(revision).await.unwrap();
        let restored = load_database(&directory).unwrap();
        assert!(restored.ice_lock_off && restored.dtls_only_off);
        let value = |key: &str| store().query_row("SELECT value FROM meta WHERE key = ?1", [key], |row| row.get::<_, String>(0)).unwrap();
        assert_eq!((value("ice_lock"), value("dtls_only")), ("0".to_owned(), "0".to_owned()));
        let _ = std::fs::remove_dir_all(directory);
    }

    /// Card p3-server-panel-fixes (the max review B's F2): a store a build before this one counted in (card 6's: no `wrap_at`
    /// column) starts its count again at its first open here, so the panel's «Счёт идёт с …» covers the WRAP names too; a
    /// store this build opened keeps its date.
    #[tokio::test]
    async fn a_store_counted_in_before_the_wrap_names_starts_its_count_again() {
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-count-again-test-{unique}"));
        let persistence = DatabasePersistence::new(directory.clone()).unwrap();
        let revision = persistence.submit(Database { ice_count_since: 1_800_000_000, ..Database::default() });
        persistence.wait(revision).await.unwrap();
        assert_eq!(load_database(&directory).unwrap().ice_count_since, 1_800_000_000, "this build's store keeps its date");
        // card 6's store: the same, without the column
        rusqlite::Connection::open(directory.join(super::DATABASE_FILE))
            .unwrap()
            .execute("ALTER TABLE passwords DROP COLUMN wrap_at", [])
            .unwrap();
        assert_eq!(load_database(&directory).unwrap().ice_count_since, 0, "counted again from this start (main.rs)");
        let _ = std::fs::remove_dir_all(directory);
    }

    #[tokio::test]
    async fn a_password_keeps_its_device_limit_and_one_without_gets_three() {
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-device-limit-test-{unique}"));
        let persistence = DatabasePersistence::new(directory.clone()).unwrap();
        let mut db = Database::default();
        let with = |limit| PasswordEntry { device_limit: limit, ..PasswordEntry::default() };
        db.passwords.insert("limited".into(), with(Some(7)));
        db.passwords.insert("default".into(), with(None));
        let revision = persistence.submit(db);
        persistence.wait(revision).await.unwrap();
        let restored = load_database(&directory).unwrap();
        assert_eq!(restored.passwords["limited"].device_limit, Some(7));
        // none stored — every password a server had before B6 — is the default 3
        assert_eq!(restored.passwords["default"].device_limit, None);
        let of = |entry: &PasswordEntry| restored.device_limit_of(entry, false);
        assert_eq!(of(&restored.passwords["limited"]), 7);
        assert_eq!(of(&restored.passwords["default"]), super::DEFAULT_DEVICE_LIMIT);
        // a value out of range never limits a password to 0 or 1000
        assert_eq!(of(&with(Some(0))), 3);
        assert_eq!(of(&with(Some(101))), 3);
        assert_eq!(of(&with(Some(100))), 100);
        let _ = std::fs::remove_dir_all(directory);
    }

    fn limits_dir(name: &str) -> std::path::PathBuf {
        let unique = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default().as_nanos();
        std::env::temp_dir().join(format!("csqtt-limits-{name}-{unique}"))
    }

    /// Card p3-limits-server: 2.6.0's dialogs wrote a 3 into every key; it is read once as «no own number», at the first start.
    #[test]
    fn a_stored_three_is_read_as_no_own_number_once() {
        let directory = limits_dir("once");
        let mut db = Database::default();
        for (password, limit) in [("three", Some(3)), ("five", Some(5)), ("none", None)] {
            db.passwords.insert(password.into(), PasswordEntry { device_limit: limit, ..Default::default() });
        }
        save_database(&directory, &db).unwrap(); // a store with no server's number, as 2.6.0 leaves one
        let mut first = load_database(&directory).unwrap();
        assert_eq!(first.device_limit, None);
        first.read_stored_default_limits_once();
        let own = |db: &Database| ["three", "five", "none"].map(|password| db.passwords[password].device_limit);
        assert_eq!((own(&first), first.device_limit), ([None, Some(5), None], Some(3)));
        assert_eq!(first.device_limit_of(&first.passwords["three"], false), 3, "the same limit until the owner changes a default");
        // the owner then sets a 3 of a key's own, and the server's 8: the next start changes nothing
        first.passwords.get_mut("none").unwrap().device_limit = Some(3);
        first.device_limit = Some(8);
        save_database(&directory, &first).unwrap();
        let mut second = load_database(&directory).unwrap();
        second.read_stored_default_limits_once();
        assert_eq!((own(&second), second.device_limit), ([None, Some(5), Some(3)], Some(8)));
        let _ = std::fs::remove_dir_all(directory);
    }

    /// Card p3-limits-server: 2.6.0 runs on the store in between. It writes the columns it names (its statement, below), so
    /// the further addresses stay — and it may give one to a new key, whose own it is then.
    #[test]
    fn a_store_that_went_back_to_2_6_0_gives_no_address_twice() {
        let directory = limits_dir("back");
        let mut db = Database { device_limit: Some(4), ..Default::default() };
        let entry = PasswordEntry {
            ip: "10.66.67.3".into(),
            extra_ips: vec!["10.66.67.4".into(), "10.66.67.5".into()],
            device_limit: Some(3),
            ..Default::default()
        };
        db.passwords.insert("alice".into(), entry);
        save_database(&directory, &db).unwrap();
        assert_eq!(load_database(&directory).unwrap().passwords["alice"].extra_ips, ["10.66.67.4", "10.66.67.5"]);
        let connection = rusqlite::Connection::open(directory.join("csqtt.db")).unwrap();
        for (password, ip) in [("alice", "10.66.67.3"), ("bob", "10.66.67.4")] {
            connection
                .execute(
                    "INSERT INTO passwords (
                        password, ip, expires_at, down_bytes, up_bytes,
                        vk_hash, ports, is_deactivated, name, vk_hashes, vk_token_enabled,
                        dtls_port, wg_port, local_port, group_id, routing_rule_id, sub_uuid, workers, device_limit,
                        old_app_at, clock_off_at, wrap_at
                    ) VALUES (?1, ?2, 0, 7, 7, '', '', 0, '', '', 0, 0, 0, 0, '', '', '', NULL, 3, NULL, NULL, NULL)
                    ON CONFLICT(password) DO UPDATE SET ip = excluded.ip, down_bytes = excluded.down_bytes,
                        up_bytes = excluded.up_bytes, device_limit = excluded.device_limit",
                    (password, ip),
                )
                .unwrap();
        }
        drop(connection);
        let back = load_database(&directory).unwrap();
        assert_eq!(back.passwords["bob"].ip, "10.66.67.4");
        assert_eq!(back.passwords["alice"].extra_ips, ["10.66.67.5"]);
        assert_eq!(back.device_limit, Some(4), "the server's number is a row 2.6.0 leaves alone");
        assert_eq!(super::get_next_ip(&back, &Default::default()).as_deref(), Some("10.66.67.6"));
        let _ = std::fs::remove_dir_all(directory);
    }

    #[test]
    fn the_connections_number_is_the_keys_else_its_groups_else_the_servers() {
        let mut db = Database::default();
        db.groups.insert("g".into(), super::ClientGroup { id: "g".into(), device_limit: Some(5), ..Default::default() });
        let key = |group: &str, device_limit| PasswordEntry { group_id: group.into(), device_limit, ..Default::default() };
        assert_eq!(db.device_limit_of(&key("", None), false), 3);
        db.device_limit = Some(8);
        assert_eq!(db.device_limit_of(&key("", None), false), 8);
        assert_eq!(db.device_limit_of(&key("g", None), false), 5);
        assert_eq!(db.device_limit_of(&key("g", Some(2)), false), 2);
        db.groups.get_mut("g").unwrap().device_limit = None;
        assert_eq!(db.device_limit_of(&key("g", None), false), 8);
        // under swg-panel only the key's own, and an empty value is 1
        assert_eq!(db.device_limit_of(&key("g", None), true), 1);
        assert_eq!(db.device_limit_of(&key("g", Some(6)), true), 6);
    }

    #[tokio::test]
    async fn client_group_vk_settings_persist_across_restarts() {
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-group-vk-test-{unique}"));
        let persistence = DatabasePersistence::new(directory.clone()).unwrap();
        let mut db = Database::default();
        let group_id = "group-123".to_string();
        db.groups.insert(
            group_id.clone(),
            super::ClientGroup {
                id: group_id.clone(),
                name: "Test Group".to_string(),
                admin_uuid: "admin-uuid-456".to_string(),
                sub_uuid: "sub-uuid-789".to_string(),
                workers: Some(99),
                device_limit: Some(6),
                bind_devices: Some(false),
                vk_token: Some("vk1.a.group_custom_token".to_string()),
                vk_hashes: Some("group_hash_1,group_hash_2".to_string()),
                routing_rule_id: String::new(),
            },
        );
        let revision = persistence.submit(db);
        persistence.wait(revision).await.unwrap();

        let restored = load_database(&directory).unwrap();
        let restored_group = restored.groups.get(&group_id).expect("group should exist");
        assert_eq!(restored_group.name, "Test Group");
        assert_eq!(restored_group.admin_uuid, "admin-uuid-456");
        assert_eq!(restored_group.workers, Some(99));
        assert_eq!((restored_group.device_limit, restored_group.bind_devices), (Some(6), Some(false)));
        // M-169: a group's stored token is dropped at load; its hashes stay
        assert_eq!(restored_group.vk_token, None);
        assert_eq!(
            restored_group.vk_hashes.as_deref(),
            Some("group_hash_1,group_hash_2")
        );
        let _ = std::fs::remove_dir_all(directory);
    }

    #[test]
    fn test_client_name_uniqueness_and_scope_isolation() {
        let mut db = Database::default();
        db.passwords.insert(
            "pass-root".to_string(),
            PasswordEntry {
                name: "Клиент100".to_string(),
                group_id: "".to_string(),
                ..PasswordEntry::default()
            },
        );
        db.passwords.insert(
            "pass-g1".to_string(),
            PasswordEntry {
                name: "Клиент100".to_string(),
                group_id: "group-1".to_string(),
                ..PasswordEntry::default()
            },
        );
        db.passwords.insert(
            "pass-g2".to_string(),
            PasswordEntry {
                name: "Клиент100".to_string(),
                group_id: "group-2".to_string(),
                ..PasswordEntry::default()
            },
        );

        let root_names = super::existing_client_names_in_scope(&db, "", None);
        assert!(super::is_client_name_taken(&root_names, "Клиент100"));
        assert!(super::is_client_name_taken(&root_names, "клиент100"));
        assert!(!super::is_client_name_taken(&root_names, "Клиент101"));

        let g1_names = super::existing_client_names_in_scope(&db, "group-1", None);
        assert!(super::is_client_name_taken(&g1_names, "Клиент100"));
        let g1_names_excl = super::existing_client_names_in_scope(&db, "group-1", Some("pass-g1"));
        assert!(!super::is_client_name_taken(&g1_names_excl, "Клиент100"));

        let gen_name = super::generate_unique_client_name(&root_names);
        assert!(gen_name.starts_with("Клиент"));
        assert_ne!(gen_name, "Клиент100");
    }

    #[test]
    fn test_random_password_format_and_entropy() {
        use std::collections::HashSet;

        let mut seen = HashSet::new();
        for _ in 0..100 {
            let pass = super::random_password();
            assert_eq!(pass.len(), super::PASSWORD_LEN);
            assert!(pass.chars().all(|c| super::PASS_CHARS.contains(&(c as u8))));
            seen.insert(pass);
        }
        assert_eq!(seen.len(), 100);
    }

    #[test]
    fn repair_migrates_passwords_and_assigns_ip() {
        let mut db = super::Database {
            main_password: "".to_string(),
            ..super::Database::default()
        };
        db.passwords
            .insert("legacy-slot-pw".to_owned(), super::PasswordEntry::default());
        db.passwords
            .insert("".to_owned(), super::PasswordEntry::default());

        assert!(!db.repair_stale_password_bindings().is_empty());
        assert_eq!(db.main_password.len(), super::PASSWORD_LEN);
        assert!(db.main_password.chars().all(|c| c.is_ascii_alphanumeric()));
        let main_sub_uuid = db.main_sub_uuid.clone();
        assert!(!main_sub_uuid.is_empty());

        let legacy_entry = db.passwords.get("legacy-slot-pw").unwrap();
        assert_eq!(legacy_entry.ip, "10.66.67.3");
        assert!(!legacy_entry.sub_uuid.is_empty());

        let (_, slot_entry) = db
            .passwords
            .iter()
            .find(|(k, _)| {
                k.len() == super::PASSWORD_LEN && *k != &db.main_password && *k != "legacy-slot-pw"
            })
            .unwrap();
        assert_eq!(slot_entry.ip, "10.66.67.4");
        assert!(!slot_entry.sub_uuid.is_empty());

        assert!(db.repair_stale_password_bindings().is_empty());
    }

    #[tokio::test]
    async fn test_password_and_ip_database_persistence() {
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-pass-ip-test-{unique}"));
        let persistence = super::DatabasePersistence::new(directory.clone()).unwrap();
        let mut db = super::Database {
            main_password: "owner12345678901".to_string(),
            ..super::Database::default()
        };
        db.passwords.insert(
            "slot123456789012".to_string(),
            super::PasswordEntry {
                name: "Клиент555".to_string(),
                ip: "10.66.67.55".to_string(),
                ..super::PasswordEntry::default()
            },
        );
        let revision = persistence.submit(db);
        persistence.wait(revision).await.unwrap();

        let restored = super::load_database(&directory).unwrap();
        assert_eq!(restored.main_password, "owner12345678901");
        let slot = restored
            .passwords
            .get("slot123456789012")
            .expect("slot must exist");
        assert_eq!(slot.ip, "10.66.67.55");
        let _ = std::fs::remove_dir_all(directory);
    }

    #[test]
    fn test_legacy_slot_migration_sets_vladilets() {
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-vladilets-test-{unique}"));
        std::fs::create_dir_all(&directory).unwrap();

        let conn = rusqlite::Connection::open(directory.join("csqtt.db")).unwrap();
        conn.execute_batch(
            "CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT);
             CREATE TABLE passwords (
                 password TEXT PRIMARY KEY,
                 ip TEXT NOT NULL DEFAULT '',
                 expires_at INTEGER NOT NULL DEFAULT 0,
                 down_bytes INTEGER NOT NULL DEFAULT 0,
                 up_bytes INTEGER NOT NULL DEFAULT 0,
                 vk_hash TEXT NOT NULL DEFAULT '',
                 ports TEXT NOT NULL DEFAULT '',
                 is_deactivated INTEGER NOT NULL DEFAULT 0,
                 name TEXT NOT NULL DEFAULT '',
                 vk_hashes TEXT NOT NULL DEFAULT '',
                 vk_token_enabled INTEGER NOT NULL DEFAULT 0,
                 dtls_port INTEGER NOT NULL DEFAULT 0,
                 wg_port INTEGER NOT NULL DEFAULT 0,
                 local_port INTEGER NOT NULL DEFAULT 0,
                 group_id TEXT NOT NULL DEFAULT '',
                 routing_rule_id TEXT NOT NULL DEFAULT '',
                 sub_uuid TEXT NOT NULL DEFAULT '',
                 workers INTEGER DEFAULT NULL
             );
             INSERT INTO meta (key, value) VALUES ('main_password', 'main123456789012');
             INSERT INTO passwords (password, name) VALUES ('main123456789012', 'Главный пароль');
             INSERT INTO passwords (password, name) VALUES ('client1234567890', 'Клиент');",
        )
        .unwrap();
        drop(conn);

        let db = super::load_database(&directory).unwrap();
        let owner = db
            .passwords
            .get("main123456789012")
            .expect("owner slot exists");
        assert_eq!(owner.name, "Владелец");

        let participant = db
            .passwords
            .get("client1234567890")
            .expect("participant slot exists");
        assert_eq!(participant.ip, "10.66.67.3");
        let _ = std::fs::remove_dir_all(directory);
    }

    /// Card p3-inspect-facts: the count of clients stands beside the store, one line and a number, from the server's
    /// start on, and follows the store wherever a snapshot of it is written.
    #[cfg(unix)]
    #[test]
    fn the_count_of_clients_stands_beside_the_store_and_follows_it() {
        use std::os::unix::fs::MetadataExt;
        let unique = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-clientcount-test-{unique}"));
        let file = directory.join(super::CLIENT_COUNT_FILE);
        let count = || std::fs::read_to_string(&file).expect("the count's file");
        let mut database = Database::default();
        // a start saves the store (main): a server with no client yet says so
        save_database(&directory, &database).expect("save database");
        assert_eq!(count(), "0\n");
        for password in ["first-client-password", "second-client-password"] {
            database.passwords.insert(password.to_owned(), PasswordEntry::default());
        }
        save_database(&directory, &database).expect("save database");
        assert_eq!(count(), "2\n");
        // the same count again is not written again: the file is the one it was
        let written = std::fs::metadata(&file).unwrap().ino();
        save_database(&directory, &database).expect("save database");
        assert_eq!(std::fs::metadata(&file).unwrap().ino(), written);
        // the panel's changes go through the persistence queue: a snapshot moves the count, traffic alone does not
        database.passwords.remove("first-client-password");
        let mut connection = None;
        super::persist_database_update(
            &directory,
            &mut connection,
            super::PersistenceUpdate::Snapshot(Box::new(database.clone())),
        )
        .expect("persist a snapshot");
        assert_eq!(count(), "1\n");
        super::persist_database_update(
            &directory,
            &mut connection,
            super::PersistenceUpdate::Traffic(super::TrafficSnapshot::default()),
        )
        .expect("persist traffic");
        assert_eq!(count(), "1\n");
        // no name and no password of a client is in it, and nothing is left beside it
        assert!(!directory.join(format!("{}.tmp", super::CLIENT_COUNT_FILE)).exists());
        assert_eq!(load_database(&directory).expect("load database").passwords.len(), 1);
        let _ = std::fs::remove_dir_all(directory);
    }

    // ── S9 (card p3-b8-notices) ──

    fn notice(id: &str, rev: u32, created_at: i64, expires_at: i64, to: NoticeTo) -> Notice {
        Notice { id: id.into(), rev, text: format!("text of {id}"), created_at, expires_at, to, ..Notice::default() }
    }

    fn notice_db() -> Database {
        let mut db = Database { main_password: "owner".into(), ..Database::default() };
        let entry = |group: &str| PasswordEntry { group_id: group.into(), ..PasswordEntry::default() };
        db.passwords.insert("masha".into(), entry("friends"));
        db.passwords.insert("oleg".into(), entry("friends"));
        db.passwords.insert("laptop".into(), entry(""));
        db.passwords.insert("off".into(), PasswordEntry { is_deactivated: true, ..entry("friends") });
        db.passwords.insert("gone".into(), PasswordEntry { expires_at: 50, ..entry("") });
        db
    }

    #[test]
    fn a_message_reaches_its_targets_and_counts_who_confirmed_it() {
        let now = 1_000;
        let mut db = notice_db();
        db.notices.insert("all".into(), notice("all", 1, 10, 2_000, NoticeTo::All));
        db.notices.insert("grp".into(), notice("grp", 1, 20, 2_000, NoticeTo::Group("friends".into())));
        db.notices.insert("two".into(), notice("two", 1, 30, 2_000, NoticeTo::Passwords(vec!["laptop".into(), "owner".into(), "stranger".into()])));
        db.notices.insert("old".into(), notice("old", 1, 40, 900, NoticeTo::All));
        let ids = |db: &Database, pw: &str, standalone: bool| -> Vec<String> {
            db.notices_for(pw, now, standalone).iter().map(|n| n.id.clone()).collect()
        };
        // a password gets all + its group + itself, newest first; an expired message reaches nobody
        assert_eq!(ids(&db, "masha", true), ["grp", "all"]);
        assert_eq!(ids(&db, "laptop", true), ["two", "all"]);
        // the owner standalone: «Всем», and a list that names it; under --desired nothing reaches the instance's key
        assert_eq!(ids(&db, "owner", true), ["two", "all"]);
        assert_eq!(ids(&db, "owner", false), Vec::<String>::new());
        assert!(!db.notice_aims_at(&db.notices["grp"], "owner", true), "the owner is in no group");
        assert!(ids(&db, "stranger", true).is_empty(), "a password the server has not is no target");
        // a password that left the group loses its message
        db.passwords.get_mut("masha").unwrap().group_id.clear();
        assert_eq!(ids(&db, "masha", true), ["all"]);
        db.passwords.get_mut("masha").unwrap().group_id = "friends".into();

        // M: the live targets (the switched-off and the expired out; the owner in «Всем» standalone); N: those that confirmed
        assert_eq!(db.notice_counts(&db.notices["all"], now, true), (0, 4), "owner, masha, oleg, laptop");
        assert_eq!(db.notice_counts(&db.notices["all"], now, false), (0, 3));
        assert_eq!(db.notice_counts(&db.notices["grp"], now, true), (0, 2), "masha, oleg — never the switched-off");
        assert!(db.record_notice_ack("all", 1, "masha", now, true).is_some());
        assert!(db.record_notice_ack("all", 1, "masha", now, true).is_none(), "a held ack adds nothing");
        assert!(!db.notice_ack_is_new("all", 1, "masha", now, true));
        assert!(db.record_notice_ack("all", 2, "oleg", now, true).is_none(), "another rev is no ack");
        assert!(db.record_notice_ack("grp", 1, "laptop", now, true).is_none(), "a message not aimed at it");
        assert!(db.record_notice_ack("nope", 1, "oleg", now, true).is_none());
        assert!(db.record_notice_ack("old", 1, "oleg", now, true).is_none(), "an expired message");
        let row = db.record_notice_ack("all", 1, "owner", now, true).unwrap();
        assert_eq!(row, NoticeAckRow { notice_id: "all".into(), password: "owner".into(), rev: 1 });
        assert_eq!(db.notice_counts(&db.notices["all"], now, true), (2, 4));
        db.passwords.get_mut("masha").unwrap().is_deactivated = true;
        assert_eq!(db.notice_counts(&db.notices["all"], now, true), (1, 3), "a switched-off target leaves N and M");

        // at most 20 a password, the newest; the live count and the standalone clean-up
        for i in 0..25 {
            db.notices.insert(format!("n{i:02}"), notice(&format!("n{i:02}"), 1, 100 + i, 2_000, NoticeTo::All));
        }
        let got = ids(&db, "laptop", true);
        assert_eq!(got.len(), NOTICES_LIVE_MAX);
        assert_eq!(got[0], "n24");
        assert_eq!(db.live_notice_count(now), 28);
        assert!(db.drop_expired_notices(now) && !db.notices.contains_key("old"));
        assert!(!db.drop_expired_notices(now));
    }

    #[test]
    fn a_message_is_plain_text_of_at_most_1000_characters() {
        assert_eq!(clean_notice_text("Работы в субботу\r\nс 3 до 4  \n "), Ok("Работы в субботу\nс 3 до 4".to_owned()));
        assert_eq!(clean_notice_text("a\rb"), Ok("a\nb".to_owned()));
        assert!(clean_notice_text("  \n ").is_err());
        assert!(clean_notice_text("tab\there").is_err());
        assert!(clean_notice_text("bell\u{7}").is_err());
        assert!(clean_notice_text("rtl\u{202e}x").is_ok(), "a format character is not a control one");
        let cyrillic = "ж".repeat(NOTICE_TEXT_MAX);
        assert_eq!(clean_notice_text(&cyrillic).unwrap().chars().count(), 1000, "characters, not bytes");
        assert!(clean_notice_text(&format!("{cyrillic}ж")).is_err());
        assert!(valid_notice_id("m7f3a2c_-Z") && valid_notice_id(&"a".repeat(NOTICE_ID_MAX)));
        assert!(!valid_notice_id("") && !valid_notice_id(&"a".repeat(NOTICE_ID_MAX + 1)) && !valid_notice_id("a:b") && !valid_notice_id("я"));
        assert!(valid_notice_id(&new_notice_id()));
    }

    #[test]
    fn a_snapshot_keeps_the_acks_queued_before_it() {
        let mut queue = PersistenceQueue::default();
        let ack = NoticeAckRow { notice_id: "a".into(), password: "p".into(), rev: 1 };
        queue.submit_notice_acks(vec![ack.clone()]);
        queue.submit_notice_acks(vec![NoticeAckRow { password: "q".into(), ..ack.clone() }]);
        queue.submit_traffic(TrafficSnapshot::default());
        queue.submit_snapshot(Database::default());
        let Some((_, PersistenceUpdate::NoticeAcks(acks))) = queue.take_pending() else { panic!("the acks first") };
        assert_eq!(acks.len(), 2, "coalesced");
        assert!(matches!(queue.take_pending(), Some((_, PersistenceUpdate::Snapshot(_)))), "the traffic went, the snapshot after");
        assert!(queue.take_pending().is_none());

        // the review's F1: an ack kept ahead of a snapshot that dropped an earlier one tells that one's waiter nothing — the
        // change is on disk only when the snapshot behind the ack is
        let mut queue = PersistenceQueue::default();
        let (s1, _) = queue.submit_snapshot(Database::default());
        let (a2, _) = queue.submit_notice_acks(vec![ack]);
        let (s3, _) = queue.submit_snapshot(Database::default());
        assert!(s1 < a2 && a2 < s3);
        let Some((revision, PersistenceUpdate::NoticeAcks(_))) = queue.take_pending() else { panic!("the ack kept, first") };
        assert!(!queue.finish(revision, true, true));
        assert!(queue.processed_revision < s1 && queue.successful_revision < s1, "S1's waiter is still waiting");
        let Some((revision, PersistenceUpdate::Snapshot(_))) = queue.take_pending() else { panic!("then S3") };
        assert!(queue.finish(revision, false, true));
        assert!(queue.successful_revision >= s1, "S3 holds S1's change: its waiter is told now");
    }

    #[tokio::test]
    async fn messages_and_their_acks_round_trip_through_the_store() {
        let unique = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default().as_nanos();
        let directory = std::env::temp_dir().join(format!("csqtt-notices-test-{unique}"));
        let persistence = DatabasePersistence::new(directory.clone()).unwrap();
        let mut db = notice_db();
        let far = now() + 86_400;
        db.notices.insert("all".into(), notice("all", 1, 10, far, NoticeTo::All));
        db.notices.insert("grp".into(), notice("grp", 2, 20, far, NoticeTo::Group("friends".into())));
        db.notices.insert("two".into(), notice("two", 1, 30, far, NoticeTo::Passwords(vec!["laptop".into(), "masha".into()])));
        persistence.wait(persistence.submit(db.clone())).await.unwrap();
        // acks go as deltas; a snapshot right after them keeps them
        let n = now();
        let rows: Vec<NoticeAckRow> = [("all", "masha"), ("all", "oleg"), ("grp", "oleg"), ("two", "laptop")]
            .iter()
            .filter_map(|(id, pw)| db.record_notice_ack(id, db.notices[*id].rev, pw, n, true))
            .collect();
        assert_eq!(rows.len(), 4);
        persistence.submit_notice_acks(rows);
        db.dns = "1.1.1.1".into();
        persistence.wait(persistence.submit(db.clone())).await.unwrap();
        let loaded = load_database(&directory).unwrap();
        let without_acks = |m: &BTreeMap<String, Notice>| m.values().map(|n| Notice { acks: BTreeSet::new(), ..n.clone() }).collect::<Vec<_>>();
        assert_eq!(without_acks(&loaded.notices), without_acks(&db.notices));
        let acks = |db: &Database, id: &str| db.notices[id].acks.iter().cloned().collect::<Vec<_>>();
        assert_eq!(acks(&loaded, "all"), ["masha", "oleg"]);
        assert_eq!(acks(&loaded, "grp"), ["oleg"]);
        assert_eq!(loaded.notices["two"].to, NoticeTo::Passwords(vec!["laptop".into(), "masha".into()]));
        assert_eq!(loaded.notices["grp"].to, NoticeTo::Group("friends".into()));
        assert_eq!(loaded.notices["grp"].rev, 2);
        // an edit (rev 3) and a removal: their acks leave the table with the snapshot; the rest stay
        let mut edited = loaded.clone();
        edited.notices.get_mut("grp").unwrap().rev = 3;
        edited.notices.get_mut("grp").unwrap().acks.clear();
        edited.notices.remove("two");
        persistence.wait(persistence.submit(edited)).await.unwrap();
        let store = rusqlite::Connection::open(directory.join(super::DATABASE_FILE)).unwrap();
        let rows: i64 = store.query_row("SELECT COUNT(*) FROM notice_acks", [], |r| r.get(0)).unwrap();
        assert_eq!(rows, 2, "the two acks of «all»");
        // a row of another rev that slipped past (a delta behind the edit) is no ack at load
        store.execute("INSERT INTO notice_acks (notice_id, password, rev) VALUES ('grp', 'masha', 2)", []).unwrap();
        let reloaded = load_database(&directory).unwrap();
        assert!(reloaded.notices["grp"].acks.is_empty());
        assert!(!reloaded.notices.contains_key("two"));
        assert_eq!(acks(&reloaded, "all"), ["masha", "oleg"]);
        let _ = std::fs::remove_dir_all(directory);
    }
}
