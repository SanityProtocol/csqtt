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
//! A shrink needs the server's help: a stream the run lets go of tells the server so (`STREAM_CLOSE`, session.rs
//! `scaled_out`), or the server keeps sending on it for hours. A server says it can in its connect line (`close-v1`);
//! with one that does not, the run holds its top from its first connect line on ([`server_closes`]), as a fixed count does.
//!
//! A run without `-dynamic-workers` installs nothing here and keeps the fixed count's path unchanged.

use crate::clock::Instant;
use std::sync::atomic::{AtomicU8, AtomicUsize, Ordering};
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
    quiet: usize,
    top: usize,
    hold: Duration,
    /// the run's target (`RuntimeParams::workers`) and its scale signal
    target: Arc<AtomicUsize>,
    notify: Arc<Notify>,
    /// the demand — quiet or top: no stream at or below it ends on a lower target ([`kept`])
    demand: AtomicUsize,
    /// whether the run's server drops a stream the run lets go of: [`UNKNOWN`] until its first connect line
    closes: AtomicU8,
    state: Mutex<State>,
}

const UNKNOWN: u8 = 0;
const CLOSES: u8 = 1;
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
            quiet,
            top,
            hold: HOLD,
            target,
            notify,
            demand: AtomicUsize::new(quiet),
            closes: AtomicU8::new(UNKNOWN),
            state: Mutex::new(State { server, bytes: 0, busy_at: None }),
        });
        demand.write(&demand.lock(), false);
        demand
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    /// The demand now: the quiet count or the top.
    pub fn demand(&self) -> usize {
        self.demand.load(Ordering::Acquire)
    }

    pub fn is_busy(&self) -> bool {
        self.demand() > self.quiet
    }

    /// A connect line said whether the server drops a stream the run lets go of. One that does not: the run holds its
    /// top from here, a shrink would leave the server sending into released streams.
    fn server_says_it_closes(&self, closes: bool) {
        let was = self.closes.swap(if closes { CLOSES } else { HOLDS }, Ordering::AcqRel);
        if closes || was == HOLDS {
            return;
        }
        crate::log_error!("[ПОТОКИ] Сервер старше 2.6.0 не закрывает отпущенные потоки: держим до {}", self.top);
        let state = self.lock();
        self.demand.store(self.top, Ordering::Release);
        self.write(&state, true);
    }

    fn holds_top(&self) -> bool {
        self.closes.load(Ordering::Acquire) == HOLDS
    }

    /// The server's number (already capped by the logins held) changed: a ceiling on the demand.
    fn server_says(&self, server: usize) {
        let mut state = self.lock();
        state.server = server;
        self.write(&state, false);
    }

    /// One stats tick: `total_bytes` is the run's byte count so far, both directions.
    pub fn tick(&self, total_bytes: i64) {
        if self.holds_top() {
            return;
        }
        let mut state = self.lock();
        let carried = total_bytes - state.bytes;
        state.bytes = total_bytes;
        let now = Instant::now();
        let demand = if carried >= BUSY_BYTES {
            state.busy_at = Some(now);
            self.top
        } else if state.busy_at.is_none_or(|at| now - at >= self.hold) {
            self.quiet
        } else {
            return;
        };
        if self.demand.swap(demand, Ordering::AcqRel) == demand {
            return;
        }
        if demand == self.top {
            crate::log_error!("[ПОТОКИ] Идёт загрузка: до {} потоков", demand.min(state.server));
        } else {
            crate::log_error!("[ПОТОКИ] Простой {} с: {demand} потока", self.hold.as_secs());
        }
        self.write(&state, true);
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
    match demand {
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

/// Under «Динамически», whether the run holds the top now (the STATS line's `busy`); `None` for a fixed count, and for
/// a run whose server holds the top (its line then says the count alone).
pub fn busy() -> Option<bool> {
    ACTIVE.get().filter(|demand| !demand.holds_top()).map(|demand| demand.is_busy())
}

/// A connect line's word on closing streams (`close-v1`), for the run's demand.
pub fn server_closes(closes: bool) {
    if let Some(demand) = ACTIVE.get() {
        demand.server_says_it_closes(closes);
    }
}

/// Whether a stream the run lets go of is told to close: a «Динамически» run whose server said it can.
pub fn closes() -> bool {
    ACTIVE.get().is_some_and(|demand| demand.closes.load(Ordering::Acquire) == CLOSES)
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
        let (demand, target) = run(20, 20);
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

    #[test]
    fn a_top_under_three_is_its_own_quiet_count() {
        let (demand, target) = run(2, 2);
        assert_eq!(at(&target), 2);
        demand.tick(BUSY_BYTES);
        assert_eq!(at(&target), 2);
    }

    /// An older server (no `close-v1`): the run holds its top from its connect line on and never shrinks, and says no
    /// `busy`; a server that closes leaves the demand as it is.
    #[test]
    fn a_server_that_cannot_close_holds_the_top() {
        let (demand, target) = run(20, 20);
        demand.server_says_it_closes(true);
        assert_eq!((at(&target), demand.closes.load(Ordering::Acquire)), (3, CLOSES));
        let (old, old_target) = run(20, 20);
        old.server_says_it_closes(false);
        assert_eq!((at(&old_target), old.demand(), kept_in(Some(&old), 20)), (20, 20, 20));
        crate::clock::tests::sleep(HOLD * 3);
        old.tick(0);
        old.tick(0);
        assert_eq!(at(&old_target), 20, "a run whose server cannot close shrank");
        assert!(old.holds_top());
    }

    #[test]
    fn a_sleep_is_quiet_time() {
        let (demand, target) = run(20, 20);
        demand.tick(BUSY_BYTES);
        crate::clock::tests::sleep(Duration::from_secs(3600));
        demand.tick(BUSY_BYTES + 100);
        assert_eq!(at(&target), 3, "an hour's sleep held the top");
    }
}
