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
//!   them, the others go on trying as before, and what it got is tried first, once on each of its relays. The server
//!   answered through them: the sets that are still silent take new ones too, once ([`login_is_silent`]). A run that had a
//!   session waits on its own logins.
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
/// How long the next try waits for the new logins that were asked for: a try of the old ones runs 4 s, and they would wait
/// it out. Past it the old ones go on.
const HEAD_START: Duration = Duration::from_secs(3);

/// The gap after change number `made`.
pub fn change_gap(made: u32) -> Duration {
    CHANGE_GAPS.get(made.saturating_sub(1) as usize).copied().unwrap_or(CHANGE_GAP_LATER)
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
}

struct Run {
    waiting: watch::Sender<bool>,
    wait: Mutex<Wait>,
    /// a try ended, or the wait began or ended
    changed: Arc<Notify>,
    /// the sessions (their incarnations) that end for a new allocation: the last word of the watcher's
    renew: watch::Sender<Vec<u64>>,
    /// the run's pause, given by the watcher's start (tests have none: never paused)
    paused: OnceLock<Arc<PauseGate>>,
    /// card p3-silent-start: whether the run's calls have other logins to give (main's word), whether any stream ever had a
    /// session, the changes of logins ordered so far, and the change whose logins the server answered through
    has_others: AtomicBool,
    had_session: AtomicBool,
    changes: AtomicU32,
    answered_change: AtomicU32,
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
            answered_change: AtomicU32::new(NOT_CHANGED),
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

/// `Run::answered_change` of a run that is not answered yet, or was before any change.
const NOT_CHANGED: u32 = u32::MAX;

/// Whether logins the change `login` brought (0: none did), silent just now, are to be replaced: the server answered this
/// start, once logins were changed, through others.
pub fn login_is_silent(login: u32) -> bool {
    with_run(|run| {
        let answered = run.answered_change.load(Ordering::Acquire);
        answered != NOT_CHANGED && answered != login
    })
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
            next_change: (cause == Cause::StartSilent
                && run.has_others.load(Ordering::Acquire)
                && !run.had_session.load(Ordering::Acquire))
            .then(|| now + CHANGE_AFTER),
            ..Wait::default()
        };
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
/// `login`: the number of the change that brought the stream's logins (0: none did); `relay`: its relay, as «Логи» names it.
pub fn heard(handshake_started: Instant, login: u32, relay: &str) {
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
        if first && run.changes.load(Ordering::Acquire) > 0 {
            run.answered_change.store(login, Ordering::Release);
        }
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
        run.answered_change.store(NOT_CHANGED, Ordering::Release);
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
pub async fn renewed(incarnation: u64) {
    let mut renew = with_run(|run| run.renew.subscribe());
    if renew.wait_for(|sessions| sessions.contains(&incarnation)).await.is_err() {
        std::future::pending::<()>().await;
    }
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
}

impl TryTicket {
    /// The try got no TUNCONF: the next one after the gap. True when this stream takes a new allocation before it waits
    /// again (every [`RENEW_EVERY`]th failed try in a row).
    pub fn failed(mut self) -> bool {
        self.settled = true;
        let (failed, renew, next) = with_run(|run| {
            let mut wait = run.lock();
            wait.failed = wait.failed.saturating_add(1);
            let now = Instant::now();
            // new logins that came meanwhile go next, at once
            let next = if wait.first_tries > 0 && wait.newest_waiting > 0 { Duration::ZERO } else { gap(wait.since, now) };
            wait.next_try = Some(now + next);
            let failed = wait.failed;
            drop(wait);
            run.changed.notify_waiters();
            (failed, self.more || failed.is_multiple_of(RENEW_EVERY), next)
        });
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

fn claim(now: Instant, login: u32) -> Claim {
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
                if !first && wait.next_change.is_some_and(|at| at <= now) {
                    let made = run.changes.fetch_add(1, Ordering::AcqRel) + 1;
                    wait.next_change = Some(now + change_gap(made));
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
/// of the change that brought its logins (0: none did); `relays`: how many relays they name.
pub async fn turn(demand: &DemandGate, cancel: &CancellationToken, login: u32, relays: u32) -> Turn {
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
        match claim(Instant::now(), login) {
            Claim::Back => return Turn::Back,
            Claim::Mine(more) => return Turn::Try(TryTicket { settled: false, more }),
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

fn renew(sessions: Vec<u64>) {
    with_run(|run| run.renew.send_replace(sessions));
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
    loop {
        let server = *words.server.borrow_and_update();
        let wanted = demand.is_wanted();
        let is_waiting = *waiting.borrow_and_update();
        if is_waiting {
            // every stream ends its session for the wait, which renews by its own rule
            renewals.first = None;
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
        if renewals.first.is_some() {
            let rest = renewals.follow(&counts(&streams).collect::<Vec<_>>());
            if !rest.is_empty() {
                renew(rest);
            }
        }
        let now_up = stats.total_bytes_up.load(Ordering::Relaxed);
        let up_moved = std::mem::replace(&mut up, now_up) != now_up;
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
                    renew(vec![first]);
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
        heard(Instant::now(), 0, "");
        assert!(!waiting(), "a TUNCONF of a run that does not wait changes nothing");
        let start = Instant::now();
        gone(Cause::Notice, "");
        assert!(waiting());
        assert_eq!(next_try(), Some(start + FIRST_TRY_AFTER_NOTICE));
        tokio::time::advance(Duration::from_millis(500)).await;
        gone(Cause::Silent, "");
        assert_eq!(next_try(), Some(start + FIRST_TRY_AFTER_NOTICE), "a second word begins no second wait");
        heard(Instant::now(), 0, "");
        assert!(!waiting());
        assert_eq!(next_try(), None);
        let again = Instant::now();
        gone(Cause::StartSilent, "");
        assert_eq!(next_try(), Some(again + FIRST_TRY));
        heard(Instant::now(), 0, "");
    }

    /// One try at a time; a failed one sets the next 4 s on (and a little), 30 s once the wait is 2 minutes old; every
    /// third failed try in a row renews the trying stream's allocation; a try dropped unsettled frees the turn at once.
    #[tokio::test(start_paused = true)]
    async fn the_runs_one_try_and_its_schedule() {
        reset();
        gone(Cause::Silent, "");
        assert!(matches!(claim(Instant::now(), 0), Claim::Later(Some(_))), "not due yet");
        tokio::time::advance(FIRST_TRY).await;
        assert!(matches!(claim(Instant::now(), 0), Claim::Mine(_)));
        assert!(matches!(claim(Instant::now(), 0), Claim::Later(None)), "the other streams wait while one tries");
        let mut renewals = Vec::new();
        for _ in 0..6 {
            let ticket = TryTicket { settled: false, more: false };
            let failed_at = Instant::now();
            renewals.push(ticket.failed());
            let next = next_try().unwrap() - failed_at;
            assert!(next >= TRY_GAP && next < TRY_GAP + Duration::from_millis(500), "{next:?}");
            tokio::time::advance(next).await;
            assert!(matches!(claim(Instant::now(), 0), Claim::Mine(_)));
        }
        assert_eq!(renewals, [false, false, true, false, false, true]);
        tokio::time::advance(QUICK).await;
        let failed_at = Instant::now();
        assert!(!TryTicket { settled: false, more: false }.failed());
        let next = next_try().unwrap() - failed_at;
        assert!(next >= TRY_GAP_LATER && next < TRY_GAP_LATER + Duration::from_millis(500), "{next:?}");
        tokio::time::advance(next).await;
        assert!(matches!(claim(Instant::now(), 0), Claim::Mine(_)));
        drop(TryTicket { settled: false, more: false });
        assert!(matches!(claim(Instant::now(), 0), Claim::Mine(_)), "a dropped try frees the turn at once");
        heard(Instant::now(), 0, "");
        assert!(matches!(claim(Instant::now(), 0), Claim::Back));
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
        assert!(!TryTicket { settled: false, more: false }.failed());
        // the next try is 4 s off; the phone sleeps (nothing wants the tunnel): no try for a minute, its time long past
        demand.slept(Duration::from_secs(600));
        assert!(!demand.is_wanted());
        let waiter = turn(&demand, &cancel, 0, 1);
        tokio::pin!(waiter);
        assert!(tokio::time::timeout(Duration::from_secs(60), &mut waiter).await.is_err(), "no try while unwanted");
        demand.want("трафик");
        match waiter.await {
            Turn::Try(ticket) => assert!(!ticket.failed()),
            _ => panic!("the try when wanted again"),
        }
        // failed again: the next 4 s off; the phone sleeps again and is wanted 1 s on — the try then, not 3 s later
        demand.slept(Duration::from_secs(600));
        let waiter = turn(&demand, &cancel, 0, 1);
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
        heard(Instant::now(), 0, "");
        assert!(matches!(turn(&demand, &cancel, 0, 1).await, Turn::Back));
        gone(Cause::Silent, "");
        cancel.cancel();
        assert!(matches!(turn(&demand, &cancel, 0, 1).await, Turn::Stop));
        heard(Instant::now(), 0, "");
    }

    /// After the server's notice, an answer to a handshake begun before it (a stopping server's last) ends no wait; one begun
    /// since does — and after a roll call any answer does: the server is alive (review A's F3).
    #[tokio::test(start_paused = true)]
    async fn an_answer_older_than_the_notice_ends_no_wait() {
        reset();
        let before = Instant::now();
        tokio::time::advance(Duration::from_millis(300)).await;
        gone(Cause::Notice, "");
        heard(before, 0, "");
        assert!(waiting(), "a stopping server's answer to a session begun before its notice ended the wait");
        tokio::time::advance(FIRST_TRY_AFTER_NOTICE).await;
        heard(Instant::now(), 0, "");
        assert!(!waiting());
        let before = Instant::now();
        tokio::time::advance(Duration::from_millis(300)).await;
        gone(Cause::Silent, "");
        heard(before, 0, "");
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
        let waiter = turn(&demand, &cancel, 0, 1);
        tokio::pin!(waiter);
        assert!(tokio::time::timeout(Duration::from_secs(60), &mut waiter).await.is_err(), "no try while paused");
        gate.set_paused(false);
        match waiter.await {
            Turn::Try(ticket) => assert!(!ticket.failed()),
            _ => panic!("the try when resumed"),
        }
        // failed: the next 4 s off; paused again and resumed 1 s on — the try then, not 3 s later
        gate.set_paused(true);
        let waiter = turn(&demand, &cancel, 0, 1);
        tokio::pin!(waiter);
        assert!(tokio::time::timeout(Duration::from_secs(1), &mut waiter).await.is_err(), "no try while paused");
        gate.set_paused(false);
        let started = Instant::now();
        match waiter.await {
            Turn::Try(ticket) => drop(ticket),
            _ => panic!("the try at once when resumed"),
        }
        assert_eq!(started.elapsed(), Duration::ZERO, "at once, not at the schedule's time");
        heard(Instant::now(), 0, "");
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
        while let Ok(step) = tokio::time::timeout_at(began + total, turn(&demand, &cancel, login, relays)).await {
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

    /// None where the run's calls have no others, none once a stream of the run had a session, none after a roll call or a
    /// notice, none while the tunnel is not wanted.
    #[tokio::test(start_paused = true)]
    async fn only_a_wanted_start_that_never_had_a_session_takes_new_logins() {
        let hour = Duration::from_secs(3_600);
        reset();
        assert!(silent_start(hour, 1, true).await.0.is_empty(), "a run with no other calls");
        reset();
        set_has_others(true);
        heard(Instant::now(), 0, "");
        assert!(silent_start(hour, 1, true).await.0.is_empty(), "a run that had a session");
        for cause in [Cause::Silent, Cause::Notice] {
            reset();
            set_has_others(true);
            gone(cause, "");
            assert!(with_run(|run| run.lock().next_change).is_none(), "{cause:?}");
        }
        reset();
        set_has_others(true);
        gone(Cause::StartSilent, "");
        let (demand, cancel) = (DemandGate::new(), CancellationToken::new());
        demand.slept(Duration::from_secs(600));
        assert!(tokio::time::timeout(hour, turn(&demand, &cancel, 0, 1)).await.is_err(), "nobody wants the tunnel");
        assert_eq!(with_run(|run| run.changes.load(Ordering::Acquire)), 0);
        reset();
    }

    /// New logins are tried at once, before any other stream's and once on each of their relays; then every stream has its
    /// turn again. A stream with them that goes away holds nobody up.
    #[tokio::test(start_paused = true)]
    async fn new_logins_are_tried_first_once_a_relay() {
        reset();
        set_has_others(true);
        gone(Cause::StartSilent, "");
        tokio::time::advance(CHANGE_AFTER).await;
        assert!(matches!(claim(Instant::now(), 0), Claim::Change(1)));
        assert!(matches!(claim(Instant::now(), 0), Claim::Later(Some(_))), "an old stream's try runs ahead of the new logins");
        tokio::time::advance(HEAD_START).await;
        assert!(matches!(claim(Instant::now(), 0), Claim::Mine(false)), "the old logins go on when the new ones are late");
        // the new logins come while another stream tries: they go at once when it fails
        let newest = NewestWaits::new(1, 2);
        assert!(matches!(claim(Instant::now(), 1), Claim::Later(None)));
        TryTicket { settled: false, more: false }.failed();
        assert!(matches!(claim(Instant::now(), 0), Claim::Later(None)), "an old stream went before the new logins");
        assert!(matches!(claim(Instant::now(), 1), Claim::Mine(true)), "a second relay is left");
        drop(newest);
        assert!(TryTicket { settled: false, more: true }.failed(), "the stream takes a new allocation for the second relay");
        let newest = NewestWaits::new(1, 2);
        assert!(matches!(claim(Instant::now(), 1), Claim::Mine(false)));
        drop(newest);
        TryTicket { settled: false, more: false }.failed();
        // both relays tried: the usual gap, anybody's turn
        assert!(matches!(claim(Instant::now(), 0), Claim::Later(Some(_))));
        tokio::time::advance(TRY_GAP + Duration::from_millis(500)).await;
        assert!(matches!(claim(Instant::now(), 0), Claim::Mine(false)));
        TryTicket { settled: false, more: false }.failed();
        // the next ones come and their stream ends before its try
        let newest = NewestWaits::new(2, 2);
        assert!(matches!(claim(Instant::now(), 0), Claim::Later(None)), "they wait for the next try's time");
        drop(newest);
        assert!(matches!(claim(Instant::now(), 0), Claim::Mine(false)), "a stream that is gone held the others up");
        reset();
    }

    /// The server answered through changed logins: any others that are silent are replaced, an earlier change's too.
    #[tokio::test(start_paused = true)]
    async fn logins_the_server_did_not_answer_through_are_replaced() {
        reset();
        set_has_others(true);
        assert!(!login_is_silent(0));
        gone(Cause::StartSilent, "");
        tokio::time::advance(CHANGE_AFTER).await;
        assert!(matches!(claim(Instant::now(), 0), Claim::Change(1)));
        assert!(!login_is_silent(0), "nobody answered yet");
        heard(Instant::now(), 2, "");
        assert!(login_is_silent(0) && login_is_silent(1));
        assert!(!login_is_silent(2));
        // answered through the start's own after a change: the change's are the ones to replace
        reset();
        set_has_others(true);
        gone(Cause::StartSilent, "");
        tokio::time::advance(CHANGE_AFTER).await;
        assert!(matches!(claim(Instant::now(), 0), Claim::Change(1)));
        heard(Instant::now(), 0, "");
        assert!(login_is_silent(1) && !login_is_silent(0));
        // answered through the start's own logins: nothing is replaced
        reset();
        gone(Cause::StartSilent, "");
        heard(Instant::now(), 0, "");
        assert!(!login_is_silent(0));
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
