// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//
// Card p3-networks: the home networks behind a router that is a client of this server. Only under the swg panel: desired.json gives
// a password its networks (`nets`), and one of the password's devices carries them — a program that said `w1` in its GETCONF: it can
// take a network's traffic and its owner allowed it. A phone never says it.
//   - The dataplane holds one sorted table for the server ([Table]): a packet whose source is not its session's own address passes
//     only when the table gives that source to this address, and only towards the tunnel's own /24, where every rightful answer
//     goes (the node puts its own tunnel address on everybody else's). Everything else a home address sends would pass by the
//     node's blocking and routing, which know a client by its tunnel address. A packet to a network goes to the device it is given to.
//     Traffic of the own address and to the /24 never reaches the table.
//   - The router is told what it carries, and for whom: `NETWORKS`, sent when it changes, when the router asks anew and once in [TELL_AGAIN] (a lost datagram).
//   - The node is told what this server holds: `<config dir>/networks.json`, put right when it says something else or is gone. The node routes a
//     network only while the file names it. It is removed at the start, before the TUN is there, so an old one never speaks for this process.

use std::collections::BTreeMap;
use std::net::Ipv4Addr;
use std::sync::Arc;
use std::sync::atomic::Ordering;
use std::time::{Duration, Instant};

use crate::App;
use crate::protocol::{DeviceKey, ProtocolCommand, Session};

pub const FILE: &str = "networks.json";
/// How many networks one password may have (the panel's own limit).
const MAX: usize = 8;
/// How often who carries is looked at, beside every change.
const EVERY: Duration = Duration::from_secs(5);
/// A device is on while a packet of its came in this many seconds (as streams.json counts).
const LIVE_SECS: u64 = 30;
/// The router is told again after this long: a datagram may be lost, and a home that stays shut would need a reconnect.
pub const TELL_AGAIN: Duration = Duration::from_secs(60);

/// One IPv4 network: its first and last address, and the length of its prefix.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub struct Net {
    first: u32,
    last: u32,
    bits: u8,
}

impl Net {
    /// `a.b.c.d/n` with no host bits, 1–32. The node judges a network before it writes it here; what would break this server
    /// itself is refused once more: one over the tunnel's own /24.
    fn parse(text: &str) -> Option<Self> {
        let (address, bits) = text.split_once('/')?;
        let first = u32::from(address.parse::<Ipv4Addr>().ok()?);
        let bits = bits.parse::<u8>().ok().filter(|bits| (1..=32).contains(bits))?;
        let hosts = u32::MAX.checked_shr(u32::from(bits)).unwrap_or(0);
        let net = Self { first, last: first | hosts, bits };
        (first & hosts == 0 && !net.overlaps(own_net())).then_some(net)
    }

    fn overlaps(self, other: Self) -> bool {
        self.first <= other.last && other.first <= self.last
    }
}

impl std::fmt::Display for Net {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}/{}", Ipv4Addr::from(self.first), self.bits)
    }
}

fn own_net() -> Net {
    let [a, b, c] = crate::swgpanel::subnet_prefix();
    let first = u32::from_be_bytes([a, b, c, 0]);
    Net { first, last: first | 0xff, bits: 24 }
}

/// What the dataplane reads: every carried network and the tunnel address it is given to, sorted; no two overlap.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Table(Box<[(Net, [u8; 4])]>);

impl Table {
    fn holder(&self, address: [u8; 4]) -> Option<[u8; 4]> {
        let address = u32::from_be_bytes(address);
        let at = self.0.partition_point(|(net, _)| net.last < address);
        self.0.get(at).filter(|(net, _)| net.first <= address).map(|(_, ip)| *ip)
    }

    /// The device a packet to a network goes to, as the route table's key.
    pub fn key_of(&self, packet: &[u8]) -> Option<usize> {
        if self.0.is_empty() || packet.first()? >> 4 != 4 {
            return None;
        }
        crate::tun_device::route_index(self.holder(packet.get(16..20)?.try_into().ok()?)?)
    }

    /// Whether a packet of the device at `tunnel_ip` with another source than its own comes from a network it carries, towards the
    /// tunnel's own /24.
    pub fn passes(&self, packet: &[u8], tunnel_ip: Option<[u8; 4]>) -> bool {
        let address = |at: std::ops::Range<usize>| packet.get(at).and_then(|bytes| <[u8; 4]>::try_from(bytes).ok());
        let (false, Some(4), Some(own), Some(source), Some(to)) =
            (self.0.is_empty(), packet.first().map(|version| version >> 4), tunnel_ip, address(12..16), address(16..20))
        else {
            return false;
        };
        to[..3] == crate::swgpanel::subnet_prefix() && self.holder(source) == Some(own)
    }
}

/// What desired.json gives and who carries it now.
#[derive(Default)]
pub struct Networks {
    state: std::sync::Mutex<State>,
    wake: tokio::sync::Notify,
}

#[derive(Default)]
struct State {
    /// each password's networks, none overlapping another's
    wanted: BTreeMap<String, Vec<Net>>,
    /// the device that carries a password's networks, and its address
    carriers: BTreeMap<String, Carrier>,
    /// the table the dataplane has
    table: Table,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Carrier {
    device: DeviceKey,
    ip: [u8; 4],
    /// its first session here: the device that came first carries
    since: u64,
    live: bool,
}

impl Networks {
    /// The table a dataplane starts with: one that failed is made anew inside a server that goes on, and nothing would send it again.
    pub fn table(&self) -> Table {
        crate::lock_unpoison(&self.state).table.clone()
    }
}

/// What a session was last told, and when.
#[derive(Default)]
pub struct Told(std::sync::Mutex<Option<(String, Instant)>>);

/// The node's word before this process has one of its own: none.
pub fn forget_file(config_dir: &std::path::Path) {
    let _ = std::fs::remove_file(config_dir.join(FILE));
}

/// desired.json's networks, `(password, its nets)` in the file's order. A value that is no list, an entry that is no network, one past
/// [MAX] and one that overlaps an earlier one are left out: never held, so the node does not route them.
pub fn take_desired<'a>(app: &Arc<App>, given: impl Iterator<Item = (&'a str, &'a serde_json::Value)>) {
    let mut wanted: BTreeMap<String, Vec<Net>> = BTreeMap::new();
    let mut taken: Vec<Net> = Vec::new();
    for (password, nets) in given {
        for net in nets.as_array().into_iter().flatten().take(MAX).filter_map(|net| Net::parse(net.as_str()?)) {
            if taken.iter().any(|other| other.overlaps(net)) {
                eprintln!("[NETWORKS] {net}: a network of this server overlaps it, left out");
                continue;
            }
            taken.push(net);
            wanted.entry(password.to_owned()).or_default().push(net);
        }
    }
    {
        let mut state = crate::lock_unpoison(&app.networks.state);
        if state.wanted == wanted {
            return;
        }
        state.wanted = wanted;
    }
    settle(app);
    app.networks.wake.notify_one();
}

/// Who carries each password's networks now, and the dataplane's table after it. Called before an address goes to a session: the
/// table then never names an address that is another device's by now.
pub fn settle(app: &Arc<App>) {
    let mut state = crate::lock_unpoison(&app.networks.state);
    if state.wanted.is_empty() && state.table.0.is_empty() {
        return;
    }
    let now = wall_secs();
    let mut devices: BTreeMap<String, Vec<Carrier>> = BTreeMap::new();
    for entry in app.sessions.iter() {
        let session = entry.value();
        if !session.carries.load(Ordering::Acquire) || !state.wanted.contains_key(&session.password) {
            continue;
        }
        let Some(ip) = *crate::lock_unpoison(&session.tunnel_ip) else { continue };
        let live = now.saturating_sub(session.last_inbound.load(Ordering::Relaxed)) < LIVE_SECS;
        let of = devices.entry(session.password.clone()).or_default();
        match of.iter_mut().find(|carrier| carrier.device == session.device) {
            Some(carrier) => {
                carrier.since = carrier.since.min(session.id);
                carrier.live |= live;
            }
            None => of.push(Carrier { device: session.device, ip, since: session.id, live }),
        }
    }
    let mut carriers = BTreeMap::new();
    for (password, devices) in devices {
        let current = state.carriers.get(&password).and_then(|now| devices.iter().find(|carrier| carrier.device == now.device));
        // the one that carries goes on while it is on; silent, it gives way to one that is on
        let next = current
            .filter(|carrier| carrier.live)
            .or_else(|| devices.iter().filter(|carrier| carrier.live).min_by_key(|carrier| carrier.since))
            .or(current);
        if let Some(carrier) = next {
            carriers.insert(password, *carrier);
        }
    }
    let mut rows: Vec<(Net, [u8; 4])> = carriers
        .iter()
        .flat_map(|(password, carrier)| state.wanted[password].iter().map(|net| (*net, carrier.ip)))
        .collect();
    rows.sort_unstable();
    let table = Table(rows.into());
    state.carriers = carriers;
    if state.table != table {
        // under the lock: two settles never send their tables in the other order
        if let Err(error) = crate::protocol::command(app, ProtocolCommand::SetNetworks(table.clone())) {
            eprintln!("[NETWORKS] {error:#}");
            return;
        }
        state.table = table;
        app.networks.wake.notify_one();
    }
}

/// What a session of `password`'s `device` is told: the networks it carries (none: it does not) and the tunnel's /24 they are for.
fn words(state: &State, password: &str, device: DeviceKey) -> String {
    let carries = state.carriers.get(password).is_some_and(|carrier| carrier.device == device);
    let to: Vec<String> = match state.wanted.get(password) {
        Some(nets) if carries => nets.iter().map(ToString::to_string).collect(),
        _ => Vec::new(),
    };
    serde_json::json!({ "version": 1, "to": to, "from": own_net().to_string() }).to_string()
}

/// Tells one router what it carries: new words at once, the same ones when `after` has passed since. One line, whole in one datagram
/// (eight networks at most): `NETWORKS:{"version":1,"to":[…],"from":"…/24"}`. Sent under the session's lock, so no older words follow newer.
pub fn tell(app: &Arc<App>, session: &Session, now: Instant, after: Duration) {
    if !session.carries.load(Ordering::Acquire)
        || !session.has_tunnel.load(Ordering::Acquire)
        || session.worker_id.load(Ordering::Acquire) > 1
    {
        return;
    }
    let mut told = crate::lock_unpoison(&session.networks_told.0);
    let words = words(&crate::lock_unpoison(&app.networks.state), &session.password, session.device);
    if told.as_ref().is_some_and(|(before, at)| *before == words && now.saturating_duration_since(*at) < after) {
        return;
    }
    let payload = format!("NETWORKS:{words}").into_bytes();
    if crate::protocol::command(app, ProtocolCommand::SendPlain { session_id: session.id, payload }).is_ok() {
        *told = Some((words, now));
    }
}

/// The node's file: `{password: {"held": [networks], "by": "<address of the device that carries them>" | ""}}`.
fn report(state: &State) -> BTreeMap<String, serde_json::Value> {
    let row = |(password, nets): (&String, &Vec<Net>)| {
        let by = state.carriers.get(password).filter(|carrier| carrier.live).map(|carrier| Ipv4Addr::from(carrier.ip).to_string());
        let held: Vec<String> = nets.iter().map(ToString::to_string).collect();
        (password.clone(), serde_json::json!({ "held": held, "by": by.unwrap_or_default() }))
    };
    state.wanted.iter().map(row).collect()
}

#[cfg(test)]
pub fn report_of(app: &Arc<App>) -> serde_json::Value {
    serde_json::json!(report(&crate::lock_unpoison(&app.networks.state)))
}

/// Puts the file right when it says something else, or is gone: without it the node takes this for a server that cannot carry networks.
pub fn keep_file(app: &App) -> anyhow::Result<()> {
    let path = app.config_dir.join(FILE);
    let bytes = serde_json::to_vec(&report(&crate::lock_unpoison(&app.networks.state)))?;
    if std::fs::read(&path).is_ok_and(|there| there == bytes) {
        return Ok(());
    }
    crate::vk_server::write_private(&path, &bytes)
}

/// The task (under `--desired` only): who carries, the routers' words and the node's file.
pub async fn run(app: Arc<App>) {
    let mut failing = false;
    let mut tick = tokio::time::interval(EVERY);
    tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    loop {
        tokio::select! {
            _ = tick.tick() => {}
            _ = app.networks.wake.notified() => {}
        }
        settle(&app);
        let sessions: Vec<Arc<Session>> = app.sessions.iter().map(|entry| entry.value().clone()).filter(|session| session.carries.load(Ordering::Acquire)).collect();
        for session in sessions {
            tell(&app, &session, Instant::now(), TELL_AGAIN);
        }
        let kept = keep_file(&app);
        if let (Err(error), false) = (&kept, failing) {
            eprintln!("[NETWORKS] {FILE} не записан: {error:#}");
        }
        failing = kept.is_err();
    }
}

fn wall_secs() -> u64 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |since| since.as_secs())
}
