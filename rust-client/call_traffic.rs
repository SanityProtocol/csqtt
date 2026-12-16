//! Card p3-rtcp-idle-like-call: the run's two words on call packets (`crate::call_shape`).
//!
//! - **The server takes them (C2):** said by every connect line (a TUNCONF with `workers=`), wherever it lands — the
//!   stream's own configuration answer or its reader loop after the hot DNS line — `call-v1` or not; one server a run, so
//!   one word a run, and a server rolled back mid-run says so at its next connect line.
//! - **The rest traffic (C5):** the silent audio of streams 1–3 at rest. It starts **off**; the app's `WAKE` (the screen
//!   came on) turns it on and `DIM` (the screen went off) off. A phone whose screen is off sends no silent audio, so the
//!   server sends nothing back, and an incoming datagram never wakes it into sending more: every failure of the app's
//!   signalling leaves it off.
//! - **The server numbers voice and video apart (card p3-rtp-header-like-vk):** `rtp-v1` in every connect line, as
//!   `call-v1`; read by every wrap of the run ([`server_splits`]): video goes on its own SSRC with its own sequence only
//!   toward a server that said it, since an older one keeps one replay window a stream.
//! - **The server answers ICE checks (card p3-ice-in-channel, plan CARD6-ICE §3.4):** `ice-v1` in every connect line, the
//!   run's one word on checks, unknown until the first line: it sets the wait before a stream's ChannelBind (up to 1 s
//!   unless the run knows the server is old) and consent (on while the server answers and the screen is on). Every stream
//!   opens with a check whatever the word says — a server can be updated or rolled back between two streams. The run's
//!   ICE identity (its ufrag, tie-breaker and network id) is drawn once, as one real call has one.

use crate::call_shape::{CallState, Draw, Due};
use crate::packet::{PacketBuf, PacketPool};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU8, Ordering};
use std::time::Duration;
use tokio::sync::watch;
use tokio::time::Instant;

/// The run's words: one core, one run.
struct Run {
    server: watch::Sender<bool>,
    rest: watch::Sender<bool>,
    /// What the log said last: 0 nothing yet, 1 «no», 2 «yes».
    said: AtomicU8,
    /// `rtp-v1`: read on every packet's wrap.
    splits: AtomicBool,
    /// `ice-v1`
    ice: watch::Sender<IceWord>,
    /// What the log said last of the checks, as `said`.
    ice_said: AtomicU8,
    identity: RunIce,
}

impl Run {
    fn new() -> Self {
        let random = rand::random::<[u8; 15]>();
        let mut c = [0u8; crate::ice::UFRAG_LEN];
        crate::ice::draw(&random[..4], &mut c);
        Self {
            server: watch::channel(false).0,
            rest: watch::channel(false).0,
            said: AtomicU8::new(0),
            splits: AtomicBool::new(false),
            ice: watch::channel(IceWord::Unknown).0,
            ice_said: AtomicU8::new(0),
            identity: RunIce {
                c,
                tie_breaker: random[4..12].try_into().unwrap_or_default(),
                // a small number, as VK's app sends (3 on Wi-Fi, 4 on mobile data, measured)
                network_id: 1 + u16::from(random[12] % 5),
            },
        }
    }
}

/// What the run knows of its server and the checks: nothing before its first connect line, then that line's word.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum IceWord {
    Unknown,
    Answers,
    Old,
}

/// The run's ICE identity: one ufrag, one tie-breaker, one network id for all its streams, as one call has.
#[derive(Clone, Copy, Debug)]
pub struct RunIce {
    pub c: [u8; crate::ice::UFRAG_LEN],
    pub tie_breaker: [u8; 8],
    pub network_id: u16,
}

/// A connect line's word on checks (`ice-v1` in it or not); «Логи» says it once, and again when it changes.
pub fn server_checks(answers: bool) {
    let word = if answers { 2 } else { 1 };
    let changed = with_run(|run| {
        run.ice.send_replace(if answers { IceWord::Answers } else { IceWord::Old });
        run.ice_said.swap(word, Ordering::AcqRel) != word
    });
    if changed {
        if answers {
            crate::log_error!("[ICE] Сервер отвечает на проверки: потоки открываются и держатся проверками, как звонок");
        } else {
            crate::log_error!("[ICE] Сервер без проверок (старая версия): потоки открываются без ожидания ответа");
        }
    }
}

/// The run's word on checks now: a stream start reads it once.
pub fn ice_word() -> IceWord {
    with_run(|run| *run.ice.borrow())
}

pub fn run_ice() -> RunIce {
    with_run(|run| run.identity)
}

#[cfg(not(test))]
fn with_run<T>(f: impl FnOnce(&Run) -> T) -> T {
    static RUN: std::sync::LazyLock<Run> = std::sync::LazyLock::new(Run::new);
    f(&RUN)
}

/// In a test the run is the test's own thread, as for the clock.
#[cfg(test)]
fn with_run<T>(f: impl FnOnce(&Run) -> T) -> T {
    thread_local! {
        static RUN: Run = Run::new();
    }
    RUN.with(f)
}

/// A connect line's word (`call-v1` in it or not). The log says it once, and again when it changes: «Логи» shows whether
/// the run's server was updated.
pub fn server_says(takes: bool) {
    let word = if takes { 2 } else { 1 };
    let changed = with_run(|run| {
        run.server.send_replace(takes);
        run.said.swap(word, Ordering::AcqRel) != word
    });
    if changed {
        if takes {
            crate::log_error!("[ЗВОНОК] Сервер принимает пакеты звонка: потоки шлют RTCP и тишину звонка");
        } else {
            crate::log_error!("[ЗВОНОК] Сервер без пакетов звонка (старая версия): потоки шлют только данные");
        }
    }
}

/// A connect line's word on numbering (`rtp-v1` in it or not).
pub fn server_numbers_apart(splits: bool) {
    with_run(|run| run.splits.store(splits, Ordering::Relaxed));
}

/// Whether the run's server numbers voice and video apart: every wrap reads it.
#[inline(always)]
pub fn server_splits() -> bool {
    with_run(|run| run.splits.load(Ordering::Relaxed))
}

/// The app's `WAKE` (on) and `DIM` (off).
pub fn rest(on: bool) {
    with_run(|run| run.rest.send_replace(on));
}

/// The run's words, for a stream's reader and writer.
pub fn words() -> Words {
    with_run(|run| Words {
        server: run.server.subscribe(),
        rest: run.rest.subscribe(),
        ice: run.ice.subscribe(),
    })
}

/// R4: the streams that send silent audio at rest — every stream a «Динамически» run holds at rest, the first three of a
/// fixed count (the operator, 2026-12-11: «All 3»).
pub const SILENT_AUDIO_STREAMS: usize = 3;

/// A stream's view of the run's words.
pub struct Words {
    pub server: watch::Receiver<bool>,
    pub rest: watch::Receiver<bool>,
    pub ice: watch::Receiver<IceWord>,
}

impl Words {
    /// R4's gate, the battery rule's: stream `id` sends silent audio only while the rest traffic is on (the screen) and
    /// the run's server takes call packets, and only among the first three streams.
    pub fn ticks(&mut self, id: usize) -> bool {
        let rest = *self.rest.borrow_and_update();
        let server = *self.server.borrow_and_update();
        id <= SILENT_AUDIO_STREAMS && rest && server
    }

    /// Consent's gate (plan §3.5): every stream checks while the run's server answers checks and the screen is on —
    /// card 5's battery rule: at screen off the phone already wakes for the 10-s keepalives, and a check every 2.5 s a
    /// stream would wake it four times as often.
    pub fn consents(&mut self) -> bool {
        let rest = *self.rest.borrow_and_update();
        rest && *self.ice.borrow_and_update() == IceWord::Answers
    }
}

/// Consent's pacing: a check every `gap` from the stream's own start (VK's app 2.3–2.7 s around its 2.51 s, a browser
/// 2.62–2.69 s around its 2.656 s: `ice::Look::client_consent_ms`; each stream's timer its own, as two agents' are), kept
/// across the writer loop's passes as [`Silence`]'s.
#[derive(Default)]
pub struct Consent {
    next: Option<Instant>,
}

impl Consent {
    /// When the next check is due; none while the stream does not check, and the pacing starts over.
    pub fn deadline(&mut self, on: bool, every: (u32, u32), now: Instant, draw: &mut impl Draw) -> Option<Instant> {
        if !on {
            self.next = None;
            return None;
        }
        Some(*self.next.get_or_insert_with(|| now + gap(every, draw)))
    }

    /// The deadline came: the next one.
    pub fn fire(&mut self, every: (u32, u32), now: Instant, draw: &mut impl Draw) {
        self.next = Some(now + gap(every, draw));
    }
}

/// R4's pacing: VK's app at rest — every 380–420 ms a comfort noise and 15–25 ms later its DTX packet — when the stream
/// sent no other RTP since the pair before. The deadlines are kept across the writer loop's passes: the RTCP the reader
/// hands the writer would push a fresh wait back on every pass.
#[derive(Default)]
pub struct Silence {
    next: Option<Instant>,
    pair: Option<Instant>,
    dtx_due: bool,
    sent: u64,
}

impl Silence {
    /// When the next silent packet is due; none while the stream does not tick, and the pacing starts over.
    pub fn deadline(&mut self, ticking: bool, now: Instant, draw: &mut impl Draw) -> Option<Instant> {
        if !ticking {
            self.next = None;
            self.dtx_due = false;
            return None;
        }
        Some(*self.next.get_or_insert_with(|| now + gap(crate::call_shape::SILENT_PAIR_GAP_MS, draw)))
    }

    /// The deadline came, with the stream's RTP count `sent`: the payload length to send now, if any.
    pub fn fire(&mut self, now: Instant, sent: u64, draw: &mut impl Draw) -> Option<usize> {
        if self.dtx_due {
            self.dtx_due = false;
            self.next = Some(self.pair.map_or(now, |pair| pair.max(now)));
            return Some(crate::call_shape::DTX_LEN);
        }
        let pair = now + gap(crate::call_shape::SILENT_PAIR_GAP_MS, draw);
        self.pair = Some(pair);
        if sent != self.sent {
            // the stream sent RTP since the pair before: no silence to fill
            self.next = Some(pair);
            return None;
        }
        self.dtx_due = true;
        self.next = Some(now + gap(crate::call_shape::SILENT_DTX_AFTER_MS, draw));
        Some(crate::call_shape::comfort_noise_len(draw))
    }

    /// The stream's RTP count after a deadline's packet, its own included.
    pub fn sent(&mut self, sent: u64) {
        self.sent = sent;
    }
}

fn gap((lo, hi): (u32, u32), draw: &mut impl Draw) -> Duration {
    Duration::from_millis(u64::from(draw.draw(lo, hi)))
}

/// C3: the RTCP decoys `due` brings, each in a packet of the pool's, handed to `send` — only while a packet is free, so a
/// decoy never takes one data needs.
pub fn decoys(
    call: &mut CallState,
    due: Due,
    ssrcs: [u32; 2],
    pool: &Arc<PacketPool>,
    draw: &mut impl Draw,
    mut send: impl FnMut(PacketBuf),
) {
    for rtcp in due.each() {
        let Some(mut decoy) = pool.try_acquire() else {
            return;
        };
        let area = decoy.read_area();
        if area.len() < crate::call_shape::RTCP_MAX {
            return;
        }
        let len = call.write(rtcp, ssrcs, server_splits(), area, draw);
        if decoy.set_read_len(len).is_ok() {
            send(decoy);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The lowest of every range.
    struct Low;

    impl Draw for Low {
        fn draw(&mut self, lo: u32, _: u32) -> u32 {
            lo
        }

        fn fill(&mut self, bytes: &mut [u8]) {
            bytes.fill(0);
        }
    }

    /// C5: the rest traffic starts off; `rest` and `server_says` reach every stream's view.
    #[test]
    fn the_rest_traffic_starts_off_and_follows_the_words() {
        let mut words = words();
        assert!(!*words.rest.borrow_and_update(), "the rest traffic is on at start");
        assert!(!*words.server.borrow_and_update(), "a server takes call packets before it said so");
        rest(true);
        server_says(true);
        assert!(words.rest.has_changed().unwrap() && *words.rest.borrow_and_update());
        assert!(*words.server.borrow_and_update());
        rest(false);
        server_says(false);
        assert!(!*words.rest.borrow_and_update());
        assert!(!*words.server.borrow_and_update(), "a server rolled back mid-run is heard");
    }

    /// R4's gate: streams 1–3 only, and only while the rest traffic is on and the server takes call packets.
    #[test]
    fn only_streams_1_to_3_tick_and_only_while_on_and_heard() {
        let mut words = words();
        assert!(!words.ticks(1), "at start");
        server_says(true);
        assert!(!words.ticks(1), "the server's word alone");
        rest(true);
        assert!(words.ticks(1) && words.ticks(3));
        assert!(!words.ticks(4), "stream 4");
        rest(false);
        assert!(!words.ticks(1), "after DIM");
        rest(true);
        server_says(false);
        assert!(!words.ticks(1), "a server without call-v1");
    }

    /// R4: no deadline while the stream does not tick; then the pair — a comfort noise, 15–25 ms later its DTX
    /// packet — every 380–420 ms the stream sent nothing else.
    #[test]
    fn silence_goes_as_pairs_only_while_on_and_quiet() {
        let t0 = Instant::now();
        let ms = |n: u64| t0 + Duration::from_millis(n);
        let mut silence = Silence::default();
        assert_eq!(silence.deadline(false, t0, &mut Low), None, "off: no tick at all");
        assert_eq!(silence.deadline(true, t0, &mut Low), Some(ms(380)));
        assert_eq!(silence.deadline(true, ms(100), &mut Low), Some(ms(380)), "a pass does not push it back");
        // the comfort noise, then its DTX packet 15 ms on
        assert_eq!(silence.fire(ms(380), 0, &mut Low), Some(crate::call_shape::COMFORT_NOISE_LEN.0 as usize));
        silence.sent(1);
        assert_eq!(silence.deadline(true, ms(380), &mut Low), Some(ms(395)));
        assert_eq!(silence.fire(ms(395), 1, &mut Low), Some(crate::call_shape::DTX_LEN));
        silence.sent(2);
        assert_eq!(silence.deadline(true, ms(395), &mut Low), Some(ms(760)), "the next pair 380 ms after this one");
        // the stream sent data meanwhile: no pair, the next one 380 ms on
        assert_eq!(silence.fire(ms(760), 9, &mut Low), None);
        silence.sent(9);
        assert_eq!(silence.deadline(true, ms(760), &mut Low), Some(ms(1140)));
        assert_eq!(silence.fire(ms(1140), 9, &mut Low), Some(crate::call_shape::COMFORT_NOISE_LEN.0 as usize));
        silence.sent(10);
        // turned off between a pair's two packets: on again, a full gap later, a fresh pair — no DTX left due
        assert_eq!(silence.deadline(false, ms(1150), &mut Low), None);
        assert_eq!(silence.deadline(true, ms(2000), &mut Low), Some(ms(2380)));
        assert_eq!(silence.fire(ms(2380), 10, &mut Low), Some(crate::call_shape::COMFORT_NOISE_LEN.0 as usize));
    }

    /// Card p3-ice-in-channel: the run's word on checks is unknown until a connect line, then that line's; consent only
    /// while it says «answers» and the screen is on.
    #[test]
    fn the_checks_word_follows_connect_lines_and_consent_the_screen() {
        let mut words = words();
        assert_eq!(ice_word(), IceWord::Unknown);
        rest(true);
        assert!(!words.consents(), "before the server said");
        server_checks(true);
        assert_eq!(ice_word(), IceWord::Answers);
        assert!(words.consents());
        rest(false);
        assert!(!words.consents(), "after DIM");
        rest(true);
        server_checks(false);
        assert_eq!(ice_word(), IceWord::Old, "a server rolled back mid-run is heard");
        assert!(!words.consents());
        server_checks(true);
        assert!(words.consents(), "and one updated mid-run");
        let identity = run_ice();
        assert_eq!(identity.c, run_ice().c, "one ufrag a run");
        assert!((1..=5).contains(&identity.network_id));
    }

    #[test]
    fn consent_goes_every_2_3_to_2_7_s_only_while_on() {
        const VK: (u32, u32) = (2_300, 2_700);
        assert_eq!(crate::ice::Look::Vk.client_consent_ms(), VK);
        assert_eq!(crate::ice::Look::Dion.client_consent_ms(), (2_620, 2_690), "a browser's 2.656 s");
        let t0 = Instant::now();
        let ms = |n: u64| t0 + Duration::from_millis(n);
        let mut consent = Consent::default();
        assert_eq!(consent.deadline(false, VK, t0, &mut Low), None);
        assert_eq!(consent.deadline(true, VK, t0, &mut Low), Some(ms(2_300)));
        assert_eq!(consent.deadline(true, VK, ms(1_000), &mut Low), Some(ms(2_300)), "a pass does not push it back");
        consent.fire(VK, ms(2_300), &mut Low);
        assert_eq!(consent.deadline(true, VK, ms(2_300), &mut Low), Some(ms(4_600)));
        assert_eq!(consent.deadline(false, VK, ms(3_000), &mut Low), None);
        assert_eq!(consent.deadline(true, VK, ms(9_000), &mut Low), Some(ms(11_300)), "on again: a full gap later");
    }

    /// C3: the decoys go in free packets only.
    #[test]
    fn decoys_take_only_free_packets() {
        let pool = PacketPool::new(2);
        let mut call = CallState::new();
        let due = call.on_rtp(1_000, true, &mut Low);
        let mut sent = Vec::new();
        decoys(&mut call, due, [7, 8], &pool, &mut Low, |packet| sent.push(packet));
        // transport-cc, SR, RR and NACK were due; two packets free
        assert_eq!(sent.iter().map(|p| (p.as_slice()[1], p.len())).collect::<Vec<_>>(), vec![(205, 38), (200, 70)]);
        assert!(sent.iter().all(|p| crate::call_shape::is_rtcp(p.as_slice())));
        drop(sent);
        let due = call.on_rtp(1_200, false, &mut Low);
        let mut again = Vec::new();
        decoys(&mut call, due, [7, 8], &pool, &mut Low, |packet| again.push(packet.len()));
        assert_eq!(again, vec![38]);
    }
}
