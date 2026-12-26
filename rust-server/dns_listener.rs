// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//! «С сервера» through one DNS question (card p3-dns-question): port 53 of the server's own address. It holds no key: a
//! name of the server's zone carries a sealed request ([`crate::dns_question`]), which is handed to the csqtt servers of
//! this machine as a datagram to their tunnel ports. The one whose password opens it answers with one sealed login, and
//! that goes back as one TXT record. To anything that is not a name of the zone the port is silent.
//!
//! Several servers on one machine share its one port 53. The first to take it listens for all; the others say every
//! [`HERE_EVERY`] on which tunnel port they are, and one of them takes the port when the listener is gone. A port another
//! program holds is left to it: it is looked at again every [`TRY_AGAIN`], never snatched while that program restarts.

use crate::App;
use crate::dns_question::{self, Asked, NOTHING, Question, TYPE_TXT};
use crate::turn_logins::{SHORT_ANSWER_MAX, SHORT_LEN};
use base64::Engine as _;
use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::net::UdpSocket;
use tokio::time::Instant;

const DNS_PORT: u16 = 53;
/// The first try after the server's start: whatever starts with the machine and wants port 53 has it by then.
const FIRST_TRY: Duration = Duration::from_secs(60);
const TRY_AGAIN: Duration = Duration::from_secs(30 * 60);
const HERE_EVERY: Duration = Duration::from_secs(30);
/// A server is handed questions for this long after it was last heard: two of its words may be lost.
const HERE_LASTS: Duration = Duration::from_secs(90);
const HERE_ANSWER: Duration = Duration::from_secs(1);
const MOST_SERVERS: usize = 8;
/// The word between the csqtt servers of one machine: this and the tunnel port; the listener answers with this alone.
const HERE: &[u8] = b"csqtt here";
/// How long a question waits for a server: well within a resolver's own patience. A login made later is given to the
/// phone's next question, which is of the same ask.
const SERVER_ANSWERS_WITHIN: Duration = Duration::from_millis(1200);
/// Questions that carry a request, a second and at once. Past either the name gets [`NOTHING`].
const REQUESTS_A_SECOND: u32 = 20;
const REQUESTS_AT_ONCE: usize = 64;
/// Answers of any kind a second; past it the port is silent.
const ANSWERS_A_SECOND: u32 = 200;

/// Holds port 53 while the server hands out logins, or says to its holder that this server is here.
pub async fn keeper(app: Arc<App>) {
    tokio::time::sleep(FIRST_TRY).await;
    let mut listening: Option<Listening> = None;
    let mut elsewhere: Option<Elsewhere> = None;
    let mut tried: Option<Instant> = None;
    loop {
        let own = if wanted(&app).await { own_address(&app).await } else { None };
        let Some(own) = own else {
            (listening, elsewhere, tried) = (None, None, None);
            tokio::time::sleep(HERE_EVERY).await;
            continue;
        };
        if listening.as_ref().is_some_and(|now| now.own != own || now.task.is_finished()) {
            (listening, tried) = (None, None);
        }
        if listening.is_none() {
            let there = match elsewhere.take().filter(|there| there.own == own) {
                Some(there) => Some(there),
                None => Elsewhere::at(own).await,
            };
            if let Some(mut there) = there {
                // another csqtt server's listener hears of this one each time; any other holder is left alone in between
                let speaks = there.answers || tried.is_none_or(|at| at.elapsed() >= TRY_AGAIN);
                if speaks {
                    there.answers = there.say_here(app.listen.port()).await;
                }
                // nobody there, or a listener that answered until now and is gone
                if speaks && !there.answers {
                    tried = Some(Instant::now());
                    match Listening::start(own, DNS_PORT, app.listen.port(), zones(&app, own).await).await {
                        Ok(now) => {
                            crate::log_event(&app, "INFO", "DNS", &format!("Логины TURN через DNS: порт 53 на {own}"));
                            listening = Some(now);
                        }
                        // two servers of a machine start together: the other one has just taken it
                        Err(error) => {
                            there.answers = there.say_here(app.listen.port()).await;
                            if !there.answers {
                                crate::log_event(&app, "WARN", "DNS", &format!("Логины TURN через DNS: порт 53 на {own} не открыт ({error})"));
                            }
                        }
                    }
                }
                elsewhere = listening.is_none().then_some(there);
            }
        } else if let Some(now) = &listening {
            // the address the clients dial may come later than the port (it is looked up at the start), or change
            *crate::lock_unpoison(&now.zones) = zones(&app, own).await;
        }
        tokio::time::sleep(HERE_EVERY).await;
    }
}

/// Only a server that hands out logins, and not under swg-panel: there port 53 is the node's to share out.
async fn wanted(app: &App) -> bool {
    !crate::swgpanel::run_by_swg() && app.db.read().await.vk_calls() == crate::model::VK_CALLS_SERVER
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
    let found = tokio::time::timeout(Duration::from_secs(5), tokio::net::lookup_host((host, 0))).await.ok()?.ok()?;
    found.into_iter().find_map(|address| match address.ip() {
        IpAddr::V4(address) => Some(address),
        IpAddr::V6(_) => None,
    })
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

    /// Says this server's tunnel port to the holder; whether the holder is a csqtt server's listener.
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
    Some(u16::from_be_bytes(word.strip_prefix(HERE)?.try_into().ok()?)).filter(|port| *port != 0)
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
            if port != tunnel && (others.len() + 1 < MOST_SERVERS || others.contains_key(&port)) {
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
        let permit = if second.requests() { room.clone().try_acquire_owned().ok() } else { None };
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
