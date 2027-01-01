// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//
// Card p3-controls-server (2.6.1, owner controls O2): what the server's owner sets for its clients beyond a key's limits — the
// client settings the owner fixes, «only apps that follow the restrictions» and «bind to device». Both switches are off unless
// switched on; with nothing set here every client is answered as before the card. The owner's main password has no row, and
// neither switch reaches it: callers ask only for a key of `Database::passwords`.

use crate::model::{Database, PasswordEntry};
use serde::{Deserialize, Serialize};

/// The refusal every core before the card takes for a final one, whatever its version (2.5.3's knows no `device_limit`): it writes
/// `FATAL_AUTH`, on which the app ends the run. The core alone tries again, 5 s to 5 min apart.
pub const DENIED_DEACTIVATED: &str = "DENIED:deactivated";
/// Final for 2.6.0's core in the same way.
pub const DENIED_DEVICE_LIMIT: &str = "DENIED:device_limit";
/// Only for a client that said `o1`: an older core takes a refusal it does not know for one that may pass, and tries again.
pub const DENIED_DEVICE_BOUND: &str = "DENIED:device_bound";

/// How long an unbound device is refused: its app connects again by itself and would take the place back first.
pub const UNBOUND_REST_SECS: i64 = 600;
/// How long `no_word_at` / `no_id_at` stands before it is written again, as `old_app_at`.
const NOTE_SECS: i64 = 3_600;

/// The settings the owner fixed for every client of the server; what is not here the user chooses. Sent in HASHES as `set` to a
/// client that said `o1`, stored as this JSON in the meta row `client_set`, read from desired.json's `client_set`.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct ClientSet {
    /// the server's own way of calls (`vk_calls`)
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub calls: bool,
    /// the server's own provider (`prov`)
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub prov: bool,
    /// 0: «Динамически»; 3–100: that many
    #[serde(skip_serializing_if = "Option::is_none")]
    pub streams: Option<u32>,
    /// the server's DNS
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub dns: bool,
    /// «Локальная сеть напрямую»
    #[serde(skip_serializing_if = "Option::is_none")]
    pub lan: Option<bool>,
}

impl ClientSet {
    pub fn streams_ok(&self) -> bool {
        self.streams.is_none_or(|streams| streams == 0 || (3..=100).contains(&streams))
    }

    /// A count no client could take is no setting.
    pub fn cleaned(mut self) -> Self {
        if !self.streams_ok() {
            self.streams = None;
        }
        self
    }

    /// The meta row's value; none: nothing is set.
    pub fn stored(&self) -> Option<String> {
        (*self != Self::default()).then(|| serde_json::to_string(self).ok()).flatten()
    }

    pub fn from_stored(value: &str) -> Self {
        serde_json::from_str::<Self>(value).unwrap_or_default().cleaned()
    }

    pub fn from_desired(value: &serde_json::Value) -> Self {
        Self::deserialize(value).unwrap_or_default().cleaned()
    }
}

/// A device that holds one of its key's places (table `bound_devices`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct BoundDevice {
    pub device: u128,
    pub bound_at: i64,
    /// when a run of the device last connected; not kept up while it is on
    pub last_at: i64,
}

/// A device id as the client sends it and the store, the panels and desired.json write it: 32 lowercase hex digits.
pub fn device_hex(device: u128) -> String {
    format!("{device:032x}")
}

pub fn device_from_hex(hex: &str) -> Option<u128> {
    (hex.len() == 32 && hex.bytes().all(|byte| byte.is_ascii_hexdigit())).then(|| u128::from_str_radix(hex, 16).ok()).flatten()
}

/// Card p3-backup: the bindings inside a copy, each `[device id, bound_at, last_at]`.
pub mod bound_json {
    use super::{BoundDevice, device_from_hex, device_hex};
    use serde::{Deserialize, Deserializer, Serialize, Serializer, de::Error};

    pub fn serialize<S: Serializer>(bound: &[BoundDevice], serializer: S) -> Result<S::Ok, S::Error> {
        bound.iter().map(|one| (device_hex(one.device), one.bound_at, one.last_at)).collect::<Vec<_>>().serialize(serializer)
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(deserializer: D) -> Result<Vec<BoundDevice>, D::Error> {
        Vec::<(String, i64, i64)>::deserialize(deserializer)?
            .into_iter()
            .map(|(device, bound_at, last_at)| {
                let device = device_from_hex(&device).ok_or_else(|| D::Error::custom("a device id is 32 hex digits"))?;
                Ok(BoundDevice { device, bound_at, last_at })
            })
            .collect()
    }
}

/// desired.json's `unbind`: `<device id>@<bound_at>`, one exact binding.
pub fn parse_unbind(text: &str) -> Option<(u128, i64)> {
    let (device, bound_at) = text.split_once('@')?;
    Some((device_from_hex(device)?, bound_at.parse().ok()?))
}

impl Database {
    /// Card p3-bind-per-key: what was chosen for a key apart from the server's switch: its own choice, else its group's; none:
    /// it follows the switch. Under swg-panel only what desired.json wrote on the key counts: a group is one from before a take-over.
    pub fn binds_by_choice(&self, entry: &PasswordEntry) -> Option<bool> {
        let group = || self.groups.get(&entry.group_id).filter(|_| !crate::swgpanel::run_by_swg());
        entry.bind_devices.or_else(|| group()?.bind_devices)
    }

    /// Card p3-bind-per-key: whether a key is bound to its devices. Everything that depends on it asks here.
    pub fn binds(&self, entry: &PasswordEntry) -> bool {
        self.binds_by_choice(entry).unwrap_or(self.bind_devices)
    }

    /// Whether the owner's switches turn a client of `key` away, and the refusal it stops on. `device`: none for an app that sends
    /// no id. `follows`: it said `o1` — which also promises an id, so without one the word does not count. Asked before the key's
    /// limit is looked at, so that a device with no place never makes a bound one give way.
    pub fn turns_away(&self, key: &str, device: Option<u128>, follows: bool, now: i64) -> Option<&'static str> {
        if self.strict_apps && !(follows && device.is_some()) {
            return Some(DENIED_DEACTIVATED);
        }
        let entry = self.passwords.get(key)?;
        if !self.binds(entry) {
            return None;
        }
        let Some(device) = device else {
            return Some(DENIED_DEACTIVATED);
        };
        if entry.bound.iter().any(|bound| bound.device == device) {
            return None;
        }
        let rests = self
            .unbound_at
            .get(&(key.to_owned(), device))
            .is_some_and(|at| (0..UNBOUND_REST_SECS).contains(&(now - at)));
        let places = self.device_limit_of(entry, crate::swgpanel::run_by_swg()) as usize;
        (rests || entry.bound.len() >= places).then_some(if follows { DENIED_DEVICE_BOUND } else { DENIED_DEVICE_LIMIT })
    }

    /// Notes a key's client that a switch would cut — one without the word (or without the id it promises), one without an id — for
    /// the list the owner sees before switching it on; at most once an hour a key. Returns whether the store changed.
    pub fn note_unfollowing(&mut self, key: &str, device: Option<u128>, follows: bool, now: i64) -> bool {
        let Some(entry) = self.passwords.get_mut(key) else {
            return false;
        };
        let mut changed = false;
        for (seen, at) in [(!follows || device.is_none(), &mut entry.no_word_at), (device.is_none(), &mut entry.no_id_at)] {
            if seen && at.is_none_or(|at| now.saturating_sub(at) >= NOTE_SECS) {
                *at = Some(now);
                changed = true;
            }
        }
        changed
    }

    /// An admitted device takes its place, or keeps it: `connects` — a new run of it — is when it was last seen. Returns whether
    /// the store changed. The caller has asked [Self::turns_away] under the same lock.
    pub fn bind_device(&mut self, key: &str, device: u128, connects: bool, now: i64) -> bool {
        if !self.passwords.get(key).is_some_and(|entry| self.binds(entry)) {
            return false;
        }
        let Some(entry) = self.passwords.get_mut(key) else {
            return false;
        };
        match entry.bound.iter_mut().find(|bound| bound.device == device) {
            Some(bound) if connects => bound.last_at = now,
            Some(_) => return false,
            None => entry.bound.push(BoundDevice { device, bound_at: now, last_at: now }),
        }
        true
    }

    /// Takes one exact binding away and refuses its device for [UNBOUND_REST_SECS]; false: the key has no such binding (it was
    /// taken away already, or the device was bound again since), and nothing changes. The caller ends the device's sessions.
    pub fn unbind_device(&mut self, key: &str, device: u128, bound_at: i64, now: i64) -> bool {
        let Some(entry) = self.passwords.get_mut(key) else {
            return false;
        };
        let before = entry.bound.len();
        entry.bound.retain(|bound| (bound.device, bound.bound_at) != (device, bound_at));
        if entry.bound.len() == before {
            return false;
        }
        self.rest_unbound(key, &[device], now);
        true
    }

    /// Card p3-unbind-all: takes every binding the key has now away, each device refused as [Self::unbind_device] refuses one. Returns
    /// the devices; none: nothing changed. The caller ends their sessions.
    pub fn unbind_all(&mut self, key: &str, now: i64) -> Vec<u128> {
        let Some(entry) = self.passwords.get_mut(key) else {
            return Vec::new();
        };
        let devices: Vec<u128> = entry.bound.drain(..).map(|bound| bound.device).collect();
        self.rest_unbound(key, &devices, now);
        devices
    }

    fn rest_unbound(&mut self, key: &str, devices: &[u128], now: i64) {
        self.unbound_at.retain(|_, at| (0..UNBOUND_REST_SECS).contains(&(now - *at)));
        self.unbound_at.extend(devices.iter().map(|device| ((key.to_owned(), *device), now)));
    }

    /// «Bind to device» of the server: going off forgets the bindings of the keys that follow it. Returns whether anything changed.
    pub fn set_bind_devices(&mut self, on: bool) -> bool {
        let changed = self.bind_devices != on;
        self.bind_devices = on;
        self.forget_unbound() || changed
    }

    /// Card p3-bind-per-key: a key that is not bound holds no bindings. Called after every change that may have ended one — of the
    /// server's switch, a key, a group, or which group a key is in — and at the start. Returns whether the store changed.
    pub fn forget_unbound(&mut self) -> bool {
        let free: std::collections::HashSet<String> =
            self.passwords.iter().filter(|(_, entry)| !self.binds(entry)).map(|(key, _)| key.clone()).collect();
        self.unbound_at.retain(|(key, _), _| !free.contains(key));
        let mut changed = false;
        for (_, entry) in self.passwords.iter_mut().filter(|(key, entry)| !entry.bound.is_empty() && free.contains(*key)) {
            entry.bound.clear();
            changed = true;
        }
        changed
    }
}
