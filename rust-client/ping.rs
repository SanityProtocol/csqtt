//! Card p3-ping-light (P3 plan PL-3, PL-4): one press of «Пинг» — every row's server timed through its provider's relays
//! by card 6's opening check, which a 6a server answers with no session; a server that answers no check (before card 6)
//! is timed by a DTLS ClientHello's first flight back. No handshake is finished, no session made, no GETCONF, no PROBE,
//! no DISCONNECT. One allocation a login, every row's permission and check at once, the allocation released at the end.
//!
//! The logins (P3 plan PL-3, the operator's Q1 «VK Teams guest»): a «С сервера» row's own, else its family's made once a
//! press — VK: a VK Teams guest's own call (no account); Dion: a Dion guest of a room the phone holds.
//!
//! stdin: `PING_TARGET:` + one [`Target`]'s JSON a line (at most [`MAX_TARGETS`]), then `PING_GO`; `STOP` at any time
//! ends the press, the allocations released first. stdout: one `PING` event a row, then the process ends.

use crate::{
    auth::TurnCredentials,
    dpi_split::DpiSplit,
    events::Events,
    ice,
    packet::PacketPool,
    turn::{TurnInbound, TurnOutbound, connect_transport},
    turn_core::ping_wire::{self, Auth, Reply},
    turn_endpoint::{TurnTransportMode, resolve_turn_endpoints},
    turn_logins::Logins,
    turn_stream::TurnStreamFrame,
};
use anyhow::{Context, Result, bail};
use serde::Deserialize;
use std::{
    collections::HashMap,
    net::SocketAddr,
    sync::Arc,
    time::Duration,
};
use tokio::{net::UdpSocket, time::Instant};
use tokio_util::sync::CancellationToken;

pub const TARGET_PREFIX: &str = "PING_TARGET:";
pub const GO: &str = "PING_GO";
/// The rows one press checks at most: one stdin line a row, each ≤ 64 KiB (a «С сервера» row's logins).
pub const MAX_TARGETS: usize = 64;
/// The whole press, from `PING_GO`: a guest's login (≤ 10 s, vk_teams / dion `NO_ANSWER_WITHIN`), an allocation (≤ 1.5 s
/// over UDP, then TCP), the checks and the hellos (≤ 3 s).
const PRESS_CAP: Duration = Duration::from_secs(25);
/// An Allocate unanswered this long over UDP goes again over TCP/TLS, where the login names a relay for it — a network
/// that drops UDP to the relays (PL-3, review Round 9). Sent again within it at 0.5 s and 1 s, as a stream's first.
const UDP_ALLOCATE_WAIT: Duration = Duration::from_millis(1_500);
const STREAM_REQUEST_WAIT: Duration = Duration::from_secs(4);
const PERMISSION_WAIT: Duration = Duration::from_secs(2);
/// An unanswered check goes again after this (card 6's opening pace, plan CARD6-ICE §3.2 AS BUILT).
const CHECK_RESEND: Duration = Duration::from_millis(300);
/// No answer to the checks this long after the first: the server takes no checks — a hello is timed instead (Q2).
const CHECK_WAIT: Duration = Duration::from_secs(1);
const HELLO_WAIT: Duration = Duration::from_secs(2);
/// The release's answer is waited this long at most (a stream's end waits 700 ms, session.rs).
const RELEASE_WAIT: Duration = Duration::from_millis(700);

/// One row of the press, as the app reads it from the profile (PingCore.kt `pingTarget`).
#[derive(Deserialize)]
pub struct Target {
    pub row: String,
    /// the server's address and port, as the profile holds them
    pub peer: String,
    pub password: String,
    /// the row starts on Dion: its relays are Dion's
    #[serde(default)]
    pub dion: bool,
    /// «С сервера»: the logins the profile holds (shared/turn_logins.rs), its own way to the relays
    #[serde(default)]
    pub logins: Option<Logins>,
    /// a Dion room of the row's, for the press's Dion guest
    #[serde(default)]
    pub room: String,
}

/// What a row's ping came to, as its `PING` event says it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Outcome {
    /// answered in `ms`: by the check (`hello` false) or by the server's first flight to a hello
    Answer { ms: u64, hello: bool },
    NoAnswer,
    /// no login could be made for the row's family; `why` for «Логи»
    NoAccess { why: String },
    /// the row could not be checked (its address, its password)
    Failed { why: String },
}

impl Outcome {
    fn event(&self, row: &str) -> serde_json::Value {
        match self {
            Self::Answer { ms, hello } => {
                serde_json::json!({"row": row, "result": "answer", "ms": ms, "by": if *hello { "hello" } else { "check" }})
            }
            Self::NoAnswer => serde_json::json!({"row": row, "result": "no_answer"}),
            Self::NoAccess { why } => serde_json::json!({"row": row, "result": "no_access", "why": why}),
            Self::Failed { why } => serde_json::json!({"row": row, "result": "failed", "why": why}),
        }
    }
}

/// Where a group of rows gets its login (PL-3): a «С сервера» row's own, or its family's guest.
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
enum Source {
    Own(String),
    VkGuest,
    DionGuest,
}

/// `-ping`: read the press, ping it, end. The process's exit status is 0 whatever the rows' outcomes.
pub async fn run(profile: crate::profiles::Profile, events: Events, cancel: CancellationToken) -> Result<i32> {
    let mut stdin = crate::spawn_stdin_reader();
    let mut targets = Vec::new();
    loop {
        let line = tokio::select! {
            _ = cancel.cancelled() => return Ok(crate::EXIT_NORMAL),
            line = tokio::time::timeout(Duration::from_secs(15), stdin.recv()) => line,
        };
        let line = line.context("пинг: тайм-аут передачи профилей")?.context("пинг: stdin закрыт")?.context("пинг: чтение stdin")?;
        let line = line.trim();
        if line == GO {
            break;
        }
        if line == "STOP" {
            return Ok(crate::EXIT_NORMAL);
        }
        let json = line.strip_prefix(TARGET_PREFIX).context("пинг: неверная строка")?;
        if targets.len() == MAX_TARGETS {
            bail!("пинг: больше {MAX_TARGETS} профилей");
        }
        targets.push(serde_json::from_str::<Target>(json).context("пинг: неверный профиль")?);
    }
    // STOP from here on ends the press as a user's «Отменить»: the allocations released, the rows not yet said left
    let stop = cancel.clone();
    tokio::spawn(async move {
        while let Some(Ok(line)) = stdin.recv().await {
            if line.trim() == "STOP" {
                stop.cancel();
                return;
            }
        }
    });
    let transport = move || -> Result<Box<dyn crate::vk_guest::GuestTransport>> {
        Ok(Box::new(crate::vk_account::HttpTransport::new(&profile)?))
    };
    // the press's own end: what is unanswered by then is said by nothing (the app reads it as no answer), the
    // allocations released as at a STOP
    let cap = cancel.clone();
    tokio::spawn(async move {
        tokio::time::sleep(PRESS_CAP).await;
        cap.cancel();
    });
    press(targets, &transport, &events, &cancel).await;
    Ok(crate::EXIT_NORMAL)
}

/// The press: the rows grouped by their login's source, each group on its own allocation, all at once; each group's rows
/// said (`PING`) as the group ends.
async fn press(
    targets: Vec<Target>,
    transport: &(dyn Fn() -> Result<Box<dyn crate::vk_guest::GuestTransport>> + Sync),
    events: &Events,
    cancel: &CancellationToken,
) {
    let mut groups: HashMap<Source, Vec<Row>> = HashMap::new();
    let mut own: HashMap<String, TurnCredentials> = HashMap::new();
    let room = targets.iter().find(|target| target.dion && !target.room.is_empty()).map(|target| target.room.clone());
    for target in targets {
        let row = match Row::of(&target).await {
            Ok(row) => row,
            Err(error) => {
                events.ping(Outcome::Failed { why: format!("{error:#}") }.event(&target.row));
                continue;
            }
        };
        let source = match own_login(target.logins.as_ref()) {
            Some(credentials) => {
                let key = credentials.username.to_string();
                own.insert(key.clone(), credentials);
                Source::Own(key)
            }
            None if target.dion => Source::DionGuest,
            None => Source::VkGuest,
        };
        groups.entry(source).or_default().push(row);
    }
    let runs = groups.into_iter().map(|(source, rows)| {
        let own = own.get(match &source { Source::Own(key) => key.as_str(), _ => "" }).cloned();
        let room = room.clone();
        async move {
            let login = async {
                match &source {
                    Source::Own(_) => own.context("пинг: логин сервера пропал"),
                    Source::VkGuest => guest_login(transport, None, events).await,
                    Source::DionGuest => match room {
                        Some(room) => guest_login(transport, Some(room), events).await,
                        None => Err(anyhow::anyhow!("нет комнаты Dion на телефоне")),
                    },
                }
            };
            let login = tokio::select! { _ = cancel.cancelled() => return, login = login => login };
            let outcomes = match login {
                Ok(login) => ping_group(&login, rows, cancel).await,
                Err(error) => {
                    let why = format!("{error:#}");
                    crate::log_error!("[ПИНГ] Нет входа {}: {why}", if source == Source::DionGuest { "Dion" } else { "VK" });
                    rows.into_iter().map(|row| (row.id, Outcome::NoAccess { why: why.clone() })).collect()
                }
            };
            for (row, outcome) in outcomes {
                events.ping(outcome.event(&row));
            }
        }
    });
    futures::future::join_all(runs).await;
}

/// A «С сервера» row's own login: the first unexpired one of its first group (the one a run takes first).
fn own_login(logins: Option<&Logins>) -> Option<TurnCredentials> {
    let now = crate::server_logins::now_secs();
    logins?.groups.iter().flatten().find(|login| login.until > now).and_then(|login| crate::server_logins::credentials_of(login).ok())
}

/// The family's guest (PL-3): a VK Teams guest's own call (hung up at once), or a Dion guest of `room`.
async fn guest_login(
    transport: &(dyn Fn() -> Result<Box<dyn crate::vk_guest::GuestTransport>> + Sync),
    room: Option<String>,
    events: &Events,
) -> Result<TurnCredentials> {
    let guests = match room {
        None => crate::vk_guest::Guests::new(transport()?),
        Some(room) => crate::vk_guest::Guests::joining_dion(transport()?, crate::vk_guest::Links::rooms(vec![room], 0, events.clone())),
    };
    Ok(guests.credentials(1).await?)
}

/// One row as the press checks it: its server, and the ICE key of its password.
struct Row {
    id: String,
    peer: SocketAddr,
    key: ice::IceKey,
}

impl Row {
    async fn of(target: &Target) -> Result<Self> {
        let peer = crate::dns::resolve_socket(target.peer.trim()).await.context("адрес сервера не найден")?;
        if !peer.is_ipv4() {
            bail!("сервер IPv6");
        }
        let wrap = crate::wrap::derive_wrap_key(&target.password).context("нет пароля")?;
        Ok(Self { id: target.row.clone(), peer, key: ice::IceKey::of(&wrap) })
    }
}

/// The relay of one allocation, over UDP or a TCP/TLS stream (turn.rs `connect_transport`, a stream's own).
struct Relay {
    outbound: TurnOutbound,
    inbound: TurnInbound,
    pool: Arc<PacketPool>,
    datagram: bool,
}

impl Relay {
    async fn connect(credentials: &TurnCredentials, mode: TurnTransportMode) -> Result<Self> {
        // the login's relays that take this transport, as a stream picks one (session.rs select_turn_address)
        let endpoints: Vec<_> = credentials
            .server_addresses
            .iter()
            .filter_map(|address| resolve_turn_endpoints(address, None, None, mode).ok())
            .flatten()
            .collect();
        if endpoints.is_empty() {
            bail!("нет TURN-адреса для {}", if mode == TurnTransportMode::Udp { "UDP" } else { "TCP" });
        }
        let (outbound, inbound, _, _) = connect_transport(&endpoints, DpiSplit::OFF).await?;
        let datagram = matches!(outbound, TurnOutbound::Udp(_));
        Ok(Self { outbound, inbound, pool: PacketPool::new(4), datagram })
    }

    async fn send(&mut self, wire: &[u8]) -> Result<()> {
        match &self.outbound {
            TurnOutbound::Udp(socket) => {
                socket.send(wire).await?;
            }
            TurnOutbound::Stream(writer) => writer.write_control(wire).await?,
        }
        Ok(())
    }

    /// The next STUN message from the relay before `until`; None at `until`.
    async fn receive(&mut self, until: Instant) -> Option<Vec<u8>> {
        loop {
            let wait = tokio::time::sleep_until(until);
            let got = match &mut self.inbound {
                TurnInbound::Udp(socket) => {
                    let mut buffer = vec![0u8; 2048];
                    tokio::select! {
                        _ = wait => return None,
                        read = receive_datagram(socket, &mut buffer) => read.map(|length| { buffer.truncate(length); buffer }),
                    }
                }
                TurnInbound::Stream(reader, _) => tokio::select! {
                    _ = wait => return None,
                    frame = reader.read_frame(&self.pool) => match frame {
                        Ok(TurnStreamFrame::Control(message)) => Some(message),
                        Ok(_) => continue,
                        Err(_) => None,
                    },
                },
            };
            match got {
                Some(message) => return Some(message),
                // a stream that closed has nothing more to say: wait out the time asked, as a silent relay
                None => {
                    tokio::time::sleep_until(until).await;
                    return None;
                }
            }
        }
    }
}

async fn receive_datagram(socket: &UdpSocket, buffer: &mut [u8]) -> Option<usize> {
    socket.recv(buffer).await.ok()
}

/// One request to the relay until its answer: sent again at 0.5 s and 1 s over UDP (a stream's first RTOs), once over a
/// stream; the answer is the one with its transaction (other messages are left: none matter before the checks go).
async fn request(
    relay: &mut Relay,
    build: &(dyn Fn([u8; 12]) -> Result<Vec<u8>> + Sync),
    auth: Option<&Auth>,
    wait: Duration,
) -> Result<Reply> {
    let transaction = ping_wire::transaction();
    let wire = build(transaction)?;
    relay.send(&wire).await?;
    let started = Instant::now();
    let deadline = started + wait;
    let mut resends = if relay.datagram { vec![started + Duration::from_millis(500), started + Duration::from_millis(1_000)] } else { Vec::new() };
    loop {
        let next = resends.first().copied().unwrap_or(deadline).min(deadline);
        match relay.receive(next).await {
            Some(message) => {
                if let Some((answered, _, reply)) = ping_wire::reply(&message, auth)
                    && answered == transaction
                {
                    return Ok(reply);
                }
            }
            None if Instant::now() >= deadline => return Err(Silent.into()),
            None => {
                resends.remove(0);
                relay.send(&wire).await?;
            }
        }
    }
}

/// A relay that did not answer a request in its time (the one failure that tries TCP after UDP).
#[derive(Debug)]
struct Silent;

impl std::fmt::Display for Silent {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str("TURN-сервер не ответил")
    }
}

impl std::error::Error for Silent {}

/// The allocation of a login (the 401 and a stale nonce answered once each); its auth for the requests after it.
async fn allocate(relay: &mut Relay, credentials: &TurnCredentials, wait: Duration) -> Result<Auth> {
    let mut auth: Option<Auth> = None;
    for _ in 0..3 {
        let reply = {
            let signed = auth.clone();
            request(relay, &|transaction| ping_wire::allocate(transaction, false, signed.as_ref()), auth.as_ref(), wait).await?
        };
        match reply {
            Reply::Done(_) => return auth.context("TURN выделил без входа"),
            Reply::Challenge(realm, nonce) => {
                auth = Some(Auth::new(&credentials.username, &credentials.password, &realm, &nonce));
            }
            Reply::Refused(code) => bail!("TURN отказал: {code}"),
        }
    }
    bail!("TURN не принял вход")
}

/// A group's press: its allocation (UDP, then TCP/TLS), each server's permission, each row's check and, unanswered, its
/// hello; the allocation released. Cancelled (STOP): released all the same, the rows left unsaid.
async fn ping_group(credentials: &TurnCredentials, rows: Vec<Row>, cancel: &CancellationToken) -> Vec<(String, Outcome)> {
    let refused = |why: String| rows.iter().map(|row| (row.id.clone(), Outcome::NoAccess { why: why.clone() })).collect::<Vec<_>>();
    // UDP first; TCP/TLS only where UDP found no relay or no answer — a relay that answered and refused is the answer
    let mut opened = None;
    let mut why = String::new();
    for (mode, wait) in [(TurnTransportMode::Udp, UDP_ALLOCATE_WAIT), (TurnTransportMode::TcpTls, STREAM_REQUEST_WAIT)] {
        let attempt = async {
            let Ok(mut relay) = Relay::connect(credentials, mode).await else { return Err(anyhow::Error::new(Silent)) };
            let auth = allocate(&mut relay, credentials, wait).await?;
            anyhow::Ok((relay, auth))
        };
        match tokio::select! { _ = cancel.cancelled() => return Vec::new(), attempt = attempt => attempt } {
            Ok(done) => {
                opened = Some(done);
                break;
            }
            Err(error) => {
                let silent = error.is::<Silent>();
                if why.is_empty() || !silent {
                    why = format!("{error:#}");
                }
                if !silent {
                    break;
                }
            }
        }
    }
    let Some((mut relay, mut auth)) = opened else {
        crate::log_error!("[ПИНГ] Аллокация не удалась: {why}");
        return refused(why);
    };
    let outcomes = tokio::select! {
        _ = cancel.cancelled() => None,
        outcomes = check_rows(&mut relay, &mut auth, credentials.look, &rows) => Some(outcomes),
    };
    let release = auth.clone();
    let _ = tokio::time::timeout(
        RELEASE_WAIT,
        request(&mut relay, &|transaction| ping_wire::release(transaction, &release), Some(&auth), RELEASE_WAIT),
    )
    .await;
    outcomes.unwrap_or_default()
}

/// What a row waits for: its check's answer (its transactions, sent at), or its hello's first flight.
struct Waiting {
    checks: Vec<([u8; 12], Instant)>,
    hello: Option<Instant>,
    done: Option<Outcome>,
}

async fn check_rows(relay: &mut Relay, auth: &mut Auth, look: ice::Look, rows: &[Row]) -> Vec<(String, Outcome)> {
    // the permissions, one a server address, all at once; a server the relay refuses is not reached (no answer)
    let mut permitted = HashMap::new();
    for row in rows {
        if permitted.contains_key(&row.peer.ip()) {
            continue;
        }
        let peer = row.peer;
        let signed = auth.clone();
        let reply = request(relay, &|transaction| ping_wire::permission(transaction, peer, &signed), Some(&*auth), PERMISSION_WAIT).await;
        let ok = match reply {
            Ok(Reply::Done(_)) => true,
            Ok(Reply::Challenge(realm, nonce)) => {
                *auth = auth.renewed(&realm, &nonce);
                let signed = auth.clone();
                matches!(
                    request(relay, &|transaction| ping_wire::permission(transaction, peer, &signed), Some(&*auth), PERMISSION_WAIT).await,
                    Ok(Reply::Done(_))
                )
            }
            _ => false,
        };
        permitted.insert(peer.ip(), ok);
    }
    let run = crate::call_traffic::run_ice();
    let pairs: Vec<ice::Pair> = rows.iter().map(|row| row.key.pair(run.c, look)).collect();
    let mut waiting: Vec<Waiting> = rows
        .iter()
        .map(|row| Waiting {
            checks: Vec::new(),
            hello: None,
            done: (!permitted.get(&row.peer.ip()).copied().unwrap_or(false)).then_some(Outcome::NoAnswer),
        })
        .collect();
    let slot = (crate::server_logins::now_secs() / 60) as u32;
    let started = Instant::now();
    let send_check = |index: usize, waiting: &mut Vec<Waiting>| {
        let transaction = ice::client_transaction(&rows[index].key, &rand::random::<[u8; 8]>(), slot);
        let check = ice::client_check(&pairs[index], &transaction, &run.tie_breaker, run.network_id, false, look);
        waiting[index].checks.push((transaction, Instant::now()));
        ice::send_indication(&ping_wire::transaction(), rows[index].peer, &check)
    };
    for index in 0..rows.len() {
        if waiting[index].done.is_none() {
            let wire = send_check(index, &mut waiting);
            let _ = relay.send(&wire).await;
        }
    }
    let mut resent = false;
    let mut hellos_sent = false;
    loop {
        if waiting.iter().all(|row| row.done.is_some()) {
            break;
        }
        let now = Instant::now();
        let next = if !resent {
            started + CHECK_RESEND
        } else if !hellos_sent {
            started + CHECK_WAIT
        } else {
            started + CHECK_WAIT + HELLO_WAIT
        };
        if now >= next {
            if !resent {
                resent = true;
                for index in 0..rows.len() {
                    if waiting[index].done.is_none() {
                        let wire = send_check(index, &mut waiting);
                        let _ = relay.send(&wire).await;
                    }
                }
            } else if !hellos_sent {
                // the servers that answered no check take none (before card 6): their first flight to a hello, timed (Q2)
                hellos_sent = true;
                for index in 0..rows.len() {
                    if waiting[index].done.is_some() {
                        continue;
                    }
                    let Ok(hello) = crate::dtls::DtlsClientHandshake::new().and_then(|mut handshake| handshake.start()) else {
                        continue;
                    };
                    waiting[index].hello = Some(Instant::now());
                    let _ = relay.send(&ice::send_indication(&ping_wire::transaction(), rows[index].peer, &hello)).await;
                }
            } else {
                break;
            }
            continue;
        }
        let Some(message) = relay.receive(next).await else { continue };
        let Some(indication) = ice::Message::parse(&message) else { continue };
        if indication.kind != ice::DATA_INDICATION {
            continue;
        }
        let (Some(from), Some(data)) = (indication.xor_peer_address(), indication.data()) else { continue };
        let at = Instant::now();
        if let Some(answer) = ice::Message::parse(data).filter(|answer| answer.kind == ice::BINDING_SUCCESS) {
            for (index, row) in waiting.iter_mut().enumerate() {
                if row.done.is_some() || rows[index].peer != from {
                    continue;
                }
                if let Some((_, sent)) = row.checks.iter().find(|(transaction, _)| *transaction == answer.transaction)
                    && answer.verify(&pairs[index].ps)
                {
                    row.done = Some(Outcome::Answer { ms: millis(at - *sent), hello: false });
                }
            }
        } else if crate::dtls::is_dtls_packet(data) {
            for (index, row) in waiting.iter_mut().enumerate() {
                if row.done.is_none() && rows[index].peer == from && let Some(sent) = row.hello {
                    row.done = Some(Outcome::Answer { ms: millis(at - sent), hello: true });
                }
            }
        }
    }
    rows.iter()
        .zip(waiting)
        .map(|(row, waiting)| (row.id.clone(), waiting.done.unwrap_or(Outcome::NoAnswer)))
        .collect()
}

fn millis(elapsed: Duration) -> u64 {
    u64::try_from(elapsed.as_millis()).unwrap_or(u64::MAX).max(1)
}

#[cfg(test)]
#[path = "ping_tests.rs"]
mod tests;
