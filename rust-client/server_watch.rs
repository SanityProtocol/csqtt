//! Card p3-server-gone (docs: CSQTT-SERVER-GONE-PLAN.md): whether the run's server still answers, and the run's wait for
//! it when it does not.
//!
//! - **The question** is the one every server since card p3-rtcp-idle-like-call already answers: one silent-audio packet
//!   (DTX, one `0xff`) on a stream's session gets one back (R5), under the session's keys — so an answer says that the
//!   session lives, where an ICE check is answered by password, a restarted server's too. Asked only of a server whose
//!   connect line says `call-v1` (every 2.6 core asks for call packets); an older one takes it for a keepalive.
//! - **When:** only while the tunnel is wanted ([`DemandGate`]) and the run not paused, and only when an answer is
//!   expected — the screen is on and one of streams 1–3 sends its silent audio (each answered), or the phone sent data since
//!   the run last heard the server — and none came for [`QUIET`]. Then a roll call: every stream asks three times in 3 s;
//!   still unanswered, every stream's relay is asked to renew the server's permission. No stream heard and a relay
//!   answered: the server is gone. No relay answered either: the network, VK's side, or a dead way.
//! - **A dead way** (card p3-silent-path): a router may forget the streams' connections while a new one passes; the TURN
//!   layer alone took over 3 minutes to replace them. So a roll call no stream heard also asks a relay on a new
//!   connection, before its last questions. That one answered and those not: one stream takes a new allocation, and once
//!   it has its session, the streams still silent take theirs ([`Renewals`]). Not answered: the network is away, and
//!   every stream stays as it is.
//! - **The wait:** every stream ends its session and keeps its allocation; one stream at a time tries the handshake again
//!   on its own ([`turn`]): [`FIRST_TRY`] after the verdict ([`FIRST_TRY_AFTER_NOTICE`] after the server's notice), then
//!   [`TRY_GAP`] after each failed try for [`QUICK`], then [`TRY_GAP_LATER`]; a try at once when the tunnel becomes
//!   wanted again; none while it is not. Every [`RENEW_EVERY`]th failed try in a row, the stream that made it takes a new
//!   allocation (the run's logins). Any stream that gets a TUNCONF ends the wait ([`heard`]).
//! - **Another call** (card p3-silent-start): a relay may work and still pass nothing back from the server, and every new
//!   allocation of the run's logins may land on it again. So a START nobody answered — no stream of the run ever had a
//!   session — takes new logins [`CHANGE_AFTER`] into the wait, then on [`change_gap`]'s growing gaps: one stream asks for
//!   them, the others go on trying as before, and what it got is tried first, once on each of its relays. A run that had a
//!   session waits on its own logins. A group that stays silent while another has its session takes other logins on
//!   [`group_gap`]'s gaps (card p3-one-group, `worker::GroupCredentials::replace_silent`).
//! - **A bad relay** (card p3-relay-later): one relay may stop passing the server's packets while another goes on, and the run's
//!   roll call, answered through the other, calls the server alive. So each relay the run's streams go through is watched in
//!   the same tick ([`Relays`]): silent for [`QUIET`] while data goes and another relay hears the server, its streams are asked,
//!   and with no answer they end for new allocations, and the server is told to keep the others ([`crate::stream_demand`]).
//!   With every relay silent the run waits; one that had a session takes other logins [`LATER_CHANGE_AFTER`] into it.
//! - **The run's word** `waiting` goes to the app in every STATS line.
//!
//! One core, one run: the words are the process's, as `call_traffic`'s.

use crate::dispatcher::{Dispatcher, WorkerEntry};
use crate::stats::Stats;
use crate::worker::{DemandGate, PauseGate};
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use tokio::sync::{Notify, watch};
use tokio::time::{Duration, Instant};
use tokio_util::sync::CancellationToken;

/// An answer expected and missing this long, in awake time, starts a roll call.
pub const QUIET: Duration = Duration::from_secs(5);
/// How often the watcher looks, while it looks at all.
const TICK: Duration = Duration::from_secs(1);
/// A roll call's questions, from its start; the relays are asked at the last of them if no stream heard by then.
const PROBES: [Duration; 3] = [Duration::ZERO, Duration::from_millis(1_500), Duration::from_millis(3_000)];
/// The new connection's answer is waited this long: it is in before the last questions go.
const ANEW_WAIT: Duration = Duration::from_millis(1_400);
/// A roll call's verdict, from its start.
const VERDICT: Duration = Duration::from_millis(4_500);
pub const FIRST_TRY: Duration = Duration::from_secs(1);
/// A restart takes the server's own stop and start (a managed one waits 750 ms before its SIGTERM).
pub const FIRST_TRY_AFTER_NOTICE: Duration = Duration::from_secs(2);
pub const TRY_GAP: Duration = Duration::from_secs(4);
pub const TRY_GAP_LATER: Duration = Duration::from_secs(30);
/// How long the tries come at [`TRY_GAP`]: a restart, an update and a reboot are back well within it.
pub const QUICK: Duration = Duration::from_secs(120);
/// Every this many failed tries in a row, the next is made on a new allocation: a dead way back cannot hold the wait.
pub const RENEW_EVERY: u32 = 3;
/// A start's first new logins, from the wait's start in awake time: the wait begins 4–5 s into the start and its first try
/// has failed by then, so about 15 s after the start.
pub const CHANGE_AFTER: Duration = Duration::from_secs(9);
/// The gaps between the next ones, then [`CHANGE_GAP_LATER`]: a server that is down costs 5 in its first ten minutes and
/// 10 at most in its first hour, one guest or account session each.
const CHANGE_GAPS: [Duration; 4] =
    [Duration::from_secs(30), Duration::from_secs(60), Duration::from_secs(120), Duration::from_secs(300)];
const CHANGE_GAP_LATER: Duration = Duration::from_secs(600);
/// Card p3-relay-later: the same in a run that had a session: a restart, an update and a reboot are over by then, and a server
/// that is down costs two in its first hour.
const LATER_CHANGE_AFTER: Duration = Duration::from_secs(300);
const LATER_CHANGE_GAPS: [Duration; 2] = [Duration::from_secs(300), Duration::from_secs(3_600)];
/// A run at rest grows at this failed try of a wait: its other logins' streams try too.
const GROW_AT: u32 = 2;
/// How long after a wait the run's streams have for their sessions before the server is told to drop the old ones of the rest.
const BACK_WITHIN: Duration = Duration::from_secs(2);
/// How much later than the others' a stream may take the next try when the last one failed on its relay.
const SAME_RELAY_LATER: Duration = Duration::from_millis(300);
/// How long the next try waits for the new logins that were asked for: a try of the old ones runs 4 s, and they would wait
/// it out. Past it the old ones go on.
const HEAD_START: Duration = Duration::from_secs(3);

/// The gap after change number `made`.
pub fn change_gap(made: u32) -> Duration {
    gap_after(made, CHANGE_GAP_LATER)
}

/// Card p3-one-group: the same for a group that stays silent while the run has its session, then once an hour: the tunnel is
/// up, and a limit VK sets for the asking would cost the groups that work.
pub fn group_gap(made: u32) -> Duration {
    gap_after(made, Duration::from_secs(3_600))
}

fn gap_after(made: u32, later: Duration) -> Duration {
    CHANGE_GAPS.get(made.saturating_sub(1) as usize).copied().unwrap_or(later)
}

/// Why the run waits.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Cause {
    /// A roll call: no stream heard the server, VK's relays answered.
    Silent,
    /// The server said it stops or restarts.
    Notice,
    /// A start's handshake got no answer, and no stream of the run has a session.
    StartSilent,
}

/// The renewal of a stream's allocation, while the run waits or its way is dead: the error its session ends with (the worker
/// makes the new allocation at once and counts it as no failure).
#[derive(Debug)]
pub struct Renewal {
    /// card p3-silent-start: new logins first — the number of the change of them this stream is to make
    pub logins: Option<u32>,
    /// card p3-relay-later: the stream's relay went silent while the run's others hear the server
    pub silent_relay: bool,
}

impl std::fmt::Display for Renewal {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("поток берёт новую аллокацию")
    }
}

impl std::error::Error for Renewal {}

pub fn is_renewal(error: &anyhow::Error) -> bool {
    error.downcast_ref::<Renewal>().is_some()
}

/// The change of logins the renewal asks for first.
pub fn wants_logins(error: &anyhow::Error) -> Option<u32> {
    error.downcast_ref::<Renewal>().and_then(|renewal| renewal.logins)
}

/// Card p3-relay-later: whether the session ended because its relay went silent.
pub fn left_a_silent_relay(error: &anyhow::Error) -> bool {
    error.downcast_ref::<Renewal>().is_some_and(|renewal| renewal.silent_relay)
}

#[derive(Default)]
struct Wait {
    /// the wait's start in awake time: the schedule's (2 minutes of tries at TRY_GAP are 2 minutes the phone was awake)
    since: Option<Instant>,
    /// the same on the boot clock, which counts the phone's sleep: the figure «Логи» is told (review B's F4)
    began: Option<crate::clock::Instant>,
    /// the server's notice began it: its last answers to handshakes begun before say nothing of the server that comes back
    notice: bool,
    /// the next try's time; none while a try runs (one at a time)
    next_try: Option<Instant>,
    failed: u32,
    /// the next new logins' time; none in a wait that takes none
    next_change: Option<Instant>,
    /// the newest logins a waiting stream came with (their change's number), the tries they still have before any other
    /// stream's, and how many streams with them wait for one now
    newest: u32,
    first_tries: u32,
    newest_waiting: usize,
    /// card p3-relay-later: the changes of logins this wait made, and the relay its last try failed on
    changes: u32,
    failed_on: String,
}

/// A session that is to end for a new allocation, and whether for its relay's silence.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Ending {
    incarnation: u64,
    silent_relay: bool,
}

struct Run {
    waiting: watch::Sender<bool>,
    wait: Mutex<Wait>,
    /// a try ended, or the wait began or ended
    changed: Arc<Notify>,
    /// the sessions (their incarnations) that end for a new allocation: the last word of the watcher's
    renew: watch::Sender<Vec<Ending>>,
    /// the run's pause, given by the watcher's start (tests have none: never paused)
    paused: OnceLock<Arc<PauseGate>>,
    /// card p3-silent-start: whether the run's calls have other logins to give (main's word), whether any stream ever had a
    /// session, and the changes of logins ordered so far
    has_others: AtomicBool,
    had_session: AtomicBool,
    changes: AtomicU32,
    /// card p3-relay-later: the waits that began without the server's notice
    losses: AtomicU32,
    /// tests: the roll calls the watcher started (M1's count)
    #[cfg(test)]
    roll_calls: std::sync::atomic::AtomicU64,
}

impl Run {
    fn new() -> Self {
        Self {
            waiting: watch::channel(false).0,
            wait: Mutex::new(Wait::default()),
            changed: Arc::new(Notify::new()),
            renew: watch::channel(Vec::new()).0,
            paused: OnceLock::new(),
            has_others: AtomicBool::new(false),
            had_session: AtomicBool::new(false),
            changes: AtomicU32::new(0),
            losses: AtomicU32::new(0),
            #[cfg(test)]
            roll_calls: std::sync::atomic::AtomicU64::new(0),
        }
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, Wait> {
        self.wait.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
    }
}

#[cfg(not(test))]
fn with_run<T>(f: impl FnOnce(&Run) -> T) -> T {
    static RUN: std::sync::LazyLock<Run> = std::sync::LazyLock::new(Run::new);
    f(&RUN)
}

/// In a test the run is the test's own thread, as `call_traffic`'s.
#[cfg(test)]
fn with_run<T>(f: impl FnOnce(&Run) -> T) -> T {
    thread_local! {
        static RUN: Run = Run::new();
    }
    RUN.with(f)
}

/// Whether the run waits for its server now.
pub fn waiting() -> bool {
    with_run(|run| *run.waiting.borrow())
}

pub fn subscribe() -> watch::Receiver<bool> {
    with_run(|run| run.waiting.subscribe())
}

fn gap(since: Option<Instant>, now: Instant) -> Duration {
    let waited = since.map_or(Duration::ZERO, |since| now.saturating_duration_since(since));
    let gap = if waited < QUICK { TRY_GAP } else { TRY_GAP_LATER };
    // a little each time, so two phones of one server do not try in step
    gap + Duration::from_millis(rand::random::<u64>() % 500)
}

/// Card p3-silent-start: a relay's name in «Логи» — two characters that tell a run's relays apart and are the same for one
/// relay in every run with this password, and say nothing of its address.
pub fn relay_mark(password: &str, host: &str) -> String {
    const SIGNS: &[u8; 32] = b"0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    let key = aws_lc_rs::hmac::Key::new(aws_lc_rs::hmac::HMAC_SHA256, password.as_bytes());
    let mut context = aws_lc_rs::hmac::Context::with_key(&key);
    context.update(b"csqtt-relay-mark-v1|");
    context.update(host.as_bytes());
    let digest = context.sign();
    digest.as_ref()[..2].iter().map(|byte| SIGNS[usize::from(byte & 31)] as char).collect()
}

/// Card p3-silent-start: whether the run's calls have other logins to give a start nobody answers.
pub fn set_has_others(has: bool) {
    with_run(|run| run.has_others.store(has, Ordering::Release));
}

/// Card p3-relay-later: how often the run lost its server without the server's notice. Logins answered before the last time are
/// unproven again: their relay may be what the run lost.
pub fn losses() -> u32 {
    with_run(|run| run.losses.load(Ordering::Acquire))
}

/// The run's server is gone (or going): every stream ends its session and waits. Said once a wait. `relay`: the relay of
/// the stream that says so, as «Логи» names it.
pub fn gone(cause: Cause, relay: &str) {
    let began = with_run(|run| {
        if *run.waiting.borrow() {
            return false;
        }
        let now = Instant::now();
        let first = if cause == Cause::Notice { FIRST_TRY_AFTER_NOTICE } else { FIRST_TRY };
        *run.lock() = Wait {
            since: Some(now),
            began: Some(crate::clock::Instant::now()),
            notice: cause == Cause::Notice,
            next_try: Some(now + first),
            next_change: match (cause, run.had_session.load(Ordering::Acquire)) {
                _ if !run.has_others.load(Ordering::Acquire) => None,
                (Cause::Notice, _) => None,
                (_, true) => Some(now + LATER_CHANGE_AFTER),
                (Cause::StartSilent, false) => Some(now + CHANGE_AFTER),
                (Cause::Silent, false) => None,
            },
            // only logins that come in this wait are its newest
            newest: run.changes.load(Ordering::Acquire),
            ..Wait::default()
        };
        if cause != Cause::Notice {
            run.losses.fetch_add(1, Ordering::AcqRel);
        }
        run.waiting.send_replace(true);
        run.changed.notify_waiters();
        true
    });
    if began {
        match cause {
            Cause::Silent => crate::log_error!("[СЕРВЕР] Сервер не отвечает ни на одном потоке — ожидание сервера"),
            Cause::Notice => crate::log_error!("[СЕРВЕР] Сервер сообщил об остановке — ожидание сервера"),
            Cause::StartSilent => crate::log_error!("[СЕРВЕР] Сервер не ответил на подключение (узел {relay}) — ожидание сервера"),
        }
    }
}

/// A stream got its TUNCONF: a run that waited has its server back — unless the server's notice began the wait and the
/// handshake began before it: a stopping server's last answer to a session it was making says nothing of the server that
/// comes back (review A's F3; that session then ends for the wait at once, its select reading the run's word). After a roll
/// call or a silent start, a handshake answered at all is the server alive.
/// `relay`: the stream's relay, as «Логи» names it.
pub fn heard(handshake_started: Instant, relay: &str) {
    let mut first = false;
    let waited = with_run(|run| {
        first = !run.had_session.swap(true, Ordering::AcqRel);
        if !*run.waiting.borrow() {
            return None;
        }
        let mut wait = run.lock();
        if wait.notice && wait.since.is_some_and(|since| handshake_started < since) {
            return None;
        }
        let began = std::mem::take(&mut *wait).began;
        drop(wait);
        run.waiting.send_replace(false);
        run.changed.notify_waiters();
        Some(began.map_or(Duration::ZERO, |began| crate::clock::Instant::now().saturating_duration_since(began)))
    });
    if let Some(waited) = waited {
        crate::log_error!("[СЕРВЕР] Сервер снова отвечает (ожидание {} с, узел {relay}) — потоки подключаются", waited.as_secs());
    } else if first {
        crate::log_error!("[СЕРВЕР] Сервер ответил (узел {relay})");
    }
}

/// Tests: a run's words as at its start — the cases of one test thread share them.
#[cfg(test)]
pub fn reset() {
    with_run(|run| {
        *run.lock() = Wait::default();
        run.waiting.send_replace(false);
        run.renew.send_replace(Vec::new());
        run.has_others.store(false, Ordering::Release);
        run.had_session.store(false, Ordering::Release);
        run.changes.store(0, Ordering::Release);
        run.losses.store(0, Ordering::Release);
        run.roll_calls.store(0, Ordering::Relaxed);
    });
}

/// Tests: the roll calls this run's watcher started.
#[cfg(test)]
pub fn roll_calls() -> u64 {
    with_run(|run| run.roll_calls.load(Ordering::Relaxed))
}

/// Resolves when the run begins to wait.
pub async fn gone_now() {
    let mut waiting = subscribe();
    loop {
        if *waiting.borrow_and_update() {
            return;
        }
        if waiting.changed().await.is_err() {
            return std::future::pending().await;
        }
    }
}

/// Card p3-silent-path: resolves when the watcher tells this session to end for a new allocation.
/// True when for its relay's silence (card p3-relay-later).
pub async fn renewed(incarnation: u64) -> bool {
    let mut renew = with_run(|run| run.renew.subscribe());
    let ending = |sessions: &[Ending]| sessions.iter().find(|ending| ending.incarnation == incarnation).copied();
    if let Ok(sessions) = renew.wait_for(|sessions| ending(sessions).is_some()).await
        && let Some(ending) = ending(&sessions)
    {
        return ending.silent_relay;
    }
    std::future::pending().await
}

/// What a stream of a waiting run does next.
pub enum Turn {
    /// The server is back: the stream's handshake, now.
    Back,
    /// The run's one try is this stream's.
    Try(TryTicket),
    /// The run takes other logins, and this stream asks for them: the change's number.
    Change(u32),
    Stop,
}

/// The run's one try, held by the stream that makes it. Dropped without [`TryTicket::failed`] (the try got its TUNCONF,
/// or the stream ended), it frees the turn as it is.
pub struct TryTicket {
    settled: bool,
    /// new logins with a relay not tried yet: the stream goes to it at once
    more: bool,
    relay: String,
}

impl TryTicket {
    /// The try got no TUNCONF: the next one after the gap. True when this stream takes a new allocation before it waits
    /// again (every [`RENEW_EVERY`]th failed try in a row).
    pub fn failed(mut self) -> bool {
        self.settled = true;
        let (failed, renew, next, grow) = with_run(|run| {
            let mut wait = run.lock();
            wait.failed = wait.failed.saturating_add(1);
            wait.failed_on.clone_from(&self.relay);
            let grow = wait.failed == GROW_AT && !wait.notice && run.had_session.load(Ordering::Acquire);
            let now = Instant::now();
            // new logins that came meanwhile go next, at once
            let next = if wait.first_tries > 0 && wait.newest_waiting > 0 { Duration::ZERO } else { gap(wait.since, now) };
            wait.next_try = Some(now + next);
            let failed = wait.failed;
            drop(wait);
            run.changed.notify_waiters();
            (failed, self.more || failed.is_multiple_of(RENEW_EVERY), next, grow)
        });
        if grow {
            // card p3-relay-later: a run at rest is on one relay; the logins it holds for its other streams may name a good one
            crate::stream_demand::grow();
        }
        // «Логи» keeps 500 records: the first tries and then every tenth
        if failed <= 3 || failed.is_multiple_of(10) {
            crate::log_error!(
                "[СЕРВЕР] Сервер пока не отвечает (попытка {failed}), следующая через {} с{}",
                next.as_secs(),
                if renew { "; поток берёт новую аллокацию" } else { "" }
            );
        }
        renew
    }
}

impl Drop for TryTicket {
    fn drop(&mut self) {
        if self.settled {
            return;
        }
        with_run(|run| {
            let mut wait = run.lock();
            if *run.waiting.borrow() && wait.next_try.is_none() {
                wait.next_try = Some(Instant::now());
            }
            drop(wait);
            run.changed.notify_waiters();
        });
    }
}

enum Claim {
    Back,
    /// the try; whether these logins have a relay not tried yet
    Mine(bool),
    Change(u32),
    /// the next try's time; none while another stream tries
    Later(Option<Instant>),
}

fn claim(now: Instant, login: u32, relay: &str) -> Claim {
    with_run(|run| {
        if !*run.waiting.borrow() {
            return Claim::Back;
        }
        let mut wait = run.lock();
        match wait.next_try {
            Some(at) if at <= now => {
                let first = wait.first_tries > 0 && wait.newest_waiting > 0;
                if first && login != wait.newest {
                    // a stream with the new logins is about to take it
                    return Claim::Later(None);
                }
                if !first && !relay.is_empty() && wait.failed_on == relay && now < at + SAME_RELAY_LATER {
                    return Claim::Later(Some(at + SAME_RELAY_LATER));
                }
                if !first && wait.next_change.is_some_and(|at| at <= now) {
                    let made = run.changes.fetch_add(1, Ordering::AcqRel) + 1;
                    wait.changes += 1;
                    let gap = if run.had_session.load(Ordering::Acquire) {
                        LATER_CHANGE_GAPS[(wait.changes as usize - 1).min(LATER_CHANGE_GAPS.len() - 1)]
                    } else {
                        change_gap(made)
                    };
                    wait.next_change = Some(now + gap);
                    wait.next_try = Some(now + HEAD_START);
                    return Claim::Change(made);
                }
                wait.next_try = None;
                if first {
                    wait.first_tries -= 1;
                }
                Claim::Mine(first && wait.first_tries > 0)
            }
            // later, or none while another stream tries
            at => Claim::Later(at),
        }
    })
}

/// The tunnel was not wanted (or the run paused) and now is: the next try at once.
fn try_now() {
    with_run(|run| {
        let mut wait = run.lock();
        let now = Instant::now();
        if wait.next_try.is_some_and(|at| at > now) {
            wait.next_try = Some(now);
        }
    });
}

/// A stream with the wait's newest logins, waiting for its turn: while one does, the logins' first tries are its.
struct NewestWaits(bool);

impl NewestWaits {
    /// `relays`: how many relays the logins name. The first stream to come with them brings one try for each.
    fn new(login: u32, relays: u32) -> Self {
        let newest = with_run(|run| {
            if login == 0 || !*run.waiting.borrow() {
                return false;
            }
            let mut wait = run.lock();
            if wait.next_change.is_none() {
                // a wait that takes no new logins keeps its order of tries
                return false;
            }
            if login > wait.newest {
                wait.newest = login;
                wait.first_tries = relays;
            }
            if login != wait.newest || wait.first_tries == 0 {
                return false;
            }
            wait.newest_waiting += 1;
            let now = Instant::now();
            if wait.next_try.is_some_and(|at| at > now) {
                wait.next_try = Some(now);
            }
            drop(wait);
            run.changed.notify_waiters();
            true
        });
        Self(newest)
    }
}

impl Drop for NewestWaits {
    fn drop(&mut self) {
        if self.0 {
            with_run(|run| {
                let mut wait = run.lock();
                wait.newest_waiting = wait.newest_waiting.saturating_sub(1);
                drop(wait);
                run.changed.notify_waiters();
            });
        }
    }
}

/// A waiting stream's next step: back when another stream heard the server, its try when the run's one try is due and
/// free, nothing while the tunnel is not wanted or the run is paused (then a try at once when it is). `login`: the number
/// of the change that brought its logins (0: none did); `relays`: how many relays they name; `relay`: the stream's own.
pub async fn turn(demand: &DemandGate, cancel: &CancellationToken, login: u32, relays: u32, relay: &str) -> Turn {
    let mut waiting = subscribe();
    let changed = with_run(|run| run.changed.clone());
    let _newest = NewestWaits::new(login, relays);
    loop {
        if !*waiting.borrow_and_update() {
            return Turn::Back;
        }
        // each wait returns at once when its word changed meanwhile, so neither can stall the stream nor spin
        if let Some(gate) = with_run(|run| run.paused.get().cloned()).filter(|gate| gate.is_paused()) {
            tokio::select! {
                _ = cancel.cancelled() => return Turn::Stop,
                _ = waiting.changed() => {}
                _ = gate.wait_until_resumed(cancel) => {}
            }
            try_now();
            continue;
        }
        if !demand.is_wanted() {
            tokio::select! {
                _ = cancel.cancelled() => return Turn::Stop,
                _ = waiting.changed() => {}
                _ = demand.wait(cancel) => {}
            }
            try_now();
            continue;
        }
        let notified = changed.notified();
        tokio::pin!(notified);
        notified.as_mut().enable();
        match claim(Instant::now(), login, relay) {
            Claim::Back => return Turn::Back,
            Claim::Mine(more) => return Turn::Try(TryTicket { settled: false, more, relay: relay.to_owned() }),
            Claim::Change(number) => return Turn::Change(number),
            Claim::Later(at) => {
                tokio::select! {
                    _ = cancel.cancelled() => return Turn::Stop,
                    _ = waiting.changed() => {}
                    _ = &mut notified => {}
                    _ = tokio::time::sleep_until(at.unwrap_or_else(Instant::now)), if at.is_some() => {}
                    // the wish may go while it waits
                    _ = demand.changed() => {}
                }
            }
        }
    }
}

/// What the watcher saw of each stream's count of packets heard.
#[derive(Default)]
struct Seen {
    counts: Vec<(usize, u64, u64)>,
}

fn counts(streams: &[WorkerEntry]) -> impl Iterator<Item = (usize, u64, u64)> + '_ {
    streams
        .iter()
        .map(|stream| (stream.channels.id, stream.channels.incarnation_id, stream.channels.heard.load(Ordering::Relaxed)))
}

impl Seen {
    fn of(streams: &[WorkerEntry]) -> Self {
        Self::of_counts(counts(streams))
    }

    fn of_counts(counts: impl Iterator<Item = (usize, u64, u64)>) -> Self {
        Self { counts: counts.collect() }
    }

    /// Whether any stream heard the server since: its count moved, or it is a session made since (a stream that finished
    /// a handshake heard it).
    fn moved(&self, streams: &[WorkerEntry]) -> bool {
        self.moved_counts(counts(streams))
    }

    fn moved_counts(&self, mut counts: impl Iterator<Item = (usize, u64, u64)>) -> bool {
        counts.any(|now| !self.counts.contains(&now))
    }
}

/// A roll call's end.
#[derive(Debug, PartialEq, Eq)]
pub(crate) enum Verdict {
    Alive,
    Gone,
    /// no stream heard, and no relay answered either
    NoRelay,
    /// the same, while a relay answered a new connection before the last questions went
    DeadWay,
    /// the tunnel stopped being wanted, the run paused, the server's word changed or no stream is left: no verdict
    Dropped,
}

/// A session and its count of packets heard, as [`Seen`] keeps them: stream, incarnation, count.
type Heard = (usize, u64, u64);

/// Card p3-silent-path: the new allocations a dead way costs. **One stream first** — the others, silent as they are, stay
/// until it has its new session, so a way that let one datagram through and closed again costs one stream, not the run. A
/// stream that is the only one left is not renewed: with no stream for 4 s the app restarts the core, with new logins.
/// **The quota:** VK holds [`LOGIN_PLACES`] allocations a login on a relay, and one that a dead way left unreleased keeps its
/// place for [`PLACE_KEPT`]. The first dead way in that time is always renewed, as the TURN layer would do it minutes later
/// (a login whose places are all taken is then refused, as there: replaced by a new one, or tried again while it is the
/// account's own); one more only while the streams, what they
/// leave and what was left before have room in one login.
#[derive(Default)]
struct Renewals {
    /// what each dead way left behind: when, and how many of one login's places
    left: Vec<(Instant, usize)>,
    /// the stream that went first (its old session), and every stream as it was at the verdict
    first: Option<(usize, u64, Vec<Heard>)>,
}

const LOGIN_PLACES: usize = crate::worker::WORKERS_PER_CREDENTIAL;
const PLACE_KEPT: Duration = Duration::from_secs(600);

impl Renewals {
    fn allowed(&mut self, now: Instant, streams: usize) -> bool {
        self.left.retain(|(at, _)| now.saturating_duration_since(*at) < PLACE_KEPT);
        if self.left.is_empty() {
            // a first stream that never came back holds up no later dead way
            self.first = None;
        }
        let left: usize = self.left.iter().map(|(_, places)| places).sum();
        let places = streams.min(LOGIN_PLACES);
        streams > 1 && self.first.is_none() && (left == 0 || left + 2 * places <= LOGIN_PLACES)
    }

    /// The way is dead: the session that ends first.
    fn begin(&mut self, now: Instant, streams: Vec<Heard>) -> Option<u64> {
        if streams.len() < 2 {
            return None; // the others ended while the roll call ran
        }
        let (id, incarnation, _) = *streams.iter().min()?;
        self.left.push((now, streams.len().min(LOGIN_PLACES)));
        self.first = Some((id, incarnation, streams));
        Some(incarnation)
    }

    /// The first stream has its new session: the sessions still as silent as they were, to end now.
    fn follow(&mut self, streams: &[Heard]) -> Vec<u64> {
        let Some((id, old, silent)) = &self.first else { return Vec::new() };
        if !streams.iter().any(|(stream, incarnation, _)| stream == id && incarnation != old) {
            return Vec::new();
        }
        let rest = streams.iter().filter(|stream| silent.contains(stream)).map(|(_, incarnation, _)| *incarnation).collect();
        self.first = None;
        rest
    }
}

fn renew(sessions: Vec<Ending>) {
    with_run(|run| run.renew.send_replace(sessions));
}

/// A stream's relay: its host, by which the watcher tells relays apart, and its name in «Логи».
#[derive(Debug, Default, PartialEq, Eq)]
pub struct RelayName {
    pub host: String,
    pub mark: String,
}

/// Card p3-relay-later: a relay is asked in at least this many rounds, one a tick, and with at least this many questions: a few
/// streams' lost packets are no bad relay.
const ROUNDS: u32 = 3;
const QUESTIONS: usize = 9;
/// The first round goes on this many streams at most: most relays that are only quiet answer it.
const FIRST_ROUND: usize = 3;
/// The last round's answer is waited this long.
const LAST_ANSWER: Duration = Duration::from_millis(1_900);
/// A relay that went this long without a verdict is judged as if it never had one.
const VERDICT_FORGOTTEN: Duration = Duration::from_secs(600);

struct Relay {
    name: Arc<RelayName>,
    streams: Vec<Heard>,
    /// when one of its streams last heard the server, and whether the phone sent data since
    heard: Instant,
    data: bool,
    /// the questions since: rounds, questions, the last round's time
    asked: Option<(u32, usize, Instant)>,
    /// the verdicts so far, the last one's time
    bad: u32,
    bad_at: Option<Instant>,
}

impl Relay {
    fn may_be_judged(&self, now: Instant) -> bool {
        self.bad_at.is_none_or(|at| now.saturating_duration_since(at) >= group_gap(self.bad))
    }
}

/// Card p3-relay-later: each relay the run's streams go through, and when it last passed something of the server's.
#[derive(Default)]
struct Relays(Vec<Relay>);

/// What a tick of [`Relays`] asks of the watcher.
#[derive(Debug, Default, PartialEq, Eq)]
struct Look {
    /// the sessions to ask the server on
    ask: Vec<u64>,
    bad: Vec<Bad>,
}

#[derive(Debug, PartialEq, Eq)]
struct Bad {
    mark: String,
    silent: Duration,
    streams: Vec<Heard>,
}

impl Relays {
    /// Nothing is expected of the server now: every relay's silence starts anew.
    fn rest(&mut self, now: Instant) {
        for relay in &mut self.0 {
            relay.heard = now;
            relay.data = false;
            relay.asked = None;
        }
    }

    fn look(&mut self, now: Instant, streams: &[(Arc<RelayName>, Heard)], data: bool) -> Look {
        for (name, _) in streams {
            if !self.0.iter().any(|relay| relay.name.host == name.host) {
                let (name, streams) = (name.clone(), Vec::new());
                self.0.push(Relay { name, streams, heard: now, data: false, asked: None, bad: 0, bad_at: None });
            }
        }
        for relay in &mut self.0 {
            let current: Vec<Heard> =
                streams.iter().filter(|(name, _)| name.host == relay.name.host).map(|(_, heard)| *heard).collect();
            // as `Seen`: a count that moved, or a session made since
            if current.iter().any(|stream| !relay.streams.contains(stream)) {
                relay.heard = now;
                relay.data = false;
                relay.asked = None;
            } else {
                relay.data |= data;
            }
            relay.streams = current;
            if relay.bad_at.is_some_and(|at| now.saturating_duration_since(at) >= group_gap(relay.bad) + VERDICT_FORGOTTEN) {
                relay.bad = 0;
                relay.bad_at = None;
            }
        }
        self.0.retain(|relay| !relay.streams.is_empty() || relay.bad_at.is_some());
        let mut look = Look::default();
        for index in 0..self.0.len() {
            // the relay that heard the server last, of the others: asked beside this one, to be heard after its questions
            let other = self
                .0
                .iter()
                .enumerate()
                .filter(|(at, relay)| *at != index && !relay.streams.is_empty())
                .max_by_key(|(_, relay)| relay.heard)
                .and_then(|(_, relay)| Some((relay.heard, relay.streams.iter().min()?.1)));
            let relay = &mut self.0[index];
            let Some((other_heard, beside)) = other.filter(|_| !relay.streams.is_empty()) else {
                relay.asked = None;
                continue;
            };
            let (rounds, questions) = match relay.asked {
                None => {
                    if now.saturating_duration_since(relay.heard) < QUIET
                        || !relay.data
                        || now.saturating_duration_since(other_heard) >= QUIET
                        || !relay.may_be_judged(now)
                    {
                        continue;
                    }
                    (0, 0)
                }
                Some((rounds, questions, last)) if rounds >= ROUNDS && questions >= QUESTIONS => {
                    if now.saturating_duration_since(last) < LAST_ANSWER {
                        continue;
                    }
                    relay.asked = None;
                    if other_heard > last {
                        relay.bad += 1;
                        relay.bad_at = Some(now);
                        let silent = now.saturating_duration_since(relay.heard);
                        look.bad.push(Bad { mark: relay.name.mark.clone(), silent, streams: relay.streams.clone() });
                    }
                    continue;
                }
                Some((rounds, questions, _)) => (rounds, questions),
            };
            let most = if rounds == 0 { FIRST_ROUND } else { usize::MAX };
            let asked = look.ask.len();
            look.ask.extend(relay.streams.iter().take(most).map(|(_, incarnation, _)| *incarnation));
            relay.asked = Some((rounds + 1, questions + look.ask.len() - asked, now));
            if !look.ask.contains(&beside) {
                look.ask.push(beside);
            }
        }
        look
    }
}

/// Card p3-relay-later: after a wait, the time the run's streams have for their sessions before the server is told to drop those
/// of the rest ([`crate::stream_demand::leave_out_all_but`]).
#[derive(Default)]
struct AfterWait {
    waited: bool,
    since: Option<Instant>,
}

impl AfterWait {
    fn waits(&mut self) {
        *self = Self { waited: true, since: None };
    }

    /// Asked once a tick of a run that does not wait; `up`: whether it has a stream. True once a wait.
    fn is_over(&mut self, now: Instant, up: bool) -> bool {
        let over = self.waited && up && now.saturating_duration_since(*self.since.get_or_insert(now)) >= BACK_WITHIN;
        if over {
            *self = Self::default();
        }
        over
    }
}

/// Stream numbers as «Логи» says them: «поток 3 переподключается», «потоки 1–3, 7 переподключаются».
fn streams_reconnect(streams: &[Heard]) -> String {
    let mut ids: Vec<usize> = streams.iter().map(|(id, _, _)| *id).collect();
    ids.sort_unstable();
    if let [id] = ids[..] {
        return format!("поток {id} переподключается");
    }
    let mut runs: Vec<(usize, usize)> = Vec::new();
    for id in ids {
        match runs.last_mut() {
            Some((_, last)) if *last + 1 == id => *last = id,
            _ => runs.push((id, id)),
        }
    }
    let said: Vec<String> =
        runs.iter().map(|(first, last)| if first == last { first.to_string() } else { format!("{first}–{last}") }).collect();
    format!("потоки {} переподключаются", said.join(", "))
}

/// Card p3-server-gone: the run's watcher. Parks on its words while it has nothing to watch — the server takes no call
/// packets, the tunnel is not wanted, the run waits — so a phone at rest pays no timer.
pub async fn watch(dispatcher: Arc<Dispatcher>, stats: Arc<Stats>, paused: Arc<PauseGate>, cancel: CancellationToken) {
    with_run(|run| {
        let _ = run.paused.set(paused.clone());
    });
    let demand = dispatcher.demand.clone();
    let mut words = crate::call_traffic::words();
    let mut waiting = subscribe();
    let mut seen = Seen::default();
    let mut up = 0i64;
    // since when an answer has been expected and none came; whether data went since the run last heard
    let mut expected: Option<Instant> = None;
    let mut data_unanswered = false;
    let mut renewals = Renewals::default();
    let mut relays = Relays::default();
    let mut after_wait = AfterWait::default();
    loop {
        let server = *words.server.borrow_and_update();
        let wanted = demand.is_wanted();
        let is_waiting = *waiting.borrow_and_update();
        if is_waiting {
            // every stream ends its session for the wait, which renews by its own rule
            renewals.first = None;
            after_wait.waits();
        }
        if !server || !wanted || is_waiting {
            expected = None;
            data_unanswered = false;
            tokio::select! {
                _ = cancel.cancelled() => return,
                _ = words.server.changed(), if !server => {}
                // `wanted`, not `changed`: a wish between the look above and this select is seen (review A's F7); and not
                // `wait`, which counts a parked stream and says so in «Логи» (the verify's V1)
                _ = demand.wanted(), if !wanted => {}
                _ = waiting.changed(), if is_waiting => {}
            }
            seen = Seen::of(&dispatcher.streams());
            up = stats.total_bytes_up.load(Ordering::Relaxed);
            relays.rest(Instant::now());
            continue;
        }
        tokio::select! {
            _ = cancel.cancelled() => return,
            _ = tokio::time::sleep(TICK) => {}
            // the wish going, the server's word and the wait are looked at once
            _ = demand.changed() => continue,
            _ = words.server.changed() => continue,
            _ = waiting.changed() => continue,
        }
        let streams = dispatcher.streams();
        // the sessions this tick ends, said in one word: a second word would take the first's place
        let mut ending: Vec<Ending> = Vec::new();
        if renewals.first.is_some() {
            let rest = renewals.follow(&counts(&streams).collect::<Vec<_>>());
            ending.extend(rest.into_iter().map(|incarnation| Ending { incarnation, silent_relay: false }));
        }
        let now_up = stats.total_bytes_up.load(Ordering::Relaxed);
        let up_moved = std::mem::replace(&mut up, now_up) != now_up;
        crate::stream_demand::say_again();
        if after_wait.is_over(Instant::now(), !streams.is_empty()) {
            crate::stream_demand::leave_out_all_but(&streams.iter().map(|stream| stream.channels.id).collect::<Vec<_>>());
        }
        if paused.is_paused() {
            relays.rest(Instant::now());
        } else {
            let names = streams.iter().map(|stream| stream.channels.relay.clone());
            let look = relays.look(Instant::now(), &names.zip(counts(&streams)).collect::<Vec<_>>(), up_moved);
            for bad in &look.bad {
                crate::log_error!(
                    "[СЕРВЕР] Узел {}: сервер не слышен {} с, через другие узлы слышен — {}",
                    bad.mark,
                    bad.silent.as_secs(),
                    streams_reconnect(&bad.streams)
                );
                crate::stream_demand::leave_out(&bad.streams.iter().map(|(id, _, _)| *id).collect::<Vec<_>>());
                ending.extend(bad.streams.iter().map(|(_, incarnation, _)| Ending { incarnation: *incarnation, silent_relay: true }));
            }
            for stream in streams.iter().filter(|stream| look.ask.contains(&stream.channels.incarnation_id)) {
                dispatcher.probe(stream).await;
            }
        }
        if !ending.is_empty() {
            renew(ending);
        }
        let moved = seen.moved(&streams);
        seen = Seen::of(&streams);
        if moved || streams.is_empty() || paused.is_paused() {
            expected = None;
            data_unanswered = false;
            continue;
        }
        data_unanswered |= up_moved;
        let rest = *words.rest.borrow_and_update()
            && streams.iter().any(|stream| stream.channels.id <= crate::call_traffic::SILENT_AUDIO_STREAMS);
        if !rest && !data_unanswered {
            expected = None;
            continue;
        }
        let now = Instant::now();
        let since = *expected.get_or_insert(now);
        if now.saturating_duration_since(since) < QUIET {
            continue;
        }
        expected = None;
        data_unanswered = false;
        crate::log_error!("[СЕРВЕР] Ответа сервера нет {} с — проверка потоков", QUIET.as_secs());
        #[cfg(test)]
        with_run(|run| run.roll_calls.fetch_add(1, Ordering::Relaxed));
        let may_renew = renewals.allowed(now, streams.len());
        match roll_call(&dispatcher, &paused, &mut words, may_renew, &cancel).await {
            Verdict::Gone => gone(Cause::Silent, ""),
            Verdict::Alive => crate::log_error!("[СЕРВЕР] Сервер ответил на проверку"),
            Verdict::NoRelay => crate::log_error!("[СЕРВЕР] Не отвечают ни сервер, ни VK — проверка сети"),
            Verdict::DeadWay => {
                if let Some(first) = renewals.begin(Instant::now(), counts(&dispatcher.streams()).collect()) {
                    crate::log_error!("[СЕРВЕР] Прежние подключения к VK молчат, новое проходит: потоки переподключаются");
                    renew(vec![Ending { incarnation: first, silent_relay: false }]);
                }
            }
            Verdict::Dropped => {}
        }
        seen = Seen::of(&dispatcher.streams());
        up = stats.total_bytes_up.load(Ordering::Relaxed);
    }
}

/// Every stream asks the server three times in 3 s; at 3 s, unanswered, every relay is asked to renew the server's
/// permission (the request libwebrtc repeats every 240 s); the verdict at 4.5 s. With `may_renew`, at the second question
/// still unheard, a relay is asked on a new connection: answered before the last questions go, it says of their silence
/// that the way is dead, not the network.
pub(crate) async fn roll_call(
    dispatcher: &Dispatcher,
    paused: &PauseGate,
    words: &mut crate::call_traffic::Words,
    may_renew: bool,
    cancel: &CancellationToken,
) -> Verdict {
    let started = Instant::now();
    let base = Seen::of(&dispatcher.streams());
    let mut asked = Vec::new();
    let mut anew: Option<tokio::task::JoinHandle<bool>> = None;
    let mut passes = false;
    for (index, at) in PROBES.iter().enumerate() {
        tokio::select! {
            _ = cancel.cancelled() => return Verdict::Dropped,
            _ = tokio::time::sleep_until(started + *at) => {}
        }
        let streams = dispatcher.streams();
        if !dispatcher.demand.is_wanted() || paused.is_paused() || !*words.server.borrow() || streams.is_empty() {
            return Verdict::Dropped;
        }
        if base.moved(&streams) {
            return Verdict::Alive;
        }
        if index == 1 && may_renew && let Some(stream) = streams.iter().min_by_key(|stream| stream.channels.id) {
            let allocation = stream.channels.allocation.clone();
            anew = Some(tokio::spawn(async move { allocation.relay_answers_anew(ANEW_WAIT).await }));
        }
        if index + 1 == PROBES.len()
            && let Some(answer) = anew.take()
        {
            passes = answer.await.unwrap_or(false);
        }
        for stream in streams.iter() {
            dispatcher.probe(stream).await;
        }
        if index + 1 == PROBES.len() {
            asked = streams
                .iter()
                .filter_map(|stream| {
                    let allocation = stream.channels.allocation.clone();
                    allocation.renew_permission().map(|baseline| (allocation, baseline))
                })
                .collect();
        }
    }
    tokio::select! {
        _ = cancel.cancelled() => return Verdict::Dropped,
        _ = tokio::time::sleep_until(started + VERDICT) => {}
    }
    if base.moved(&dispatcher.streams()) {
        return Verdict::Alive;
    }
    if asked.iter().any(|(allocation, baseline)| allocation.permission_answered_since(*baseline)) {
        Verdict::Gone
    } else if passes {
        Verdict::DeadWay
    } else {
        Verdict::NoRelay
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn next_try() -> Option<Instant> {
        with_run(|run| run.lock().next_try)
    }

    /// Card p3-silent-path: a dead way costs the lowest stream first; the others follow once it has its new session, and only
    /// those that heard nothing meanwhile.
    #[test]
    fn a_dead_way_renews_one_stream_and_then_the_silent_rest() {
        let mut renewals = Renewals::default();
        let now = Instant::now();
        assert!(renewals.allowed(now, 3));
        assert_eq!(renewals.begin(now, vec![(2, 12, 5), (1, 11, 7), (3, 13, 9)]), Some(11));
        assert!(!renewals.allowed(now, 3), "a second stream went before the first was back");
        assert!(renewals.follow(&[(1, 11, 7), (2, 12, 5), (3, 13, 9)]).is_empty(), "the first is not back: its old session");
        assert!(renewals.follow(&[(2, 12, 5), (3, 13, 9)]).is_empty(), "the first is not back: no session");
        // back; stream 3 heard the server meanwhile and stays
        assert_eq!(renewals.follow(&[(2, 12, 5), (3, 13, 10), (1, 21, 0)]), [12]);
        assert!(renewals.follow(&[(2, 12, 5), (1, 21, 0)]).is_empty(), "said once");
        assert_eq!(Renewals::default().begin(now, vec![(1, 11, 7)]), None, "the only stream left was renewed");
    }

    /// Silence after silence stays within one login's 10 places, what the dead ways left counted with the streams that live:
    /// 3 quiet streams are renewed twice in ten minutes, a loading run once; then the TURN layer acts alone. A lone stream
    /// never.
    #[test]
    fn dead_ways_in_a_row_stay_within_one_logins_streams() {
        for (streams, most) in [(1usize, 0), (2, 4), (3, 2), (10, 1), (20, 1)] {
            let mut renewals = Renewals::default();
            let start = Instant::now();
            let run = || (1..=streams).map(|id| (id, id as u64, 0)).collect::<Vec<_>>();
            let mut rounds = 0;
            for second in (0..599).step_by(15) {
                let now = start + Duration::from_secs(second);
                if renewals.allowed(now, streams) {
                    renewals.begin(now, run());
                    renewals.follow(&[(1, 100, 0)]);
                    rounds += 1;
                }
            }
            assert_eq!(rounds, most, "{streams} streams");
            assert_eq!(renewals.allowed(start + PLACE_KEPT, streams), streams > 1, "{streams} streams: 10 minutes on");
        }
        // a first stream that never comes back: nothing more for 10 minutes, then again
        let mut renewals = Renewals::default();
        let start = Instant::now();
        assert_eq!(renewals.begin(start, vec![(1, 11, 7), (2, 12, 5)]), Some(11));
        assert!(!renewals.allowed(start + PLACE_KEPT - Duration::from_secs(1), 2));
        assert!(renewals.allowed(start + PLACE_KEPT, 2));
    }

    /// The wait begins once whatever said it; its first try 1 s on (2 s after the server's notice); a TUNCONF ends it.
    #[tokio::test(start_paused = true)]
    async fn a_wait_begins_once_and_ends_at_the_first_tunconf() {
        reset();
        assert!(!waiting());
        heard(Instant::now(), "");
        assert!(!waiting(), "a TUNCONF of a run that does not wait changes nothing");
        let start = Instant::now();
        gone(Cause::Notice, "");
        assert!(waiting());
        assert_eq!(next_try(), Some(start + FIRST_TRY_AFTER_NOTICE));
        tokio::time::advance(Duration::from_millis(500)).await;
        gone(Cause::Silent, "");
        assert_eq!(next_try(), Some(start + FIRST_TRY_AFTER_NOTICE), "a second word begins no second wait");
        heard(Instant::now(), "");
        assert!(!waiting());
        assert_eq!(next_try(), None);
        let again = Instant::now();
        gone(Cause::StartSilent, "");
        assert_eq!(next_try(), Some(again + FIRST_TRY));
        heard(Instant::now(), "");
    }

    /// One try at a time; a failed one sets the next 4 s on (and a little), 30 s once the wait is 2 minutes old; every
    /// third failed try in a row renews the trying stream's allocation; a try dropped unsettled frees the turn at once.
    #[tokio::test(start_paused = true)]
    async fn the_runs_one_try_and_its_schedule() {
        reset();
        gone(Cause::Silent, "");
        assert!(matches!(claim(Instant::now(), 0, ""), Claim::Later(Some(_))), "not due yet");
        tokio::time::advance(FIRST_TRY).await;
        assert!(matches!(claim(Instant::now(), 0, ""), Claim::Mine(_)));
        assert!(matches!(claim(Instant::now(), 0, ""), Claim::Later(None)), "the other streams wait while one tries");
        let mut renewals = Vec::new();
        for _ in 0..6 {
            let ticket = TryTicket { settled: false, more: false, relay: String::new() };
            let failed_at = Instant::now();
            renewals.push(ticket.failed());
            let next = next_try().unwrap() - failed_at;
            assert!(next >= TRY_GAP && next < TRY_GAP + Duration::from_millis(500), "{next:?}");
            tokio::time::advance(next).await;
            assert!(matches!(claim(Instant::now(), 0, ""), Claim::Mine(_)));
        }
        assert_eq!(renewals, [false, false, true, false, false, true]);
        tokio::time::advance(QUICK).await;
        let failed_at = Instant::now();
        assert!(!TryTicket { settled: false, more: false, relay: String::new() }.failed());
        let next = next_try().unwrap() - failed_at;
        assert!(next >= TRY_GAP_LATER && next < TRY_GAP_LATER + Duration::from_millis(500), "{next:?}");
        tokio::time::advance(next).await;
        assert!(matches!(claim(Instant::now(), 0, ""), Claim::Mine(_)));
        drop(TryTicket { settled: false, more: false, relay: String::new() });
        assert!(matches!(claim(Instant::now(), 0, ""), Claim::Mine(_)), "a dropped try frees the turn at once");
        heard(Instant::now(), "");
        assert!(matches!(claim(Instant::now(), 0, ""), Claim::Back));
    }

    /// A waiting stream's turn: none while the tunnel is not wanted, even past the try's time; the try at once when it is
    /// wanted again before that time; back when another stream heard the server; stopped by the run's end.
    #[tokio::test(start_paused = true)]
    async fn a_turn_waits_for_the_wish_and_ends_back_or_stopped() {
        reset();
        let demand = DemandGate::new();
        let cancel = CancellationToken::new();
        gone(Cause::Silent, "");
        with_run(|run| run.lock().next_try = None);
        assert!(!TryTicket { settled: false, more: false, relay: String::new() }.failed());
        // the next try is 4 s off; the phone sleeps (nothing wants the tunnel): no try for a minute, its time long past
        demand.slept(Duration::from_secs(600));
        assert!(!demand.is_wanted());
        let waiter = turn(&demand, &cancel, 0, 1, "");
        tokio::pin!(waiter);
        assert!(tokio::time::timeout(Duration::from_secs(60), &mut waiter).await.is_err(), "no try while unwanted");
        demand.want("трафик");
        match waiter.await {
            Turn::Try(ticket) => assert!(!ticket.failed()),
            _ => panic!("the try when wanted again"),
        }
        // failed again: the next 4 s off; the phone sleeps again and is wanted 1 s on — the try then, not 3 s later
        demand.slept(Duration::from_secs(600));
        let waiter = turn(&demand, &cancel, 0, 1, "");
        tokio::pin!(waiter);
        assert!(tokio::time::timeout(Duration::from_secs(1), &mut waiter).await.is_err(), "no try while unwanted");
        demand.want("трафик");
        let started = Instant::now();
        match waiter.await {
            Turn::Try(ticket) => drop(ticket),
            _ => panic!("the try at once when wanted again"),
        }
        assert_eq!(started.elapsed(), Duration::ZERO, "at once, not at the schedule's time");
        // another stream got its TUNCONF: this one's turn is back
        heard(Instant::now(), "");
        assert!(matches!(turn(&demand, &cancel, 0, 1, "").await, Turn::Back));
        gone(Cause::Silent, "");
        cancel.cancel();
        assert!(matches!(turn(&demand, &cancel, 0, 1, "").await, Turn::Stop));
        heard(Instant::now(), "");
    }

    /// After the server's notice, an answer to a handshake begun before it (a stopping server's last) ends no wait; one begun
    /// since does — and after a roll call any answer does: the server is alive (review A's F3).
    #[tokio::test(start_paused = true)]
    async fn an_answer_older_than_the_notice_ends_no_wait() {
        reset();
        let before = Instant::now();
        tokio::time::advance(Duration::from_millis(300)).await;
        gone(Cause::Notice, "");
        heard(before, "");
        assert!(waiting(), "a stopping server's answer to a session begun before its notice ended the wait");
        tokio::time::advance(FIRST_TRY_AFTER_NOTICE).await;
        heard(Instant::now(), "");
        assert!(!waiting());
        let before = Instant::now();
        tokio::time::advance(Duration::from_millis(300)).await;
        gone(Cause::Silent, "");
        heard(before, "");
        assert!(!waiting(), "after a roll call a handshake answered at all is the server alive");
    }

    /// A paused run tries nothing, even past the try's time; resumed before the time of its next, the try at once (review
    /// A's F6).
    #[tokio::test(start_paused = true)]
    async fn a_paused_run_tries_nothing_and_at_once_when_resumed() {
        reset();
        let demand = DemandGate::new();
        let cancel = CancellationToken::new();
        let gate = Arc::new(PauseGate::new());
        with_run(|run| {
            let _ = run.paused.set(gate.clone());
        });
        gone(Cause::Silent, "");
        gate.set_paused(true);
        let waiter = turn(&demand, &cancel, 0, 1, "");
        tokio::pin!(waiter);
        assert!(tokio::time::timeout(Duration::from_secs(60), &mut waiter).await.is_err(), "no try while paused");
        gate.set_paused(false);
        match waiter.await {
            Turn::Try(ticket) => assert!(!ticket.failed()),
            _ => panic!("the try when resumed"),
        }
        // failed: the next 4 s off; paused again and resumed 1 s on — the try then, not 3 s later
        gate.set_paused(true);
        let waiter = turn(&demand, &cancel, 0, 1, "");
        tokio::pin!(waiter);
        assert!(tokio::time::timeout(Duration::from_secs(1), &mut waiter).await.is_err(), "no try while paused");
        gate.set_paused(false);
        let started = Instant::now();
        match waiter.await {
            Turn::Try(ticket) => drop(ticket),
            _ => panic!("the try at once when resumed"),
        }
        assert_eq!(started.elapsed(), Duration::ZERO, "at once, not at the schedule's time");
        heard(Instant::now(), "");
    }

    /// The watcher's eye: a stream heard the server when its count moved or it is a session made since; one gone, or
    /// unchanged, is no news.
    #[test]
    fn a_stream_heard_the_server_when_its_count_moved_or_it_is_new() {
        let seen = Seen::of_counts([(1, 10, 5), (2, 11, 0)].into_iter());
        assert!(!seen.moved_counts([(1, 10, 5), (2, 11, 0)].into_iter()));
        assert!(!seen.moved_counts([(1, 10, 5)].into_iter()), "a stream that ended heard nothing");
        assert!(seen.moved_counts([(1, 10, 6), (2, 11, 0)].into_iter()));
        assert!(seen.moved_counts([(1, 10, 5), (2, 12, 0)].into_iter()), "a session made since");
        assert!(seen.moved_counts([(1, 10, 5), (2, 11, 0), (3, 13, 0)].into_iter()));
    }

    /// One waiting stream of a start whose server says nothing for `total`, each try 4 s of silence: when it took new logins,
    /// and how many tries it made. `arrives`: whether new logins come.
    async fn silent_start(total: Duration, relays: u32, arrives: bool) -> (Vec<u64>, u32) {
        let (demand, cancel) = (DemandGate::new(), CancellationToken::new());
        let began = Instant::now();
        let (mut changes_at, mut tries, mut login) = (Vec::new(), 0, 0);
        gone(Cause::StartSilent, "");
        while let Ok(step) = tokio::time::timeout_at(began + total, turn(&demand, &cancel, login, relays, "")).await {
            match step {
                Turn::Try(ticket) => {
                    tries += 1;
                    tokio::time::sleep(Duration::from_secs(4)).await;
                    ticket.failed();
                }
                Turn::Change(number) => {
                    changes_at.push(began.elapsed().as_secs());
                    if arrives {
                        login = number;
                    }
                }
                Turn::Back | Turn::Stop => panic!("nobody answered"),
            }
        }
        (changes_at, tries)
    }

    /// Card p3-silent-start: what a server that is down costs — 5 changes of logins in its first ten minutes, 10 at most in its
    /// first hour, the first about 9 s into the wait; the tries go on between them.
    #[tokio::test(start_paused = true)]
    async fn a_silent_start_takes_new_logins_on_growing_gaps() {
        for arrives in [true, false] {
            reset();
            set_has_others(true);
            let (at, tries) = silent_start(Duration::from_secs(3_600), 2, arrives).await;
            assert!((9..=15).contains(&at[0]), "the first at {} s", at[0]);
            assert_eq!(at.iter().filter(|at| **at < 600).count(), 5, "{at:?}");
            assert!((9..=10).contains(&at.len()), "{at:?}");
            assert!(tries > 100, "{tries} tries in an hour");
            // each gap is its own or longer: a try running at its time is waited for
            for (pair, gap) in at.windows(2).zip([30, 60, 120, 300, 600, 600, 600, 600, 600]) {
                assert!(pair[1] - pair[0] >= gap, "{at:?}");
            }
        }
        reset();
    }

    /// None where the run's calls have no others, none after the server's notice, none while the tunnel is not wanted.
    #[tokio::test(start_paused = true)]
    async fn only_a_wanted_run_whose_server_did_not_say_it_stops_takes_new_logins() {
        let hour = Duration::from_secs(3_600);
        reset();
        assert!(silent_start(hour, 1, true).await.0.is_empty(), "a run with no other calls");
        for had_session in [true, false] {
            reset();
            set_has_others(true);
            if had_session {
                heard(Instant::now(), "");
            }
            gone(Cause::Notice, "");
            assert!(with_run(|run| run.lock().next_change).is_none(), "after the notice");
        }
        reset();
        set_has_others(true);
        gone(Cause::StartSilent, "");
        let (demand, cancel) = (DemandGate::new(), CancellationToken::new());
        demand.slept(Duration::from_secs(600));
        assert!(tokio::time::timeout(hour, turn(&demand, &cancel, 0, 1, "")).await.is_err(), "nobody wants the tunnel");
        assert_eq!(with_run(|run| run.changes.load(Ordering::Acquire)), 0);
        reset();
    }

    /// Card p3-relay-later: a run that had a session waits 5 minutes before it takes other logins — a restart, an update and a
    /// reboot cost none — then 5 more, then an hour: two in the first hour of a server that is down. Each wait counts anew.
    #[tokio::test(start_paused = true)]
    async fn a_run_that_had_a_session_takes_other_logins_late_and_rarely() {
        reset();
        set_has_others(true);
        heard(Instant::now(), "");
        for _ in 0..2 {
            let (at, _) = silent_start(Duration::from_secs(3_600), 2, true).await;
            assert_eq!(at.len(), 2, "{at:?}");
            // with the next try, and those come every 30 s by then
            let late = |at: u64, from: u64| (from..=from + 35).contains(&at);
            assert!(late(at[0], 300) && late(at[1], at[0] + 300), "{at:?}");
            heard(Instant::now(), "");
        }
        gone(Cause::Silent, "");
        assert_eq!(with_run(|run| run.lock().next_change), Some(Instant::now() + LATER_CHANGE_AFTER));
        reset();
    }

    /// Card p3-relay-later: after a failed try the streams of its relay leave the next one to another relay's for a moment.
    #[tokio::test(start_paused = true)]
    async fn the_next_try_goes_to_another_relay() {
        reset();
        gone(Cause::Silent, "");
        tokio::time::advance(FIRST_TRY).await;
        assert!(matches!(claim(Instant::now(), 0, "a"), Claim::Mine(_)), "no relay failed yet");
        TryTicket { settled: false, more: false, relay: "a".to_owned() }.failed();
        let at = next_try().unwrap();
        tokio::time::advance(at - Instant::now()).await;
        assert!(matches!(claim(Instant::now(), 0, "a"), Claim::Later(Some(later)) if later == at + SAME_RELAY_LATER));
        assert!(matches!(claim(Instant::now(), 0, "b"), Claim::Mine(_)));
        TryTicket { settled: false, more: false, relay: "b".to_owned() }.failed();
        // the only relay's own stream takes it a moment later
        tokio::time::advance(next_try().unwrap() + SAME_RELAY_LATER - Instant::now()).await;
        assert!(matches!(claim(Instant::now(), 0, "b"), Claim::Mine(_)));
        reset();
    }

    /// A run of streams on named relays, seen once a second.
    struct Seconds {
        relays: Relays,
        now: Instant,
        streams: Vec<(Arc<RelayName>, Heard)>,
    }

    impl Seconds {
        /// `relays`: each relay's name and its number of streams.
        fn new(relays: &[(&str, usize)]) -> Self {
            let mut streams = Vec::new();
            for (name, count) in relays {
                let name = Arc::new(RelayName { host: (*name).to_owned(), mark: name.to_uppercase() });
                for _ in 0..*count {
                    let id = streams.len() + 1;
                    streams.push((name.clone(), (id, 100 + id as u64, 0)));
                }
            }
            let mut run = Self { relays: Relays::default(), now: Instant::now(), streams };
            run.relays.look(run.now, &run.streams, false);
            run
        }

        /// A second on: one packet heard on a stream of each of `heard`.
        fn second(&mut self, heard: &[&str], data: bool) -> Look {
            self.now += Duration::from_secs(1);
            for relay in heard {
                let stream = self.streams.iter_mut().find(|(name, _)| name.host == *relay).unwrap();
                stream.1.2 += 1;
            }
            self.relays.look(self.now, &self.streams, data)
        }

        /// The seconds until a verdict, `heard` going on; how many questions went on `silent`'s streams.
        fn until_bad(&mut self, heard: &[&str], most: u32) -> Option<(u32, Bad)> {
            (1..=most).find_map(|second| self.second(heard, true).bad.pop().map(|bad| (second, bad)))
        }
    }

    /// Card p3-relay-later: a relay that passes nothing while another does is bad after about 9 s, and its streams are named. A
    /// lone stream is asked as often as ten are, so it takes longer.
    #[test]
    fn a_relay_silent_beside_another_is_bad() {
        let mut run = Seconds::new(&[("a", 10), ("b", 10)]);
        let (at, bad) = run.until_bad(&["b"], 60).expect("no verdict");
        assert_eq!((at, bad.silent, bad.mark.as_str()), (9, Duration::from_secs(9), "A"));
        assert_eq!(bad.streams.iter().map(|(id, _, _)| *id).collect::<Vec<_>>(), (1..=10).collect::<Vec<_>>());
        let mut run = Seconds::new(&[("a", 1), ("b", 2)]);
        assert_eq!(run.until_bad(&["b"], 60).expect("no verdict").0, 15);
        let mut run = Seconds::new(&[("a", 10), ("b", 10), ("c", 10)]);
        let mut said = Vec::new();
        for _ in 0..12 {
            said.extend(run.second(&["c"], true).bad.into_iter().map(|bad| bad.mark));
        }
        assert_eq!(said, ["A", "B"], "two bad relays of three");
    }

    /// The questions: first on three of the relay's streams, then on all, each round beside one of the relay that is heard.
    #[test]
    fn a_silent_relays_streams_are_asked_beside_one_that_is_heard() {
        let mut run = Seconds::new(&[("a", 10), ("b", 10)]);
        let asked: Vec<Vec<u64>> = (0..9).map(|_| run.second(&["b"], true).ask).collect();
        let all = (101..=110).chain([111]).collect::<Vec<u64>>();
        assert!(asked[..4].iter().all(Vec::is_empty), "asked within {QUIET:?}: {asked:?}");
        assert_eq!(asked[4..], [vec![101, 102, 103, 111], all.clone(), all, vec![], vec![]]);
    }

    /// No verdict where anything else may be the cause: nothing was sent, no other relay hears either, the relay is the only
    /// one, one answer came, or nothing was heard elsewhere after the last questions.
    #[test]
    fn a_relay_is_not_bad_for_any_other_silence() {
        let mut run = Seconds::new(&[("a", 10), ("b", 10)]);
        for _ in 0..60 {
            assert_eq!(run.second(&["b"], false), Look::default(), "the phone sent nothing");
        }
        let mut run = Seconds::new(&[("a", 10), ("b", 10)]);
        for _ in 0..60 {
            assert_eq!(run.second(&[], true), Look::default(), "asked while nothing is heard: the roll call does that");
        }
        let mut run = Seconds::new(&[("a", 10), ("b", 10)]);
        assert!(run.until_bad(&[], 60).is_none(), "the whole run is silent: the roll call's");
        let mut run = Seconds::new(&[("a", 10)]);
        assert!(run.until_bad(&[], 60).is_none(), "the only relay");
        // the first question's answer, every time
        let mut run = Seconds::new(&[("a", 10), ("b", 10)]);
        let mut answer = false;
        for _ in 0..300 {
            let look = run.second(if answer { &["a", "b"] } else { &["b"] }, true);
            answer = look.ask.contains(&101);
            assert!(look.bad.is_empty(), "a relay that answers was called bad");
        }
        // the other relay falls silent with it at the last questions: the network
        let mut run = Seconds::new(&[("a", 10), ("b", 10)]);
        assert!(run.until_bad(&["b"], 7).is_none());
        assert!(run.until_bad(&[], 30).is_none(), "the network went during the questions");
        // a pause in between starts the silence anew
        let mut run = Seconds::new(&[("a", 10), ("b", 10)]);
        assert!(run.until_bad(&["b"], 8).is_none());
        run.relays.rest(run.now);
        assert_eq!(run.until_bad(&["b"], 60).expect("no verdict").0, 9);
    }

    /// A relay that stays bad, or comes and goes, is judged again on growing gaps; ten quiet minutes past them start it over.
    #[test]
    fn a_relay_is_judged_again_on_growing_gaps() {
        let mut run = Seconds::new(&[("a", 10), ("b", 10)]);
        let began = run.now;
        let mut at = Vec::new();
        while run.now - began < Duration::from_secs(3_600) {
            if !run.second(&["b"], true).bad.is_empty() {
                at.push((run.now - began).as_secs());
            }
        }
        assert_eq!(at.len(), 5, "{at:?}");
        for (pair, gap) in at.windows(2).zip([30, 60, 120, 300]) {
            assert!((gap..gap + 10).contains(&(pair[1] - pair[0])), "{at:?}");
        }
        let mut run = Seconds::new(&[("a", 10), ("b", 10)]);
        run.until_bad(&["b"], 20).expect("no verdict");
        for _ in 0..31 + VERDICT_FORGOTTEN.as_secs() {
            run.second(&["a", "b"], true);
        }
        assert_eq!(run.relays.0[0].bad, 0, "a verdict is never forgotten");
    }

    /// The streams have 2 s after a wait, from the first look that finds one up; a second wait starts them anew; said once.
    #[test]
    fn the_streams_have_a_moment_to_return_after_a_wait() {
        let mut after = AfterWait::default();
        let now = Instant::now();
        assert!(!after.is_over(now, true) && !after.is_over(now + BACK_WITHIN, true), "no wait yet");
        after.waits();
        assert!(!after.is_over(now, true));
        after.waits();
        let now = now + BACK_WITHIN;
        assert!(!after.is_over(now, false) && !after.is_over(now + BACK_WITHIN, false), "none is up");
        assert!(!after.is_over(now + BACK_WITHIN, true));
        assert!(after.is_over(now + 2 * BACK_WITHIN, true));
        assert!(!after.is_over(now + 3 * BACK_WITHIN, true), "said twice");
    }

    #[test]
    fn the_streams_of_a_bad_relay_are_named() {
        let of = |ids: &[usize]| streams_reconnect(&ids.iter().map(|id| (*id, 0, 0)).collect::<Vec<_>>());
        assert_eq!(of(&[3]), "поток 3 переподключается");
        assert_eq!(of(&[12, 11, 13]), "потоки 11–13 переподключаются");
        assert_eq!(of(&[2, 4, 5, 9]), "потоки 2, 4–5, 9 переподключаются");
    }

    /// New logins are tried at once, before any other stream's and once on each of their relays; then every stream has its
    /// turn again. A stream with them that goes away holds nobody up.
    #[tokio::test(start_paused = true)]
    async fn new_logins_are_tried_first_once_a_relay() {
        reset();
        set_has_others(true);
        gone(Cause::StartSilent, "");
        tokio::time::advance(CHANGE_AFTER).await;
        assert!(matches!(claim(Instant::now(), 0, ""), Claim::Change(1)));
        assert!(matches!(claim(Instant::now(), 0, ""), Claim::Later(Some(_))), "an old stream's try runs ahead of the new logins");
        tokio::time::advance(HEAD_START).await;
        assert!(matches!(claim(Instant::now(), 0, ""), Claim::Mine(false)), "the old logins go on when the new ones are late");
        // the new logins come while another stream tries: they go at once when it fails
        let newest = NewestWaits::new(1, 2);
        assert!(matches!(claim(Instant::now(), 1, ""), Claim::Later(None)));
        TryTicket { settled: false, more: false, relay: String::new() }.failed();
        assert!(matches!(claim(Instant::now(), 0, ""), Claim::Later(None)), "an old stream went before the new logins");
        assert!(matches!(claim(Instant::now(), 1, ""), Claim::Mine(true)), "a second relay is left");
        drop(newest);
        assert!(TryTicket { settled: false, more: true, relay: String::new() }.failed(), "the stream takes a new allocation for the second relay");
        let newest = NewestWaits::new(1, 2);
        assert!(matches!(claim(Instant::now(), 1, ""), Claim::Mine(false)));
        drop(newest);
        TryTicket { settled: false, more: false, relay: String::new() }.failed();
        // both relays tried: the usual gap, anybody's turn
        assert!(matches!(claim(Instant::now(), 0, ""), Claim::Later(Some(_))));
        tokio::time::advance(TRY_GAP + Duration::from_millis(500)).await;
        assert!(matches!(claim(Instant::now(), 0, ""), Claim::Mine(false)));
        TryTicket { settled: false, more: false, relay: String::new() }.failed();
        // the next ones come and their stream ends before its try
        let newest = NewestWaits::new(2, 2);
        assert!(matches!(claim(Instant::now(), 0, ""), Claim::Later(None)), "they wait for the next try's time");
        drop(newest);
        assert!(matches!(claim(Instant::now(), 0, ""), Claim::Mine(false)), "a stream that is gone held the others up");
        reset();
    }

    #[test]
    fn a_relays_mark_is_the_same_every_time_and_tells_relays_apart() {
        assert_eq!(relay_mark("pw", "192.0.2.1"), relay_mark("pw", "192.0.2.1"));
        assert_eq!(relay_mark("pw", "192.0.2.1").len(), 2);
        let marks: std::collections::HashSet<String> = (0..20).map(|n| relay_mark("pw", &format!("192.0.2.{n}"))).collect();
        assert!(marks.len() >= 18, "{marks:?}");
        assert_ne!(relay_mark("pw", "192.0.2.1"), relay_mark("another", "192.0.2.1"));
    }
}
