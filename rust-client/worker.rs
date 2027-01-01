use crate::{
    auth::{CallUnavailable, TurnCredentials, VkAuth, VkRateLimitError},
    dispatcher::Dispatcher,
    events::Events,
    obfs::ObfsMode,
    packet::PacketPool,
    repair::RepairState,
    session::{
        ConfigDeliveryState, SessionConfig, SessionRuntime, ShutdownCoordinator, TurnAllocateError,
        run_session,
    },
    srtp_mode::SrtpMode,
    stats::Stats,
    turn::TurnRequestError,
    turn_endpoint::TurnTransportMode,
};
use std::{
    collections::HashSet,
    net::SocketAddr,
    ops::Range,
    sync::{
        Arc, LazyLock,
        atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering},
    },
    time::Duration,
};
use tokio::sync::{Mutex, Notify, mpsc, oneshot};
use tokio::time::Instant;
use tokio_util::sync::CancellationToken;

pub const WORKERS_PER_GROUP: usize = 10;
const _: () = assert!(WORKERS_PER_GROUP == 10);
pub const GROUPS_PER_CREDENTIAL: usize = 1;
pub const WORKERS_PER_CREDENTIAL: usize = WORKERS_PER_GROUP * GROUPS_PER_CREDENTIAL;
/// Card p3-one-group: a lone stream's lost packets are no bad relay; a group of 10 has these at once.
const SILENT_HANDSHAKES: usize = 2;
/// Card p3-relay-later: the mark of logins that worked until their relay went silent, where the number of the run's losses stands.
const UNPROVEN: u32 = u32::MAX;
const _: () = assert!(WORKERS_PER_CREDENTIAL == 10);
/// The mean gap between two streams' starts; each gap is drawn from half of it to one and a half, so the streams do not
/// open on a 100.0-ms beat no client has, and the relays see the same rate on the whole.
pub const WORKER_START_INTERVAL: Duration = Duration::from_millis(100);
/// How long a STOP (or a group's end) waits for its streams to end by themselves: each session's cancel path releases
/// its allocation (`Refresh LIFETIME=0`, as a call that hangs up), which takes a round trip. Dropping the task sets at
/// once only detached the workers, and the runtime's end then cut their releases off. A worker not done by then is
/// left as before.
const STOP_DRAIN: Duration = Duration::from_millis(1_500);
const CREDENTIAL_POST_DELAY: Duration = Duration::from_millis(100);
const CREDENTIAL_FETCH_TIMEOUT: Duration = Duration::from_secs(240);
const FATAL_RETRY_BASE: Duration = Duration::from_secs(5);
const FATAL_RETRY_CAP: Duration = Duration::from_secs(300);
const RECOVERY_LOG_INTERVAL_MS: u64 = 10_000;
static RECOVERY_CLOCK: LazyLock<std::time::Instant> = LazyLock::new(std::time::Instant::now);
static NETWORK_RECOVERY_LOG: RecoveryLogGate = RecoveryLogGate::new();
static TURN_TIMEOUT_RECOVERY_LOG: RecoveryLogGate = RecoveryLogGate::new();
static WRAP_TIMEOUT_RECOVERY_LOG: RecoveryLogGate = RecoveryLogGate::new();
static GETCONF_TIMEOUT_RECOVERY_LOG: RecoveryLogGate = RecoveryLogGate::new();

struct RecoveryLogGate {
    pending: AtomicU64,
    next_report_ms: AtomicU64,
}

impl RecoveryLogGate {
    const fn new() -> Self {
        Self {
            pending: AtomicU64::new(0),
            next_report_ms: AtomicU64::new(0),
        }
    }

    fn observe(&self, now_ms: u64) -> Option<u64> {
        self.pending.fetch_add(1, Ordering::Relaxed);
        loop {
            let deadline = self.next_report_ms.load(Ordering::Acquire);
            if deadline != 0 && now_ms < deadline {
                return None;
            }
            let next = now_ms.saturating_add(RECOVERY_LOG_INTERVAL_MS).max(1);
            if self
                .next_report_ms
                .compare_exchange(deadline, next, Ordering::AcqRel, Ordering::Acquire)
                .is_ok()
            {
                return Some(self.pending.swap(0, Ordering::AcqRel));
            }
        }
    }
}

fn recovery_now_ms() -> u64 {
    RECOVERY_CLOCK
        .elapsed()
        .as_millis()
        .min(u128::from(u64::MAX)) as u64
}

pub fn credential_failure_delay(failures: usize) -> Duration {
    const LADDER: [Duration; 7] = [
        Duration::from_secs(2),
        Duration::from_secs(3),
        Duration::from_secs(5),
        Duration::from_secs(10),
        Duration::from_secs(15),
        Duration::from_secs(20),
        Duration::from_secs(30),
    ];
    let index = failures.min(LADDER.len() - 1);
    LADDER[index]
}

pub struct RuntimeParams {
    pub peer: SocketAddr,
    pub turn_host: Option<Arc<str>>,
    pub turn_port: Option<Arc<str>>,
    pub turn_ip_pool: Arc<crate::turn_ip_pool::TurnIpPool>,
    pub turn_transport: TurnTransportMode,
    pub dpi_split: crate::dpi_split::DpiSplit,
    pub srtp_mode: SrtpMode,
    pub hashes: Arc<[String]>,
    pub wrap_key: [u8; 32],
    pub client_wrap_key: [u8; 32],
    /// D2: whether this run's server binds keys to the password, one for all its sessions (`session::ServerBinding`)
    pub bind: Arc<crate::session::ServerBinding>,
    pub mode: ObfsMode,
    pub generation: u64,
    pub salt: Arc<str>,
    pub local_port: Arc<str>,
    pub password: Arc<str>,
    /// B6: the device id every worker's GETCONF carries (`protocol::device_id`)
    pub device_id: Option<Arc<str>>,
    pub workers: Arc<AtomicUsize>,
    pub configured_workers: usize,
    /// The streams of one group (one credential set): 10, or under account entry («По хешам») the slider's N, 1–10
    pub group_size: usize,
    /// «По хешам» (`account`): a hash's set is the account's join into that call. Another join of the same account
    /// into the same call gets nothing (plan VK-ACCOUNT-ENTRY M3, M13), so the core never takes a new set for a hash
    /// on its own — not after 10 attempts, a 486 or a mismatch; only when VK refuses the set itself (401 / 438 / 441).
    pub account_entry: bool,
}

pub struct GroupContext {
    pub params: Arc<RuntimeParams>,
    pub auth: Arc<VkAuth>,
    pub dispatcher: Arc<Dispatcher>,
    pub pool: Arc<PacketPool>,
    pub stats: Arc<Stats>,
    pub events: Events,
    pub paused: Arc<PauseGate>,
    pub demand: Arc<DemandGate>,
    pub config_tx: mpsc::Sender<String>,
    pub start_pacer: Arc<WorkerStartPacer>,
    pub credential_pacer: Arc<tokio::sync::Mutex<()>>,
    pub ready_credential_tx: Option<mpsc::UnboundedSender<usize>>,
    pub config_sent: Arc<AtomicBool>,
    pub config_in_flight: Arc<AtomicBool>,
    pub server_stream_repair: Arc<AtomicBool>,
    pub repair: Arc<RepairState>,
    pub shutdown: Arc<ShutdownCoordinator>,
    pub cancel: CancellationToken,
    pub scale_notify: Arc<tokio::sync::Notify>,
}

pub struct PauseGate {
    paused: AtomicBool,
    changed: Notify,
}

impl PauseGate {
    pub fn new() -> Self {
        Self {
            paused: AtomicBool::new(false),
            changed: Notify::new(),
        }
    }

    pub fn set_paused(&self, paused: bool) {
        if self.paused.swap(paused, Ordering::AcqRel) != paused {
            self.changed.notify_waiters();
        }
    }

    pub(crate) fn is_paused(&self) -> bool {
        self.paused.load(Ordering::Acquire)
    }

    pub(crate) async fn wait_until_resumed(&self, cancel: &CancellationToken) -> bool {
        while self.is_paused() {
            let notified = self.changed.notified();
            tokio::pin!(notified);
            notified.as_mut().enable();
            if !self.is_paused() {
                break;
            }
            tokio::select! {
                _ = cancel.cancelled() => return false,
                _ = notified.as_mut() => {},
                _ = tokio::time::sleep(Duration::from_millis(250)) => {},
            }
        }
        true
    }
}

/// §1.9: whether anybody wants the tunnel now. A sleep of the phone ends the wish: what woke it may need no tunnel at
/// all. Until a packet from the phone, or the app's WAKE (the screen) or RESUME (a network), says otherwise, a worker
/// whose path through the relay did not survive the sleep makes no new allocation and fetches no credential: VK counts
/// both, and a phone on a table must not spend them at every wake of a night. A phone that never sleeps never comes
/// here: the wish it starts with stays.
pub struct DemandGate {
    wanted: AtomicBool,
    /// workers waiting for the wish
    parked: AtomicUsize,
    changed: Notify,
    count: SleepCount,
    /// when the app last asked for the tunnel itself: WAKE or RESUME
    asked_at: std::sync::Mutex<Option<crate::clock::Instant>>,
    /// when the last sleep was said, and whether a stream was lost to it yet
    last_sleep: std::sync::Mutex<Option<(crate::clock::Instant, bool)>>,
}

/// What the phone's sleeps cost since the screen last came on, said in one line when it comes on again: «Логи» keeps
/// 500 records and a night has more, and these are the figures the night on a phone is read for (§1.9).
#[derive(Default)]
struct SleepCount {
    sleeps: AtomicU64,
    long_sleeps: AtomicU64,
    longest_secs: AtomicU64,
    /// sleeps that cost at least one stream: how often the streams had to be made again
    costly_sleeps: AtomicU64,
    streams_lost: AtomicU64,
    credentials: AtomicU64,
    quota_refusals: AtomicU64,
}

impl DemandGate {
    pub fn new() -> Self {
        Self {
            wanted: AtomicBool::new(true),
            parked: AtomicUsize::new(0),
            changed: Notify::new(),
            count: SleepCount::default(),
            asked_at: std::sync::Mutex::new(None),
            last_sleep: std::sync::Mutex::new(None),
        }
    }

    pub fn is_wanted(&self) -> bool {
        self.wanted.load(Ordering::Acquire)
    }

    /// The phone slept for `gap`. Every sleep is counted; one of 5 minutes or more, which a relay's permission does not
    /// survive, is also logged to the second.
    pub fn slept(&self, gap: Duration) {
        self.count.sleeps.fetch_add(1, Ordering::Relaxed);
        self.count.longest_secs.fetch_max(gap.as_secs(), Ordering::Relaxed);
        if gap >= Duration::from_secs(300) {
            self.count.long_sleeps.fetch_add(1, Ordering::Relaxed);
            crate::log_error!("[СОН] Телефон спал {} мин {} с", gap.as_secs() / 60, gap.as_secs() % 60);
        }
        let now = crate::clock::Instant::now();
        *self.last_sleep.lock().unwrap_or_else(|poisoned| poisoned.into_inner()) = Some((now, false));
        // the watcher says a sleep up to one tick of its timer after it ended, and the app's WAKE or RESUME may come
        // first: a sleep that ended with the app asking for the tunnel leaves it wanted
        let asked = self.asked_at.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
        if asked.is_some_and(|at| now - at < crate::clock::SLEEP_SEEN) {
            return;
        }
        drop(asked);
        if self.wanted.swap(false, Ordering::AcqRel) {
            self.changed.notify_waiters();
        }
    }

    /// A stream that worked has ended. True, and counted, when a sleep cost it: nobody has wanted the tunnel since the
    /// phone slept, or the sleep was said in the last [`Self::LOST_TO_SLEEP`] (whoever woke the phone wanted the
    /// tunnel at once, and the relay's verdict on the streams came after).
    fn stream_lost_to_sleep(&self) -> bool {
        let mut last_sleep = self.last_sleep.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
        let just_slept = last_sleep.is_some_and(|(at, _)| crate::clock::Instant::now() - at < Self::LOST_TO_SLEEP);
        if self.is_wanted() && !just_slept {
            return false;
        }
        self.count.streams_lost.fetch_add(1, Ordering::Relaxed);
        if let Some((_, costly)) = last_sleep.as_mut()
            && !std::mem::replace(costly, true)
        {
            self.count.costly_sleeps.fetch_add(1, Ordering::Relaxed);
        }
        true
    }

    /// The relay's verdict on a stream after a sleep comes within seconds (3 s when it is silent); a stream that ends
    /// later than this after one was lost to something else.
    const LOST_TO_SLEEP: Duration = Duration::from_secs(30);

    /// VK was asked for a TURN credential.
    fn credential_asked(&self) {
        self.count.credentials.fetch_add(1, Ordering::Relaxed);
    }

    /// VK refused an allocation for its quota: allocations a sleep cut off still count against the credential.
    fn quota_refused(&self) {
        self.count.quota_refusals.fetch_add(1, Ordering::Relaxed);
    }

    /// The count since the last line, in a line, and a new count from here. With no sleep to say there is no line, and
    /// nothing is taken: the relay's verdict on the wake the screen caused comes seconds after its line, and what that
    /// wake cost (the streams, the credentials their repair asked VK for) stays for the next line.
    fn count_line(&self) -> Option<String> {
        let count = &self.count;
        if count.sleeps.load(Ordering::Relaxed) == 0 {
            return None;
        }
        let take = |counter: &AtomicU64| counter.swap(0, Ordering::Relaxed);
        let (sleeps, long, longest) = (take(&count.sleeps), take(&count.long_sleeps), take(&count.longest_secs));
        let (costly, lost) = (take(&count.costly_sleeps), take(&count.streams_lost));
        let (credentials, quota) = (take(&count.credentials), take(&count.quota_refusals));
        Some(format!(
            "[СОН] С прошлого включения экрана — снов: {sleeps}, из них дольше 5 минут: {long} (самый долгий {} мин \
             {} с), с потерей потоков: {costly}; потоков потеряно: {lost}; запросов кредов VK: {credentials}; отказов \
             VK по квоте: {quota}",
            longest / 60,
            longest % 60,
        ))
    }

    /// The app's WAKE: the screen came on. The count of the time it was off is said, and the tunnel is wanted.
    pub fn screen_on(&self) {
        if let Some(line) = self.count_line() {
            crate::log_error!("{line}");
        }
        self.asked("экран");
    }

    /// The app's RESUME: a network came back. The tunnel is wanted.
    pub fn network_back(&self) {
        self.asked("сеть");
    }

    fn asked(&self, cause: &str) {
        *self.asked_at.lock().unwrap_or_else(|poisoned| poisoned.into_inner()) = Some(crate::clock::Instant::now());
        self.want(cause);
    }

    /// Somebody wants the tunnel; `cause` goes to the log when that is news. Called for every packet the phone sends.
    #[inline]
    pub fn want(&self, cause: &str) {
        if self.wanted.load(Ordering::Relaxed) {
            return;
        }
        if !self.wanted.swap(true, Ordering::AcqRel) {
            if self.parked.load(Ordering::Acquire) != 0 {
                crate::log_error!("[СОН] Туннель нужен ({cause}): потоки восстанавливаются");
            }
            self.changed.notify_waiters();
        }
    }

    /// Resolves once the wish is there; false if `cancel` came first.
    pub(crate) async fn wait(&self, cancel: &CancellationToken) -> bool {
        if self.is_wanted() {
            return true;
        }
        struct Parked<'a>(&'a AtomicUsize);
        impl Drop for Parked<'_> {
            fn drop(&mut self) {
                self.0.fetch_sub(1, Ordering::AcqRel);
            }
        }
        if self.parked.fetch_add(1, Ordering::AcqRel) == 0 {
            crate::log_error!("[СОН] Потоки ждут, пока туннель понадобится");
        }
        let _parked = Parked(&self.parked);
        loop {
            let notified = self.changed.notified();
            tokio::pin!(notified);
            notified.as_mut().enable();
            if self.is_wanted() {
                return true;
            }
            tokio::select! {
                _ = cancel.cancelled() => return false,
                _ = notified.as_mut() => {},
            }
        }
    }

    /// Resolves when the wish comes or goes: STATS says so at once.
    pub async fn changed(&self) {
        self.changed.notified().await;
    }

    /// Card p3-server-gone (the verify's V1): [`Self::wait`] for a watcher, which is no stream — resolves once the wish is
    /// there (one between the caller's look and this call too), counted as no parked stream, so it says no «[СОН] Потоки
    /// ждут…» and no «…потоки восстанавливаются» for streams that are all alive.
    pub(crate) async fn wanted(&self) {
        loop {
            let notified = self.changed.notified();
            tokio::pin!(notified);
            notified.as_mut().enable();
            if self.is_wanted() {
                return;
            }
            notified.await;
        }
    }

    /// Tests: the streams waiting for the wish.
    #[cfg(test)]
    pub(crate) fn parked_now(&self) -> usize {
        self.parked.load(Ordering::Acquire)
    }
}

pub struct WorkerStartPacer {
    next: Mutex<Instant>,
    interval: Duration,
}

impl WorkerStartPacer {
    pub fn new(interval: Duration) -> Self {
        Self {
            next: Mutex::new(Instant::now()),
            interval,
        }
    }

    async fn wait(&self, cancel: &CancellationToken) -> bool {
        let mut next = tokio::select! {
            biased;
            _ = cancel.cancelled() => return false,
            next = self.next.lock() => next,
        };
        let scheduled = (*next).max(Instant::now());
        tokio::select! {
            biased;
            _ = cancel.cancelled() => false,
            _ = tokio::time::sleep_until(scheduled) => {
                *next = scheduled + jittered(self.interval);
                true
            },
        }
    }
}

fn jittered(interval: Duration) -> Duration {
    use rand::RngExt;
    let micros = u64::try_from(interval.as_micros()).unwrap_or(u64::MAX);
    Duration::from_micros(rand::rng().random_range(micros / 2..=micros.saturating_add(micros / 2)))
}

/// Waits up to STOP_DRAIN for `tasks` to end by themselves, before they are dropped.
async fn drain_on_stop<T: 'static>(tasks: &mut tokio::task::JoinSet<T>) {
    let _ = tokio::time::timeout(STOP_DRAIN, async {
        while tasks.join_next().await.is_some() {}
    })
    .await;
}

struct ConfigFlightGuard {
    in_flight: Arc<AtomicBool>,
    acquired: bool,
}

impl ConfigFlightGuard {
    fn acquire(sent: &AtomicBool, in_flight: Arc<AtomicBool>) -> Self {
        let acquired = !sent.load(Ordering::Acquire)
            && in_flight
                .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
                .is_ok();
        Self {
            in_flight,
            acquired,
        }
    }
}

impl Drop for ConfigFlightGuard {
    fn drop(&mut self) {
        if self.acquired {
            self.in_flight.store(false, Ordering::Release);
        }
    }
}

pub async fn run_groups(context: Arc<GroupContext>) {
    let hash_count = context.params.hashes.len();
    if hash_count == 0 {
        return;
    }
    let availability: Vec<_> = (0..hash_count)
        .map(|_| Arc::new(HashAvailability::new(&context.cancel)))
        .collect();
    let mut credentials_by_hash: Vec<Vec<Arc<GroupCredentials>>> =
        (0..hash_count).map(|_| Vec::new()).collect();
    let mut next_credential_id = 1usize;

    let mut get_group_credentials = |group_index: usize, hash_index: usize| -> Arc<GroupCredentials> {
        let group_index_for_hash = group_index / hash_count;
        let cohort_index = credential_cohort_index(group_index_for_hash);
        while credentials_by_hash[hash_index].len() <= cohort_index {
            credentials_by_hash[hash_index].push(Arc::new(GroupCredentials {
                credential_id: next_credential_id,
                hash: context.params.hashes[hash_index].clone(),
                context: context.clone(),
                state: tokio::sync::Mutex::new(CredentialCache::new(context.params.account_entry)),
                fetch_gate: tokio::sync::Mutex::new(()),
                failures: AtomicUsize::new(0),
                replacing: Default::default(),
                availability: availability[hash_index].clone(),
            }));
            next_credential_id = next_credential_id.saturating_add(1);
        }
        credentials_by_hash[hash_index][cohort_index].clone()
    };

    let mut tasks = tokio::task::JoinSet::<usize>::new();
    let mut table = GroupTable::new(context.params.account_entry, hash_count);

    // one pass: a dead link hands its group the last assigned group's link (K10) — before a group's end is read, so a
    // group that ended on a dead link is known to have a new one — then the groups the target needs start
    let mut pass = |table: &mut GroupTable, tasks: &mut tokio::task::JoinSet<usize>, ended: Option<usize>| {
        let unavailable: Vec<bool> = availability
            .iter()
            .map(|hash| hash.unavailable.load(Ordering::Acquire))
            .collect();
        let moved = table.links_died(&unavailable);
        for group_index in &moved.cancel {
            table.cancel(*group_index);
        }
        if let Some(group_index) = ended {
            table.ended(group_index);
        }
        if moved.changed {
            crate::log_error!(
                "[ГРУППЫ] Ссылка не работает: её потоки переходят на рабочую, ссылок в работе {}",
                table.assigned()
            );
            crate::stream_demand::links(context.params.group_size * table.assigned());
        }
        let target = context.params.workers.load(Ordering::Acquire);
        for (group_index, hash_index) in table.to_start(target, context.params.group_size) {
            let group_id = group_index + 1;
            let group_creds = get_group_credentials(group_index, hash_index);
            let group_context = context.clone();
            let group_cancel = context.cancel.child_token();
            table.started(group_index, hash_index, group_cancel.clone());
            tasks.spawn(async move {
                run_group(group_id, group_context, group_creds, group_cancel).await;
                group_index
            });
        }
    };

    pass(&mut table, &mut tasks, None);

    loop {
        tokio::select! {
            biased;
            _ = context.cancel.cancelled() => break,
            _ = context.scale_notify.notified() => pass(&mut table, &mut tasks, None),
            result = tasks.join_next(), if !tasks.is_empty() => {
                let ended = match result {
                    Some(Ok(group_index)) => Some(group_index),
                    Some(Err(error)) => {
                        crate::log_error!("[СУПЕРВИЗОР] Задача группы завершилась аварийно: {error}");
                        None
                    }
                    None => None,
                };
                // a dead link's group ended, or a group handed its link over: a notify that came while a branch ran is
                // lost (B4), so look again here
                if context.cancel.is_cancelled() {
                    if let Some(group_index) = ended {
                        table.ended(group_index);
                    }
                } else {
                    pass(&mut table, &mut tasks, ended);
                }
                if !context.cancel.is_cancelled() && tasks.is_empty() {
                    break;
                }
            }
        }
    }
    drain_on_stop(&mut tasks).await;
}

async fn run_group(
    group_id: usize,
    context: Arc<GroupContext>,
    group_creds: Arc<GroupCredentials>,
    group_cancel: CancellationToken,
) {
    if !context.paused.wait_until_resumed(&group_cancel).await {
        return;
    }
    let mut workers = tokio::task::JoinSet::<usize>::new();
    let mut spawned_worker_ids = std::collections::HashSet::new();

    let spawn_workers = |workers: &mut tokio::task::JoinSet<usize>,
                         spawned: &mut std::collections::HashSet<usize>| {
        let total_workers = context.params.workers.load(Ordering::Acquire);
        for id in group_worker_ids(group_id, total_workers, context.params.group_size) {
            if spawned.insert(id) {
                let worker_context = context.clone();
                let worker_creds = group_creds.clone();
                let worker_cancel = group_cancel.clone();
                workers.spawn(async move {
                    let result = tokio::spawn(supervise_worker(
                        id,
                        worker_context,
                        worker_creds,
                        worker_cancel,
                    ))
                    .await;
                    if let Err(error) = result {
                        crate::log_error!(
                            "[ГРУППА #{group_id}][ВОРКЕР #{id}] Супервизор завершился аварийно: {error}"
                        );
                    }
                    id
                });
            }
        }
    };

    spawn_workers(&mut workers, &mut spawned_worker_ids);

    loop {
        tokio::select! {
            biased;
            _ = group_cancel.cancelled() => break,
            _ = context.cancel.cancelled() => break,
            _ = context.scale_notify.notified() => {
                spawn_workers(&mut workers, &mut spawned_worker_ids);
            }
            result = workers.join_next(), if !workers.is_empty() => {
                match result {
                    Some(Ok(id)) => {
                        spawned_worker_ids.remove(&id);
                        let total_workers = context.params.workers.load(Ordering::Acquire);
                        if !group_cancel.is_cancelled()
                            && !context.cancel.is_cancelled()
                            && id <= total_workers
                            && !group_creds.is_unavailable()
                        {
                            spawn_workers(&mut workers, &mut spawned_worker_ids);
                        }
                    }
                    Some(Err(error)) => {
                        crate::log_error!("[ГРУППА #{group_id}] Задача воркера завершилась аварийно: {error}");
                    }
                    None => {}
                }
                if !group_cancel.is_cancelled()
                    && !context.cancel.is_cancelled()
                    && workers.is_empty()
                    && group_creds.is_unavailable()
                {
                    crate::log_error!("[ГРУППА #{group_id}] Credentials недоступны, группа остановлена");
                    break;
                }
            }
        }
    }
    drain_on_stop(&mut workers).await;
}

struct HashAvailability {
    unavailable: AtomicBool,
    cancel: CancellationToken,
}

impl HashAvailability {
    fn new(parent_cancel: &CancellationToken) -> Self {
        Self {
            unavailable: AtomicBool::new(false),
            cancel: parent_cancel.child_token(),
        }
    }

    fn mark_unavailable(&self) {
        self.unavailable.store(true, Ordering::Release);
        self.cancel.cancel();
    }
}

pub struct GroupCredentials {
    pub credential_id: usize,
    pub hash: String,
    pub context: Arc<GroupContext>,
    state: tokio::sync::Mutex<CredentialCache>,
    fetch_gate: tokio::sync::Mutex<()>,
    failures: AtomicUsize,
    replacing: std::sync::Mutex<Replacing>,
    availability: Arc<HashAvailability>,
}

/// Card p3-one-group: the other logins a silent group asked for ([`GroupCredentials::replace_silent`]).
#[derive(Default)]
struct Replacing {
    asked: u32,
    next: Option<tokio::time::Instant>,
}

struct CachedCredentials {
    value: TurnCredentials,
    generation: u64,
    /// card p3-silent-start: the change that brought them (0: none did)
    login: u32,
    /// card p3-one-group: whether any stream had a session through them (card p3-relay-later: how often
    /// the run had lost its server by then), and the handshakes nobody answered until then
    answered: Option<u32>,
    silent: usize,
    allocation_attempts: usize,
    allocation_mismatches: usize,
}

#[derive(Clone)]
struct CredentialLease {
    value: TurnCredentials,
    generation: u64,
    /// card p3-silent-start: the change that brought them (0: none did)
    login: u32,
}

#[derive(Default)]
struct CredentialCache {
    current: Option<CachedCredentials>,
    quota_blocked: Option<TurnCredentials>,
    next_generation: u64,
    quota_retries: usize,
    /// account entry: the set is kept (`RuntimeParams::account_entry`)
    held: bool,
}

enum QuotaRotation {
    Rotated(Duration),
    /// account entry: the account's 10 on that call are in use (M13: dropped allocations hold them up to 600 s);
    /// the stream waits and tries again on the same set
    Held(Duration),
    Replaced,
}

enum AllocationMismatch {
    RetryCurrent,
    Rotated,
    Replaced,
}

impl CredentialCache {
    fn new(held: bool) -> Self {
        Self {
            held,
            ..Self::default()
        }
    }

    fn reserve(&mut self) -> Option<CredentialLease> {
        if !self.held
            && self
                .current
                .as_ref()
                .is_some_and(|cached| cached.allocation_attempts >= WORKERS_PER_CREDENTIAL)
        {
            self.current = None;
        }
        let cached = self.current.as_mut()?;
        cached.allocation_attempts = cached.allocation_attempts.saturating_add(1);
        Some(CredentialLease {
            value: cached.value.clone(),
            generation: cached.generation,
            login: cached.login,
        })
    }

    fn store(&mut self, credentials: TurnCredentials) -> bool {
        if self
            .quota_blocked
            .as_ref()
            .is_some_and(|blocked| same_turn_credentials(blocked, &credentials))
            && self.quota_retries < 2
        {
            return false;
        }
        self.quota_blocked = None;
        self.next_generation = self.next_generation.saturating_add(1).max(1);
        self.current = Some(CachedCredentials {
            value: credentials,
            generation: self.next_generation,
            login: 0,
            answered: None,
            silent: 0,
            allocation_attempts: 0,
            allocation_mismatches: 0,
        });
        true
    }

    /// Card p3-silent-start: logins the change `login` brought.
    fn store_changed(&mut self, credentials: TurnCredentials, login: u32) -> bool {
        let stored = self.store(credentials);
        if stored && let Some(cached) = self.current.as_mut() {
            cached.login = login;
        }
        stored
    }

    fn record_allocation(&mut self, lease: &CredentialLease) {
        if let Some(cached) = self.current.as_mut()
            && cached.generation == lease.generation
            && same_turn_credentials(&cached.value, &lease.value)
        {
            cached.allocation_mismatches = 0;
            self.quota_retries = 0;
        }
    }

    /// Card p3-one-group: the lease's logins, while they are the group's still and never gave a stream a session — or gave one
    /// before the run last lost its server (card p3-relay-later): this relay may be what it lost.
    fn never_answered(&mut self, lease: &CredentialLease) -> Option<&mut CachedCredentials> {
        let losses = crate::server_watch::losses();
        self.current.as_mut().filter(|cached| cached.generation == lease.generation && cached.answered != Some(losses))
    }

    /// Card p3-relay-later: the lease's relay went silent: its logins count as never answered until they are again.
    fn relay_went_silent(&mut self, lease: &CredentialLease) {
        if let Some(cached) = self.current.as_mut().filter(|cached| cached.generation == lease.generation) {
            cached.answered = Some(UNPROVEN);
            cached.silent = 0;
        }
    }

    /// Whether the lease's logins worked and are unproven since: their relay may be silent to the phone too.
    fn worked_before(&mut self, lease: &CredentialLease) -> bool {
        self.never_answered(lease).is_some_and(|cached| cached.answered.is_some())
    }

    fn release(&mut self, lease: &CredentialLease) {
        if let Some(cached) = self.current.as_mut()
            && cached.generation == lease.generation
            && same_turn_credentials(&cached.value, &lease.value)
        {
            cached.allocation_attempts = cached.allocation_attempts.saturating_sub(1);
        }
    }

    fn invalidate(&mut self, lease: &CredentialLease) -> bool {
        if self.current.as_ref().is_some_and(|cached| {
            cached.generation == lease.generation
                && same_turn_credentials(&cached.value, &lease.value)
        }) {
            self.current = None;
            return true;
        }
        false
    }

    fn rotate_after_quota(&mut self, lease: &CredentialLease) -> QuotaRotation {
        let Some(cached) = self.current.as_ref() else {
            return QuotaRotation::Replaced;
        };
        if cached.generation != lease.generation
            || !same_turn_credentials(&cached.value, &lease.value)
        {
            return QuotaRotation::Replaced;
        }
        if self.held {
            let delay = credential_failure_delay(self.quota_retries);
            self.quota_retries = self.quota_retries.saturating_add(1);
            return QuotaRotation::Held(delay);
        }
        let rejected = cached.value.clone();
        self.current = None;
        self.quota_blocked = Some(rejected);
        let delay = quota_rotation_delay(self.quota_retries);
        self.quota_retries = self.quota_retries.saturating_add(1);
        QuotaRotation::Rotated(delay)
    }

    fn next_quota_delay(&mut self) -> Duration {
        let delay = quota_rotation_delay(self.quota_retries);
        self.quota_retries = self.quota_retries.saturating_add(1);
        delay
    }

    fn retry_after_mismatch(&mut self, lease: &CredentialLease) -> AllocationMismatch {
        let Some(cached) = self.current.as_mut() else {
            return AllocationMismatch::Replaced;
        };
        if cached.generation != lease.generation
            || !same_turn_credentials(&cached.value, &lease.value)
        {
            return AllocationMismatch::Replaced;
        }
        if cached.allocation_mismatches == 0 || self.held {
            cached.allocation_mismatches = 1;
            return AllocationMismatch::RetryCurrent;
        }
        self.current = None;
        AllocationMismatch::Rotated
    }
}

impl GroupCredentials {
    fn is_unavailable(&self) -> bool {
        self.availability.unavailable.load(Ordering::Acquire)
    }

    fn cancellation_token(&self) -> CancellationToken {
        self.availability.cancel.clone()
    }

    async fn get(&self) -> Option<CredentialLease> {
        if self.is_unavailable() {
            return None;
        }
        if let Some(lease) = self.state.lock().await.reserve() {
            return Some(lease);
        }
        let credential_stream_id = credential_stream_id(self.credential_id);
        let _fetch = tokio::select! {
            _ = self.context.cancel.cancelled() => return None,
            _ = self.availability.cancel.cancelled() => return None,
            guard = self.fetch_gate.lock() => guard,
        };
        if let Some(lease) = self.state.lock().await.reserve() {
            return Some(lease);
        }
        let _guard = tokio::select! {
            _ = self.context.cancel.cancelled() => return None,
            _ = self.availability.cancel.cancelled() => return None,
            guard = self.context.credential_pacer.lock() => guard,
        };
        if self.is_unavailable() {
            return None;
        }
        let short_hash: String = self.hash.chars().take(8).collect();
        crate::log_error!(
            "[КРЕД #{}] Запрос (звонок: {short_hash}...)",
            self.credential_id
        );
        self.context.demand.credential_asked();
        let fetched = tokio::select! {
            _ = self.context.cancel.cancelled() => return None,
            _ = self.availability.cancel.cancelled() => return None,
            result = tokio::time::timeout(
                CREDENTIAL_FETCH_TIMEOUT,
                self.context.auth.get_credentials(&self.hash, credential_stream_id),
            ) => result.unwrap_or_else(|_| Err(anyhow::anyhow!(
                "VK не вернул credential за {CREDENTIAL_FETCH_TIMEOUT:?}"
            ))),
        };
        match fetched {
            Ok(creds) => {
                let server_addresses = creds.server_addresses.clone();
                let mut state = self.state.lock().await;
                if !state.store(creds) {
                    let delay = state.next_quota_delay();
                    drop(state);
                    crate::log_error!(
                        "[TURN][RETRY] VK вернул прежний credential после 486; новый запрос через {:?}",
                        delay
                    );
                    tokio::select! {
                        _ = self.context.cancel.cancelled() => return None,
                        _ = self.availability.cancel.cancelled() => return None,
                        _ = tokio::time::sleep(delay) => {}
                    }
                    return None;
                }
                drop(state);
                self.failures.store(0, Ordering::Relaxed);
                tokio::select! {
                    _ = self.context.cancel.cancelled() => return None,
                    _ = self.availability.cancel.cancelled() => return None,
                    _ = tokio::time::sleep(CREDENTIAL_POST_DELAY) => {}
                }
                crate::log_error!(
                    "[КРЕД #{}] OK, TURN: {:?}, до {} воркеров",
                    self.credential_id,
                    server_addresses,
                    WORKERS_PER_CREDENTIAL
                );
                self.context.events.progress("credentials");
                self.state.lock().await.reserve()
            }
            Err(error) => {
                if let Some(call) = error.downcast_ref::<CallUnavailable>() {
                    self.availability.mark_unavailable();
                    self.context.events.call_unavailable(&self.hash, call.code);
                    // «Динамически» on «По ссылкам» (review F3): the quiet streams move to a working link (run_groups)
                    self.context.scale_notify.notify_waiters();
                    return None;
                }
                let failures = self.failures.fetch_add(1, Ordering::Relaxed);
                let delay = if error.downcast_ref::<VkRateLimitError>().is_some() || failures >= 5 {
                    self.failures.store(0, Ordering::Relaxed);
                    Duration::from_secs(30)
                } else {
                    credential_failure_delay(failures)
                };
                crate::log_error!(
                    "[КРЕД #{}] Ошибка: {error:#}. Повторяем через {delay:?}...",
                    self.credential_id
                );
                tokio::select! {
                    _ = self.context.cancel.cancelled() => return None,
                    _ = self.availability.cancel.cancelled() => return None,
                    _ = tokio::time::sleep(delay) => {}
                }
                None
            }
        }
    }

    /// Card p3-silent-start: change `number` of the logins of a start nobody answers. It ends with the wait it is for: a server
    /// that answers meanwhile keeps the logins it answered through.
    async fn change(&self, number: u32) {
        let mut waiting = crate::server_watch::subscribe();
        let marks = tokio::select! {
            biased;
            _ = waiting.wait_for(|waiting| !*waiting) => return,
            marks = self.take_other(number, true, None) => marks,
        };
        if let Some(marks) = marks {
            crate::log_error!("[СЕРВЕР] Сервер не отвечает через этот звонок — взят другой ({marks})");
        }
    }

    /// Card p3-one-group: the run has its session through another group, and a handshake of this one got no answer. A group
    /// whose logins never gave a stream a session asks for others, on [`crate::server_watch::group_gap`]'s gaps for as long as it stays silent,
    /// its streams trying on with what it has.
    async fn replace_silent(&self, lease: &CredentialLease) {
        let params = &self.context.params;
        // a TURN server of the user's own choice carries every login
        if params.turn_host.is_some() || params.turn_ip_pool.is_custom() {
            return;
        }
        match self.state.lock().await.never_answered(lease) {
            Some(cached) => {
                cached.silent += 1;
                if cached.silent < SILENT_HANDSHAKES {
                    return;
                }
            }
            None => return,
        }
        if !self.context.demand.is_wanted() || self.context.paused.is_paused() {
            return;
        }
        {
            let mut replacing = self.replacing.lock().unwrap_or_else(|error| error.into_inner());
            let now = tokio::time::Instant::now();
            if replacing.next.is_some_and(|next| now < next) {
                return;
            }
            replacing.asked += 1;
            replacing.next = Some(now + crate::server_watch::group_gap(replacing.asked));
        }
        self.take_other(0, false, Some(lease)).await;
    }

    /// Card p3-one-group: a stream has its session through the lease's logins. Silent again on later ones, the group asks
    /// from the first gap.
    async fn answered(&self, lease: &CredentialLease) {
        if let Some(cached) = self.state.lock().await.never_answered(lease) {
            cached.answered = Some(crate::server_watch::losses());
            cached.silent = 0;
            *self.replacing.lock().unwrap_or_else(|error| error.into_inner()) = Replacing::default();
        }
    }

    /// Other logins for the group, asked for once and only while the tunnel is wanted and the run not paused; the group keeps
    /// what it has until they come, and whatever else the provider says ends, moves or stops nothing. The relays' marks when
    /// they came. `onward`: the call that carries the run is the one to leave. `silent`: only in place of these logins, if
    /// nobody was answered through them meanwhile.
    async fn take_other(&self, login: u32, onward: bool, silent: Option<&CredentialLease>) -> Option<String> {
        let fetch = async {
            let _fetch = self.fetch_gate.lock().await;
            let _one = self.context.credential_pacer.lock().await;
            self.context.demand.credential_asked();
            tokio::time::timeout(CREDENTIAL_FETCH_TIMEOUT, self.context.auth.other_credentials(self.credential_id, onward))
                .await
                .unwrap_or_else(|_| Err(anyhow::anyhow!("нет ответа за {CREDENTIAL_FETCH_TIMEOUT:?}")))
        };
        let fetched = tokio::select! {
            biased;
            _ = self.context.cancel.cancelled() => return None,
            _ = self.availability.cancel.cancelled() => return None,
            _ = self.unwanted() => return None,
            fetched = fetch => fetched,
        };
        match fetched {
            Ok(Some(credentials)) => {
                let marks = crate::session::relay_marks(&credentials.server_addresses, &self.context.params.password);
                let mut state = self.state.lock().await;
                if silent.is_some_and(|lease| state.never_answered(lease).is_none()) {
                    return None;
                }
                state.store_changed(credentials, login).then_some(marks)
            }
            Ok(None) => {
                crate::log_error!("[СЕРВЕР] Другого звонка нет: набор #{} остаётся прежним", self.credential_id);
                None
            }
            Err(error) => {
                crate::log_error!("[СЕРВЕР] Другой звонок не получен, набор #{} остаётся прежним: {error:#}", self.credential_id);
                None
            }
        }
    }

    /// The tunnel is not wanted, or the run is paused.
    async fn unwanted(&self) {
        while self.context.demand.is_wanted() && !self.context.paused.is_paused() {
            tokio::time::sleep(Duration::from_millis(250)).await;
        }
    }

    async fn invalidate(&self, lease: &CredentialLease) {
        let mut state = self.state.lock().await;
        if state.invalidate(lease) {
            crate::log_error!(
                "[КРЕД #{}] Невалиден, запрашиваем новый",
                self.credential_id
            );
        }
    }

    async fn record_allocation(&self, lease: &CredentialLease) {
        self.state.lock().await.record_allocation(lease);
    }

    async fn release_allocation(&self, lease: &CredentialLease) {
        self.state.lock().await.release(lease);
    }

    async fn rotate_after_quota(&self, lease: &CredentialLease) -> QuotaRotation {
        self.state.lock().await.rotate_after_quota(lease)
    }

    async fn retry_after_mismatch(&self, lease: &CredentialLease) -> AllocationMismatch {
        self.state.lock().await.retry_after_mismatch(lease)
    }
}

async fn supervise_worker(
    id: usize,
    context: Arc<GroupContext>,
    group_creds: Arc<GroupCredentials>,
    worker_cancel: CancellationToken,
) {
    let endpoint_cursor = Arc::new(AtomicUsize::new(0));
    loop {
        if worker_cancel.is_cancelled()
            || context.cancel.is_cancelled()
            || (id > context.params.workers.load(Ordering::Acquire)
                && id > crate::stream_demand::kept(context.params.configured_workers))
        {
            return;
        }
        let task = tokio::spawn(worker_loop(
            id,
            context.clone(),
            group_creds.clone(),
            endpoint_cursor.clone(),
            worker_cancel.clone(),
        ));
        match task.await {
            Ok(()) => {
                if worker_cancel.is_cancelled()
                    || context.cancel.is_cancelled()
                    || (id > context.params.workers.load(Ordering::Acquire)
                        && id > crate::stream_demand::kept(context.params.configured_workers))
                {
                    return;
                }
                tokio::select! {
                    _ = context.cancel.cancelled() => return,
                    _ = worker_cancel.cancelled() => return,
                    _ = tokio::time::sleep(Duration::from_millis(500)) => {}
                }
            }
            Err(error)
                if error.is_panic()
                    && !worker_cancel.is_cancelled()
                    && !context.cancel.is_cancelled() =>
            {
                crate::log_error!(
                    "[ВОРКЕР #{id}] Паника изолирована, перезапуск через 1 секунду: {error}"
                );
                tokio::select! {
                    _ = context.cancel.cancelled() => return,
                    _ = worker_cancel.cancelled() => return,
                    _ = tokio::time::sleep(Duration::from_secs(1)) => {}
                }
            }
            Err(error) => {
                if !worker_cancel.is_cancelled() && !context.cancel.is_cancelled() {
                    crate::log_error!("[ВОРКЕР #{id}] Задача отменена: {error}");
                }
                return;
            }
        }
    }
}

async fn worker_loop(
    id: usize,
    context: Arc<GroupContext>,
    group_creds: Arc<GroupCredentials>,
    endpoint_cursor: Arc<AtomicUsize>,
    worker_cancel: CancellationToken,
) {
    let mut attempt = 0usize;
    let mut fatal_streak = 0usize;
    loop {
        if worker_cancel.is_cancelled()
            || context.cancel.is_cancelled()
            || (id > context.params.workers.load(Ordering::Acquire)
                && id > crate::stream_demand::kept(context.params.configured_workers))
        {
            return;
        }
        if !context.paused.wait_until_resumed(&worker_cancel).await {
            return;
        }
        let credential_lease = loop {
            if group_creds.is_unavailable() {
                return;
            }
            // §1.9: after a sleep, no credential and no allocation until somebody wants the tunnel
            if !context.demand.wait(&worker_cancel).await {
                return;
            }
            if let Some(lease) = group_creds.get().await {
                break lease;
            }
            if worker_cancel.is_cancelled()
                || context.cancel.is_cancelled()
                || group_creds.is_unavailable()
            {
                return;
            }
        };
        if !context.start_pacer.wait(&worker_cancel).await {
            group_creds.release_allocation(&credential_lease).await;
            return;
        }
        if !context.paused.wait_until_resumed(&worker_cancel).await {
            group_creds.release_allocation(&credential_lease).await;
            return;
        }
        let config_guard = if id > 1 && !context.config_sent.load(Ordering::Acquire) {
            tokio::task::yield_now().await;
            ConfigFlightGuard::acquire(&context.config_sent, context.config_in_flight.clone())
        } else {
            ConfigFlightGuard::acquire(&context.config_sent, context.config_in_flight.clone())
        };
        let get_config = config_guard.acquired;
        let turn_endpoint_cursor = endpoint_cursor.fetch_add(1, Ordering::Relaxed);
        let credential_generation = context.repair.credential_generation(id);
        let (turn_host, turn_port) = match context.params.turn_ip_pool.select_target(id) {
            Some((host, port)) => (
                Some(host),
                port.or_else(|| context.params.turn_port.clone()),
            ),
            None => (
                context.params.turn_host.clone(),
                context.params.turn_port.clone(),
            ),
        };
        let target_turn_host = turn_host.clone();
        let session_config = SessionConfig {
            id,
            peer: context.params.peer,
            turn_host,
            turn_port,
            turn_transport: context.params.turn_transport,
            dpi_split: context.params.dpi_split,
            srtp_mode: context.params.srtp_mode,
            local_port: context.params.local_port.clone(),
            password: context.params.password.clone(),
            device_id: context.params.device_id.clone(),
            generation: context.params.generation,
            salt: context.params.salt.clone(),
            mode: context.params.mode,
            wrap_key: context.params.wrap_key,
            client_wrap_key: context.params.client_wrap_key,
            bind: context.params.bind.clone(),
            get_config,
            server_stream_repair: context.server_stream_repair.clone(),
            repair: context.repair.clone(),
            turn_endpoint_cursor,
            login: credential_lease.login,
            configured_workers: context.params.configured_workers,
        };
        let (ready_tx, mut ready_rx) = oneshot::channel();
        let answered = Arc::new(Notify::new());
        let (allocation_started_tx, mut allocation_started_rx) = oneshot::channel();
        let (allocation_tx, mut allocation_rx) = oneshot::channel();
        let session_cancel = worker_cancel.child_token();
        let creds_cancel = group_creds.cancellation_token();
        let mut session = Box::pin(run_session(
            session_config,
            credential_lease.value.clone(),
            SessionRuntime {
                dispatcher: context.dispatcher.clone(),
                pool: context.pool.clone(),
                stats: context.stats.clone(),
                events: context.events.clone(),
                config_tx: context.config_tx.clone(),
                config_delivery: get_config.then(|| ConfigDeliveryState {
                    sent: context.config_sent.clone(),
                    in_flight: context.config_in_flight.clone(),
                }),
                cancel: session_cancel.clone(),
                shutdown: context.shutdown.clone(),
                ready_tx: Some(ready_tx),
                answered: answered.clone(),
                allocation_started: Some(allocation_started_tx),
                allocation_ready: Some(allocation_tx),
                scale_notify: Some(context.scale_notify.clone()),
                target_workers: Some(context.params.workers.clone()),
                configured_workers: context.params.configured_workers,
            },
        ));
        let mut allocation_started_observed = false;
        let mut allocation_observed = false;
        let mut ready_observed = false;
        let mut was_ready = false;
        let mut creds_cancel_observed = false;
        let result = loop {
            tokio::select! {
                result = &mut session => break result,
                _ = creds_cancel.cancelled(), if !creds_cancel_observed => {
                    creds_cancel_observed = true;
                    session_cancel.cancel();
                }
                ready = &mut ready_rx, if !ready_observed => {
                    ready_observed = true;
                    if ready.is_ok() {
                        was_ready = true;
                        if let Some(sender) = &context.ready_credential_tx {
                            let _ = sender.send(group_creds.credential_id);
                        }
                    }
                }
                _ = answered.notified() => group_creds.answered(&credential_lease).await,
                _started = &mut allocation_started_rx, if !allocation_started_observed => {
                    allocation_started_observed = true;
                }
                allocated = &mut allocation_rx, if !allocation_observed => {
                    allocation_observed = true;
                    if allocated.is_ok() {
                        group_creds.record_allocation(&credential_lease).await;
                        context.events.network_recovered();
                        if let Some(host) = &target_turn_host {
                            context.params.turn_ip_pool.mark_healthy(host);
                        }
                    }
                }
            }
        };
        group_creds.release_allocation(&credential_lease).await;
        if was_ready {
            attempt = 0;
            fatal_streak = 0;
            // the night's record (§1.9): why a stream that worked before the sleep is gone after it
            if let Err(error) = &result
                && context.demand.stream_lost_to_sleep()
            {
                crate::log_error!("[СОН] Поток не пережил сон: {error:#}");
            }
        }
        drop(config_guard);
        let unwanted = id > context.params.workers.load(Ordering::Acquire)
            && id > crate::stream_demand::kept(context.params.configured_workers);
        if worker_cancel.is_cancelled()
            || context.cancel.is_cancelled()
            || unwanted
            || group_creds.is_unavailable()
        {
            if unwanted {
                // card p3-dynamic-streams (review F2): this stream's session may have left a route on the server
                crate::stream_demand::stray();
            }
            return;
        }
        if context.paused.is_paused() {
            continue;
        }
        // cards p3-server-gone, p3-silent-path: a stream of a run that waits for its server, or whose connection the network
        // forgot, takes a new allocation with the run's logins,
        // which is no failure of its own and no fault of the TURN host's
        if result.as_ref().err().is_some_and(crate::server_watch::is_renewal) {
            attempt = 0;
            if result.as_ref().err().is_some_and(crate::server_watch::left_a_silent_relay) {
                group_creds.state.lock().await.relay_went_silent(&credential_lease);
            }
            if let Some(number) = result.as_ref().err().and_then(crate::server_watch::wants_logins) {
                tokio::select! {
                    _ = worker_cancel.cancelled() => return,
                    _ = group_creds.change(number) => {}
                }
            }
            tokio::select! {
                _ = context.cancel.cancelled() => return,
                _ = worker_cancel.cancelled() => return,
                _ = tokio::time::sleep(Duration::from_millis(100 + rand::random::<u64>() % 201)) => {}
            }
            continue;
        }
        // card p3-one-group: no answer, while the run has its session through another stream; card p3-relay-later: nor one of
        // the relay itself, where these logins worked before
        let relay_silent = !was_ready
            && result.as_ref().err().is_some_and(|error| is_transport_timeout(&error.to_string().to_ascii_lowercase()))
            && !context.dispatcher.streams().is_empty()
            && group_creds.state.lock().await.worked_before(&credential_lease);
        if relay_silent || result.as_ref().err().is_some_and(|error| error.downcast_ref::<crate::session::ServerSilent>().is_some()) {
            tokio::select! {
                _ = worker_cancel.cancelled() => return,
                _ = group_creds.replace_silent(&credential_lease) => {}
            }
        }
        let mut delay = worker_retry_delay(attempt.max(1));
        if let Err(error) = &result {
            let message = error.to_string();
            let lower = message.to_ascii_lowercase();
            if lower.contains("invalid_worker_count")
                || message.contains("превышен лимит потоков")
                || (id > context.params.workers.load(Ordering::Acquire)
                    && id > crate::stream_demand::kept(context.params.configured_workers))
            {
                return;
            }
            let is_repair = lower.contains("target_repair");
            let is_quota = is_turn_allocation_quota(error, &lower);
            if let (false, false, false, Some(host)) =
                (is_repair, is_quota, was_ready, &target_turn_host)
            {
                context.params.turn_ip_pool.mark_failed(host);
            }
            let tcp_stream_reset = context.params.turn_transport == TurnTransportMode::TcpTls
                && is_remote_tcp_stream_reset(error, &lower);
            if context.params.turn_transport == TurnTransportMode::TcpTls && !tcp_stream_reset {
                let phase = if was_ready {
                    "активная аллокация завершилась"
                } else {
                    "создание аллокации завершилось"
                };
                crate::log_error!("[TURN][TCP] {phase}: {error:#}");
            }
            if lower.contains("target_repair") {
                attempt = 0;
                delay = Duration::from_millis(50 + rand::random::<u64>() % 151);
                if context.repair.credential_generation(id) > credential_generation {
                    group_creds.invalidate(&credential_lease).await;
                }
                crate::log_error!("[ВОРКЕР #{id}] Repair: пересоздаём поток");
                tokio::select! {
                    _ = context.cancel.cancelled() => return,
                    _ = worker_cancel.cancelled() => return,
                    _ = tokio::time::sleep(delay) => {}
                }
                continue;
            }
            if lower.contains("turn channel rebind retry exhausted")
                || lower.contains("turn allocation entered destroying unexpectedly")
            {
                attempt = 0;
                delay = Duration::from_millis(50 + rand::random::<u64>() % 151);
                tokio::select! {
                    _ = context.cancel.cancelled() => return,
                    _ = worker_cancel.cancelled() => return,
                    _ = tokio::time::sleep(delay) => {}
                }
                continue;
            }
            attempt = attempt.saturating_add(1);
            delay = worker_retry_delay(attempt);
            let credentials_invalid = should_invalidate_turn_credentials(error, &lower);
            if credentials_invalid {
                group_creds.invalidate(&credential_lease).await;
                attempt = 0;
                delay = Duration::from_millis(100 + rand::random::<u64>() % 51);
            }
            if is_turn_allocation_quota(error, &lower) {
                match group_creds.rotate_after_quota(&credential_lease).await {
                    QuotaRotation::Rotated(quota_delay) => {
                        context.demand.quota_refused();
                        attempt = 0;
                        delay = quota_delay;
                        crate::log_error!(
                            "[TURN][RETRY] Квота Allocate у креда #{}; обновляем cohort до {} потоков через {:?}",
                            group_creds.credential_id,
                            WORKERS_PER_CREDENTIAL,
                            delay
                        );
                    }
                    QuotaRotation::Held(quota_delay) => {
                        context.demand.quota_refused();
                        attempt = 0;
                        delay = quota_delay;
                        crate::log_error!(
                            "[TURN][RETRY] Квота Allocate у звонка креда #{} занята (аккаунт); повтор через {:?}",
                            group_creds.credential_id,
                            delay
                        );
                    }
                    QuotaRotation::Replaced => {
                        attempt = 0;
                        delay = Duration::from_millis(50 + rand::random::<u64>() % 151);
                    }
                }
            } else if is_turn_allocation_mismatch(error, &lower) {
                match group_creds.retry_after_mismatch(&credential_lease).await {
                    AllocationMismatch::RetryCurrent => {
                        attempt = 0;
                        delay = Duration::from_millis(50 + rand::random::<u64>() % 51);
                    }
                    AllocationMismatch::Rotated => {
                        attempt = 0;
                        delay = Duration::from_millis(100 + rand::random::<u64>() % 51);
                        crate::log_error!(
                            "[TURN][RETRY] Allocation mismatch у креда #{}; обновляем cohort",
                            group_creds.credential_id
                        );
                    }
                    AllocationMismatch::Replaced => {
                        attempt = 0;
                        delay = Duration::from_millis(50 + rand::random::<u64>() % 51);
                    }
                }
            } else if credentials_invalid {
                crate::log_error!(
                    "[TURN][RETRY] Аутентификация у креда #{} исчерпана; обновляем cohort",
                    group_creds.credential_id
                );
            } else if tcp_stream_reset {
                delay = tcp_stream_retry_delay(attempt);
                crate::log_error!(
                    "[TURN][TCP] Удалённая сторона закрыла TCP-поток; восстановление через {:?}",
                    delay
                );
            } else if let Some(refused) = server_refused(error) {
                fatal_streak = fatal_streak.saturating_add(1);
                delay = fatal_retry_delay(fatal_streak);
                crate::log_error!("[ВОРКЕР #{id}] {refused}, повтор через {delay:?}");
            } else if is_local_network_down(error) {
                context.events.network_timeout();
                delay = Duration::from_millis(250 + rand::random::<u64>() % 751);
                if let Some(count) = NETWORK_RECOVERY_LOG.observe(recovery_now_ms()) {
                    crate::log_error!(
                        "[СЕТЬ][RETRY] Локальный маршрут недоступен, {count} попыток восстановления"
                    );
                }
            } else {
                if is_transport_timeout(&lower) {
                    context.events.network_timeout();
                }
                if message.contains("FATAL_AUTH")
                    || message.contains("FATAL_PROTOCOL")
                    || message.contains("хеш мёртв")
                {
                    fatal_streak = fatal_streak.saturating_add(1);
                    delay = fatal_retry_delay(fatal_streak);
                    let display_message = message
                        .replace("FATAL_AUTH", "AUTH_RETRY")
                        .replace("FATAL_PROTOCOL", "PROTOCOL_RETRY");
                    crate::log_error!(
                        "[ВОРКЕР #{id}] Ошибка подключения, изолированный повтор через {:?}: {display_message}",
                        delay
                    );
                } else if lower.contains("wrap_auth_timeout") {
                    if let Some(count) = WRAP_TIMEOUT_RECOVERY_LOG.observe(recovery_now_ms()) {
                        crate::log_error!(
                            "[HANDSHAKE][RETRY] WRAP_AUTH_TIMEOUT, {count} попыток восстановления"
                        );
                    }
                } else if lower.contains("getconf") && lower.contains("timeout") {
                    if let Some(count) = GETCONF_TIMEOUT_RECOVERY_LOG.observe(recovery_now_ms()) {
                        crate::log_error!(
                            "[GETCONF][RETRY] Нет подтверждения, {count} попыток восстановления"
                        );
                    }
                } else if lower.contains("turn ") && lower.contains("transaction timeout") {
                    if let Some(count) = TURN_TIMEOUT_RECOVERY_LOG.observe(recovery_now_ms()) {
                        crate::log_error!(
                            "[TURN][RETRY] Нет ответа на служебную транзакцию, {count} попыток восстановления"
                        );
                    }
                } else if lower.contains("turn ") {
                    crate::log_error!("[ВОРКЕР #{id}] [TURN][RETRY] Попытка {attempt}: {message}");
                } else {
                    crate::log_error!("[ВОРКЕР #{id}] Ошибка (попытка {attempt}): {message}");
                }
                if lower.contains("getconf") {
                    delay = worker_retry_delay(attempt).min(Duration::from_secs(1));
                }
                if lower.contains("error 29") || lower.contains("cannot create socket") {
                    delay = Duration::from_secs(2 + rand::random::<u64>() % 3);
                    crate::log_error!(
                        "[ВОРКЕР #{id}] [СЕТЬ][RETRY] Временная ошибка сокета, пересоздаём транспорт через {:?}: {message}",
                        delay
                    );
                }
            }
        }
        tokio::select! {
            _ = context.cancel.cancelled() => return,
            _ = worker_cancel.cancelled() => return,
            _ = tokio::time::sleep(delay) => {}
        }
    }
}

fn worker_retry_delay(attempt: usize) -> Duration {
    worker_retry_delay_with_jitter(attempt, rand::random::<u64>() % 251)
}

fn worker_retry_delay_with_jitter(attempt: usize, jitter_ms: u64) -> Duration {
    let shift = attempt.saturating_sub(1).min(4) as u32;
    let base_ms = 250u64.saturating_mul(1u64 << shift).min(4_000);
    Duration::from_millis(base_ms.saturating_add(jitter_ms.min(250)))
}

fn fatal_retry_delay(streak: usize) -> Duration {
    fatal_retry_delay_with_jitter(streak, rand::random::<u64>() % 1_000)
}

fn fatal_retry_delay_with_jitter(streak: usize, jitter_ms: u64) -> Duration {
    let shift = streak.saturating_sub(1).min(6) as u32;
    let base_ms = (FATAL_RETRY_BASE.as_millis() as u64).saturating_mul(1u64 << shift);
    let cap_ms = FATAL_RETRY_CAP.as_millis() as u64;
    Duration::from_millis(base_ms.saturating_add(jitter_ms.min(1_000)).min(cap_ms))
}

fn tcp_stream_retry_delay(attempt: usize) -> Duration {
    quota_rotation_delay(attempt.saturating_sub(1))
}

fn quota_rotation_delay(attempt: usize) -> Duration {
    Duration::from_millis(match attempt {
        0 => 100,
        1 => 300,
        2 => 500,
        3 => 800,
        _ => 1_500,
    })
}

fn turn_allocate_stun_code(error: &anyhow::Error) -> Option<i32> {
    error.chain().find_map(|cause| {
        cause
            .downcast_ref::<TurnAllocateError>()
            .and_then(TurnAllocateError::stun_code)
    })
}

fn turn_stun_code(error: &anyhow::Error) -> Option<i32> {
    error.chain().find_map(|cause| {
        cause
            .downcast_ref::<TurnRequestError>()
            .map(TurnRequestError::stun_code)
    })
}

fn is_turn_allocation_quota(error: &anyhow::Error, message: &str) -> bool {
    turn_allocate_stun_code(error) == Some(486)
        || (message.contains("turn allocate")
            && [
                "stun error 486",
                "allocation quota reached",
                "quota reached",
            ]
            .iter()
            .any(|marker| message.contains(marker)))
}

fn is_turn_allocation_mismatch(error: &anyhow::Error, message: &str) -> bool {
    match turn_stun_code(error) {
        Some(437) => true,
        Some(400) => message.contains("channelbind"),
        _ => {
            message.contains("stun error 437")
                || (message.contains("stun error 400") && message.contains("channelbind"))
        }
    }
}

fn should_invalidate_turn_credentials(error: &anyhow::Error, message: &str) -> bool {
    if let Some(stun_code) = turn_stun_code(error) {
        return matches!(stun_code, 401 | 438 | 441);
    }
    message.contains("turn ")
        && [
            "stun error 401",
            "stun error 438",
            "stun error 441",
            "unauthorized",
            "wrong credential",
            "authentication failed",
        ]
        .iter()
        .any(|marker| message.contains(marker))
}

fn same_turn_credentials(left: &TurnCredentials, right: &TurnCredentials) -> bool {
    left.username == right.username
        && left.password == right.password
        && left.server_addresses == right.server_addresses
}

/// The server's alert that ended the stream's handshake: a full server or a hello it refuses — a refusal that lasts, so
/// the stream waits the long retry (5 s, doubled to 5 min), as for a refused password, where it started over at once.
fn server_refused(error: &anyhow::Error) -> Option<&crate::session::ServerRefusedHandshake> {
    error.chain().find_map(|cause| cause.downcast_ref())
}

fn is_local_network_down(error: &anyhow::Error) -> bool {
    for cause in error.chain() {
        if let Some(io_error) = cause.downcast_ref::<std::io::Error>()
            && matches!(
                io_error.raw_os_error(),
                Some(100 | 101 | 113 | 10_050 | 10_051 | 10_065)
            )
        {
            return true;
        }
    }
    let message = format!("{error:#}").to_ascii_lowercase();
    [
        "network is unreachable",
        "network is down",
        "no route to host",
        "no route to network",
        "enetunreach",
        "enetdown",
        "ehostunreach",
    ]
    .iter()
    .any(|marker| message.contains(marker))
        || [100, 101, 113, 10_050, 10_051, 10_065]
            .into_iter()
            .any(|code| contains_os_error_code(&message, code))
}

fn is_remote_tcp_stream_reset(error: &anyhow::Error, message: &str) -> bool {
    error.chain().any(|cause| {
        cause
            .downcast_ref::<std::io::Error>()
            .is_some_and(|io_error| {
                matches!(
                    io_error.kind(),
                    std::io::ErrorKind::ConnectionReset
                        | std::io::ErrorKind::ConnectionAborted
                        | std::io::ErrorKind::BrokenPipe
                )
            })
    }) || [
        "connection reset by peer",
        "connection aborted",
        "broken pipe",
    ]
    .iter()
    .any(|marker| message.contains(marker))
}

fn is_transport_timeout(message: &str) -> bool {
    [
        "transaction timeout",
        "request timeout",
        "i/o timeout",
        "timed out",
        "deadline has elapsed",
    ]
    .iter()
    .any(|marker| message.contains(marker))
}

fn contains_os_error_code(message: &str, code: i32) -> bool {
    let needle = format!("os error {code}");
    message.match_indices(&needle).any(|(index, _)| {
        message[index + needle.len()..]
            .chars()
            .next()
            .is_none_or(|character| !character.is_ascii_digit())
    })
}

/// The links a run is given, by kind (card p3-teams-links, plan CALL-PROVIDERS §13 C1): VK call hashes, which only an
/// account joins, and VK Teams links, which guests join — told apart by the host (`vk_teams::link_code`) and each kept
/// whole. One list carries both (`CSQTT_VK_HASHES`); a core before this card dropped a Teams link (`normalize_hash`).
#[derive(Debug, Default, PartialEq, Eq)]
pub struct CallLinks {
    pub vk: Vec<String>,
    pub teams: Vec<String>,
    /// Dion rooms (card p3-dion), whole (`https://dion.vc/event/<slug>`, `dion::link_slug`): guests join them
    pub dion: Vec<String>,
}

/// At most this many of each kind (the VK hashes' cap of the run, `MAX_VK_HASHES`, and the same for Teams links).
pub const MAX_LINKS_OF_A_KIND: usize = 6;

pub fn parse_links(raw: &str) -> CallLinks {
    let mut teams: Vec<String> = Vec::new();
    let mut dion: Vec<String> = Vec::new();
    for token in raw.split([',', ';', '\n', '\r', '\t', ' ']) {
        if let Some(code) = crate::vk_teams::link_code(token) {
            let link = crate::vk_teams::link_of(code);
            if !teams.contains(&link) && teams.len() < MAX_LINKS_OF_A_KIND {
                teams.push(link);
            }
        } else if let Some(slug) = crate::dion::link_slug(token) {
            let link = crate::dion::link_of(slug);
            if !dion.contains(&link) && dion.len() < MAX_LINKS_OF_A_KIND {
                dion.push(link);
            }
        }
    }
    let mut vk = parse_hashes(raw);
    vk.truncate(MAX_LINKS_OF_A_KIND);
    CallLinks { vk, teams, dion }
}

pub fn parse_hashes(raw: &str) -> Vec<String> {
    let mut seen = HashSet::new();
    raw.split([',', ';', '\n', '\r', '\t', ' '])
        .filter_map(normalize_hash)
        .filter(|hash| seen.insert(hash.clone()))
        .collect()
}

fn normalize_hash(input: &str) -> Option<String> {
    let mut value = input.trim().trim_matches(['<', '>', '"', '\'']).to_owned();
    if value.is_empty() {
        return None;
    }
    let lower = value.to_ascii_lowercase();
    if let Some(index) = lower.find("/call/join/") {
        value = value[index + "/call/join/".len()..].to_owned();
    } else if lower.starts_with("http://") || lower.starts_with("https://") {
        return None;
    }
    if let Some(index) = value.find(['?', '#', '/']) {
        value.truncate(index);
    }
    let value = value.trim().trim_matches('/');
    (!value.is_empty()).then(|| value.to_owned())
}

/// The groups a target of [target_total] streams needs, [group_size] streams a group. Under account entry («По хешам»)
/// never more than one a hash: the server floors a request below 3 streams to 3, and a second group for a hash would take
/// a set of its own — another join of the same account into the same call (the review's F2 of p3-vk-account-entry).
fn groups_for(target_total: usize, group_size: usize, hash_count: usize, account_entry: bool) -> usize {
    let needed = target_total.div_ceil(group_size.max(1));
    if account_entry { needed.min(hash_count) } else { needed }
}

/// Card p3-dynamic-streams, review B7 (K10): which link each group runs on, and which groups run. Under account entry
/// («По ссылкам») a group's stream numbers belong to the working links, not to a fixed link: when a link dies, its group
/// takes the link of the last assigned group, which is let go of ([`hand_over`]) — so the numbers in use stay 1..n ×
/// the working links, the server's stream limit (which refuses a number above it) counts only streams that can run, and
/// the quiet group (the first) is always on a working link. One group a link at any moment: a group starts only when no
/// running group holds its link. Other ways: group *g* on link *g* mod the links, as before.
struct GroupTable {
    account_entry: bool,
    hash_count: usize,
    /// account entry: each group index's link; the assigned ones are always the first
    links: Vec<Option<usize>>,
    /// account entry: the links already handed over
    handled: Vec<bool>,
    /// the groups started and not to start again, with the link each was started on
    started: std::collections::HashMap<usize, usize>,
    /// the running groups' cancels
    running: std::collections::HashMap<usize, CancellationToken>,
}

/// What a pass of [`GroupTable::links_died`] changed: the groups to cancel (their link was handed over), and whether the
/// assignment moved at all.
struct HandedOver {
    cancel: Vec<usize>,
    changed: bool,
}

impl GroupTable {
    fn new(account_entry: bool, hash_count: usize) -> Self {
        Self {
            account_entry,
            hash_count,
            links: (0..hash_count).map(Some).collect(),
            handled: vec![false; hash_count],
            started: std::collections::HashMap::new(),
            running: std::collections::HashMap::new(),
        }
    }

    /// The groups that have a link: every link under account entry while it works.
    fn assigned(&self) -> usize {
        if self.account_entry { self.links.iter().flatten().count() } else { self.hash_count }
    }

    fn link_of(&self, group_index: usize) -> Option<usize> {
        if self.account_entry {
            self.links.get(group_index).copied().flatten()
        } else {
            Some(group_hash_index(group_index, self.hash_count))
        }
    }

    /// Links newly unavailable: each hands its group over once.
    fn links_died(&mut self, unavailable: &[bool]) -> HandedOver {
        let mut moved = HandedOver { cancel: Vec::new(), changed: false };
        if !self.account_entry {
            return moved;
        }
        for (hash_index, dead) in unavailable.iter().enumerate().take(self.hash_count) {
            if *dead && !self.handled[hash_index] {
                self.handled[hash_index] = true;
                moved.changed = true;
                moved.cancel.extend(hand_over(&mut self.links, hash_index));
            }
        }
        moved
    }

    fn cancel(&self, group_index: usize) {
        if let Some(cancel) = self.running.get(&group_index) {
            cancel.cancel();
        }
    }

    fn held(&self, hash_index: usize) -> bool {
        self.running.keys().any(|group| self.started.get(group) == Some(&hash_index))
    }

    /// The groups to start for a target of [target_total] streams: not started yet, with a link, and under account entry
    /// a link no running group holds.
    fn to_start(&self, target_total: usize, group_size: usize) -> Vec<(usize, usize)> {
        let needed = groups_for(target_total, group_size, self.assigned(), self.account_entry);
        (0..needed)
            .filter(|group| !self.started.contains_key(group))
            .filter_map(|group| self.link_of(group).map(|link| (group, link)))
            .filter(|(_, link)| !(self.account_entry && self.held(*link)))
            .collect()
    }

    fn started(&mut self, group_index: usize, hash_index: usize, cancel: CancellationToken) {
        self.started.insert(group_index, hash_index);
        self.running.insert(group_index, cancel);
    }

    /// A group ended. One handed another link meanwhile may start again on it; one that ended on its own link (the run
    /// stopping, or outside account entry its link dead) is not started again, as before.
    fn ended(&mut self, group_index: usize) {
        self.running.remove(&group_index);
        if self.started.get(&group_index).copied() != self.link_of(group_index) {
            self.started.remove(&group_index);
        }
    }
}

/// Link [dead] stopped working: its group takes the link of the last assigned group, and a dead link of the last group
/// just leaves it unassigned; the assigned groups stay the first ones. Returns the groups to cancel: the dead link's own
/// — its workers are started again every 500 ms on a dead link and never end it (`supervise_worker`; the second verify's
/// W1), so it ends only by its cancel, and then starts again on its new link — and the last one, whose link it takes.
fn hand_over(links: &mut [Option<usize>], dead: usize) -> Vec<usize> {
    let Some(group) = links.iter().position(|link| *link == Some(dead)) else {
        return Vec::new();
    };
    let Some(last) = links.iter().rposition(Option::is_some) else {
        return Vec::new();
    };
    links[group] = links[last];
    links[last] = None;
    if last == group { vec![group] } else { vec![group, last] }
}

pub(crate) fn group_worker_ids(group_id: usize, total_workers: usize, group_size: usize) -> Range<usize> {
    let group_size = group_size.max(1);
    let first = (group_id - 1) * group_size + 1;
    if first > total_workers {
        return first..first;
    }
    let last = (first + group_size).min(total_workers + 1);
    first..last
}

fn credential_stream_id(credential_id: usize) -> usize {
    credential_id * 100
}

fn group_hash_index(group_index: usize, hash_count: usize) -> usize {
    group_index % hash_count
}

fn credential_cohort_index(group_index_for_hash: usize) -> usize {
    group_index_for_hash / GROUPS_PER_CREDENTIAL
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Card p3-server-gone (the second verify's W1): the watcher's wait for the wish wakes when the wish comes back, and
    /// counts no stream as parked meanwhile.
    #[tokio::test]
    async fn the_watchers_wait_wakes_with_the_wish_and_counts_no_stream() {
        let gate = DemandGate::new();
        gate.slept(Duration::from_secs(600));
        assert!(!gate.is_wanted());
        let wanted = gate.wanted();
        tokio::pin!(wanted);
        assert!(tokio::time::timeout(Duration::from_millis(50), &mut wanted).await.is_err(), "woke with no wish");
        assert_eq!(gate.parked_now(), 0, "counted as a parked stream");
        gate.want("трафик");
        tokio::time::timeout(Duration::from_secs(1), wanted).await.expect("not woken by the wish");
    }

    #[tokio::test]
    async fn pause_gate_blocks_new_work_until_resume() {
        let gate = Arc::new(PauseGate::new());
        let cancel = CancellationToken::new();
        gate.set_paused(true);
        let waiting_gate = gate.clone();
        let waiting_cancel = cancel.clone();
        let wait =
            tokio::spawn(async move { waiting_gate.wait_until_resumed(&waiting_cancel).await });
        tokio::task::yield_now().await;
        assert!(!wait.is_finished());
        gate.set_paused(false);
        assert!(wait.await.unwrap());
    }

    /// §1.9: after a sleep a worker starts nothing (no credential, no allocation) until the tunnel is wanted.
    #[tokio::test]
    async fn dormant_waits_for_traffic() {
        let gate = Arc::new(DemandGate::new());
        let cancel = CancellationToken::new();
        assert!(gate.wait(&cancel).await, "a phone that never slept waits for nothing");

        gate.slept(Duration::from_secs(90));
        assert!(!gate.is_wanted());
        let mut waiting = Box::pin(gate.wait(&cancel));
        assert!(
            tokio::time::timeout(Duration::from_millis(50), &mut waiting).await.is_err(),
            "a worker went on with nobody wanting the tunnel"
        );
        gate.want("трафик");
        assert!(tokio::time::timeout(Duration::from_secs(1), &mut waiting).await.unwrap());
        assert!(gate.is_wanted());
        assert_eq!(gate.parked.load(Ordering::Acquire), 0);

        // a second sleep ends the wish again; a stop ends the wait
        gate.slept(Duration::from_secs(400));
        let stopped = CancellationToken::new();
        let waiting = tokio::spawn({
            let (gate, stopped) = (gate.clone(), stopped.clone());
            async move { gate.wait(&stopped).await }
        });
        tokio::task::yield_now().await;
        stopped.cancel();
        assert!(!waiting.await.unwrap());
    }

    fn auth(mode: &str, own_call: Option<Arc<crate::vk_guest::OwnCall>>, events: &Events, cancel: &CancellationToken) -> VkAuth {
        VkAuth::new(
            mode,
            crate::profiles::profile("firefox", ""),
            &[],
            crate::captcha::CaptchaSolver::new("auto", cancel.clone()),
            own_call,
            None,
            None,
            events.clone(),
        )
    }

    /// A run's first group, its context without a tunnel.
    fn a_group(auth: VkAuth, events: &Events, cancel: &CancellationToken) -> (Arc<GroupContext>, Arc<GroupCredentials>) {
        let pool = PacketPool::new(8);
        let dispatcher = Arc::new(Dispatcher::for_test(pool.clone(), 8));
        let (config_tx, _config_rx) = mpsc::channel(1);
        let context = Arc::new(GroupContext {
            params: Arc::new(RuntimeParams {
                peer: "127.0.0.1:9".parse().unwrap(),
                turn_host: None,
                turn_port: None,
                turn_ip_pool: Arc::new(crate::turn_ip_pool::TurnIpPool::new(Vec::new(), 1)),
                turn_transport: TurnTransportMode::Udp,
                dpi_split: crate::dpi_split::DpiSplit::OFF,
                srtp_mode: SrtpMode::parse("dtls").unwrap(),
                hashes: Arc::from(vec!["h".repeat(20)]),
                wrap_key: [0; 32],
                client_wrap_key: [0; 32],
                bind: Default::default(),
                mode: ObfsMode::Unified,
                generation: 1,
                salt: Arc::from("salt"),
                local_port: Arc::from("9000"),
                password: Arc::from("password"),
                device_id: None,
                workers: Arc::new(AtomicUsize::new(1)),
                configured_workers: 1,
                group_size: WORKERS_PER_GROUP,
                account_entry: false,
            }),
            auth: Arc::new(auth),
            demand: dispatcher.demand.clone(),
            dispatcher,
            pool,
            stats: Arc::new(Stats::default()),
            events: events.clone(),
            paused: Arc::new(PauseGate::new()),
            config_tx,
            start_pacer: Arc::new(WorkerStartPacer::new(WORKER_START_INTERVAL)),
            credential_pacer: Arc::new(tokio::sync::Mutex::new(())),
            ready_credential_tx: None,
            config_sent: Arc::new(AtomicBool::new(false)),
            config_in_flight: Arc::new(AtomicBool::new(false)),
            server_stream_repair: Arc::new(AtomicBool::new(false)),
            repair: RepairState::new(1),
            shutdown: Arc::new(ShutdownCoordinator::new()),
            cancel: cancel.clone(),
            scale_notify: Arc::new(tokio::sync::Notify::new()),
        });
        let credentials = Arc::new(GroupCredentials {
            credential_id: 1,
            hash: context.params.hashes[0].clone(),
            context: context.clone(),
            state: tokio::sync::Mutex::new(CredentialCache::default()),
            fetch_gate: tokio::sync::Mutex::new(()),
            failures: AtomicUsize::new(0),
            replacing: Default::default(),
            availability: Arc::new(HashAvailability::new(cancel)),
        });
        (context, credentials)
    }

    /// §1.9: a worker of a tunnel at rest spends nothing of VK's: it asks for no credential and makes no allocation
    /// until the tunnel is wanted. (The credential pacer is held here, so a worker that got past the gate would wait
    /// behind it instead of calling VK from a test.)
    #[tokio::test]
    async fn dormant_allocates_nothing() {
        let cancel = CancellationToken::new();
        let events = Events::new(false);
        let (context, credentials) = a_group(auth("vkcalls", None, &events, &cancel), &events, &cancel);
        let _no_fetch = context.credential_pacer.clone().lock_owned().await;

        // the phone slept before the worker's turn came
        context.demand.slept(Duration::from_secs(120));
        let worker = tokio::spawn(worker_loop(
            1,
            context.clone(),
            credentials.clone(),
            Arc::new(AtomicUsize::new(0)),
            cancel.clone(),
        ));
        tokio::time::sleep(Duration::from_millis(100)).await;
        assert_eq!(context.demand.parked.load(Ordering::Acquire), 1, "the worker is not waiting at the gate");
        assert!(credentials.fetch_gate.try_lock().is_ok(), "a credential was being asked for with nobody wanting the tunnel");
        assert_eq!(credentials.state.lock().await.next_generation, 0);

        // the tunnel is wanted: the worker goes for its credential (and waits behind the pacer held above)
        context.demand.want("трафик");
        tokio::time::timeout(Duration::from_secs(2), async {
            while credentials.fetch_gate.try_lock().is_ok() {
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
        })
        .await
        .expect("the worker did not go on once the tunnel was wanted");
        assert_eq!(context.demand.parked.load(Ordering::Acquire), 0);
        cancel.cancel();
        tokio::time::timeout(Duration::from_secs(2), worker).await.unwrap().unwrap();
    }

    /// §1.9: the watcher may say a sleep after the app asked for the tunnel (its timer ticks every 10 s, and naps add
    /// up to a sleep only at a tick). The screen is on, or the network just came back: the tunnel stays wanted. Any
    /// later sleep ends the wish again.
    #[test]
    fn a_sleep_said_after_the_app_asked_leaves_the_tunnel_wanted() {
        for ask in [DemandGate::screen_on, DemandGate::network_back] {
            let gate = DemandGate::new();
            gate.slept(Duration::from_secs(30));
            ask(&gate);
            assert!(gate.is_wanted());
            gate.slept(Duration::from_secs(16));
            assert!(gate.is_wanted(), "the tunnel went to rest right after the app asked for it");
            // later the phone slept again
            crate::clock::tests::sleep(Duration::from_secs(40));
            gate.slept(Duration::from_secs(40));
            assert!(!gate.is_wanted());
        }
    }

    /// §1.9: the night's figures are one line when the screen comes on, and a new count starts there.
    #[test]
    fn the_sleeps_count_is_said_once_when_the_screen_comes_on() {
        let gate = DemandGate::new();
        assert_eq!(gate.count_line(), None, "a phone that never slept has nothing to count");
        // a sleep that cost nothing; one that cost ten streams, nobody wanting the tunnel; one after which the phone's
        // own packet wanted the tunnel at once and the relay's verdict on four streams came after
        gate.slept(Duration::from_secs(40));
        gate.slept(Duration::from_secs(760));
        for _ in 0..10 {
            assert!(gate.stream_lost_to_sleep());
        }
        gate.slept(Duration::from_secs(301));
        gate.want("трафик");
        for _ in 0..4 {
            assert!(gate.stream_lost_to_sleep(), "a stream lost right after a sleep is the sleep's, wanted or not");
        }
        gate.credential_asked();
        gate.quota_refused();
        gate.quota_refused();
        // long after the last sleep, with the tunnel wanted, a stream's end is not a sleep's doing
        crate::clock::tests::sleep(Duration::from_secs(120));
        assert!(!gate.stream_lost_to_sleep());
        assert_eq!(
            gate.count_line().as_deref(),
            Some(
                "[СОН] С прошлого включения экрана — снов: 3, из них дольше 5 минут: 2 (самый долгий 12 мин 40 с), \
                 с потерей потоков: 2; потоков потеряно: 14; запросов кредов VK: 1; отказов VK по квоте: 2"
            )
        );
        assert_eq!(gate.count_line(), None, "the count was said twice");
        // the screen: its line is said, and the tunnel is wanted, whatever was counted
        gate.slept(Duration::from_secs(90));
        gate.screen_on();
        assert!(gate.is_wanted());
        assert_eq!(gate.count_line(), None);
        // the relay's verdict on the wake the screen caused comes after that line, and the repair asks VK for a
        // credential: with no sleep since, the next coming on of the screen says nothing and keeps them for the line
        // after the next sleep
        for _ in 0..3 {
            assert!(gate.stream_lost_to_sleep());
        }
        gate.credential_asked();
        gate.screen_on();
        assert_eq!(gate.count_line(), None);
        gate.slept(Duration::from_secs(20));
        assert_eq!(
            gate.count_line().as_deref(),
            Some(
                "[СОН] С прошлого включения экрана — снов: 1, из них дольше 5 минут: 0 (самый долгий 0 мин 20 с), с \
                 потерей потоков: 1; потоков потеряно: 3; запросов кредов VK: 1; отказов VK по квоте: 0"
            )
        );
    }

    /// §1.9: the app hears of the rest and of its end at once (STATS), not at the next tick.
    #[tokio::test]
    async fn dormant_changes_are_announced() {
        let gate = Arc::new(DemandGate::new());
        let mut changed = Box::pin(gate.changed());
        assert!(tokio::time::timeout(Duration::from_millis(20), &mut changed).await.is_err());
        gate.slept(Duration::from_secs(30));
        tokio::time::timeout(Duration::from_secs(1), &mut changed).await.unwrap();
        let mut changed = Box::pin(gate.changed());
        // a second sleep with the wish already gone is no news
        gate.slept(Duration::from_secs(30));
        assert!(tokio::time::timeout(Duration::from_millis(20), &mut changed).await.is_err());
        gate.want("экран");
        tokio::time::timeout(Duration::from_secs(1), &mut changed).await.unwrap();
    }

    #[test]
    fn parses_and_deduplicates_vk_hashes() {
        assert_eq!(
            parse_hashes("abc, https://vk.ru/call/join/def?x=1;abc"),
            vec!["abc", "def"]
        );
    }

    #[test]
    fn rejects_unrelated_http_urls() {
        assert!(parse_hashes("https://example.com/not-a-call").is_empty());
    }

    #[test]
    fn links_are_told_apart_by_kind_and_teams_links_kept_whole() {
        let code = |n: usize| format!("{}{n}", "T".repeat(55));
        let team = |n: usize| format!("https://calls.myteam.mail.ru/join/{}", code(n));
        let raw = format!("abcdefghijklmnop1,{},https://vk.com/call/join/abcdefghijklmnop2 {} ;{}", team(1), team(2), team(1));
        let links = parse_links(&raw);
        assert_eq!(links.vk, vec!["abcdefghijklmnop1", "abcdefghijklmnop2"]);
        assert_eq!(links.teams, vec![team(1), team(2)], "whole, deduplicated, in order");
        // a hash check and the account's run see no Teams link: today's reader drops it
        assert_eq!(parse_hashes(&raw), links.vk);
        // a Teams code alone is a VK hash (it is never carried bare), a near miss is neither kind
        assert_eq!(parse_links(&code(3)).teams, Vec::<String>::new());
        assert!(parse_links(&format!("https://www.calls.myteam.mail.ru/join/{}", code(4))).teams.is_empty());
        // six of each kind at most
        let many: Vec<String> = (0..8).map(team).chain((0..8).map(|n| format!("abcdefghijklmnop{n}"))).collect();
        let links = parse_links(&many.join(","));
        assert_eq!((links.teams.len(), links.vk.len()), (MAX_LINKS_OF_A_KIND, MAX_LINKS_OF_A_KIND));
        // card p3-dion: Dion rooms are a third kind, kept whole; no VK hash, no Teams link
        let room = "https://dion.vc/event/kqz-mtr-wpa";
        let links = parse_links(&format!("{room},{},abcdefghijklmnop1, HTTPS://DION.VC/event/kqz-mtr-wpa", team(1)));
        assert_eq!((links.dion, links.teams.len(), links.vk.len()), (vec![room.to_owned()], 1, 1));
        assert!(parse_hashes(room).is_empty(), "an old core and a hash check drop a room");
        let rooms: Vec<String> = (0..8).map(|n| format!("https://dion.vc/event/room-{n}")).collect();
        assert_eq!(parse_links(&rooms.join(",")).dion.len(), MAX_LINKS_OF_A_KIND);
    }

    #[test]
    fn every_credential_cohort_is_dedicated_to_one_complete_group() {
        for group_id in 1..=18 {
            let workers: Vec<_> = group_worker_ids(group_id, 18 * WORKERS_PER_GROUP, WORKERS_PER_GROUP).collect();
            assert_eq!(workers.len(), WORKERS_PER_GROUP);
        }
        for groups_per_hash in 1usize..=18 {
            let cohorts = groups_per_hash.div_ceil(GROUPS_PER_CREDENTIAL);
            for cohort_index in 0..cohorts {
                let assigned = (0..groups_per_hash)
                    .filter(|group_index| credential_cohort_index(*group_index) == cohort_index)
                    .count();
                assert!((1..=GROUPS_PER_CREDENTIAL).contains(&assigned));
                assert!(assigned * WORKERS_PER_GROUP <= WORKERS_PER_CREDENTIAL);
                assert_eq!(
                    credential_stream_id(cohort_index + 1),
                    (cohort_index + 1) * 100
                );
            }
        }
    }

    #[test]
    fn group_worker_ids_supports_custom_totals() {
        let workers_4: Vec<_> = group_worker_ids(1, 4, WORKERS_PER_GROUP).collect();
        assert_eq!(workers_4, vec![1, 2, 3, 4]);
        let workers_5: Vec<_> = group_worker_ids(1, 5, WORKERS_PER_GROUP).collect();
        assert_eq!(workers_5, vec![1, 2, 3, 4, 5]);
        let workers_4_grp2: Vec<_> = group_worker_ids(2, 4, WORKERS_PER_GROUP).collect();
        assert!(workers_4_grp2.is_empty());
        let workers_30: Vec<_> = group_worker_ids(3, 30, WORKERS_PER_GROUP).collect();
        assert_eq!(workers_30, (21..=30).collect::<Vec<_>>());
    }

    /// The server floors a request below three streams to three: under account entry that adds no group (the review's F2).
    #[test]
    fn under_account_entry_the_servers_floor_of_three_adds_no_group() {
        // one hash × one stream: the server agrees 3, and the run stays one group, one set, one join
        assert_eq!(groups_for(3, 1, 1, true), 1);
        // one stream on each of two hashes, two on one hash: one group a hash
        assert_eq!(groups_for(3, 1, 2, true), 2);
        assert_eq!(groups_for(3, 2, 1, true), 1);
        // N × hashes as asked is one group a hash
        assert_eq!(groups_for(30, 10, 3, true), 3);
        // the guest ways still grow with the agreed count
        assert_eq!(groups_for(3, 1, 1, false), 3);
        assert_eq!(groups_for(30, 10, 1, false), 3);
    }

    /// «По хешам» by account: N streams per hash, one group (one set) per hash, ids 1..=N × hashes with no gap —
    /// the server refuses a worker id above the agreed count (rust-server protocol.rs, `worker_id > desired_count`).
    #[test]
    fn account_entry_runs_n_streams_on_each_hash_in_one_group() {
        for hashes in 1..=6usize {
            for streams in 1..=10usize {
                let total = streams * hashes;
                let groups = total.div_ceil(streams);
                assert_eq!(groups, hashes);
                let mut ids = Vec::new();
                let mut by_hash = vec![0usize; hashes];
                for group_index in 0..groups {
                    let group: Vec<_> = group_worker_ids(group_index + 1, total, streams).collect();
                    assert_eq!(group.len(), streams);
                    by_hash[group_hash_index(group_index, hashes)] += group.len();
                    // one set per hash: each hash's only group is its first cohort
                    assert_eq!(credential_cohort_index(group_index / hashes), 0);
                    ids.extend(group);
                }
                assert_eq!(ids, (1..=total).collect::<Vec<_>>());
                assert_eq!(by_hash, vec![streams; hashes]);
            }
        }
        // one hash × one stream is a valid run
        assert_eq!(group_worker_ids(1, 1, 1).collect::<Vec<_>>(), vec![1]);
    }

    #[test]
    fn under_account_entry_a_set_is_never_replaced_by_the_core_itself() {
        let credentials = TurnCredentials {
            look: crate::ice::Look::Vk,
            username: Arc::from("joined"),
            password: Arc::from("secret"),
            server_addresses: Arc::from([Arc::from("turn.example:3478")]),
        };
        let mut cache = CredentialCache::new(true);
        cache.store(credentials.clone());
        // more than ten attempts: still the same set
        for _ in 0..3 * WORKERS_PER_CREDENTIAL {
            let lease = cache.reserve().expect("the joined set stays");
            assert!(same_turn_credentials(&lease.value, &credentials));
        }
        // a 486: the stream waits on the same set, longer each time, back to the start after an allocation
        let lease = cache.reserve().unwrap();
        let delays: Vec<_> = (0..8)
            .map(|_| match cache.rotate_after_quota(&lease) {
                QuotaRotation::Held(delay) => delay,
                _ => panic!("a held set is not rotated"),
            })
            .collect();
        assert_eq!(delays, (0..8).map(credential_failure_delay).collect::<Vec<_>>());
        assert!(cache.current.is_some());
        cache.record_allocation(&lease);
        assert!(matches!(cache.rotate_after_quota(&lease), QuotaRotation::Held(delay) if delay == credential_failure_delay(0)));
        // a mismatch: retried on the same set, never rotated
        for _ in 0..3 {
            assert!(matches!(cache.retry_after_mismatch(&lease), AllocationMismatch::RetryCurrent));
        }
        assert!(cache.current.is_some());
        // VK refusing the set itself (401 / 438): the one way to a new join
        assert!(cache.invalidate(&lease));
        assert!(cache.reserve().is_none());
    }

    #[test]
    fn worker_groups_are_evenly_distributed_for_every_supported_hash_count() {
        for hash_count in 1..=6 {
            for groups in 1usize..=18 {
                let mut counts = vec![0usize; hash_count];
                for group_index in 0..groups {
                    counts[group_hash_index(group_index, hash_count)] += 1;
                }
                assert_eq!(counts.iter().sum::<usize>(), groups);
                let minimum = counts.iter().copied().min().unwrap();
                let maximum = counts.iter().copied().max().unwrap();
                assert!(maximum - minimum <= 1);
            }
        }
    }

    #[test]
    fn twenty_and_forty_workers_are_evenly_split_across_two_hashes() {
        for total in [20, 40] {
            let groups = total / WORKERS_PER_GROUP;
            let mut groups_by_hash = [0usize; 2];
            let mut cohorts_by_hash = [0usize; 2];
            for group_index in 0..groups {
                let hash_index = group_hash_index(group_index, groups_by_hash.len());
                let group_index_for_hash = groups_by_hash[hash_index];
                groups_by_hash[hash_index] += 1;
                cohorts_by_hash[hash_index] = cohorts_by_hash[hash_index]
                    .max(credential_cohort_index(group_index_for_hash) + 1);
            }
            let half_groups = groups / 2;
            assert_eq!(groups_by_hash, [half_groups, half_groups]);
            assert_eq!(cohorts_by_hash, [half_groups, half_groups]);
            assert_eq!(
                groups_by_hash.map(|g| g * WORKERS_PER_GROUP),
                [total / 2, total / 2]
            );
        }
    }

    /// Card p3-dynamic-streams (review B7, K10): a dead link's group takes the last assigned group's link, so the stream
    /// numbers in use stay the first ones — first, middle, last and only link, and two in a row.
    #[test]
    fn a_dead_link_hands_its_group_the_last_link() {
        let mut links = vec![Some(0), Some(1), Some(2)];
        assert_eq!(hand_over(&mut links, 0), vec![0, 2], "the dead link's group ends by its cancel; the last lets its link go");
        assert_eq!(links, vec![Some(2), Some(1), None]);
        assert_eq!(hand_over(&mut links, 1), vec![1], "the last assigned group's own link: it is just unassigned");
        assert_eq!(links, vec![Some(2), None, None]);
        assert_eq!(hand_over(&mut links, 2), vec![0]);
        assert_eq!(links, vec![None, None, None]);
        assert!(hand_over(&mut links, 2).is_empty(), "a link no group holds");
        let mut middle = vec![Some(0), Some(1), Some(2), Some(3)];
        assert_eq!(hand_over(&mut middle, 1), vec![1, 3]);
        assert_eq!(middle, vec![Some(0), Some(3), Some(2), None]);
    }

    /// K10 through the table: a quiet run on two links whose first dies runs its first group (numbers 1–3, under any
    /// server limit of 3) on the second link; busy, the group on the link handed over is cancelled first, and the dead
    /// link's group starts only once that link is free.
    #[test]
    fn the_first_group_moves_to_a_working_link() {
        let quiet = |table: &GroupTable| table.to_start(3, 3);
        let mut table = GroupTable::new(true, 2);
        assert_eq!(quiet(&table), vec![(0, 0)]);
        let first = CancellationToken::new();
        table.started(0, 0, first.clone());
        let moved = table.links_died(&[true, false]);
        assert!(moved.changed);
        assert_eq!(moved.cancel, vec![0, 1], "the dead link's group, and the second, which hands its link over");
        for group in &moved.cancel {
            table.cancel(*group);
        }
        assert!(first.is_cancelled(), "the dead link's group never ends by itself (its workers restart on a dead link)");
        assert_eq!(table.assigned(), 1);
        assert!(quiet(&table).is_empty(), "the dead link's group still runs");
        table.ended(0);
        assert_eq!(quiet(&table), vec![(0, 1)], "the first group on the second link");
        assert!(!table.links_died(&[true, false]).changed, "a link is handed over once");

        // busy on three links: the middle one dies
        let mut busy = GroupTable::new(true, 3);
        let cancels: Vec<_> = (0..3).map(|_| CancellationToken::new()).collect();
        for (group, link) in busy.to_start(9, 3) {
            busy.started(group, link, cancels[group].clone());
        }
        let moved = busy.links_died(&[false, true, false]);
        assert_eq!(moved.cancel, vec![1, 2]);
        for group in &moved.cancel {
            busy.cancel(*group);
        }
        assert!(cancels[1].is_cancelled() && cancels[2].is_cancelled() && !cancels[0].is_cancelled());
        busy.ended(1);
        assert!(busy.to_start(9, 3).is_empty(), "link 3 is still held by the group handing it over");
        busy.ended(2);
        assert_eq!(busy.to_start(9, 3), vec![(1, 2)], "numbers 4–6 on link 3; 7–9 are let go of");
        assert_eq!(busy.assigned(), 2);
    }

    /// The other ways keep their mapping, and a group that ended on its own link is not started again.
    #[test]
    fn other_ways_and_ended_groups_keep_todays_rules() {
        let mut guest = GroupTable::new(false, 2);
        assert_eq!(guest.to_start(30, 10), vec![(0, 0), (1, 1), (2, 0)]);
        assert!(!guest.links_died(&[true, false]).changed);
        guest.started(0, 0, CancellationToken::new());
        guest.ended(0);
        assert!(!guest.to_start(30, 10).iter().any(|(group, _)| *group == 0), "an ended group started again");
        let mut account = GroupTable::new(true, 2);
        account.started(0, 0, CancellationToken::new());
        account.ended(0);
        assert!(account.to_start(3, 3).is_empty(), "a group that ended on its own link started again");
    }

    #[test]
    fn unavailable_hash_stops_only_its_own_worker_groups() {
        let root_cancel = CancellationToken::new();
        let unavailable = HashAvailability::new(&root_cancel);
        let healthy = HashAvailability::new(&root_cancel);
        unavailable.mark_unavailable();
        assert!(unavailable.unavailable.load(Ordering::Acquire));
        assert!(unavailable.cancel.is_cancelled());
        assert!(!healthy.unavailable.load(Ordering::Acquire));
        assert!(!healthy.cancel.is_cancelled());
        assert!(!root_cancel.is_cancelled());
    }

    #[test]
    fn config_flight_is_globally_exclusive_and_released_by_drop() {
        let sent = AtomicBool::new(false);
        let in_flight = Arc::new(AtomicBool::new(false));
        let first = ConfigFlightGuard::acquire(&sent, in_flight.clone());
        assert!(first.acquired);
        let second = ConfigFlightGuard::acquire(&sent, in_flight.clone());
        assert!(!second.acquired);
        drop(first);
        let third = ConfigFlightGuard::acquire(&sent, in_flight);
        assert!(third.acquired);
    }

    #[test]
    fn delivered_config_prevents_new_flight() {
        let sent = AtomicBool::new(true);
        let in_flight = Arc::new(AtomicBool::new(false));
        let guard = ConfigFlightGuard::acquire(&sent, in_flight.clone());
        assert!(!guard.acquired);
        assert!(!in_flight.load(Ordering::Acquire));
    }

    #[tokio::test(start_paused = true)]
    async fn global_worker_start_pacer_spaces_all_max_starts_by_configured_interval() {
        let pacer = Arc::new(WorkerStartPacer::new(WORKER_START_INTERVAL));
        let cancel = CancellationToken::new();
        let started = Instant::now();
        let mut tasks = tokio::task::JoinSet::new();
        for _ in 0..100 {
            let pacer = pacer.clone();
            let cancel = cancel.clone();
            tasks.spawn(async move {
                assert!(pacer.wait(&cancel).await);
                Instant::now()
            });
        }
        let mut starts = Vec::with_capacity(100);
        while let Some(result) = tasks.join_next().await {
            starts.push(result.unwrap());
        }
        starts.sort_unstable();
        assert_eq!(starts.len(), 100);
        assert_eq!(starts[0], started);
        // each gap drawn from 50 to 150 ms: no 100.0-ms beat, the same rate on the whole (the 99 gaps' total is held
        // within a fifth of 9.9 s; it spreads by about 0.3 s)
        let gaps: Vec<Duration> = starts.windows(2).map(|pair| pair[1].duration_since(pair[0])).collect();
        assert!(
            gaps.iter().all(|gap| *gap >= WORKER_START_INTERVAL / 2 && *gap <= WORKER_START_INTERVAL * 3 / 2),
            "{gaps:?}"
        );
        assert!(gaps.iter().any(|gap| *gap != gaps[0]), "every gap is the same");
        let total = starts[99].duration_since(started);
        assert!(
            total >= WORKER_START_INTERVAL * 99 * 4 / 5 && total <= WORKER_START_INTERVAL * 99 * 6 / 5,
            "{total:?}"
        );
    }

    /// A STOP waits for its tasks to end by themselves (a stream's release takes a round trip), and no longer than
    /// STOP_DRAIN for one that does not.
    #[tokio::test(start_paused = true)]
    async fn a_stop_waits_for_its_tasks_up_to_its_bound() {
        let released = Arc::new(AtomicUsize::new(0));
        let mut tasks = tokio::task::JoinSet::new();
        let after_a_round_trip = released.clone();
        tasks.spawn(async move {
            tokio::time::sleep(Duration::from_millis(80)).await;
            after_a_round_trip.fetch_add(1, Ordering::SeqCst);
        });
        let started = Instant::now();
        drain_on_stop(&mut tasks).await;
        assert_eq!(released.load(Ordering::SeqCst), 1, "the stop did not wait for the release");
        assert_eq!(Instant::now() - started, Duration::from_millis(80));
        tasks.spawn(std::future::pending::<()>());
        let started = Instant::now();
        drain_on_stop(&mut tasks).await;
        assert_eq!(Instant::now() - started, STOP_DRAIN);
    }

    #[tokio::test(start_paused = true)]
    async fn cancelled_worker_start_does_not_wait_for_a_reserved_slot() {
        let pacer = WorkerStartPacer::new(WORKER_START_INTERVAL);
        let cancel = CancellationToken::new();
        cancel.cancel();
        assert!(!pacer.wait(&cancel).await);
    }

    #[tokio::test(start_paused = true)]
    async fn cancelled_queued_reconnect_does_not_consume_the_next_slot() {
        let pacer = Arc::new(WorkerStartPacer::new(WORKER_START_INTERVAL));
        let live = CancellationToken::new();
        assert!(pacer.wait(&live).await);
        let cancelled = CancellationToken::new();
        let queued = {
            let pacer = pacer.clone();
            let cancelled = cancelled.clone();
            tokio::spawn(async move { pacer.wait(&cancelled).await })
        };
        tokio::task::yield_now().await;
        cancelled.cancel();
        assert!(!queued.await.unwrap());
        let before = Instant::now();
        assert!(pacer.wait(&live).await);
        let waited = Instant::now() - before;
        assert!(waited >= WORKER_START_INTERVAL / 2 && waited <= WORKER_START_INTERVAL * 3 / 2, "{waited:?}");
    }

    #[tokio::test(start_paused = true)]
    async fn isolated_reconnect_after_idle_starts_immediately() {
        let pacer = WorkerStartPacer::new(WORKER_START_INTERVAL);
        let cancel = CancellationToken::new();
        assert!(pacer.wait(&cancel).await);
        tokio::time::advance(Duration::from_secs(60)).await;
        let before = Instant::now();
        assert!(pacer.wait(&cancel).await);
        assert_eq!(Instant::now(), before);
    }

    #[test]
    fn a_servers_refusal_is_read_through_the_sessions_context() {
        let refused = anyhow::Error::new(crate::session::ServerRefusedHandshake(crate::dtls::ALERT_INTERNAL_ERROR))
            .context("инициализация SRTP");
        assert_eq!(server_refused(&refused).map(|refusal| refusal.0), Some(crate::dtls::ALERT_INTERNAL_ERROR));
        assert!(server_refused(&anyhow::anyhow!("DTLS handshake got no answer from the server")).is_none());
        // what the worker says of it carries none of the words the app stops the tunnel on
        let said = format!("{}", crate::session::ServerRefusedHandshake(crate::dtls::ALERT_HANDSHAKE_FAILURE));
        assert!(!said.contains("FATAL_") && !said.contains("AUTH_RETRY"), "{said}");
    }

    #[test]
    fn fatal_retry_delay_doubles_from_five_seconds_to_five_minute_cap() {
        let expected_secs = [5, 10, 20, 40, 80, 160, 300, 300, 300, 300];
        for (index, expected) in expected_secs.iter().enumerate() {
            let delay = fatal_retry_delay_with_jitter(index + 1, 0);
            assert_eq!(
                delay,
                Duration::from_secs(*expected),
                "streak {}",
                index + 1
            );
        }
        assert_eq!(
            fatal_retry_delay_with_jitter(usize::MAX, 999),
            Duration::from_secs(300)
        );
    }

    #[test]
    fn worker_retry_delay_is_bounded_and_caps_at_4250_milliseconds() {
        for (attempt, minimum_ms) in [
            (0, 250),
            (1, 250),
            (2, 500),
            (3, 1_000),
            (4, 2_000),
            (5, 4_000),
            (16, 4_000),
            (usize::MAX, 4_000),
        ] {
            assert_eq!(
                worker_retry_delay_with_jitter(attempt, 0),
                Duration::from_millis(minimum_ms)
            );
            assert_eq!(
                worker_retry_delay_with_jitter(attempt, u64::MAX),
                Duration::from_millis(minimum_ms + 250)
            );
        }
    }

    #[test]
    fn worker_retry_delay_is_monotonic_for_every_jitter_value() {
        for jitter_ms in 0..=250 {
            let delays: Vec<_> = (1..=32)
                .map(|attempt| worker_retry_delay_with_jitter(attempt, jitter_ms))
                .collect();
            assert!(delays.windows(2).all(|window| window[0] <= window[1]));
            assert_eq!(delays[0], Duration::from_millis(250 + jitter_ms));
            assert_eq!(delays[4], Duration::from_millis(4_000 + jitter_ms));
            assert_eq!(delays[31], Duration::from_millis(4_000 + jitter_ms));
        }
    }

    #[test]
    fn tcp_stream_reset_uses_the_short_capped_retry_ladder() {
        let delays: Vec<_> = (1..=8).map(tcp_stream_retry_delay).collect();
        assert_eq!(
            delays,
            vec![
                Duration::from_millis(100),
                Duration::from_millis(300),
                Duration::from_millis(500),
                Duration::from_millis(800),
                Duration::from_millis(1_500),
                Duration::from_millis(1_500),
                Duration::from_millis(1_500),
                Duration::from_millis(1_500),
            ]
        );
    }

    #[test]
    fn tcp_stream_reset_is_distinguished_from_a_local_route_failure() {
        let reset = anyhow::Error::new(std::io::Error::from_raw_os_error(104));
        assert!(is_remote_tcp_stream_reset(
            &reset,
            "turn stream read failed: connection reset by peer (os error 104)"
        ));
        let route = anyhow::Error::new(std::io::Error::from_raw_os_error(101));
        assert!(!is_remote_tcp_stream_reset(
            &route,
            "turn stream read failed: network is unreachable (os error 101)"
        ));
    }

    #[test]
    fn recovery_log_gate_coalesces_storms_without_losing_counts() {
        let gate = RecoveryLogGate::new();
        assert_eq!(gate.observe(0), Some(1));
        for now in 1..10_000 {
            assert_eq!(gate.observe(now), None);
        }
        assert_eq!(gate.observe(10_000), Some(10_000));
        for _ in 0..100_000 {
            assert_eq!(gate.observe(10_001), None);
        }
        assert_eq!(gate.observe(20_000), Some(100_001));
    }

    #[test]
    fn turn_credentials_are_invalidated_after_exhausted_auth_but_not_quota_rejection() {
        let error = anyhow::anyhow!("TURN Allocate failed: unauthorized; STUN error 401");
        assert!(should_invalidate_turn_credentials(
            &error,
            "turn allocate failed: unauthorized; stun error 401"
        ));
        let error = anyhow::anyhow!("TURN Allocate failed: wrong credentials; STUN error 441");
        assert!(should_invalidate_turn_credentials(
            &error,
            "turn allocate failed: wrong credentials; stun error 441"
        ));
        let error = anyhow::Error::new(TurnRequestError::new(0, 0, 438));
        assert!(should_invalidate_turn_credentials(
            &error,
            "turn refresh failed: stun error 438"
        ));
        let error =
            anyhow::anyhow!("TURN Allocate failed: Allocation Quota Reached; STUN error 486");
        assert!(!should_invalidate_turn_credentials(
            &error,
            "turn allocate failed: allocation quota reached; stun error 486"
        ));
        let error = anyhow::anyhow!("TURN ChannelBind hard timeout");
        assert!(!should_invalidate_turn_credentials(
            &error,
            "turn channelbind hard timeout"
        ));
        let error = anyhow::anyhow!("TURN Allocate hard timeout");
        assert!(!should_invalidate_turn_credentials(
            &error,
            "turn allocate hard timeout"
        ));
        let error = anyhow::anyhow!("TURN Allocate failed: Unknown Attribute; STUN error 420");
        assert!(!should_invalidate_turn_credentials(
            &error,
            "turn allocate failed: unknown attribute; stun error 420"
        ));
        let error = anyhow::anyhow!("TURN Allocate failed: Insufficient Capacity; STUN error 508");
        assert!(!should_invalidate_turn_credentials(
            &error,
            "turn allocate failed: insufficient capacity; stun error 508"
        ));
    }

    #[test]
    fn allocation_quota_is_recognized_structurally() {
        let error = anyhow::anyhow!("TURN Allocate failed: STUN error 486");
        assert!(is_turn_allocation_quota(
            &error,
            "turn allocate failed: stun error 486"
        ));
    }

    #[test]
    fn credential_identity_includes_secret_and_not_only_turn_addresses() {
        let addresses: Arc<[Arc<str>]> = Arc::from([Arc::from("turn.example:3478")]);
        let first = TurnCredentials {
            look: crate::ice::Look::Vk,
            username: Arc::from("first"),
            password: Arc::from("secret-a"),
            server_addresses: addresses.clone(),
        };
        let same = first.clone();
        let replacement = TurnCredentials {
            look: crate::ice::Look::Vk,
            username: Arc::from("second"),
            password: Arc::from("secret-b"),
            server_addresses: addresses,
        };
        assert!(same_turn_credentials(&first, &same));
        assert!(!same_turn_credentials(&first, &replacement));
    }

    #[test]
    fn credential_cache_never_reuses_a_credential_after_nine_allocate_attempts() {
        let addresses: Arc<[Arc<str>]> = Arc::from([Arc::from("turn.example:3478")]);
        let credentials = TurnCredentials {
            look: crate::ice::Look::Vk,
            username: Arc::from("first"),
            password: Arc::from("secret-a"),
            server_addresses: addresses,
        };
        let mut cache = CredentialCache::default();
        cache.store(credentials.clone());
        for _ in 0..WORKERS_PER_CREDENTIAL {
            let lease = cache.reserve().expect("allocation slot must be available");
            cache.record_allocation(&lease);
        }
        assert!(cache.current.is_some());
        assert!(cache.reserve().is_none());
        assert!(cache.current.is_none());
    }

    #[test]
    fn quota_rotation_is_bounded_and_resets_after_successful_allocate() {
        let addresses: Arc<[Arc<str>]> = Arc::from([Arc::from("turn.example:3478")]);
        let first = TurnCredentials {
            look: crate::ice::Look::Vk,
            username: Arc::from("first"),
            password: Arc::from("secret-a"),
            server_addresses: addresses.clone(),
        };
        let second = TurnCredentials {
            look: crate::ice::Look::Vk,
            username: Arc::from("second"),
            password: Arc::from("secret-b"),
            server_addresses: addresses.clone(),
        };
        let third = TurnCredentials {
            look: crate::ice::Look::Vk,
            username: Arc::from("third"),
            password: Arc::from("secret-c"),
            server_addresses: addresses,
        };
        let mut cache = CredentialCache::default();
        cache.store(first.clone());
        let first_lease = cache.reserve().unwrap();
        assert!(matches!(
            cache.rotate_after_quota(&first_lease),
            QuotaRotation::Rotated(delay) if delay == Duration::from_millis(100)
        ));
        assert!(cache.store(second.clone()));
        let second_lease = cache.reserve().unwrap();
        assert!(matches!(
            cache.rotate_after_quota(&second_lease),
            QuotaRotation::Rotated(delay) if delay == Duration::from_millis(300)
        ));
        assert_eq!(
            (0..8).map(quota_rotation_delay).collect::<Vec<_>>(),
            vec![
                Duration::from_millis(100),
                Duration::from_millis(300),
                Duration::from_millis(500),
                Duration::from_millis(800),
                Duration::from_millis(1_500),
                Duration::from_millis(1_500),
                Duration::from_millis(1_500),
                Duration::from_millis(1_500),
            ]
        );
        assert!(cache.store(third));
        let successful_lease = cache.reserve().unwrap();
        cache.record_allocation(&successful_lease);
        let reset_lease = cache.reserve().unwrap();
        assert!(matches!(
            cache.rotate_after_quota(&reset_lease),
            QuotaRotation::Rotated(delay) if delay == Duration::from_millis(100)
        ));
    }

    #[test]
    fn quota_rejected_credentials_are_never_reused() {
        let addresses: Arc<[Arc<str>]> = Arc::from([Arc::from("turn.example:3478")]);
        let rejected = TurnCredentials {
            look: crate::ice::Look::Vk,
            username: Arc::from("first"),
            password: Arc::from("secret-a"),
            server_addresses: addresses.clone(),
        };
        let fresh = TurnCredentials {
            look: crate::ice::Look::Vk,
            username: Arc::from("second"),
            password: Arc::from("secret-b"),
            server_addresses: addresses,
        };
        let mut cache = CredentialCache::default();
        assert!(cache.store(rejected.clone()));
        let rejected_lease = cache.reserve().unwrap();
        assert!(matches!(
            cache.rotate_after_quota(&rejected_lease),
            QuotaRotation::Rotated(_)
        ));
        assert!(!cache.store(rejected));
        assert!(cache.store(fresh));
    }

    #[test]
    fn allocation_mismatch_retries_once_then_rotates_and_resets_after_allocate() {
        let addresses: Arc<[Arc<str>]> = Arc::from([Arc::from("turn.example:3478")]);
        let first = TurnCredentials {
            look: crate::ice::Look::Vk,
            username: Arc::from("first"),
            password: Arc::from("secret-a"),
            server_addresses: addresses.clone(),
        };
        let second = TurnCredentials {
            look: crate::ice::Look::Vk,
            username: Arc::from("second"),
            password: Arc::from("secret-b"),
            server_addresses: addresses,
        };
        let mut cache = CredentialCache::default();
        cache.store(first);
        let first_attempt = cache.reserve().unwrap();
        assert!(matches!(
            cache.retry_after_mismatch(&first_attempt),
            AllocationMismatch::RetryCurrent
        ));
        let retry_attempt = cache.reserve().unwrap();
        assert!(matches!(
            cache.retry_after_mismatch(&retry_attempt),
            AllocationMismatch::Rotated
        ));
        cache.store(second);
        let successful_attempt = cache.reserve().unwrap();
        cache.record_allocation(&successful_attempt);
        let next_attempt = cache.reserve().unwrap();
        assert!(matches!(
            cache.retry_after_mismatch(&next_attempt),
            AllocationMismatch::RetryCurrent
        ));
    }

    #[test]
    fn allocation_mismatch_classifier_accepts_437_and_channelbind_400_only() {
        let error = anyhow::Error::new(TurnRequestError::new(0, 0, 437));
        assert!(is_turn_allocation_mismatch(
            &error,
            "turn refresh failed: stun error 437"
        ));
        let error = anyhow::Error::new(TurnRequestError::new(0, 0, 400));
        assert!(is_turn_allocation_mismatch(
            &error,
            "turn channelbind failed: stun error 400"
        ));
        assert!(!is_turn_allocation_mismatch(
            &error,
            "turn allocate failed: stun error 400"
        ));
    }

    #[test]
    fn local_network_classifier_uses_io_codes_and_not_generic_timeouts() {
        assert!(is_local_network_down(&anyhow::Error::new(
            std::io::Error::from_raw_os_error(101)
        )));
        assert!(is_local_network_down(&anyhow::anyhow!(
            "writer: Network is unreachable (os error 101)"
        )));
        assert!(!is_local_network_down(&anyhow::anyhow!(
            "reader: read udp 127.0.0.1:3478: i/o timeout"
        )));
        assert!(!is_local_network_down(&anyhow::anyhow!(
            "PEER_LIVENESS_TIMEOUT"
        )));
        assert!(!is_local_network_down(&anyhow::anyhow!(
            "connect failed (os error 10061)"
        )));
        assert!(!is_local_network_down(&anyhow::anyhow!(
            "connect timed out (os error 10060)"
        )));
    }

    #[test]
    fn transport_timeout_classifier_ignores_non_timeout_turn_errors() {
        assert!(is_transport_timeout("turn refresh transaction timeout"));
        assert!(is_transport_timeout("reader: i/o timeout"));
        assert!(is_transport_timeout("operation timed out"));
        assert!(!is_transport_timeout("turn channelbind: stun error 438"));
        assert!(!is_transport_timeout("turn allocate: stun error 486"));
    }

    #[test]
    fn credential_failure_ladder_matches_anti_flood_spec() {
        assert_eq!(credential_failure_delay(0), Duration::from_secs(2));
        assert_eq!(credential_failure_delay(1), Duration::from_secs(3));
        assert_eq!(credential_failure_delay(2), Duration::from_secs(5));
        assert_eq!(credential_failure_delay(3), Duration::from_secs(10));
        assert_eq!(credential_failure_delay(4), Duration::from_secs(15));
        assert_eq!(credential_failure_delay(5), Duration::from_secs(20));
        assert_eq!(credential_failure_delay(6), Duration::from_secs(30));
        assert_eq!(credential_failure_delay(100), Duration::from_secs(30));
    }

    // ------------------------------------------------------------ card p3-silent-start

    /// A guest's own call on the fake VK Teams: a group that holds its first login, the run waiting for a silent server.
    async fn a_silent_group() -> (Arc<crate::vk_guest::tests::Teams>, Events, CancellationToken, Arc<GroupContext>, Arc<GroupCredentials>, CredentialLease) {
        use crate::vk_guest::{Guests, Identity, OwnCall, tests::{Fake, Teams}};
        crate::server_watch::reset();
        crate::server_watch::set_has_others(true);
        let teams = Teams::healthy();
        let events = Events::new(true);
        let cancel = CancellationToken::new();
        let call = OwnCall::new(Identity::Guest, Some(Guests::new(Box::new(Fake(teams.clone())))), None, true, events.clone());
        let (context, group) = a_group(auth("auto_js", Some(Arc::new(call)), &events, &cancel), &events, &cancel);
        let lease = group.get().await.expect("the start's login");
        crate::server_watch::gone(crate::server_watch::Cause::StartSilent, "");
        (teams, events, cancel, context, group, lease)
    }

    async fn username(group: &GroupCredentials) -> Arc<str> {
        group.state.lock().await.current.as_ref().expect("the group has logins").value.username.clone()
    }

    fn guests_of(teams: &crate::vk_guest::tests::Teams) -> usize {
        teams.steps().iter().filter(|step| *step == "rapi/auth/guest").count()
    }

    /// Every change asks for a new guest, whatever stream makes it and however old its own logins are; one that is refused
    /// leaves the group its logins and says nothing to the app.
    #[tokio::test(start_paused = true)]
    async fn every_change_asks_and_a_refused_one_leaves_the_logins() {
        let (teams, events, cancel, _context, group, lease) = a_silent_group().await;
        assert_eq!(lease.login, 0);
        for number in 1..=3 {
            let before = username(&group).await;
            group.change(number).await;
            assert_ne!(username(&group).await, before, "change {number} asked nobody");
            assert_eq!(group.get().await.unwrap().login, number);
        }
        assert_eq!(guests_of(&teams), 4);
        let kept = username(&group).await;
        teams.answer("rapi/auth/guest", 200, serde_json::json!({"status": {"code": 40300, "reason": "guests are disabled"}}));
        group.change(4).await;
        assert_eq!(username(&group).await, kept);
        assert!(!cancel.is_cancelled());
        assert!(events.captured().iter().all(|(kind, _)| kind != "ERROR"), "{:?}", events.captured());
        crate::server_watch::reset();
    }

    /// A change ends with its wait: a server that answers while the new guest is made keeps the logins it answered through.
    /// Nobody is asked while the tunnel is not wanted or the run is paused.
    #[tokio::test(start_paused = true)]
    async fn a_change_the_server_or_the_phone_no_longer_needs_is_dropped() {
        let (teams, _events, _cancel, context, group, _lease) = a_silent_group().await;
        let kept = username(&group).await;
        *teams.delay.lock().unwrap() = Some(Duration::from_secs(1));
        let (_, ()) = tokio::join!(group.change(1), async {
            tokio::time::sleep(Duration::from_secs(2)).await;
            crate::server_watch::heard(tokio::time::Instant::now(), "");
        });
        assert_eq!(username(&group).await, kept, "the answered logins were replaced");
        crate::server_watch::gone(crate::server_watch::Cause::StartSilent, "");
        let asked = guests_of(&teams);
        context.paused.set_paused(true);
        group.change(2).await;
        context.paused.set_paused(false);
        context.demand.slept(Duration::from_secs(120));
        group.change(3).await;
        assert_eq!(guests_of(&teams), asked, "a guest was asked for");
        assert_eq!(username(&group).await, kept);
        crate::server_watch::reset();
    }

    /// The run has its session through another group and this one stays silent: other logins after two unanswered handshakes,
    /// then on the gaps: 5 in the first hour, then one an hour. A captcha or a refusal ends nothing, asks the user nothing and
    /// leaves the group its own.
    #[tokio::test(start_paused = true)]
    async fn a_silent_group_takes_other_logins_on_the_gaps_for_as_long_as_it_is_silent() {
        let (teams, events, cancel, _context, group, lease) = a_silent_group().await;
        crate::server_watch::heard(tokio::time::Instant::now(), "");
        let began = tokio::time::Instant::now();
        let kept = username(&group).await;
        group.replace_silent(&lease).await;
        assert_eq!(guests_of(&teams), 1, "asked at the first unanswered handshake");
        teams.answer("auth.anonymLogin", 200, serde_json::json!({"error_code": 14, "error_msg": "captcha needed"}));
        for _ in 0..5 {
            group.replace_silent(&lease).await;
        }
        assert_eq!(guests_of(&teams), 2, "asked again before the gap");
        tokio::time::advance(crate::server_watch::group_gap(1)).await;
        teams.answer("rapi/auth/guest", 200, serde_json::json!({"status": {"code": 40300, "reason": "guests are disabled"}}));
        group.replace_silent(&lease).await;
        assert_eq!(guests_of(&teams), 3, "not asked after the gap");
        assert_eq!(username(&group).await, kept);
        assert!(!cancel.is_cancelled());
        assert!(events.captured().iter().all(|(kind, _)| !kind.contains("ERROR") && !kind.contains("CAPTCHA")), "{:?}", events.captured());
        for (hours, asked) in [(1, 5), (5, 9)] {
            while began.elapsed() < Duration::from_secs(3_600) * hours {
                tokio::time::advance(Duration::from_secs(5)).await;
                let lease = group.get().await.unwrap();
                group.replace_silent(&lease).await;
                group.release_allocation(&lease).await;
            }
            assert_eq!(guests_of(&teams), 1 + asked, "in {hours} h");
        }
        assert_ne!(username(&group).await, kept);
        crate::server_watch::reset();
    }

    /// Logins that gave a stream its session are not replaced, whatever fails later, nor by others that were asked for before;
    /// nor are the group's newer ones for a handshake through its old ones.
    #[tokio::test(start_paused = true)]
    async fn a_group_that_was_answered_keeps_its_logins() {
        let (teams, _events, _cancel, _context, group, old) = a_silent_group().await;
        group.change(1).await;
        let lease = group.get().await.unwrap();
        let answered = username(&group).await;
        for _ in 0..5 {
            group.replace_silent(&old).await;
        }
        assert_eq!(guests_of(&teams), 2);
        // the answer comes while the other logins are fetched
        let pacer = group.context.credential_pacer.lock().await;
        group.replace_silent(&lease).await;
        let asking = group.replace_silent(&lease);
        tokio::pin!(asking);
        assert!(futures::poll!(asking.as_mut()).is_pending());
        group.answered(&lease).await;
        drop(pacer);
        asking.await;
        assert_eq!((username(&group).await, guests_of(&teams)), (answered.clone(), 3));
        for _ in 0..5 {
            tokio::time::advance(Duration::from_secs(3_600)).await;
            group.replace_silent(&lease).await;
        }
        assert_eq!((username(&group).await, guests_of(&teams)), (answered, 3));
        crate::server_watch::reset();
    }

    /// Card p3-relay-later: logins that worked are replaced after all once their relay went silent and two handshakes stay
    /// unanswered; a stream answered first — through the login's other relay — keeps them.
    #[tokio::test(start_paused = true)]
    async fn a_group_whose_relay_went_silent_takes_other_logins_unless_it_is_answered() {
        let (teams, _events, _cancel, _context, group, lease) = a_silent_group().await;
        crate::server_watch::heard(tokio::time::Instant::now(), "");
        group.answered(&lease).await;
        group.state.lock().await.relay_went_silent(&lease);
        group.replace_silent(&lease).await;
        group.answered(&lease).await;
        for _ in 0..5 {
            group.replace_silent(&lease).await;
        }
        assert_eq!(guests_of(&teams), 1, "answered logins were replaced");
        group.state.lock().await.relay_went_silent(&lease);
        group.replace_silent(&lease).await;
        assert_eq!(guests_of(&teams), 1, "asked at the first unanswered handshake");
        group.replace_silent(&lease).await;
        assert_eq!(guests_of(&teams), 2);
        crate::server_watch::reset();
    }

    /// Card p3-relay-later: the run lost its server and is back through another group: logins answered before that are replaced
    /// when they stay silent. After the server's own notice they are not.
    #[tokio::test(start_paused = true)]
    async fn logins_answered_before_the_run_lost_its_server_are_unproven() {
        use crate::server_watch::{Cause, gone, heard};
        for (cause, asked) in [(Cause::Notice, 0), (Cause::Silent, 1)] {
            let (teams, _events, _cancel, _context, group, lease) = a_silent_group().await;
            assert!(!group.state.lock().await.worked_before(&lease), "logins that never worked");
            heard(tokio::time::Instant::now(), "");
            group.answered(&lease).await;
            assert!(!group.state.lock().await.worked_before(&lease), "proven logins");
            gone(cause, "");
            tokio::time::advance(Duration::from_secs(5)).await;
            heard(tokio::time::Instant::now(), "");
            assert_eq!(group.state.lock().await.worked_before(&lease), asked == 1);
            for _ in 0..2 {
                group.replace_silent(&lease).await;
            }
            assert_eq!(guests_of(&teams), 1 + asked, "{cause:?}");
            crate::server_watch::reset();
        }
    }

    /// A handshake that ends while the tunnel is not wanted or the run is paused spends no gap; an answer starts them over.
    #[tokio::test(start_paused = true)]
    async fn a_silent_groups_gaps_wait_for_the_wish_and_start_over_after_an_answer() {
        let (teams, _events, _cancel, context, group, lease) = a_silent_group().await;
        context.paused.set_paused(true);
        for _ in 0..5 {
            group.replace_silent(&lease).await;
        }
        assert_eq!(guests_of(&teams), 1);
        context.paused.set_paused(false);
        group.replace_silent(&lease).await;
        assert_eq!(guests_of(&teams), 2, "the pause spent the gap");
        let lease = group.get().await.unwrap();
        group.answered(&lease).await;
        group.invalidate(&lease).await;
        let lease = group.get().await.unwrap();
        for _ in 0..2 {
            group.replace_silent(&lease).await;
        }
        assert_eq!(guests_of(&teams), 4, "the gap from before the answer held");
        crate::server_watch::reset();
    }
}
