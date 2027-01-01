//! «Динамически» (card p3-dynamic-streams; the measure's §6a and the operator's answer, 2026-12-10): a run holds
//! [`QUIET_WORKERS`] streams while the phone is quiet and grows to its own count, the top, while something loads.
//!
//! The server is told the top exactly as a fixed count is told (every stream's registration, the config stream's
//! GETWORKERS): it sizes «С сервера»'s login pushes by it, and a new stream's TUNCONF answers with its limit or that
//! count — so it is never told a quiet 3. The core keeps the demand itself, and every number the server sends (TUNCONF,
//! TUNWORKERS, the logins' cap) is a ceiling on it: the target is `min(demand, the server's number)`, written in one
//! place under one lock ([`set_target`], which `apply_workers_limit` and `ServerLogins::rescale` call). Growth never
//! waits on the server: the top's logins are held from the start, and nothing is asked at a grow or a shrink.
//!
//! The meter rides the stats task's 500-ms tick and reads its byte counters: no new counter on the packet path. A tick
//! that carries [`BUSY_BYTES`] grows the run to the top; [`HOLD`] with no such tick takes it back to the quiet count.
//! The hold counts on the boot clock, so a phone's sleep is quiet time.
//!
//! A shrink needs the server's help: a stream the run let go of keeps its route on the server for hours, and what the
//! server sends there is lost. So the run tells the server, on a stream it keeps, which streams it keeps
//! (`KEEP:<gen>:<mask>`, session.rs `keep_sender`), and the server drops the rest and answers `KEPT:<gen>`; until that
//! answer the word is sent again. The word moves ([`StreamDemand::mark`]) at a shrink, when a worker ends above the
//! streams kept (it may have left a route), when a dead link's numbers go («По ссылкам», [`links`]) and when a kept
//! stream registers while the run is quiet (the start, a wake, a server restart). A server says it can in its connect line (`keep-v1`);
//! with one that does not, the run holds its top from its first connect line on ([`server_keeps`]), as a fixed count does.
//!
//! A run without `-dynamic-workers` installs the fixed form ([`StreamDemand::fixed`]) and keeps the fixed count's path
//! unchanged: its only use is the word, after a dead link moved a group on «По ссылкам» ([`links`], card p3-dynamic-backlog)
//! and after a relay went silent ([`leave_out`], card p3-relay-later): the streams let go of keep no server route.

use crate::clock::Instant;
use std::sync::atomic::{AtomicU8, AtomicU32, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;
use tokio::sync::Notify;

/// What a quiet run holds: the product's floor (`-exact-workers` floors at 3, main.rs `run_streams`) and the fewest
/// every server agrees to (rust-server TUNWORKERS: a request under 3 is agreed as 3).
pub const QUIET_WORKERS: usize = 3;

/// The bytes, both directions together, of one stats tick (500 ms) that mean something loads: ~0.5 Mbit/s. A
/// messenger's keepalives and pushes stay under it; a page or a video's first half second goes over it.
pub const BUSY_BYTES: i64 = 32 * 1024;

/// How long a run keeps the top after the last busy tick: a video player fetches a piece every few seconds, and each
/// shrink and grow costs ~17 allocations and handshakes, so a run shrinks only after a quiet minute.
pub const HOLD: Duration = Duration::from_secs(60);

static ACTIVE: OnceLock<Arc<StreamDemand>> = OnceLock::new();

pub struct StreamDemand {
    /// «Динамически»; false: the fixed form, the word after a dead link only ([`StreamDemand::fixed`])
    dynamic: bool,
    /// what a quiet run holds: [`QUIET_WORKERS`], or the top when lower
    quiet: usize,
    top: usize,
    /// the stream numbers the run can hold: its top, or under «По ссылкам» n × the working links ([`links`]); a number
    /// above it is never kept
    cap: AtomicUsize,
    hold: Duration,
    /// the run's target (`RuntimeParams::workers`) and its scale signal
    target: Arc<AtomicUsize>,
    notify: Arc<Notify>,
    /// the demand — quiet or top: no stream at or below it ends on a lower target ([`kept`])
    demand: AtomicUsize,
    /// whether the run's server drops the streams the run does not keep: [`UNKNOWN`] until its first connect line
    keeps: AtomicU8,
    /// the run's word to the server on the streams it keeps: `word` moves when it must be said again, `acked` is the last
    /// `word` the server answered
    word: AtomicU32,
    acked: AtomicU32,
    /// card p3-relay-later: the streams of a relay that went silent, by number as in the mask: not kept until each has a new
    /// session
    left_out: Mutex<LeftOut>,
    /// the senders of that word (session.rs `keep_sender`)
    keep_notify: Notify,
    state: Mutex<State>,
}

/// Streams by number, as in the mask. One in both is kept: the server may hold its new session already. It stays left out until
/// it has that session, so one whose return fails is not kept again.
#[derive(Default)]
struct LeftOut {
    out: u128,
    /// those asking for their session now ([`Returning`])
    returning: u128,
    /// when the streams kept are said again, [`SAID_AGAIN`] after the last one left out came back
    say_at: Option<Instant>,
}

/// A stream asking for its session ([`returning`]).
pub struct Returning {
    demand: Option<Arc<StreamDemand>>,
    id: usize,
}

impl Returning {
    /// The stream has its session.
    pub fn there(self) {
        if let Some(demand) = &self.demand {
            demand.returned(self.id, true);
        }
    }
}

impl Drop for Returning {
    fn drop(&mut self) {
        if let Some(demand) = &self.demand {
            demand.returned(self.id, false);
        }
    }
}

/// Card p3-relay-later: how long after a left-out stream's return the server is told the streams kept once more.
const SAID_AGAIN: Duration = Duration::from_secs(5);

const UNKNOWN: u8 = 0;
const KEEPS: u8 = 1;
/// an older server: no shrink, the run holds its top
const HOLDS: u8 = 2;

struct State {
    /// the server's last number, capped by the logins held
    server: usize,
    /// the stats' byte total at the last tick
    bytes: i64,
    /// the last busy tick
    busy_at: Option<Instant>,
}

impl StreamDemand {
    /// `top`: the run's count; `server`: what the run may hold now (its count capped by the logins held). The target
    /// starts quiet.
    pub fn new(top: usize, server: usize, target: Arc<AtomicUsize>, notify: Arc<Notify>) -> Arc<Self> {
        let quiet = QUIET_WORKERS.min(top).max(1);
        let demand = Arc::new(Self {
            dynamic: true,
            quiet,
            top,
            cap: AtomicUsize::new(top),
            hold: HOLD,
            target,
            notify,
            demand: AtomicUsize::new(quiet),
            keeps: AtomicU8::new(UNKNOWN),
            word: AtomicU32::new(0),
            acked: AtomicU32::new(0),
            left_out: Mutex::default(),
            keep_notify: Notify::new(),
            state: Mutex::new(State { server, bytes: 0, busy_at: None }),
        });
        demand.write(&demand.lock(), false);
        demand
    }

    /// A fixed count (card p3-dynamic-backlog, on «По ссылкам»; card p3-relay-later, any): the demand is its count for good and
    /// the target stays the server's number, as with nothing installed; only a dead link's handover ([`links`]) and a silent
    /// relay ([`leave_out`]) move the word, so the streams let go of are dropped on a server that says `keep-v1`.
    pub fn fixed(top: usize, target: Arc<AtomicUsize>, notify: Arc<Notify>) -> Arc<Self> {
        Arc::new(Self {
            dynamic: false,
            quiet: top,
            top,
            cap: AtomicUsize::new(top),
            hold: HOLD,
            target,
            notify,
            demand: AtomicUsize::new(top),
            keeps: AtomicU8::new(UNKNOWN),
            word: AtomicU32::new(0),
            acked: AtomicU32::new(0),
            left_out: Mutex::default(),
            keep_notify: Notify::new(),
            state: Mutex::new(State { server: top, bytes: 0, busy_at: None }),
        })
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    /// The demand now: the quiet count or the top.
    pub fn demand(&self) -> usize {
        self.demand.load(Ordering::Acquire)
    }

    fn quiet(&self) -> usize {
        self.quiet
    }

    fn cap(&self) -> usize {
        self.cap.load(Ordering::Acquire)
    }

    pub fn is_busy(&self) -> bool {
        self.demand() > self.quiet()
    }

    /// A connect line said whether the server drops the streams the run does not keep. One that does not: the run holds
    /// its top from here, a shrink would leave the server sending into released streams. Under the state's lock, so a
    /// tick never stores a quiet demand after it (review F5).
    fn server_says_it_keeps(&self, keeps: bool) {
        let state = self.lock();
        let was = self.keeps.swap(if keeps { KEEPS } else { HOLDS }, Ordering::AcqRel);
        // the fixed form holds its count anyway: only the flag
        if keeps || was == HOLDS || !self.dynamic {
            return;
        }
        crate::log_error!("[ПОТОКИ] Сервер старше 2.6.0 не закрывает отпущенные потоки: держим до {}", self.top);
        self.demand.store(self.top, Ordering::Release);
        self.write(&state, true);
    }

    /// Whether the run can hold more than its quiet count at all: its top and the server's number above it. One that
    /// cannot — «По ссылкам» on one link (3 × 1), a server's limit of 3 — is at its count whatever the server.
    fn grows(&self) -> bool {
        self.top.min(self.lock().server) > self.quiet
    }

    /// The STATS line's `held` (card p3-dynamic-old-server-line): the streams a «Динамически» run holds for good because
    /// its server is older than 2.6.0 — its target, none above a dead link's handover — so the app's line says «Всегда N
    /// — сервер не обновлён»; `None` when an updated server would hold no fewer (the review's F1).
    fn held_now(&self) -> Option<usize> {
        (self.dynamic && self.holds_top() && self.grows())
            .then(|| self.target.load(Ordering::Acquire).min(self.cap()).max(1))
    }

    /// The STATS line's `busy`: «Динамически» on a server that drops what it lets go of, for a run that can grow at all;
    /// `None` otherwise (a run that cannot grow says its count alone).
    fn busy_now(&self) -> Option<bool> {
        (self.dynamic && !self.holds_top() && self.grows()).then(|| self.is_busy())
    }

    /// Stream `id` registered: under «Динамически», one of the quiet streams while quiet moves the word.
    fn registered(&self, id: usize) {
        if self.dynamic && self.server_keeps() && !self.is_busy() && id <= self.quiet() {
            self.mark();
        }
    }

    fn holds_top(&self) -> bool {
        self.keeps.load(Ordering::Acquire) == HOLDS
    }

    fn server_keeps(&self) -> bool {
        self.keeps.load(Ordering::Acquire) == KEEPS
    }

    /// The word on the streams kept must be said (again): a new `gen`, which the senders send.
    fn mark(&self) {
        self.word.fetch_add(1, Ordering::AcqRel);
        self.keep_notify.notify_waiters();
    }

    /// The streams the run keeps now: ids 1..=demand, none above the numbers it can hold, none left out with a silent relay.
    /// Bit *i* is worker id *i*.
    fn kept_mask(&self) -> u128 {
        let held = self.held();
        let left_out = self.left_out();
        held & !(left_out.out & !left_out.returning)
    }

    /// The streams the run is to hold: ids 1..=demand, none above the numbers it can.
    fn held(&self) -> u128 {
        up_to(self.demand().min(self.cap()))
    }

    fn left_out(&self) -> std::sync::MutexGuard<'_, LeftOut> {
        self.left_out.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    /// Card p3-relay-later: these streams' relay went silent: the server is told to drop them.
    fn leave_out(&self, ids: &[usize]) {
        self.left_out().out |= ids.iter().fold(0, |mask, id| mask | bit(*id));
        self.mark();
    }

    /// Card p3-relay-later: a wait is over, and these streams are up: the server still holds the old sessions of the others the
    /// run keeps, and what it sends into one whose relay went silent is lost.
    fn leave_out_all_but(&self, up: &[usize]) {
        let missing = self.held() & !up.iter().fold(0, |mask, id| mask | bit(*id));
        if missing != 0 {
            self.left_out().out |= missing;
            self.mark();
        }
    }

    fn returning(self: &Arc<Self>, id: usize) -> Returning {
        self.left_out().returning |= bit(id);
        Returning { demand: Some(self.clone()), id }
    }

    /// Stream `id` has its session, or its try ended without. Of one left out, the second is said: the server may hold what it
    /// asked for on a way that is silent. The first is said [`SAID_AGAIN`] later: a word from before it, late on a slow path, may
    /// have dropped it. Said at once it would do that to the next one coming back. One coming back just as it is said may still be
    /// dropped: the word after its own return puts the server's list right, and the server asks for it.
    fn returned(&self, id: usize, there: bool) {
        let say = {
            let mut left_out = self.left_out();
            left_out.returning &= !bit(id);
            let was_out = left_out.out & bit(id) != 0;
            if there && was_out {
                left_out.out &= !bit(id);
                left_out.say_at = Some(Instant::now() + SAID_AGAIN);
            }
            was_out && !there
        };
        if say {
            self.mark();
        }
    }

    /// Once a second: whether the streams kept are due to be said again.
    fn say_again(&self) {
        let due = {
            let mut left_out = self.left_out();
            let due = left_out.say_at.is_some_and(|at| Instant::now() >= at);
            if due {
                left_out.say_at = None;
            }
            due
        };
        if due {
            self.mark();
        }
    }

    /// Card p3-relay-later: a run at rest that hears nothing grows once, as at a load, so its other logins' streams try too;
    /// with no load it is back at rest after the hold.
    fn grow(&self) {
        if !self.dynamic || self.holds_top() {
            return;
        }
        let mut state = self.lock();
        state.busy_at = Some(Instant::now());
        if self.demand.swap(self.top, Ordering::AcqRel) != self.top {
            self.write(&state, true);
        }
    }

    pub fn is_dynamic(&self) -> bool {
        self.dynamic
    }

    /// The `gen` stream `id` sends now: while the server has not answered the last word and `id` is a stream the run
    /// keeps, on a server that drops the others.
    pub fn keep_due(&self, id: usize) -> Option<u32> {
        if !self.server_keeps() {
            return None;
        }
        let generation = self.word.load(Ordering::Acquire);
        if generation == self.acked.load(Ordering::Acquire) || id >= 128 {
            return None;
        }
        (self.kept_mask() & (1u128 << id) != 0).then_some(generation)
    }

    /// The word itself, as it is now: `KEEP:<word>:<mask>`. The word is read before the mask (the verify's V3): what moves
    /// the word is written before it moves, so a mask newer than its word is only said again, never one older answered.
    pub fn keep_message(&self) -> String {
        let word = self.word.load(Ordering::Acquire);
        let mask = self.kept_mask();
        format!("KEEP:{word}:{mask:x}")
    }

    pub fn keep_notified(&self) -> tokio::sync::futures::Notified<'_> {
        self.keep_notify.notified()
    }

    /// The server answered `KEPT:<gen>`: the word of that `gen` reached it. An answer to an older word changes nothing —
    /// what moved it since (a stray's route, a dead link) is not yet said.
    fn server_kept(&self, generation: u32) {
        if generation == self.word.load(Ordering::Acquire) {
            self.acked.store(generation, Ordering::Release);
            self.keep_notify.notify_waiters();
        }
    }

    /// «По ссылкам» (review B7, K10): a dead link's group took another link's place, and the numbers above n × the
    /// working links are let go of: said, so the server drops them.
    pub(crate) fn links(&self, cap: usize) {
        let cap = cap.min(self.top);
        if self.cap.swap(cap, Ordering::AcqRel) != cap {
            self.mark();
        }
    }

    /// The server's number (already capped by the logins held) changed: a ceiling on the demand.
    fn server_says(&self, server: usize) {
        let mut state = self.lock();
        state.server = server;
        self.write(&state, false);
    }

    /// One stats tick: `total_bytes` is the run's byte count so far, both directions.
    pub fn tick(&self, total_bytes: i64) {
        if self.holds_top() || !self.dynamic {
            return;
        }
        let mut state = self.lock();
        if self.holds_top() {
            return;
        }
        let carried = total_bytes - state.bytes;
        state.bytes = total_bytes;
        let now = Instant::now();
        let demand = if carried >= BUSY_BYTES {
            state.busy_at = Some(now);
            self.top
        } else if state.busy_at.is_none_or(|at| now - at >= self.hold) {
            self.quiet()
        } else {
            return;
        };
        // a shrink only once the server said it drops what the run lets go of: before its first connect line a run
        // that grew keeps its top (the verify's B5)
        if demand < self.demand() && !self.server_keeps() {
            return;
        }
        // nor while a stream it would rest on is left out with its silent relay
        if demand < self.demand() && self.left_out().out & up_to(demand) != 0 {
            return;
        }
        if self.demand.swap(demand, Ordering::AcqRel) == demand {
            return;
        }
        if demand == self.top {
            crate::log_error!("[ПОТОКИ] Идёт загрузка: до {} потоков", demand.min(state.server));
        } else {
            crate::log_error!("[ПОТОКИ] Простой {} с: {demand} потока", self.hold.as_secs());
        }
        self.write(&state, true);
        // a shrink is said; so is a grow while numbers are let go of («По ссылкам», a dead link): the server's repair
        // round would otherwise lift its mask at the grow and ask for them each minute (the verify's V4)
        if demand != self.top || self.cap() < self.top {
            drop(state);
            self.mark();
        }
    }

    /// The target from the demand and the server's number, under the state's lock, so a server's answer and a tick
    /// never write it out of order. The demand (the floor the sessions read) is stored before the target moves; the
    /// signal goes out on a change of either, so a stream above a lowered demand ends at once.
    fn write(&self, state: &State, demand_moved: bool) {
        let target = self.demand().min(state.server).max(1);
        if self.target.swap(target, Ordering::AcqRel) != target || demand_moved {
            self.notify.notify_waiters();
        }
    }
}

/// A stream's bit; none past the mask.
fn bit(id: usize) -> u128 {
    if id < 128 { 1 << id } else { 0 }
}

/// The mask of stream numbers 1..=`top`.
fn up_to(top: usize) -> u128 {
    (u128::MAX >> (127 - top.min(127) as u32)) & !1
}

/// Makes `demand` the run's: its target is written here from now on. Once a process.
pub fn install(demand: Arc<StreamDemand>) {
    let _ = ACTIVE.set(demand);
}

pub fn active() -> Option<&'static Arc<StreamDemand>> {
    ACTIVE.get()
}

/// The server's number for the run's target (TUNCONF, TUNWORKERS, the logins' cap): the target itself for a fixed
/// count, a ceiling on the demand under «Динамически».
pub fn set_target(server: usize, target: &AtomicUsize, notify: Option<&Arc<Notify>>) {
    set_target_in(ACTIVE.get().map(Arc::as_ref), server, target, notify);
}

fn set_target_in(demand: Option<&StreamDemand>, server: usize, target: &AtomicUsize, notify: Option<&Arc<Notify>>) {
    match demand.filter(|demand| demand.dynamic) {
        Some(demand) => demand.server_says(server),
        None => {
            if target.swap(server, Ordering::AcqRel) != server
                && let Some(notify) = notify
            {
                notify.notify_waiters();
            }
        }
    }
}

/// The streams no lower target ends: the run's own count, or under «Динамически» the demand. A stream ends only above
/// both the target and this.
pub fn kept(configured: usize) -> usize {
    kept_in(ACTIVE.get().map(Arc::as_ref), configured)
}

fn kept_in(demand: Option<&StreamDemand>, configured: usize) -> usize {
    demand.map_or(configured, StreamDemand::demand)
}

/// Under «Динамически», whether the run holds the top now (the STATS line's `busy`); `None` for a fixed count, for a run
/// whose server holds the top (it says `held` instead) and for one that cannot grow (its line says the count alone).
pub fn busy() -> Option<bool> {
    ACTIVE.get().and_then(|demand| demand.busy_now())
}

/// The streams a «Динамически» run holds for good because its server cannot drop what it lets go of (the STATS line's
/// `held`); `None` otherwise.
pub fn held() -> Option<usize> {
    ACTIVE.get().and_then(|demand| demand.held_now())
}

/// A connect line's word on dropping the streams a run does not keep (`keep-v1`), for the run's demand.
pub fn server_keeps(keeps: bool) {
    if let Some(demand) = ACTIVE.get() {
        demand.server_says_it_keeps(keeps);
    }
}

/// The server answered a KEEP (`KEPT:<gen>`).
pub fn server_kept(generation: u32) {
    if let Some(demand) = ACTIVE.get() {
        demand.server_kept(generation);
    }
}

/// A worker ends above the streams kept (worker.rs): its session may have left a route on the server — a GETCONF that
/// landed after the demand fell (review F2), one given up after the server took it, a relay error after the hold.
pub fn stray() {
    if let Some(demand) = ACTIVE.get().filter(|demand| demand.server_keeps()) {
        demand.mark();
    }
}

/// Stream `id` registered: one the run keeps, while it is quiet (the run's start, a wake, a server restart), says the
/// streams kept, so the server drops what the run let go of and its repair round asks for none of them.
pub fn registered(id: usize) {
    if let Some(demand) = ACTIVE.get() {
        demand.registered(id);
    }
}

/// Card p3-relay-later (server_watch.rs): these streams' relay went silent while another hears the server.
pub fn leave_out(ids: &[usize]) {
    if let Some(demand) = ACTIVE.get() {
        demand.leave_out(ids);
    }
}

/// The watcher's tick ([`StreamDemand::say_again`]).
pub fn say_again() {
    if let Some(demand) = ACTIVE.get() {
        demand.say_again();
    }
}

/// A wait is over, and these streams are up ([`StreamDemand::leave_out_all_but`]).
pub fn leave_out_all_but(up: &[usize]) {
    if let Some(demand) = ACTIVE.get() {
        demand.leave_out_all_but(up);
    }
}

/// Stream `id` is about to ask for its session (session.rs), to be held until it has it or fails: no word drops it meanwhile.
pub fn returning(id: usize) -> Returning {
    match ACTIVE.get() {
        Some(demand) => demand.returning(id),
        None => Returning { demand: None, id },
    }
}

/// A run that waits for its server and had a session: a «Динамически» one at rest grows once.
pub fn grow() {
    if let Some(demand) = ACTIVE.get() {
        demand.grow();
    }
}

/// «По ссылкам» (worker.rs `run_groups`): the stream numbers the run can hold after a dead link's group moved (K10).
pub fn links(cap: usize) {
    if let Some(demand) = ACTIVE.get() {
        demand.links(cap);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn run(top: usize, server: usize) -> (Arc<StreamDemand>, Arc<AtomicUsize>) {
        let target = Arc::new(AtomicUsize::new(server));
        (StreamDemand::new(top, server, target.clone(), Arc::new(Notify::new())), target)
    }

    fn at(target: &AtomicUsize) -> usize {
        target.load(Ordering::Acquire)
    }

    #[test]
    fn a_run_starts_quiet_and_grows_to_the_top_on_a_busy_tick() {
        let (demand, target) = run(20, 20);
        assert_eq!((at(&target), demand.demand(), demand.is_busy()), (3, 3, false));
        demand.tick(BUSY_BYTES - 1);
        assert_eq!(at(&target), 3, "a tick under the bar grew the run");
        demand.tick(2 * BUSY_BYTES - 1);
        assert_eq!((at(&target), demand.demand(), demand.is_busy()), (20, 20, true));
        assert_eq!(kept_in(Some(&demand), 20), 20);
    }

    #[test]
    fn the_run_holds_the_top_for_the_hold_and_then_goes_quiet() {
        let (demand, target) = keeping(20);
        demand.tick(BUSY_BYTES);
        crate::clock::tests::sleep(HOLD - Duration::from_secs(1));
        demand.tick(BUSY_BYTES);
        assert_eq!(at(&target), 20, "the run shrank inside the hold");
        // a busy tick inside the hold starts it again
        demand.tick(2 * BUSY_BYTES);
        crate::clock::tests::sleep(HOLD - Duration::from_secs(1));
        demand.tick(2 * BUSY_BYTES);
        assert_eq!(at(&target), 20, "a busy tick did not renew the hold");
        crate::clock::tests::sleep(Duration::from_secs(1));
        demand.tick(2 * BUSY_BYTES);
        assert_eq!((at(&target), demand.demand()), (3, 3));
        assert_eq!(kept_in(Some(&demand), 20), 3, "streams above the quiet count are kept");
    }

    #[test]
    fn every_server_number_is_a_ceiling_and_never_a_demand() {
        let (demand, target) = run(20, 20);
        // a quiet run told 20 by a stream's TUNCONF stays quiet
        set_target_in(Some(&demand), 20, &target, None);
        assert_eq!(at(&target), 3);
        demand.tick(BUSY_BYTES);
        assert_eq!(at(&target), 20);
        // a limit under the top holds the busy run to it; the floor stays the demand, as a fixed run keeps its count
        set_target_in(Some(&demand), 10, &target, None);
        assert_eq!((at(&target), kept_in(Some(&demand), 20)), (10, 20));
        set_target_in(Some(&demand), 30, &target, None);
        assert_eq!(at(&target), 20, "a server's number above the top raised the run past it");
        // the logins held for one group only: a ceiling under the quiet count too
        set_target_in(Some(&demand), 2, &target, None);
        assert_eq!(at(&target), 2);
    }

    #[test]
    fn a_fixed_count_takes_the_servers_number_and_keeps_its_own() {
        let target = AtomicUsize::new(20);
        set_target_in(None, 10, &target, None);
        assert_eq!(at(&target), 10);
        assert_eq!(kept_in(None, 20), 20);
    }

    /// Card p3-relay-later: the streams of a silent relay are not kept until each is back; the word moves at once; a grow and a
    /// shrink in between leave them out; a run does not come to rest on them.
    #[test]
    fn a_silent_relays_streams_are_left_out_until_each_is_back() {
        let (demand, _) = keeping(20);
        demand.tick(BUSY_BYTES);
        let word = demand.word.load(Ordering::Acquire);
        demand.leave_out(&(1..=10).collect::<Vec<_>>());
        assert_eq!(demand.word.load(Ordering::Acquire), word + 1);
        assert_eq!(demand.kept_mask(), 0x1F_F800, "11 to 20");
        assert!(demand.keep_due(1).is_none() && demand.keep_due(11).is_some(), "said by a stream that is left out");
        crate::clock::tests::sleep(HOLD);
        demand.tick(BUSY_BYTES);
        assert_eq!(demand.demand(), 20, "at rest on the silent relay's streams");
        demand.returning(1).there();
        demand.returning(2).there();
        demand.tick(BUSY_BYTES);
        assert_eq!(demand.demand(), 20, "stream 3 is still out");
        demand.returning(3).there();
        demand.tick(BUSY_BYTES);
        assert_eq!((demand.demand(), demand.kept_mask()), (3, 0b1110));
        demand.tick(2 * BUSY_BYTES);
        assert_eq!(demand.kept_mask(), 0x1F_F80E, "a grow took 4 to 10 back");
    }

    /// The same under a fixed count.
    #[test]
    fn a_fixed_count_leaves_a_silent_relays_streams_out() {
        let demand = StreamDemand::fixed(20, Arc::new(AtomicUsize::new(20)), Arc::new(Notify::new()));
        demand.leave_out(&[20]);
        assert_eq!(demand.keep_due(1), None, "a server that knows no KEEP was told");
        demand.server_says_it_keeps(true);
        assert_eq!((demand.keep_due(1), demand.kept_mask()), (Some(1), 0xF_FFFE));
        demand.returning(20).there();
        assert_eq!(demand.kept_mask(), 0x1F_FFFE);
    }

    /// A stream asking for its session is kept meanwhile, whoever leaves it out and when; it stays left out until it has the
    /// session, and one that gets none is not kept again. That is said at once, a return 5 s after the last; of one never left out, nothing.
    #[test]
    fn a_stream_asking_for_its_session_is_kept_meanwhile() {
        let (demand, _) = keeping(4);
        demand.tick(BUSY_BYTES);
        let said = |kept: u128, moved: u32, what: &str| {
            assert_eq!((demand.kept_mask(), demand.word.swap(0, Ordering::AcqRel)), (kept, moved), "{what}");
        };
        demand.word.store(0, Ordering::Release);
        demand.returning(3).there();
        drop(demand.returning(3));
        said(0b11110, 0, "3 was never left out");
        for wait in [false, true] {
            let back = demand.returning(2);
            if wait {
                demand.leave_out_all_but(&[3, 4]);
            } else {
                demand.leave_out(&[1, 2]);
            }
            said(0b11100, 1, "2 is asking");
            drop(back);
            said(0b11000, 1, "2 got none");
            let back = demand.returning(2);
            said(0b11100, 0, "2 asks again");
            back.there();
            said(0b11100, 0, "2 is there");
            demand.returning(1).there();
            said(0b11110, 0, "1 is there");
        }
        demand.leave_out_all_but(&[1, 2, 3, 4]);
        said(0b11110, 0, "all are up");
        // the returns, 5 s after the last one, once, whoever is still out
        demand.leave_out(&[1, 2, 4]);
        demand.returning(1).there();
        crate::clock::tests::sleep(SAID_AGAIN / 2);
        demand.returning(2).there();
        said(0b01110, 1, "1 and 2 are there, 4 is out");
        crate::clock::tests::sleep(SAID_AGAIN / 2);
        demand.say_again();
        said(0b01110, 0, "not 5 s since 2's return");
        crate::clock::tests::sleep(SAID_AGAIN / 2);
        demand.say_again();
        demand.say_again();
        said(0b01110, 1, "said again");
    }

    /// A stream of a silent relay that only asks for its session does not let the run go to rest on it.
    #[test]
    fn a_stream_asking_for_its_session_does_not_bring_the_rest() {
        let (demand, _) = keeping(20);
        demand.tick(BUSY_BYTES);
        demand.leave_out(&[1, 2, 3]);
        let back = [1, 2, 3].map(|id| demand.returning(id));
        crate::clock::tests::sleep(HOLD);
        demand.tick(BUSY_BYTES);
        assert_eq!(demand.demand(), 20);
        back.map(Returning::there);
        demand.tick(BUSY_BYTES);
        assert_eq!(demand.demand(), 3);
    }

    /// A run at rest whose server is silent grows for one hold; a fixed count and one that holds its top do nothing.
    #[test]
    fn a_run_at_rest_grows_once_for_its_silent_server() {
        let (demand, target) = keeping(20);
        demand.grow();
        assert_eq!((at(&target), demand.is_busy()), (20, true));
        crate::clock::tests::sleep(HOLD - Duration::from_secs(1));
        demand.tick(0);
        assert_eq!(at(&target), 20);
        crate::clock::tests::sleep(Duration::from_secs(1));
        demand.tick(0);
        assert_eq!(at(&target), 3);
        let fixed = StreamDemand::fixed(10, Arc::new(AtomicUsize::new(10)), Arc::new(Notify::new()));
        fixed.grow();
        assert!(fixed.lock().busy_at.is_none());
    }

    #[test]
    fn a_top_under_three_is_its_own_quiet_count() {
        let (demand, target) = run(2, 2);
        assert_eq!(at(&target), 2);
        demand.tick(BUSY_BYTES);
        assert_eq!(at(&target), 2);
    }

    /// An older server (no `keep-v1`): the run holds its top from its connect line on and never shrinks, and says no
    /// `busy`; a server that keeps leaves the demand as it is.
    #[test]
    fn a_server_that_cannot_close_holds_the_top() {
        let (demand, target) = run(20, 20);
        demand.server_says_it_keeps(true);
        assert_eq!((at(&target), demand.keeps.load(Ordering::Acquire)), (3, KEEPS));
        let (old, old_target) = run(20, 20);
        old.server_says_it_keeps(false);
        assert_eq!((at(&old_target), old.demand(), kept_in(Some(&old), 20)), (20, 20, 20));
        crate::clock::tests::sleep(HOLD * 3);
        old.tick(0);
        old.tick(0);
        assert_eq!(at(&old_target), 20, "a run whose server cannot close shrank");
        assert!(old.holds_top());
        // card p3-dynamic-old-server-line: said as `held` with what it holds, never as `busy`
        assert_eq!((old.held_now(), old.busy_now()), (Some(20), None));
        assert_eq!(demand.held_now(), None, "a run whose server keeps reported held");
        // after a dead link's handover it holds the working links' streams, not the top (the review's F2)
        old.links(15);
        assert_eq!(old.held_now(), Some(15));
        // a server's limit at the quiet count: an updated server would hold no more — not held, not busy (F1)
        set_target_in(Some(&old), 3, &old_target, None);
        assert_eq!((old.held_now(), old.busy_now()), (None, None));
    }

    #[test]
    fn a_sleep_is_quiet_time() {
        let (demand, target) = keeping(20);
        demand.tick(BUSY_BYTES);
        crate::clock::tests::sleep(Duration::from_secs(3600));
        demand.tick(BUSY_BYTES + 100);
        assert_eq!(at(&target), 3, "an hour's sleep held the top");
    }

    fn keeping(top: usize) -> (Arc<StreamDemand>, Arc<AtomicUsize>) {
        let (demand, target) = run(top, top);
        demand.server_says_it_keeps(true);
        (demand, target)
    }

    /// The run's word on the streams kept: the ids 1..=demand, said again at a shrink until the server answers that very
    /// word; only the streams kept send it, and an answer to an older word leaves the newer one due.
    #[test]
    fn a_shrink_says_the_streams_kept_until_the_server_answers_that_word() {
        let (demand, _) = keeping(20);
        assert_eq!(demand.keep_due(1), None, "nothing to say before anything moved");
        demand.tick(BUSY_BYTES);
        assert_eq!(demand.keep_due(1), None, "a grow says nothing");
        crate::clock::tests::sleep(HOLD);
        demand.tick(BUSY_BYTES);
        let generation = demand.keep_due(1).expect("a shrink is said");
        assert_eq!(demand.keep_message(), format!("KEEP:{generation}:e"));
        assert_eq!((demand.keep_due(3), demand.keep_due(4)), (Some(generation), None), "only a kept stream says it");
        // a worker ended above the streams kept after the word went out: said again; the old answer does not end it
        demand.mark();
        demand.server_kept(generation);
        assert_eq!(demand.keep_due(1), Some(generation + 1));
        demand.server_kept(generation + 1);
        assert_eq!(demand.keep_due(1), None);
    }

    /// The verify's B5: before a server said `keep-v1` a run that grew keeps its top — a shrink then would leave the
    /// server routing to the streams let go of — and shrinks once it did.
    #[test]
    fn a_run_shrinks_only_once_its_server_said_it_keeps() {
        let (demand, target) = run(20, 20);
        demand.tick(BUSY_BYTES);
        crate::clock::tests::sleep(HOLD);
        demand.tick(BUSY_BYTES);
        assert_eq!(at(&target), 20, "a run shrank before its server said keep-v1");
        demand.server_says_it_keeps(true);
        demand.tick(BUSY_BYTES);
        assert_eq!(at(&target), 3);
    }

    #[test]
    fn a_server_that_cannot_close_is_never_told() {
        let (old, _) = run(20, 20);
        old.server_says_it_keeps(false);
        old.mark();
        assert_eq!(old.keep_due(1), None);
        let (fixed_or_unknown, _) = run(20, 20);
        fixed_or_unknown.mark();
        assert_eq!(fixed_or_unknown.keep_due(1), None, "a word before the connect line said keep-v1");
    }

    /// «По ссылкам» (review B7, K10): a dead link's group moved and the numbers above n × the working links go — said at
    /// once, and at every grow while they are out, so the server's round never asks for them.
    #[test]
    fn numbers_let_go_with_a_dead_link_are_never_kept() {
        let (demand, target) = keeping(9);
        assert_eq!(at(&target), 3);
        demand.links(6);
        let quiet_word = demand.keep_due(1).expect("the numbers let go of are said");
        assert_eq!(demand.keep_message(), format!("KEEP:{quiet_word}:e"), "quiet: still 1–3");
        demand.server_kept(quiet_word);
        demand.links(6);
        assert_eq!(demand.keep_due(1), None, "the same links said again");
        demand.tick(BUSY_BYTES);
        assert_eq!(at(&target), 9, "the target stays the top: groups_for caps the groups at the links left");
        let busy_word = demand.keep_due(4).expect("a grow with numbers let go of is said");
        assert_eq!(demand.keep_message(), format!("KEEP:{busy_word}:7e"), "busy: 1–6, never 7–9");
        assert_eq!(demand.keep_due(7), None, "a number let go of says nothing");
        demand.server_kept(busy_word);
        crate::clock::tests::sleep(HOLD);
        demand.tick(BUSY_BYTES);
        assert_eq!(at(&target), 3);
    }

    #[test]
    fn the_kept_mask_covers_every_id_up_to_the_demand() {
        let (demand, _) = keeping(100);
        demand.tick(BUSY_BYTES);
        assert_eq!(demand.kept_mask(), (u128::MAX >> 27) & !1);
        assert_eq!(demand.kept_mask().count_ones(), 100);
    }

    fn fixed(top: usize, server: usize) -> (Arc<StreamDemand>, Arc<AtomicUsize>) {
        let target = Arc::new(AtomicUsize::new(server));
        let demand = StreamDemand::fixed(top, target.clone(), Arc::new(Notify::new()));
        demand.server_says_it_keeps(true);
        (demand, target)
    }

    /// Card p3-dynamic-backlog: a fixed count on «По ссылкам» keeps today's path — its count, the server's number as its
    /// target, no tick, no `busy`, no word at a registration — and says only the numbers a dead link's handover let go of.
    #[test]
    fn a_fixed_count_says_only_what_a_dead_link_let_go_of() {
        let (demand, target) = fixed(9, 6);
        assert_eq!((at(&target), demand.demand(), kept_in(Some(&demand), 9)), (6, 9, 9), "the fixed form touched the target");
        set_target_in(Some(&demand), 12, &target, None);
        assert_eq!(at(&target), 12, "the server's number is a fixed run's target, as with nothing installed");
        set_target_in(Some(&demand), 9, &target, None);
        demand.tick(0);
        crate::clock::tests::sleep(HOLD * 2);
        demand.tick(0);
        assert_eq!((at(&target), demand.demand()), (9, 9), "a fixed count shrank");
        assert_eq!(demand.busy_now(), None, "a fixed count reported busy");
        assert_eq!(demand.held_now(), None, "a fixed count reported held");
        demand.registered(1);
        assert!(demand.keep_due(1).is_none(), "a word before a link died");
        demand.links(6);
        let word = demand.keep_due(1).expect("a dead link's numbers are said");
        assert_eq!(demand.keep_message(), format!("KEEP:{word}:7e"));
        assert_eq!(demand.keep_due(7), None);
        // an older server (its first connect line says no keep-v1): the flag alone — its limit under the count stays the
        // target — and nothing is said at a dead link
        let target = Arc::new(AtomicUsize::new(9));
        let old = StreamDemand::fixed(9, target.clone(), Arc::new(Notify::new()));
        set_target_in(Some(&old), 6, &target, None);
        old.server_says_it_keeps(false);
        assert_eq!((at(&target), old.demand()), (6, 9), "an older server's connect line moved a fixed run's target");
        assert_eq!(old.held_now(), None, "a fixed count on an older server reported held: it holds its count anyway");
        old.links(6);
        assert_eq!(old.keep_due(1), None, "a word to a server that cannot keep");
    }

    /// The review's F1 (and its B2): a run that cannot grow — «По ссылкам» on one link, 3 × 1 — says neither `held` on an
    /// older server nor `busy` on a new one: its line says the count alone.
    #[test]
    fn a_run_that_cannot_grow_says_neither_held_nor_busy() {
        let (one_link, _) = run(3, 3);
        one_link.server_says_it_keeps(false);
        assert_eq!((one_link.held_now(), one_link.busy_now()), (None, None));
        let (new_server, _) = keeping(3);
        new_server.tick(BUSY_BYTES);
        assert_eq!(new_server.busy_now(), None, "a one-link run said «телефон в простое» while loading");
    }
}
