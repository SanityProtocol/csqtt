// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//! «С сервера» through one DNS question (card p3-dns-question): port 53 of the server's own address. It holds no key: a
//! name of the server's zone carries a sealed request ([`crate::dns_question`]), which is handed to the csqtt servers of
//! this machine as a datagram to their tunnel ports. The one whose password opens it answers with one sealed login, and
//! that goes back as one TXT record. To anything that is not a name of the zone the port is silent.
//!
//! Several servers on one machine share its one port 53. The first to take it listens for all; the others say every
//! [`HERE_EVERY`] on which tunnel port they are, and one of them takes the port when the listener is gone. A port another
//! program holds is left to it: it is looked at again every [`TRY_AGAIN`], and one found free is taken only when it is still
//! free [`FREED_FOR`] later, so a program that restarts keeps it.
//!
//! Whether the way works is looked at only when the owner opens it in the panel or changes it: the question for that goes
//! to public resolvers and carries the server's address, as a phone's does.
//!
//! The firewall lets port 53 in only while the listener holds it: a standing opening would show whatever other DNS server
//! the machine runs, or will run, to everybody.
//!
//! Under swg-panel (card p3-dns-swg) port 53 may be another service's, and the firewall is the node's: the node hands the
//! questions of this server's names over to an inner port, says which in desired.json ([`Given`]), and checks the way itself.

use crate::App;
use crate::dns_question::{self, Asked, NOTHING, Question, TYPE_TXT};
use crate::turn_logins::{SHORT_ANSWER_MAX, SHORT_LEN, may_be_short_request};
use base64::Engine as _;
use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, SocketAddr, SocketAddrV4};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::net::UdpSocket;
use tokio::time::Instant;

const DNS_PORT: u16 = 53;
/// The first try after the server's start: whatever starts with the machine and wants port 53 has it by then.
const FIRST_TRY: Duration = Duration::from_secs(60);
const TRY_AGAIN: Duration = Duration::from_secs(30 * 60);
const FREED_FOR: Duration = Duration::from_secs(60);
/// The owner's looks closer together than this are one.
const LOOK_APART: Duration = Duration::from_secs(10);
const HERE_EVERY: Duration = Duration::from_secs(30);
/// A server is handed questions for this long after it was last heard: two of its words may be lost.
const HERE_LASTS: Duration = Duration::from_secs(90);
const HERE_ANSWER: Duration = Duration::from_secs(1);
const MOST_SERVERS: usize = 8;
/// Addresses of one server that desired.json may name.
const MOST_ZONES: usize = 8;
/// The word between the csqtt servers of one machine: this and the tunnel port; the listener answers with this alone.
const HERE: &[u8] = b"csqtt here";
/// How long a question waits for a server: enough for a login that is there, less than a resolver waits before it asks
/// again or gives up with an error. A login made later is given to the phone's next question, which is of the same ask.
const SERVER_ANSWERS_WITHIN: Duration = Duration::from_millis(150);
/// Questions that carry a request, a second and at once. Past either the name gets [`NOTHING`].
const REQUESTS_A_SECOND: u32 = 20;
const REQUESTS_AT_ONCE: usize = 64;
/// Answers of any kind a second; past it the port is silent.
const ANSWERS_A_SECOND: u32 = 200;
/// The server's own check asks these, from outside its machine: the two a phone asks beside its network's own.
const RESOLVERS: [SocketAddr; 2] = [
    SocketAddr::new(IpAddr::V4(Ipv4Addr::new(77, 88, 8, 8)), DNS_PORT),
    SocketAddr::new(IpAddr::V4(Ipv4Addr::new(195, 208, 4, 1)), DNS_PORT),
];
const RESOLVER_ANSWERS_WITHIN: Duration = Duration::from_secs(5);

/// How the way through DNS stands, as the server's own check found it last.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Found {
    /// A question of a public resolver came to port 53 of this machine and its answer went back.
    Works,
    /// Another program holds port 53 (its name, empty when it cannot be seen).
    Taken(String),
    /// The public resolvers answer, but the zone's service does not.
    NoZone,
    /// The zone leads here and nothing arrives.
    NotArriving,
    /// The server has no IPv4 address the zone could lead to.
    NoAddress,
    /// No public resolver answers this machine: nothing is known.
    Unknown,
}

/// What the check found last; None while the way is closed or nobody has looked.
pub fn found() -> Option<Found> {
    crate::lock_unpoison(&FOUND).clone()
}

/// The owner looks at the way, or changed it: the keeper turns at once and checks.
pub fn look() {
    LOOK.notify_one();
}

impl Found {
    pub fn works(&self) -> bool {
        *self == Self::Works
    }

    pub fn words(&self) -> String {
        match self {
            Self::Works => "Работает".to_owned(),
            Self::Taken(by) if by.is_empty() => "Порт 53 на сервере занят другой программой".to_owned(),
            Self::Taken(by) => format!("Порт 53 на сервере занят программой {by}"),
            Self::NoZone => "Служба sslip.io сейчас не отвечает".to_owned(),
            Self::NotArriving => "Запросы не доходят: откройте порт 53 (UDP) у хостера".to_owned(),
            Self::NoAddress => "Нужен адрес IPv4".to_owned(),
            Self::Unknown => "Не удалось проверить: сервер не получает ответов DNS".to_owned(),
        }
    }
}

static FOUND: Mutex<Option<Found>> = Mutex::new(None);
static LOOK: tokio::sync::Notify = tokio::sync::Notify::const_new();
/// The address whose port 53 the firewall lets in for this server.
static OPENED: Mutex<Option<Ipv4Addr>> = Mutex::new(None);
/// One change of the firewall at a time: the server's stop closes after an opening under way, never before it.
static FIREWALL: Mutex<()> = Mutex::new(());
/// The last address a name of the server's gave: one failed lookup changes nothing.
static DIALLED: Mutex<Option<(String, Ipv4Addr)>> = Mutex::new(None);

/// desired.json's `net_dns` (card p3-dns-swg): where the node hands over the questions, and the addresses the clients dial.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Given {
    pub at: SocketAddrV4,
    pub zones: Vec<Ipv4Addr>,
}

impl Given {
    /// None for no key and for one of a shape this server does not know: the way is closed then. A zone it cannot read is left out.
    pub fn of(value: &serde_json::Value) -> Option<Self> {
        let at: SocketAddrV4 = value.get("at")?.as_str()?.parse().ok()?;
        let zones: Vec<Ipv4Addr> = value.get("zones")?.as_array()?.iter().filter_map(|zone| zone.as_str()?.parse().ok()).take(MOST_ZONES).collect();
        (!at.ip().is_unspecified() && at.port() != 0 && !zones.is_empty()).then_some(Self { at, zones })
    }
}

/// The keeper under swg-panel: it listens where the node says while the server hands out logins, and nothing else.
async fn given_keeper(app: Arc<App>) {
    let mut held = None;
    let mut refused = false;
    loop {
        let turn = given_turn(&app, &mut held).await;
        match &turn {
            Ok(true) => crate::log_event(&app, "INFO", "DNS", "Логины TURN через DNS: включены"),
            Err(error) if !refused => crate::log_event(&app, "WARN", "DNS", &format!("Логины TURN через DNS: внутренний порт не открыт ({error})")),
            _ => {}
        }
        refused = turn.is_err();
        rest().await;
    }
}

/// One look at what the node gives. Whether this server took the port now; an error when another program has it, or the
/// machine does not have the address.
async fn given_turn(app: &App, held: &mut Option<(SocketAddrV4, Listening)>) -> std::io::Result<bool> {
    let given = {
        let db = app.db.read().await;
        db.swg_net_dns.clone().filter(|_| db.vk_calls() == crate::model::VK_CALLS_SERVER)
    };
    if held.as_ref().is_some_and(|(at, now)| given.as_ref().is_none_or(|given| given.at != *at) || now.task.is_finished()) {
        *held = None;
    }
    let Some(given) = given else { return Ok(false) };
    let zones = given.zones.iter().map(|zone| dns_question::automatic_zone(*zone)).collect();
    if let Some((_, now)) = held {
        *crate::lock_unpoison(&now.zones) = zones;
        return Ok(false);
    }
    let (own, port, tunnel) = (*given.at.ip(), given.at.port(), app.listen.port());
    if another_listens(own, port, tunnel).await {
        return Ok(false);
    }
    match Listening::start(own, port, tunnel, zones).await {
        Ok(now) => {
            *held = Some((given.at, now));
            Ok(true)
        }
        // two servers of the node that start together: the other one was first
        Err(_) if another_listens(own, port, tunnel).await => Ok(false),
        Err(error) => Err(error),
    }
}

/// Whether a csqtt server listens there; it is told this one's tunnel port.
async fn another_listens(own: Ipv4Addr, port: u16, tunnel: u16) -> bool {
    match Elsewhere::on(own, port).await {
        Some(there) => there.say_here(tunnel).await,
        None => false,
    }
}

/// Holds port 53 while the server hands out logins, or says to its holder that this server is here.
pub async fn keeper(app: Arc<App>) {
    if crate::swgpanel::run_by_swg() {
        return given_keeper(app).await;
    }
    // what a killed server left open: at once, and when the address the clients dial is known
    for wait in [Duration::ZERO, FIRST_TRY] {
        tokio::time::sleep(wait).await;
        if let Some(own) = own_address(&app).await {
            clear(own).await;
        }
    }
    let mut listening: Option<Listening> = None;
    let mut elsewhere: Option<Elsewhere> = None;
    // when the port is tried next; None: now
    let mut next_try: Option<Instant> = None;
    // another program held the port at the last try
    let mut theirs = false;
    let mut let_in = Instant::now();
    let mut checked: Option<Instant> = None;
    let mut looked = false;
    loop {
        if looked && theirs {
            next_try = None;
        }
        let wanted = {
            let db = app.db.read().await;
            db.vk_calls() == crate::model::VK_CALLS_SERVER && !db.net_dns_off
        };
        let own = if wanted { own_address(&app).await } else { None };
        if listening.as_ref().is_some_and(|now| Some(now.own) != own || now.task.is_finished()) {
            stop().await;
            (listening, next_try, checked) = (None, None, None);
            say(&app, None);
        }
        let Some(own) = own else {
            (elsewhere, next_try, theirs, checked) = (None, None, false, None);
            say(&app, wanted.then_some(Found::NoAddress));
            looked = rest().await;
            continue;
        };
        if let Some(now) = &listening {
            // the address the clients dial may come later than the port (it is looked up at the start), or change
            *crate::lock_unpoison(&now.zones) = zones(&app, own).await;
        } else {
            let there = match elsewhere.take() {
                Some(there) if there.own == own => Some(there),
                other => {
                    if other.is_some() {
                        // what was known is of the address before
                        (theirs, next_try) = (false, None);
                    }
                    Elsewhere::at(own).await
                }
            };
            if let Some(mut there) = there {
                // another csqtt server's listener hears of this one each time; any other holder is left alone in between
                let speaks = there.answers || next_try.is_none_or(|at| Instant::now() >= at);
                if speaks {
                    there.answers = there.say_here(app.listen.port()).await;
                }
                if there.answers && theirs {
                    theirs = false;
                    say(&app, None);
                }
                // nobody there, or a listener that answered until now and is gone
                if speaks && !there.answers && theirs && UdpSocket::bind((own, DNS_PORT)).await.is_ok() {
                    // the program that held it may be starting again
                    (theirs, next_try) = (false, Some(Instant::now() + FREED_FOR));
                    say(&app, None);
                } else if speaks && !there.answers {
                    next_try = Some(Instant::now() + TRY_AGAIN);
                    checked = None;
                    match Listening::start(own, DNS_PORT, app.listen.port(), zones(&app, own).await).await {
                        Ok(now) => {
                            *crate::lock_unpoison(&OPENED) = Some(own);
                            firewall(own, Opening::Open).await;
                            let_in = Instant::now();
                            crate::log_event(&app, "INFO", "DNS", &format!("Логины TURN через DNS: порт 53 на {own}"));
                            listening = Some(now);
                            theirs = false;
                        }
                        // two servers of a machine start together: the other one has just taken it
                        Err(error) => {
                            for _ in 0..3 {
                                there.answers = there.answers || there.say_here(app.listen.port()).await;
                            }
                            if !there.answers {
                                if !theirs {
                                    crate::log_event(&app, "WARN", "DNS", &format!("Логины TURN через DNS: порт 53 на {own} не открыт ({error})"));
                                }
                                theirs = true;
                                say(&app, Some(Found::Taken(holder(own).await)));
                            }
                        }
                    }
                }
                elsewhere = listening.is_none().then_some(there);
            }
        }
        let open = listening.is_some() || elsewhere.as_ref().is_some_and(|there| there.answers);
        if listening.is_some() && (looked || let_in.elapsed() >= TRY_AGAIN) {
            // a reload of the firewall drops what was let in
            firewall(own, Opening::Open).await;
            let_in = Instant::now();
        }
        if open && looked && checked.is_none_or(|at| at.elapsed() >= LOOK_APART) {
            let address = dialled_address(&app).await.unwrap_or(own);
            say(&app, Some(check(address, &RESOLVERS).await));
            checked = Some(Instant::now());
        }
        looked = rest().await;
    }
}

/// Waits for the next turn; whether the owner looks.
async fn rest() -> bool {
    tokio::time::timeout(HERE_EVERY, LOOK.notified()).await.is_ok()
}

/// The server stops, or lets the port go: the firewall is closed again.
pub async fn stop() {
    let opened = crate::lock_unpoison(&OPENED).take();
    if let Some(own) = opened {
        firewall(own, Opening::Close).await;
    }
}

/// Closes what this server left open when it was killed. firewalld's rule carries no server's name: where another csqtt
/// server listens now it is that one's, and stays.
async fn clear(own: Ipv4Addr) {
    let mut shared = false;
    if let Some(there) = Elsewhere::at(own).await {
        for _ in 0..3 {
            shared = shared || there.say_here(0).await;
        }
    }
    firewall(own, if shared { Opening::CloseOwn } else { Opening::Close }).await;
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Opening {
    Open,
    Close,
    /// The rule in this server's name alone.
    CloseOwn,
}

/// What the check found, into the log when it changed.
fn say(app: &Arc<App>, found: Option<Found>) {
    let mut last = crate::lock_unpoison(&FOUND);
    if *last != found {
        if let Some(found) = &found {
            crate::log_event(app, "INFO", "DNS", &format!("Логины TURN через DNS: {}", found.words()));
        }
        *last = found;
    }
}

/// Lets port 53 of `own` in, or closes it again: an iptables rule of the instance's (ufw's own rules come after it), and
/// firewalld's until its next reload where it runs, since an accept of iptables' does not count there. In Docker the
/// server cannot speak to the host's firewalld: the check then says the requests do not arrive.
async fn firewall(own: Ipv4Addr, to: Opening) {
    let _ = tokio::task::spawn_blocking(move || {
        let _one = crate::lock_unpoison(&FIREWALL);
        let open = to == Opening::Open;
        // the server stopped meanwhile
        if open && *crate::lock_unpoison(&OPENED) != Some(own) {
            return;
        }
        let Some(rule) = crate::tokio_io::dns_opening(own) else { return };
        if open {
            if let Err(error) = rule.install() {
                eprintln!("[NET] {error:#}");
            }
        } else {
            rule.remove();
        }
        if to == Opening::CloseOwn {
            return;
        }
        let firewalld = |argument: &str| std::process::Command::new("firewall-cmd").args(["-q", argument]).output().is_ok_and(|output| output.status.success());
        if firewalld("--state") {
            let rule = format!("rule family=\"ipv4\" destination address=\"{own}\" port port=\"53\" protocol=\"udp\" accept");
            let held = firewalld(&format!("--query-rich-rule={rule}"));
            if held != open {
                firewalld(&format!("--{}-rich-rule={rule}", if open { "add" } else { "remove" }));
            }
        }
    })
    .await;
}

/// The program that holds port 53 of `own`; empty when it cannot be seen (from inside a container).
async fn holder(own: Ipv4Addr) -> String {
    let listed = tokio::process::Command::new("ss").args(["-H", "-lunp", "sport = :53"]).output().await;
    listed.map(|output| holder_in(&String::from_utf8_lossy(&output.stdout), own)).unwrap_or_default()
}

/// Only a listener on `own` or on every address is in the way: systemd-resolved's 127.0.0.53 or a bridge's dnsmasq is not.
fn holder_in(listed: &str, own: Ipv4Addr) -> String {
    let ways = [format!(" {own}:53 "), " 0.0.0.0:53 ".to_owned(), " *:53 ".to_owned(), " [::]:53 ".to_owned()];
    let named = |line: &str| line.split_once("((\"").and_then(|(_, rest)| rest.split_once('"')).map(|(name, _)| name.to_owned());
    listed.lines().filter(|line| ways.iter().any(|way| line.contains(way.as_str()))).find_map(named).unwrap_or_default()
}

/// Random bytes the listener takes for a request (any other it does not hand on): the check's name is a new one each time, so
/// no resolver has an answer to it kept.
fn strangers_request() -> [u8; SHORT_LEN] {
    loop {
        let mut request = [0u8; SHORT_LEN];
        rand::RngCore::fill_bytes(&mut rand::thread_rng(), &mut request);
        if may_be_short_request(&request) {
            return request;
        }
    }
}

/// Asks public resolvers for a name of the server's own zone, one nobody has asked for: its question must come to port 53
/// here and [`NOTHING`] go back.
async fn check(address: Ipv4Addr, resolvers: &[SocketAddr]) -> Found {
    let zone = dns_question::automatic_zone(address);
    let Some(name) = dns_question::name_of(&strangers_request(), &zone) else { return Found::Unknown };
    let said = ask_resolvers(&name, resolvers).await;
    if said.iter().any(|(response, id)| dns_question::texts(response, *id) == [NOTHING]) {
        return Found::Works;
    }
    // the service itself: the address's plain name, which it answers for alone
    let service = zone.trim_start_matches("_acme-challenge.");
    let said = ask_resolvers(service, resolvers).await;
    match said.iter().any(|(response, _)| dns_question::is_found(response)) {
        true => Found::NotArriving,
        false if said.is_empty() => Found::Unknown,
        false => Found::NoZone,
    }
}

/// What the resolvers respond to a question for `name`, each asked twice at most.
async fn ask_resolvers(name: &str, resolvers: &[SocketAddr]) -> Vec<(Vec<u8>, u16)> {
    let mut asked = tokio::task::JoinSet::new();
    for resolver in resolvers.iter().copied() {
        let name = name.to_owned();
        asked.spawn(async move {
            for _ in 0..2 {
                let id = rand::random::<u16>();
                let packet = dns_question::query(&name, id)?;
                if let Ok(Ok(response)) = tokio::time::timeout(RESOLVER_ANSWERS_WITHIN, dns_question::over_udp(resolver, &packet, id)).await {
                    return Some((response, id));
                }
            }
            None
        });
    }
    asked.join_all().await.into_iter().flatten().collect()
}

/// The machine's address the questions come to: the one the clients dial if the machine has it, else its default route's.
/// Never every address: port 53 of the others may be somebody's.
async fn own_address(app: &App) -> Option<Ipv4Addr> {
    match app.listen.ip() {
        IpAddr::V4(one) if !one.is_unspecified() => return Some(one),
        _ => {}
    }
    if let Some(dialled) = dialled_address(app).await
        && !dialled.is_loopback()
        && UdpSocket::bind((dialled, 0)).await.is_ok()
    {
        return Some(dialled);
    }
    let probe = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0)).await.ok()?;
    // sends nothing: it only asks the routing table
    probe.connect((Ipv4Addr::new(77, 88, 8, 8), DNS_PORT)).await.ok()?;
    match probe.local_addr().ok()?.ip() {
        IpAddr::V4(own) if !own.is_loopback() => Some(own),
        _ => None,
    }
}

/// The IPv4 address the clients dial: the server's public address, a name of it looked up.
async fn dialled_address(app: &App) -> Option<Ipv4Addr> {
    let host = app.public_ip.read().await.trim().to_owned();
    if host.is_empty() {
        return None;
    }
    if let Ok(address) = host.parse() {
        return Some(address);
    }
    let found = tokio::time::timeout(Duration::from_secs(5), tokio::net::lookup_host((host.as_str(), 0))).await;
    let found = found.ok().and_then(Result::ok).and_then(|mut found| {
        found.find_map(|address| match address.ip() {
            IpAddr::V4(address) => Some(address),
            IpAddr::V6(_) => None,
        })
    });
    kept(&mut crate::lock_unpoison(&DIALLED), host, found)
}

/// What `host` leads to: as looked up now, else as it was the last time.
fn kept(last: &mut Option<(String, Ipv4Addr)>, host: String, found: Option<Ipv4Addr>) -> Option<Ipv4Addr> {
    if let Some(found) = found {
        *last = Some((host, found));
        return Some(found);
    }
    last.as_ref().filter(|(name, _)| *name == host).map(|(_, address)| *address)
}

/// The zones this server answers for: a phone makes the name from the address it dials.
async fn zones(app: &App, own: Ipv4Addr) -> Vec<String> {
    let mut zones = vec![dns_question::automatic_zone(own)];
    if let Some(dialled) = dialled_address(app).await.filter(|dialled| *dialled != own) {
        zones.push(dns_question::automatic_zone(dialled));
    }
    zones
}

/// Port 53 in another program's hands, asked whether that is a csqtt server.
struct Elsewhere {
    own: Ipv4Addr,
    socket: UdpSocket,
    answers: bool,
}

impl Elsewhere {
    async fn at(own: Ipv4Addr) -> Option<Self> {
        Self::on(own, DNS_PORT).await
    }

    async fn on(own: Ipv4Addr, port: u16) -> Option<Self> {
        let socket = UdpSocket::bind((own, 0)).await.ok()?;
        socket.connect((own, port)).await.ok()?;
        Some(Self { own, socket, answers: false })
    }

    /// Says this server's tunnel port to the holder, or 0: it only asks. Whether the holder is a csqtt server's listener.
    async fn say_here(&self, tunnel: u16) -> bool {
        let mut buffer = [0u8; 64];
        // an answer that came late to the last word is not this one's
        while self.socket.try_recv(&mut buffer).is_ok() {}
        if self.socket.send(&here(tunnel)).await.is_err() {
            return false;
        }
        matches!(
            tokio::time::timeout(HERE_ANSWER, self.socket.recv(&mut buffer)).await,
            Ok(Ok(read)) if &buffer[..read] == HERE
        )
    }
}

fn here(tunnel: u16) -> Vec<u8> {
    [HERE, &tunnel.to_be_bytes()].concat()
}

fn tunnel_in(word: &[u8]) -> Option<u16> {
    Some(u16::from_be_bytes(word.strip_prefix(HERE)?.try_into().ok()?))
}

/// The listener while it runs; dropped, it lets the port go.
struct Listening {
    own: Ipv4Addr,
    zones: Arc<Mutex<Vec<String>>>,
    task: tokio::task::JoinHandle<()>,
    #[cfg(test)]
    at: SocketAddr,
}

impl Drop for Listening {
    fn drop(&mut self) {
        self.task.abort();
    }
}

impl Listening {
    async fn start(own: Ipv4Addr, port: u16, tunnel: u16, zones: Vec<String>) -> std::io::Result<Self> {
        let socket = Arc::new(UdpSocket::bind((own, port)).await?);
        #[cfg(test)]
        let at = socket.local_addr()?;
        let zones = Arc::new(Mutex::new(zones));
        let task = tokio::spawn(listen(socket, own, tunnel, zones.clone()));
        Ok(Self {
            own,
            zones,
            task,
            #[cfg(test)]
            at,
        })
    }
}

async fn listen(socket: Arc<UdpSocket>, own: Ipv4Addr, tunnel: u16, zones: Arc<Mutex<Vec<String>>>) {
    let mut others: HashMap<u16, Instant> = HashMap::new();
    let room = Arc::new(tokio::sync::Semaphore::new(REQUESTS_AT_ONCE));
    let mut second = Second::new();
    // the servers' work goes with the listener: its tasks end when it is dropped
    let mut waiting = tokio::task::JoinSet::new();
    let mut buffer = [0u8; 2048];
    loop {
        while waiting.try_join_next().is_some() {}
        let (read, from) = match socket.recv_from(&mut buffer).await {
            Ok(got) => got,
            Err(_) => {
                tokio::time::sleep(Duration::from_millis(100)).await;
                continue;
            }
        };
        let packet = &buffer[..read];
        if from.ip() == IpAddr::V4(own)
            && let Some(port) = tunnel_in(packet)
        {
            others.retain(|_, heard| heard.elapsed() < HERE_LASTS);
            if port != 0 && port != tunnel && (others.len() + 1 < MOST_SERVERS || others.contains_key(&port)) {
                others.insert(port, Instant::now());
            }
            let _ = socket.send_to(HERE, from).await;
            continue;
        }
        let Some(question) = dns_question::question_in(packet) else { continue };
        let asked = dns_question::asked(&question.name, &crate::lock_unpoison(&zones));
        if asked == Asked::Foreign || !second.answers() {
            continue;
        }
        let Asked::Request(request) = asked else {
            answer(&socket, from, question.no_record()).await;
            continue;
        };
        if question.kind != TYPE_TXT {
            answer(&socket, from, question.no_record()).await;
            continue;
        }
        // what no phone sends is not handed on: the dataplane would take it for the tunnel's own
        let permit = if may_be_short_request(&request) && second.requests() { room.clone().try_acquire_owned().ok() } else { None };
        let Some(permit) = permit else {
            answer(&socket, from, question.text(NOTHING)).await;
            continue;
        };
        others.retain(|_, heard| heard.elapsed() < HERE_LASTS);
        let ports: Vec<u16> = std::iter::once(tunnel).chain(others.keys().copied()).collect();
        let socket = socket.clone();
        waiting.spawn(async move {
            let sealed = ask_servers(own, &ports, &request).await;
            answer(&socket, from, reply(&question, sealed.as_deref())).await;
            drop(permit);
        });
    }
}

fn reply(question: &Question, sealed: Option<&[u8]>) -> Option<Vec<u8>> {
    match sealed {
        Some(sealed) => question.text(&base64::engine::general_purpose::STANDARD_NO_PAD.encode(sealed)),
        None => question.text(NOTHING),
    }
}

async fn answer(socket: &UdpSocket, to: SocketAddr, message: Option<Vec<u8>>) {
    if let Some(message) = message {
        let _ = socket.send_to(&message, to).await;
    }
}

/// The sealed answer of whichever of the machine's servers opens the request. Each question has a socket of its own, so an
/// answer needs no mark of the question it is for.
async fn ask_servers(own: Ipv4Addr, ports: &[u16], request: &[u8; SHORT_LEN]) -> Option<Vec<u8>> {
    let socket = UdpSocket::bind((own, 0)).await.ok()?;
    for port in ports {
        let _ = socket.send_to(request, (own, *port)).await;
    }
    let mut buffer = [0u8; 2048];
    let first = async {
        loop {
            match socket.recv_from(&mut buffer).await {
                Ok((read, SocketAddr::V4(from))) if *from.ip() == own && ports.contains(&from.port()) && (1..=SHORT_ANSWER_MAX).contains(&read) => {
                    return buffer[..read].to_vec();
                }
                Ok(_) => {}
                Err(_) => tokio::time::sleep(Duration::from_millis(100)).await,
            }
        }
    };
    tokio::time::timeout(SERVER_ANSWERS_WITHIN, first).await.ok()
}

/// What the port gave in the second that runs.
struct Second {
    since: Instant,
    answers: u32,
    requests: u32,
}

impl Second {
    fn new() -> Self {
        Self { since: Instant::now(), answers: 0, requests: 0 }
    }

    fn answers(&mut self) -> bool {
        if self.since.elapsed() >= Duration::from_secs(1) {
            *self = Self::new();
        }
        self.answers += 1;
        self.answers <= ANSWERS_A_SECOND
    }

    fn requests(&mut self) -> bool {
        self.requests += 1;
        self.requests <= REQUESTS_A_SECOND
    }
}

#[cfg(test)]
#[path = "dns_listener_tests.rs"]
mod tests;
