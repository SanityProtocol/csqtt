//! «С сервера» in the core (plan VK-ACCOUNT-ENTRY §4c D4, D5; card p3-vk-server-calls): the TURN logins the server
//! made under its own VK account. The core makes no VK request of its own in this way. Its logins come from the app at
//! a start (the ones it kept, `TURN_LOGINS_BOOTSTRAP:` on stdin), from the server straight to its tunnel port when
//! those are not enough (`turn_logins`, Q30), and through the tunnel while it runs (`TURNLOGINS`). Every set the core
//! takes is said to the app (`TURN_LOGINS` event), which keeps it for the next start.
//!
//! A group of 10 streams holds two logins on two relay hosts; each fetch of the group's credentials takes the other one
//! (`get`). So the worker's rule for a new set — after a 486, or after 10 allocations on one — moves the group to its
//! other host, where the client's dropped relays (a network switch) do not hold the account's 10 (M18).

use crate::auth::TurnCredentials;
use crate::events::Events;
use crate::turn_logins::{self, AnswerParts, Keys, Login, Logins};
use anyhow::{Context, Result, bail};
use std::net::SocketAddr;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

/// A kept login with at least this left starts a run without asking the server (card p3-from-server-start). It is the time to
/// the first connect, which brings fresh ones: past a login's `until` nothing usable is held, and [`ServerLogins::get`] would
/// ask the server that may be out of reach. The allocation itself is safe: `until` is VK's own end less 30 min.
const START_LEFT_SECS: u64 = 5 * 60;
/// The direct request: resent while no answer comes, for at most [`DIRECT_TIMEOUT`], each gap drawn from this range
/// (1.5 s on average, as the fixed gap was) so no fixed period marks the requests.
const DIRECT_RESEND_MS: std::ops::RangeInclusive<u64> = 1000..=2000;

fn direct_resend_gap() -> Duration {
    use rand::RngExt;
    Duration::from_millis(rand::rng().random_range(DIRECT_RESEND_MS))
}
pub const DIRECT_TIMEOUT: Duration = Duration::from_secs(20);
pub const BOOTSTRAP_PREFIX: &str = "TURN_LOGINS_BOOTSTRAP:";

/// Why the server gave no logins (`ERROR` codes the app reads).
pub const ERROR_UNREACHABLE: &str = "TURN_LOGINS_UNREACHABLE";
pub const ERROR_REFUSED_PREFIX: &str = "TURN_LOGINS_";

pub fn now_secs() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|elapsed| elapsed.as_secs())
        .unwrap_or(0)
}

pub static ACTIVE_LOGINS: OnceLock<Arc<ServerLogins>> = OnceLock::new();

/// `-keep-server-logins` (card p3-from-server-start): this run began as «С сервера», got no logins and goes on as «Свой
/// звонок». It uses none of the server's logins, but takes its push for the app to keep, so the next start is «С сервера».
pub static KEEPS_FOR_NEXT: AtomicBool = AtomicBool::new(false);

/// Whether this run is on «С сервера».
fn active() -> bool {
    ACTIVE_LOGINS.get().is_some()
}

/// Whether GETCONF announces `t1`, and so `TURNLOGINS` comes: a run on «С сервера», or one that keeps them for the next.
pub fn reads_push() -> bool {
    active() || KEEPS_FOR_NEXT.load(Ordering::Relaxed)
}

pub fn install(logins: Arc<ServerLogins>) {
    let _ = ACTIVE_LOGINS.set(logins);
}

/// The workers a run agreed with the server (TUNCONF's `workers=`), capped on «С сервера» by the groups it holds logins
/// for: a group's workers start when its logins have come, never before to back off on none (the verify's N3).
pub fn cap_agreed(agreed: usize) -> usize {
    ACTIVE_LOGINS.get().map_or(agreed, |held| held.cap(agreed))
}

/// A `TURNLOGINS` message of the server, reassembled: its logins replace the held ones, and the app keeps them.
pub fn pushed(json: &str, events: &Events) {
    take_push(json, events, ACTIVE_LOGINS.get());
}

/// `held`: the run's own logins; None: the run only keeps the server's for the next start ([`KEEPS_FOR_NEXT`]).
fn take_push(json: &str, events: &Events, held: Option<&Arc<ServerLogins>>) {
    let Ok(logins) = serde_json::from_str::<Logins>(json) else {
        crate::log_error!("[С СЕРВЕРА] Логины от сервера не разобраны");
        return;
    };
    if !logins.refused.is_empty() {
        crate::log_error!("[С СЕРВЕРА] Сервер не дал логинов: {}", logins.refused);
        // a run that only keeps them for the next start lost nothing: the line above is all it says
        if held.is_some() {
            events.error(&refusal_code(&logins.refused), &refusal_message(&logins.refused), false);
        }
        return;
    }
    if let Some(held) = held {
        held.replace(&logins);
        held.rescale();
    }
    crate::log_error!("[С СЕРВЕРА] Свежие логины через туннель: групп {}", logins.groups.len());
    events.turn_logins(json);
}

pub fn refusal_code(refused: &str) -> String {
    format!("{ERROR_REFUSED_PREFIX}{}", refused.to_ascii_uppercase())
}

pub fn refusal_message(refused: &str) -> String {
    match refused {
        turn_logins::refusal::OFF => "Сервер больше не раздаёт звонки VK",
        turn_logins::refusal::NO_ACCOUNT => "Аккаунт VK сервера не работает",
        turn_logins::refusal::DENIED => "Пароль подключения отключён или истёк",
        turn_logins::refusal::DEVICES => "Достигнут лимит устройств для этого пароля",
        _ => "Сервер не смог получить звонки VK, попробует позже",
    }
    .to_owned()
}

#[derive(Default)]
struct Held {
    groups: Vec<Vec<Login>>,
    /// per group, how many fetches it has had: the next takes login `taken % len`
    taken: Vec<usize>,
    no_dns: bool,
}

/// The logins this run holds, and how to ask the server for more.
pub struct ServerLogins {
    held: Mutex<Held>,
    peer: SocketAddr,
    password: Arc<str>,
    device: Option<u128>,
    streams: u32,
    fetching: tokio::sync::Mutex<()>,
    events: Events,
    direct_timeout: Duration,
    /// The workers the run wants (its setting, then the server's agreed count); the run's target is this capped by the
    /// groups held, raised when a push brings more.
    agreed: AtomicUsize,
    scale: OnceLock<(Arc<AtomicUsize>, Arc<tokio::sync::Notify>)>,
}

impl ServerLogins {
    pub fn new(logins: &Logins, peer: SocketAddr, password: Arc<str>, device: Option<u128>, streams: u32, events: Events) -> Arc<Self> {
        let held = Self {
            held: Mutex::new(Held::default()),
            peer,
            password,
            device,
            streams,
            fetching: tokio::sync::Mutex::new(()),
            events,
            direct_timeout: DIRECT_TIMEOUT,
            agreed: AtomicUsize::new(streams as usize),
            scale: OnceLock::new(),
        };
        held.replace(logins);
        Arc::new(held)
    }

    pub fn replace(&self, logins: &Logins) {
        let groups = turn_logins::usable(logins, now_secs());
        let mut held = self.held.lock().unwrap_or_else(|error| error.into_inner());
        // a group's same ones again (every connect brings them): its next is still its next (card p3-one-group)
        let taken = groups.iter().enumerate().map(|(index, group)| if held.groups.get(index) == Some(group) { held.taken[index] } else { 0 }).collect();
        held.taken = taken;
        held.groups = groups;
        held.no_dns = logins.no_dns;
    }

    /// The run's target workers and its scale signal: a push that brings more groups raises the target to them.
    pub fn scale_with(&self, target: Arc<AtomicUsize>, notify: Arc<tokio::sync::Notify>) {
        let _ = self.scale.set((target, notify));
    }

    /// `agreed` workers capped by the groups held (at least one).
    pub fn cap(&self, agreed: usize) -> usize {
        self.agreed.store(agreed, Ordering::Release);
        let now = now_secs();
        let usable = self.held.lock().unwrap_or_else(|error| error.into_inner()).groups.iter().filter(|group| group.iter().any(|login| login.until > now)).count();
        agreed.min(usable * crate::worker::WORKERS_PER_GROUP).max(1)
    }

    fn rescale(&self) {
        if let Some((target, notify)) = self.scale.get() {
            let workers = self.cap(self.agreed.load(Ordering::Acquire));
            crate::stream_demand::set_target(workers, target, Some(notify));
        }
    }

    fn any_usable(&self) -> bool {
        let now = now_secs();
        self.held.lock().unwrap_or_else(|error| error.into_inner()).groups.iter().flatten().any(|login| login.until > now)
    }

    fn take(&self, group: usize) -> Option<Login> {
        let now = now_secs();
        let mut held = self.held.lock().unwrap_or_else(|error| error.into_inner());
        let Held { groups, taken, .. } = &mut *held;
        let logins: Vec<&Login> = groups.get(group)?.iter().filter(|login| login.until > now).collect();
        if logins.is_empty() {
            return None;
        }
        let login = logins[taken[group] % logins.len()].clone();
        taken[group] = taken[group].wrapping_add(1);
        Some(login)
    }

    /// The credentials of group `credential_id` (1-based, as the worker numbers its credential sets): its next login.
    /// A group with none while others have logins waits for the server's through the tunnel (they come at the run's first
    /// connect: a direct answer carries the first groups only); with none usable at all the server is asked straight.
    pub async fn get(&self, credential_id: usize) -> Result<TurnCredentials> {
        let group = credential_id.saturating_sub(1);
        if let Some(login) = self.take(group) {
            return credentials_of(&login);
        }
        if self.any_usable() {
            bail!("логины группы {} придут с сервера через туннель", group + 1);
        }
        {
            let _one = self.fetching.lock().await;
            if self.take_peek(group) {
                // another group's fetch brought them meanwhile
            } else {
                let no_dns = self.held.lock().unwrap_or_else(|error| error.into_inner()).no_dns;
                let logins = request(self.peer, no_dns, &self.password, self.device, self.streams, self.direct_timeout)
                    .await
                    .context("логины с сервера")?;
                if !logins.refused.is_empty() {
                    bail!("{}", refusal_message(&logins.refused));
                }
                self.replace(&logins);
                if let Ok(json) = serde_json::to_string(&logins) {
                    self.events.turn_logins(&json);
                }
            }
        }
        let login = self.take(group).with_context(|| format!("сервер не дал логина для группы {}", group + 1))?;
        credentials_of(&login)
    }

    /// Card p3-silent-start: whether any group holds a second login, on its own relay.
    pub fn has_others(&self) -> bool {
        let now = now_secs();
        self.held.lock().unwrap_or_else(|error| error.into_inner()).groups.iter().any(|group| group.iter().filter(|login| login.until > now).count() > 1)
    }

    /// The other login group `credential_id` holds, with no question to the server: it does not answer.
    pub fn other(&self, credential_id: usize) -> Result<Option<TurnCredentials>> {
        let group = credential_id.saturating_sub(1);
        let now = now_secs();
        let several = {
            let held = self.held.lock().unwrap_or_else(|error| error.into_inner());
            held.groups.get(group).is_some_and(|logins| logins.iter().filter(|login| login.until > now).count() > 1)
        };
        if !several {
            return Ok(None);
        }
        self.take(group).as_ref().map(credentials_of).transpose()
    }

    fn take_peek(&self, group: usize) -> bool {
        let now = now_secs();
        let held = self.held.lock().unwrap_or_else(|error| error.into_inner());
        held.groups.get(group).is_some_and(|logins| logins.iter().any(|login| login.until > now))
    }
}

pub(crate) fn credentials_of(login: &Login) -> Result<TurnCredentials> {
    let addresses: Vec<Arc<str>> = login
        .urls
        .iter()
        .map(|url| url.trim())
        .filter(|url| crate::turn_endpoint::is_supported_turn_uri(url))
        .map(Arc::from)
        .collect();
    if addresses.is_empty() {
        bail!("в логине сервера нет адреса TURN");
    }
    Ok(TurnCredentials {
        look: crate::turn_logins::look_of(login),
        username: Arc::from(login.username.as_str()),
        password: Arc::from(login.credential.as_str()),
        server_addresses: addresses.into(),
    })
}

/// A socket of one try of the direct request.
async fn try_socket(peer: SocketAddr) -> Result<tokio::net::UdpSocket> {
    let bind: SocketAddr = if peer.is_ipv4() { "0.0.0.0:0".parse()? } else { "[::]:0".parse()? };
    let socket = tokio::net::UdpSocket::bind(bind).await.context("UDP-сокет запроса логинов")?;
    socket.connect(peer).await.context("адрес сервера")?;
    Ok(socket)
}

/// The answer that comes to one try's socket: the server sends each answer whole to the port that asked.
async fn answer_on(socket: tokio::net::UdpSocket, ask: turn_logins::Ask, keys: Arc<Keys>) -> Logins {
    let mut answer = AnswerParts::to(ask);
    let mut buffer = vec![0u8; 2048];
    loop {
        match socket.recv(&mut buffer).await {
            Ok(read) => {
                if let Some(logins) = answer.take(&buffer[..read], &keys) {
                    return logins;
                }
            }
            // an ICMP error on a connected socket (nothing listens there): the answer may still come
            Err(_) => tokio::time::sleep(Duration::from_millis(200)).await,
        }
    }
}

/// The direct request (Q30): one datagram to the server's tunnel port, sealed and with no mark (F22), sent again after a
/// gap drawn from 1–2 s as a request of its own of the same ask (no two alike: the review's F2), the sealed answer's
/// parts collected, for at most `timeout`. A timeout is the server being unreachable from this network.
/// Card p3-from-server-start: every try leaves from a NEW socket and all of them are listened on to the end — on a network
/// that lets single exchanges through, the repeats of one socket are what it cuts. The server knows an ask by its address,
/// not its port (`vk_server::take_direct`).
/// Card p3-dns-question: when no answer has come for a few seconds the same ask goes through the network's DNS too
/// ([`crate::dns_ask`]), until `timeout` — never with `no_dns`, the owner's word in the logins last held.
pub async fn request(peer: SocketAddr, no_dns: bool, password: &str, device: Option<u128>, streams: u32, timeout: Duration) -> Result<Logins> {
    request_by(peer, dns_way(peer, no_dns), password, device, streams, timeout).await
}

fn dns_way(peer: SocketAddr, no_dns: bool) -> Option<crate::dns_ask::Way> {
    if no_dns { None } else { crate::dns_ask::Way::to(peer) }
}

async fn request_by(
    peer: SocketAddr,
    dns: Option<crate::dns_ask::Way>,
    password: &str,
    device: Option<u128>,
    streams: u32,
    timeout: Duration,
) -> Result<Logins> {
    // no way to the server at all is said at once; a later try's socket that fails is only that try's
    let mut socket = Some(try_socket(peer).await?);
    let keys = Arc::new(Keys::of(password));
    let ask = turn_logins::new_ask().context("нет случайных байтов для запроса логинов")?;
    let streams = streams.min(u32::from(u16::MAX)) as u16;
    // dropped with the function: the tries that got nothing end with it
    let mut tries = tokio::task::JoinSet::new();
    if let Some(way) = dns {
        tries.spawn(crate::dns_ask::ask(way, keys.clone(), ask, streams, device));
    }
    let deadline = tokio::time::Instant::now() + timeout;
    crate::log_error!("[С СЕРВЕРА] Запрос логинов напрямую к серверу");
    loop {
        let now = tokio::time::Instant::now();
        if now >= deadline {
            bail!("сервер не ответил на запрос логинов за {} с", timeout.as_secs());
        }
        if let Some(socket) = socket.take() {
            let packet = turn_logins::request(&keys, ask, now_secs(), streams, device)
                .context("нет случайных байтов для запроса логинов")?;
            // a send that fails (no route yet) is tried again at the next resend
            let _ = socket.send(&packet).await;
            tries.spawn(answer_on(socket, ask, keys.clone()));
        }
        let until = (now + direct_resend_gap()).min(deadline);
        tokio::select! {
            Some(Ok(logins)) = tries.join_next() => {
                crate::log_error!(
                    "[С СЕРВЕРА] Ответ сервера: групп {}{}",
                    logins.groups.len(),
                    if logins.refused.is_empty() { String::new() } else { format!(", отказ {}", logins.refused) }
                );
                return Ok(logins);
            }
            () = tokio::time::sleep_until(until) => socket = try_socket(peer).await.ok(),
        }
    }
}

/// The logins a start runs on (D5), and whether they are the server's (new to the app): the app's own while any group of them
/// has [`START_LEFT_SECS`] left — the groups it lacks come with the server's push at the first connect (card
/// p3-from-server-start; until it a start with fewer groups than its streams asked the server first, 20 s of silence on a
/// network that cuts it off, for an answer of one group) — else the server's answer to a direct request; the app's alone, if
/// the server cannot be reached and some of them are still usable. `Err` carries the event the app acts on: unreachable with none (D6), or the refusal.
pub async fn for_start(
    cached: Option<Logins>,
    peer: SocketAddr,
    password: &str,
    device: Option<u128>,
    streams: u32,
    timeout: Duration,
) -> std::result::Result<(Logins, bool), (String, String)> {
    let now = now_secs();
    let usable = cached.as_ref().map(|logins| turn_logins::usable(logins, now)).unwrap_or_default();
    if cached.as_ref().is_some_and(|logins| !turn_logins::usable(logins, now + START_LEFT_SECS).is_empty()) {
        crate::log_error!("[С СЕРВЕРА] Логины из памяти приложения: групп {}", usable.len());
        return Ok((cached.expect("usable came from it"), false));
    }
    let no_dns = cached.as_ref().is_some_and(|logins| logins.no_dns);
    match request(peer, no_dns, password, device, streams, timeout).await {
        Ok(logins) if logins.refused.is_empty() && !logins.groups.is_empty() => Ok((logins, true)),
        // the server said no for now, but kept logins still run: they do (D6 is for none usable; the review's F12) —
        // not for a refused password or the device limit, where no way to the server works
        Ok(logins)
            if !logins.refused.is_empty()
                && !usable.is_empty()
                && logins.refused != turn_logins::refusal::DENIED
                && logins.refused != turn_logins::refusal::DEVICES =>
        {
            crate::log_error!("[С СЕРВЕРА] Сервер не дал логинов ({}): запуск на сохранённых, групп {}", logins.refused, usable.len());
            Ok((cached.expect("usable came from it"), false))
        }
        Ok(logins) if !logins.refused.is_empty() => {
            Err((refusal_code(&logins.refused), refusal_message(&logins.refused)))
        }
        Ok(_) | Err(_) if !usable.is_empty() => {
            crate::log_error!("[С СЕРВЕРА] Сервер недоступен: запуск на сохранённых логинах, групп {}", usable.len());
            Ok((cached.expect("usable came from it"), false))
        }
        _ => Err((
            ERROR_UNREACHABLE.to_owned(),
            "Сервер недоступен из этой сети: звонки VK не получить".to_owned(),
        )),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_direct_requests_gaps_are_drawn_not_fixed() {
        let gaps: Vec<u64> = (0..2_000).map(|_| direct_resend_gap().as_millis() as u64).collect();
        assert!(gaps.iter().all(|gap| (1_000..=2_000).contains(gap)), "{:?} {:?}", gaps.iter().min(), gaps.iter().max());
        let distinct = gaps.iter().collect::<std::collections::HashSet<_>>().len();
        assert!(distinct > 500, "{distinct} distinct gaps of 2 000");
        let mean = gaps.iter().sum::<u64>() as f64 / gaps.len() as f64;
        // 1.5 s on average, as the fixed gap was: the same number of requests in DIRECT_TIMEOUT (σ of the mean ≈ 6.5 ms)
        assert!((1_460.0..=1_540.0).contains(&mean), "mean {mean}");
        // both halves of the range are drawn
        assert!(gaps.iter().any(|gap| *gap < 1_100) && gaps.iter().any(|gap| *gap > 1_900));
    }

    fn login(name: &str, until: u64) -> Login {
        Login { username: name.into(), credential: "c".into(), urls: vec!["turn:10.0.0.1:3478?transport=udp".into()], until, kind: String::new() }
    }

    fn logins(groups: Vec<Vec<Login>>) -> Logins {
        Logins { version: turn_logins::VERSION, streams: (groups.len() * 10) as u32, groups, ..Default::default() }
    }

    fn held(groups: Vec<Vec<Login>>) -> Arc<ServerLogins> {
        let mut held = ServerLogins::new(&logins(groups), "127.0.0.1:9".parse().unwrap(), Arc::from("pw"), None, 20, Events::new(false));
        Arc::get_mut(&mut held).unwrap().direct_timeout = Duration::from_millis(400);
        held
    }

    #[tokio::test]
    async fn each_fetch_of_a_group_takes_its_other_login_so_a_486_moves_it_to_the_other_host() {
        let far = now_secs() + 3600;
        let held = held(vec![vec![login("a1", far), login("a2", far)], vec![login("b1", far), login("b2", far)]]);
        let first = held.get(1).await.unwrap();
        let second = held.get(1).await.unwrap();
        let third = held.get(1).await.unwrap();
        assert_eq!((&*first.username, &*second.username, &*third.username), ("a1", "a2", "a1"));
        assert_eq!(&*held.get(2).await.unwrap().username, "b1", "groups are apart");
    }

    /// Card p3-silent-start: a start the server does not answer takes the group's other login, and asks nobody for one.
    #[test]
    fn a_silent_start_takes_the_groups_other_login_when_it_holds_one() {
        let far = now_secs() + 3600;
        let two = held(vec![vec![login("a1", far), login("a2", far)], vec![login("b1", far)]]);
        assert!(two.has_others());
        assert_eq!(&*two.take(0).unwrap().username, "a1");
        assert_eq!(&*two.other(1).unwrap().unwrap().username, "a2");
        assert!(two.other(2).unwrap().is_none(), "a group's one login is no other");
        assert!(two.other(3).unwrap().is_none());
        // a connect brings the same logins, and a group more: the next is not the one the group holds
        assert_eq!(&*two.take(0).unwrap().username, "a1");
        two.replace(&logins(vec![vec![login("a1", far), login("a2", far)], vec![login("b2", far)], vec![login("c1", far)]]));
        assert_eq!(&*two.other(1).unwrap().unwrap().username, "a2");
        let one = held(vec![vec![login("old", now_secs() - 1), login("a", far)]]);
        assert!(!one.has_others());
        assert!(one.other(1).unwrap().is_none());
    }

    #[tokio::test]
    async fn an_ended_login_is_skipped_and_a_group_with_none_asks_the_server() {
        let now = now_secs();
        let held = held(vec![vec![login("old", now - 1), login("new", now + 3600)]]);
        assert_eq!(&*held.get(1).await.unwrap().username, "new");
        assert_eq!(&*held.get(1).await.unwrap().username, "new");
        // group 2 has none while group 1 has: it waits for the server's through the tunnel, no direct request
        let Err(error) = tokio::time::timeout(Duration::from_secs(1), held.get(2)).await.unwrap() else {
            panic!("a group with no login got credentials");
        };
        assert!(format!("{error:#}").contains("через туннель"), "{error:#}");
        // none usable at all: the server is asked (127.0.0.1:9, nothing answers) — an error, not a panic
        let gone = self::held(vec![vec![login("old", now - 1)]]);
        let Err(error) = tokio::time::timeout(Duration::from_secs(30), gone.get(1)).await.unwrap() else {
            panic!("a run with no login and no server got credentials");
        };
        assert!(format!("{error:#}").contains("логины с сервера"), "{error:#}");
    }

    #[tokio::test]
    async fn a_start_takes_the_apps_logins_when_they_cover_the_streams_and_says_why_when_nothing_works() {
        let far = now_secs() + 3600;
        let peer: SocketAddr = "127.0.0.1:9".parse().unwrap();
        let two = logins(vec![vec![login("a", far)], vec![login("b", far)]]);
        let started = for_start(Some(two.clone()), peer, "pw", None, 20, Duration::from_millis(300)).await.unwrap();
        assert_eq!(started, (two, false), "the app's own, no request");
        // one group starts a run that asks 20: no request, no wait
        let one = logins(vec![vec![login("a", far)]]);
        let asked = std::time::Instant::now();
        assert_eq!(for_start(Some(one.clone()), peer, "pw", None, 20, Duration::from_secs(3)).await.unwrap(), (one.clone(), false));
        assert!(asked.elapsed() < Duration::from_secs(2), "waited {:?}", asked.elapsed());
        // none usable, the server unreachable: D6's event
        let gone = logins(vec![vec![login("a", now_secs() - 1)]]);
        let (code, _) = for_start(Some(gone), peer, "pw", None, 20, Duration::from_millis(300)).await.unwrap_err();
        assert_eq!(code, ERROR_UNREACHABLE);
        assert_eq!(for_start(None, peer, "pw", None, 20, Duration::from_millis(300)).await.unwrap_err().0, ERROR_UNREACHABLE);
    }

    /// A server that answers the first request it gets with `answer`.
    async fn answering(answer: Logins) -> SocketAddr {
        let server = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let peer = server.local_addr().unwrap();
        tokio::spawn(async move {
            let mut buffer = vec![0u8; 2048];
            let (read, from) = server.recv_from(&mut buffer).await.unwrap();
            let keys = Keys::of("pw");
            let request = turn_logins::open_request(&buffer[..read], &keys.request, now_secs()).unwrap();
            for part in turn_logins::seal_answer(&keys, request.ask, &answer) {
                server.send_to(&part, from).await.unwrap();
            }
        });
        peer
    }

    #[tokio::test]
    async fn one_kept_group_of_three_starts_the_run_at_once_unless_it_is_about_to_end() {
        let now = now_secs();
        let server = logins(vec![vec![login("fresh", now + 7 * 3600)]]);
        let kept = |left: u64| Logins { streams: 30, ..logins(vec![vec![login("a", now + left)], vec![login("b", now - 1)], vec![login("c", now - 1)]]) };
        // the server is out of reach: the run starts on the one group, not after the request's 20 s
        let silent = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let asked = std::time::Instant::now();
        let started = for_start(Some(kept(600)), silent.local_addr().unwrap(), "pw", None, 30, Duration::from_secs(5)).await.unwrap();
        assert_eq!(started, (kept(600), false));
        assert!(asked.elapsed() < Duration::from_secs(1), "waited {:?}", asked.elapsed());
        assert!(silent.try_recv(&mut [0u8; 2048]).is_err(), "the server is not asked");
        // under five minutes: the server first, and what is kept when it does not answer
        let started = for_start(Some(kept(60)), answering(server.clone()).await, "pw", None, 30, Duration::from_secs(5)).await.unwrap();
        assert_eq!(started, (server, true));
        let started = for_start(Some(kept(60)), silent.local_addr().unwrap(), "pw", None, 30, Duration::from_millis(300)).await.unwrap();
        assert_eq!(started, (kept(60), false));
    }

    #[tokio::test]
    async fn every_try_leaves_from_a_new_socket_and_the_first_ones_late_answer_is_heard() {
        let server = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let peer = server.local_addr().unwrap();
        let answer = logins(vec![vec![login("a", now_secs() + 3600)]]);
        let sent = answer.clone();
        let ports = tokio::spawn(async move {
            let mut buffer = vec![0u8; 2048];
            let mut from = Vec::new();
            let mut ask = None;
            for _ in 0..3 {
                let (read, address) = server.recv_from(&mut buffer).await.unwrap();
                ask = turn_logins::open_request(&buffer[..read], &Keys::of("pw").request, now_secs()).map(|request| request.ask);
                from.push(address);
            }
            for part in turn_logins::seal_answer(&Keys::of("pw"), ask.unwrap(), &sent) {
                server.send_to(&part, from[0]).await.unwrap();
            }
            from.iter().map(|address| address.port()).collect::<std::collections::HashSet<_>>().len()
        });
        assert_eq!(request(peer, false, "pw", None, 30, Duration::from_secs(10)).await.unwrap(), answer);
        assert_eq!(ports.await.unwrap(), 3, "three tries, three ports");
    }

    /// Card p3-dns-question: a server out of reach, a resolver that brings its answer.
    #[tokio::test]
    async fn a_server_out_of_reach_answers_through_dns_and_one_in_reach_is_never_asked_for_there() {
        use crate::dns_question::{Asked, asked, question_in};
        use base64::Engine as _;
        let zone = crate::dns_question::automatic_zone(std::net::Ipv4Addr::new(203, 0, 113, 7));
        let resolver = Arc::new(tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap());
        let way = |after: u64| crate::dns_ask::Way {
            zone: zone.clone(),
            own: vec![resolver.local_addr().unwrap()],
            public: Vec::new(),
            after: Duration::from_millis(after),
        };
        // in reach: its answer comes first, no name is asked for
        let direct = logins(vec![vec![login("direct", now_secs() + 3600)]]);
        let peer = answering(direct.clone()).await;
        assert_eq!(request_by(peer, Some(way(1_000)), "pw", None, 30, Duration::from_secs(5)).await.unwrap(), direct);
        assert!(resolver.try_recv(&mut [0u8; 2048]).is_err());
        // out of reach
        let silent = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let through = logins(vec![vec![login("dns", now_secs() + 3600)]]);
        let (said, there, zones) = (through.clone(), resolver.clone(), [zone.clone()]);
        tokio::spawn(async move {
            let mut buffer = [0u8; 2048];
            let (read, from) = there.recv_from(&mut buffer).await.unwrap();
            let question = question_in(&buffer[..read]).unwrap();
            let Asked::Request(request) = asked(&question.name, &zones) else { panic!() };
            let keys = Keys::of("pw");
            let ask = turn_logins::open_short_request(&request, &keys.request, now_secs()).unwrap().ask;
            let sealed = turn_logins::seal_short_answer(&keys, ask, &said).unwrap();
            let text = base64::engine::general_purpose::STANDARD_NO_PAD.encode(sealed);
            there.send_to(&question.text(&text).unwrap(), from).await.unwrap();
        });
        let peer = silent.local_addr().unwrap();
        assert_eq!(request_by(peer, Some(way(100)), "pw", None, 30, Duration::from_secs(5)).await.unwrap(), through);
        // neither way: a DNS that stays silent adds nothing to the time the direct request has alone
        for dns in [Some(way(100)), None] {
            let from = std::time::Instant::now();
            assert!(request_by(peer, dns, "pw", None, 30, Duration::from_millis(2_600)).await.is_err());
            assert!((2_600..3_100).contains(&from.elapsed().as_millis()), "{:?}", from.elapsed());
        }
    }

    /// A network that lets only some direct messages out: the direct tries go on beside the questions, and the way that gets
    /// through first starts the run.
    #[tokio::test]
    async fn direct_tries_go_on_beside_a_silent_dns() {
        let server = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let peer = server.local_addr().unwrap();
        let resolver = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let way = crate::dns_ask::Way {
            zone: crate::dns_question::automatic_zone(std::net::Ipv4Addr::new(203, 0, 113, 7)),
            own: vec![resolver.local_addr().unwrap()],
            public: Vec::new(),
            after: Duration::from_millis(100),
        };
        let answer = logins(vec![vec![login("a", now_secs() + 3600)]]);
        let sent = answer.clone();
        tokio::spawn(async move {
            let mut buffer = vec![0u8; 2048];
            for _ in 0..3 {
                server.recv_from(&mut buffer).await.unwrap();
            }
            let (read, from) = server.recv_from(&mut buffer).await.unwrap();
            let ask = turn_logins::open_request(&buffer[..read], &Keys::of("pw").request, now_secs()).unwrap().ask;
            for part in turn_logins::seal_answer(&Keys::of("pw"), ask, &sent) {
                server.send_to(&part, from).await.unwrap();
            }
        });
        assert_eq!(request_by(peer, Some(way), "pw", None, 30, Duration::from_secs(20)).await.unwrap(), answer);
        assert!(resolver.try_recv(&mut [0u8; 2048]).is_ok(), "the DNS was asked meanwhile");
    }

    #[test]
    fn the_owners_word_against_the_dns_way_comes_with_the_logins_and_goes_with_them() {
        let peer: SocketAddr = "203.0.113.7:46000".parse().unwrap();
        assert!(dns_way(peer, false).is_some() && dns_way(peer, true).is_none());
        let open = logins(vec![vec![login("a", now_secs() + 3600)]]);
        let closed = serde_json::to_string(&Logins { no_dns: true, ..open.clone() }).unwrap();
        let run = held(open.groups.clone());
        let said = |run: &Arc<ServerLogins>| run.held.lock().unwrap().no_dns;
        assert!(!said(&run));
        let events = Events::new(true);
        take_push(&closed, &events, Some(&run));
        assert!(said(&run));
        // an older server says nothing of it
        let open = serde_json::to_string(&open).unwrap();
        assert!(!open.contains("no_dns"));
        take_push(&open, &events, Some(&run));
        assert!(!said(&run));
    }

    #[test]
    fn a_run_that_only_keeps_the_servers_logins_tells_the_app_of_them_and_never_of_a_refusal() {
        let kinds = |events: &Events| events.captured().into_iter().map(|(kind, _)| kind).collect::<Vec<_>>();
        let good = serde_json::to_string(&logins(vec![vec![login("a", now_secs() + 3600)]])).unwrap();
        let no = serde_json::to_string(&Logins { version: turn_logins::VERSION, refused: "off".into(), ..Default::default() }).unwrap();
        let keeps = Events::new(true);
        take_push(&no, &keeps, None);
        take_push(&good, &keeps, None);
        assert_eq!(kinds(&keeps), ["TURN_LOGINS"]);
        // a run on «С сервера» itself says the refusal, as before
        let own = Events::new(true);
        take_push(&no, &own, Some(&held(vec![vec![login("a", now_secs() + 3600)]])));
        assert_eq!(kinds(&own), ["ERROR"]);
    }

    #[tokio::test]
    async fn a_run_starts_the_groups_it_holds_and_grows_when_a_push_brings_more() {
        let far = now_secs() + 3600;
        let held = held(vec![vec![login("a", far)]]);
        let target = Arc::new(AtomicUsize::new(0));
        let notify = Arc::new(tokio::sync::Notify::new());
        held.scale_with(target.clone(), notify.clone());
        // 30 agreed, one group held: its 10 workers only — none for groups whose logins have not come (the verify's N3)
        assert_eq!(held.cap(30), 10);
        target.store(10, Ordering::Release);
        let woken = notify.notified();
        tokio::pin!(woken);
        woken.as_mut().enable();
        held.replace(&logins(vec![vec![login("a", far)], vec![login("b", far)], vec![login("c", far)]]));
        held.rescale();
        assert_eq!(target.load(Ordering::Acquire), 30, "the push's groups start");
        tokio::time::timeout(Duration::from_secs(1), woken).await.expect("the run told to grow");
        // never past what was agreed
        held.replace(&logins(vec![vec![login("a", far)]; 5]));
        held.rescale();
        assert_eq!(target.load(Ordering::Acquire), 30);
    }

    #[tokio::test]
    async fn the_direct_request_reaches_a_server_and_reads_its_answer_or_refusal() {
        let server = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let peer = server.local_addr().unwrap();
        let far = now_secs() + 3600;
        let answer = logins(vec![vec![login("a", far), login("b", far)]]);
        let sent = answer.clone();
        let served = tokio::spawn(async move {
            // the first datagram unanswered: the core sends its ask again, a request of its own (the review's F2)
            let mut buffer = vec![0u8; 2048];
            let (read, _) = server.recv_from(&mut buffer).await.unwrap();
            let first = buffer[..read].to_vec();
            let (read, from) = server.recv_from(&mut buffer).await.unwrap();
            let again = buffer[..read].to_vec();
            let keys = Keys::of("pw");
            let one = turn_logins::open_request(&first, &keys.request, now_secs()).expect("our request opens");
            let request = turn_logins::open_request(&again, &keys.request, now_secs()).expect("our resend opens");
            assert_eq!((request.ask, request.streams, request.device), (one.ask, 30, Some(5)), "one ask");
            assert_ne!(first[..12], again[..12], "a resend is not the same datagram");
            for part in turn_logins::seal_answer(&keys, request.ask, &sent) {
                server.send_to(&part, from).await.unwrap();
            }
        });
        let got = request(peer, false, "pw", Some(5), 30, Duration::from_secs(5)).await.unwrap();
        assert_eq!(got, answer);
        served.await.unwrap();
        // a refusal for now (busy) with kept logins still usable: the run goes on them (the review's F12); a refused
        // password is never run on them
        for (why, runs) in [(turn_logins::refusal::BUSY, true), (turn_logins::refusal::DENIED, false)] {
            let server = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
            let peer = server.local_addr().unwrap();
            tokio::spawn(async move {
                let mut buffer = vec![0u8; 2048];
                let (read, from) = server.recv_from(&mut buffer).await.unwrap();
                let keys = Keys::of("pw");
                let request = turn_logins::open_request(&buffer[..read], &keys.request, now_secs()).unwrap();
                let no = Logins { version: turn_logins::VERSION, refused: why.into(), ..Default::default() };
                for part in turn_logins::seal_answer(&keys, request.ask, &no) {
                    server.send_to(&part, from).await.unwrap();
                }
            });
            let one = logins(vec![vec![login("a", now_secs() + 60)]]);
            let started = for_start(Some(Logins { streams: 20, ..one.clone() }), peer, "pw", None, 20, Duration::from_secs(5)).await;
            assert_eq!(started.is_ok(), runs, "{why}");
        }
        let (code, message) = (refusal_code("no_account"), refusal_message("no_account"));
        assert_eq!(code, "TURN_LOGINS_NO_ACCOUNT");
        assert!(message.contains("Аккаунт VK сервера"));
    }
}
