//! The core's second front: a C face (ios/csqtt_core.h) for a system that starts no programs. The run is the program's own: the same
//! arguments, the same lines in and out. Only the packets differ: they come and go by calls, in the TUN's place.
//!
//! One run per process, for the core keeps its state in globals: the extension ends its process after a run.
use crate::{
    Arguments, EXIT_FATAL, MAX_STDIN_LINE_BYTES, STDIN_QUEUE_CAPACITY, StdinLine, dispatcher::Dispatcher, events::EVENT_PREFIX,
    packet::{PacketBuf, PacketPool}, stats::Stats,
};
use clap::Parser;
use std::{
    ffi::{CStr, c_char, c_void},
    io::Write,
    panic::{AssertUnwindSafe, catch_unwind},
    sync::{
        Arc, Condvar, Mutex, OnceLock, PoisonError,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant},
};
use tokio::sync::mpsc;
use tokio_util::sync::CancellationToken;

const OK: i32 = 0;
const STARTED_BEFORE: i32 = -1;
const BAD_CALL: i32 = -2;
const NOT_RUNNING: i32 = -3;
const BUSY: i32 = -4;
const STILL_RUNNING: i32 = -5;
/// What the program exits with on arguments it cannot read.
const EXIT_ARGUMENTS: i32 = 2;

const EVENT: i32 = 1;
const WORDS: i32 = 2;

const UPLINK_QUEUE: usize = 256;
const BATCH: usize = 64;

#[repr(C)]
#[derive(Clone, Copy)]
pub struct Packet {
    bytes: *const u8,
    length: usize,
}

type LineCallback = unsafe extern "C" fn(*mut c_void, i32, *const u8, usize);
type PacketsCallback = unsafe extern "C" fn(*mut c_void, *const Packet, usize);

pub(crate) struct Face {
    context: *mut c_void,
    line: LineCallback,
    packets: PacketsCallback,
    commands: mpsc::Sender<StdinLine>,
    unread: Mutex<Option<mpsc::Receiver<StdinLine>>>,
    uplink: OnceLock<(mpsc::Sender<PacketBuf>, Arc<PacketPool>)>,
    stopping: CancellationToken,
    /// The run is starting, reads no STOP yet, and has made no call that would have to be left.
    starting: AtomicBool,
    ended: Mutex<Option<i32>>,
    end: Condvar,
}

// SAFETY: the header asks for callbacks that may be called from any thread; `context` is only handed back to them
unsafe impl Send for Face {}
unsafe impl Sync for Face {}

static FACE: OnceLock<Face> = OnceLock::new();
static STARTED: AtomicBool = AtomicBool::new(false);

/// The library's caller; none when the core runs as the program.
pub(crate) fn here() -> Option<&'static Face> {
    FACE.get()
}

/// The lines the program would read from stdin; to the first who asks.
pub(crate) fn commands() -> Option<mpsc::Receiver<StdinLine>> {
    let mut unread = here()?.unread.lock().unwrap_or_else(PoisonError::into_inner);
    // asked for twice: a channel already closed, as a stdin already read to its end
    Some(unread.take().unwrap_or_else(|| mpsc::channel(1).1))
}

pub(crate) fn starting(now: bool) {
    if let Some(face) = here() {
        face.starting.store(now, Ordering::Release);
    }
}

/// Returns when the library was told to stop and the run is still starting: it may wait long for a server. The program is
/// killed then.
pub(crate) async fn stopped_at_start() {
    let Some(face) = here() else {
        return std::future::pending().await;
    };
    face.stopping.cancelled().await;
    while !face.starting.load(Ordering::Acquire) {
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
}

/// Where the logger writes: the events, and the words for the log.
pub(crate) fn writers() -> Option<(LineWriter, LineWriter)> {
    let face = here()?;
    let writer = |kind| LineWriter { face, kind, line: Vec::new() };
    Some((writer(EVENT), writer(WORDS)))
}

/// Hands whole lines to the callback.
pub(crate) struct LineWriter {
    face: &'static Face,
    kind: i32,
    line: Vec<u8>,
}

impl Write for LineWriter {
    fn write(&mut self, bytes: &[u8]) -> std::io::Result<usize> {
        let mut parts = bytes.split(|&byte| byte == b'\n');
        self.line.extend_from_slice(parts.next().unwrap_or_default());
        for part in parts {
            self.face.say(self.kind, &self.line);
            self.line.clear();
            // a long rule from the server is megabytes: not kept for the lines after it
            self.line.shrink_to(4096);
            self.line.extend_from_slice(part);
        }
        Ok(bytes.len())
    }

    fn flush(&mut self) -> std::io::Result<()> {
        Ok(())
    }
}

impl Face {
    fn say(&self, kind: i32, text: &[u8]) {
        // SAFETY: `text` lives through the call; the rest is the caller's own
        unsafe { (self.line)(self.context, kind, text.as_ptr(), text.len()) }
    }

    fn end(&self, code: i32) {
        self.say(EVENT, format!("{EVENT_PREFIX}EXIT|{{\"code\":{code}}}").as_bytes());
        *self.ended.lock().unwrap_or_else(PoisonError::into_inner) = Some(code);
        self.end.notify_all();
    }

    /// The phone's packets to the streams: what the TUN's reader does.
    pub(crate) fn send_up(&'static self, dispatcher: Arc<Dispatcher>, stats: Arc<Stats>) -> impl Future<Output = ()> + Send {
        let (sender, mut packets) = mpsc::channel::<PacketBuf>(UPLINK_QUEUE);
        let _ = self.uplink.set((sender, dispatcher.pool().clone()));
        async move {
            let cancel = dispatcher.cancelled();
            loop {
                let packet = tokio::select! {
                    biased;
                    _ = cancel.cancelled() => return,
                    packet = packets.recv() => match packet {
                        Some(packet) => packet,
                        None => return,
                    },
                };
                if !Dispatcher::is_forwardable_packet(packet.as_slice()) {
                    continue;
                }
                dispatcher.demand.want("трафик");
                // not dropped here, as the TUN's reader does: the call services go past the tunnel, and a sign-in's or a captcha's
                // page is what brings the streams back
                if dispatcher.workers_snapshot().is_empty()
                    && let Some(diag) = &stats.diag
                {
                    diag.no_worker_drops.fetch_add(1, Ordering::Relaxed);
                }
                stats.total_bytes_up.fetch_add(packet.len() as i64, Ordering::Relaxed);
                dispatcher.dispatch(packet).await;
            }
        }
    }

    /// The streams' packets to the phone: what the TUN's writer does.
    pub(crate) async fn take_down(&'static self, dispatcher: Arc<Dispatcher>, stats: Arc<Stats>) {
        let cancel = dispatcher.cancelled();
        let mut batch: Vec<PacketBuf> = Vec::with_capacity(BATCH);
        loop {
            while batch.len() < BATCH
                && let Some(mut packet) = dispatcher.pop_inbound()
            {
                crate::dispatcher::strip_legacy_downlink_prefix(&mut packet);
                if Dispatcher::is_forwardable_packet(packet.as_slice()) {
                    batch.push(packet);
                }
            }
            if batch.is_empty() {
                tokio::select! {
                    biased;
                    _ = cancel.cancelled() => return,
                    _ = dispatcher.inbound_ready() => {}
                }
                continue;
            }
            self.hand_down(&batch);
            stats.total_bytes_down.fetch_add(batch.iter().map(|packet| packet.len() as i64).sum(), Ordering::Relaxed);
            batch.clear();
            tokio::task::yield_now().await;
            if cancel.is_cancelled() {
                return;
            }
        }
    }

    fn hand_down(&self, batch: &[PacketBuf]) {
        let mut packets = [Packet { bytes: std::ptr::null(), length: 0 }; BATCH];
        for (packet, buffer) in packets.iter_mut().zip(batch) {
            *packet = Packet { bytes: buffer.as_slice().as_ptr(), length: buffer.len() };
        }
        // SAFETY: the buffers in `batch` live through the call
        unsafe { (self.packets)(self.context, packets.as_ptr(), batch.len().min(BATCH)) }
    }
}

/// SAFETY: `items` is null or `count` pointers, each null or a C string.
unsafe fn texts(items: *const *const c_char, count: usize) -> Option<Vec<String>> {
    if count == 0 {
        return Some(Vec::new());
    }
    if items.is_null() {
        return None;
    }
    // SAFETY: the caller's word, above
    unsafe { std::slice::from_raw_parts(items, count) }
        .iter()
        .map(|&item| (!item.is_null()).then(|| unsafe { CStr::from_ptr(item) }.to_str().ok().map(str::to_owned)).flatten())
        .collect()
}

/// SAFETY: as ios/csqtt_core.h says.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn csqtt_start(
    arguments: *const *const c_char,
    argument_count: usize,
    settings: *const *const c_char,
    setting_count: usize,
    context: *mut c_void,
    line: Option<LineCallback>,
    packets: Option<PacketsCallback>,
) -> i32 {
    // SAFETY: the header's
    let (arguments, settings) = unsafe { (texts(arguments, argument_count), texts(settings, setting_count)) };
    let (Some(arguments), Some(settings), Some(line), Some(packets)) = (arguments, settings, line, packets) else {
        return BAD_CALL;
    };
    let settings: Option<std::collections::HashMap<_, _>> =
        settings.iter().map(|setting| setting.split_once('=').map(|(name, value)| (name.to_owned(), value.to_owned()))).collect();
    let Some(settings) = settings else {
        return BAD_CALL;
    };
    if STARTED.swap(true, Ordering::AcqRel) {
        return STARTED_BEFORE;
    }
    let _ = crate::settings::GIVEN.set(settings);
    let (commands, unread) = mpsc::channel(STDIN_QUEUE_CAPACITY);
    let face = FACE.get_or_init(|| Face {
        context,
        line,
        packets,
        commands,
        unread: Mutex::new(Some(unread)),
        uplink: OnceLock::new(),
        stopping: CancellationToken::new(),
        starting: AtomicBool::new(false),
        ended: Mutex::new(None),
        end: Condvar::new(),
    });
    std::panic::set_hook(Box::new(|info| crate::log_error!("[PANIC] Rust client task failed: {info}")));
    let run = move || {
        let code = catch_unwind(AssertUnwindSafe(|| run(arguments))).unwrap_or(EXIT_FATAL);
        face.end(code);
    };
    if std::thread::Builder::new().name("csqtt".to_owned()).spawn(run).is_err() {
        face.end(EXIT_FATAL);
    }
    OK
}

fn run(arguments: Vec<String>) -> i32 {
    // the relay's connections are a file each, and iOS gives a process 256
    crate::proxy::more_files();
    let named = std::iter::once("client".to_owned()).chain(arguments);
    match Arguments::try_parse_from(crate::normalized_arguments(named)) {
        Ok(arguments) => crate::run_to_end(arguments),
        Err(error) => {
            crate::log_error!("[ФАТАЛ] {error}");
            let _ = crate::logging::shutdown(Duration::from_secs(1));
            EXIT_ARGUMENTS
        }
    }
}

/// SAFETY: `line` is null or a C string.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn csqtt_command(line: *const c_char) -> i32 {
    let Some(face) = here() else {
        return NOT_RUNNING;
    };
    if line.is_null() {
        return BAD_CALL;
    }
    // SAFETY: the header's
    match unsafe { CStr::from_ptr(line) }.to_str() {
        Ok(line) if line.len() <= MAX_STDIN_LINE_BYTES => face.command(line),
        _ => BAD_CALL,
    }
}

impl Face {
    fn command(&self, line: &str) -> i32 {
        match self.commands.try_send(Ok(line.to_owned())) {
            Ok(()) => OK,
            Err(mpsc::error::TrySendError::Full(_)) => BUSY,
            Err(mpsc::error::TrySendError::Closed(_)) => NOT_RUNNING,
        }
    }
}

/// SAFETY: `packets` is null or `count` packets, each with its bytes readable.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn csqtt_packets_in(packets: *const Packet, count: usize) {
    let Some((uplink, pool)) = here().and_then(|face| face.uplink.get()) else {
        return;
    };
    if packets.is_null() || count == 0 {
        return;
    }
    // a callback runs on the core's own threads, which must not wait for the core
    let may_wait = tokio::runtime::Handle::try_current().is_err();
    // SAFETY: the header's
    for packet in unsafe { std::slice::from_raw_parts(packets, count) } {
        if packet.bytes.is_null() || packet.length == 0 {
            continue;
        }
        // no buffer: lost, as in a full TUN, and sent again by whoever sent it
        let Some(mut buffer) = pool.try_acquire() else {
            continue;
        };
        let area = buffer.read_area();
        if packet.length > area.len() {
            continue;
        }
        // SAFETY: the header's; `area` is that long
        area[..packet.length].copy_from_slice(unsafe { std::slice::from_raw_parts(packet.bytes, packet.length) });
        if buffer.set_read_len(packet.length).is_err() {
            continue;
        }
        if let Err(mpsc::error::TrySendError::Full(buffer)) = uplink.try_send(buffer)
            && may_wait
            && uplink.blocking_send(buffer).is_err()
        {
            return;
        }
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn csqtt_stop(milliseconds: u32) -> i32 {
    let Some(face) = here() else {
        return NOT_RUNNING;
    };
    let until = Instant::now() + Duration::from_millis(milliseconds.into());
    face.stopping.cancel();
    let mut asked = false;
    let mut ended = face.ended.lock().unwrap_or_else(PoisonError::into_inner);
    loop {
        if let Some(code) = *ended {
            return code;
        }
        asked = asked || face.command("STOP") != BUSY;
        let left = until.saturating_duration_since(Instant::now());
        if left.is_zero() {
            return STILL_RUNNING;
        }
        let nap = if asked { left } else { left.min(Duration::from_millis(50)) };
        ended = face.end.wait_timeout(ended, nap).unwrap_or_else(PoisonError::into_inner).0;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    extern "C" fn heard(context: *mut c_void, kind: i32, text: *const u8, length: usize) {
        // SAFETY: the test's own vector, which outlives the run; the text is the call's
        let (lines, text) = unsafe { (&*context.cast::<Mutex<Vec<(i32, String)>>>(), std::slice::from_raw_parts(text, length)) };
        lines.lock().unwrap().push((kind, String::from_utf8(text.to_vec()).unwrap()));
    }

    extern "C" fn nothing(_: *mut c_void, _: *const Packet, _: usize) {}

    #[test]
    fn a_writer_hands_over_whole_lines() {
        let lines: Mutex<Vec<(i32, String)>> = Mutex::default();
        let (commands, unread) = mpsc::channel(1);
        let face: &'static Face = Box::leak(Box::new(Face {
            context: (&raw const lines).cast_mut().cast(),
            line: heard,
            packets: nothing,
            commands,
            unread: Mutex::new(Some(unread)),
            uplink: OnceLock::new(),
            stopping: CancellationToken::new(),
            starting: AtomicBool::new(false),
            ended: Mutex::new(None),
            end: Condvar::new(),
        }));
        let mut writer = LineWriter { face, kind: WORDS, line: Vec::new() };
        for piece in ["on", "e (x", "2)\ntwo\n", "\nthr"] {
            writer.write_all(piece.as_bytes()).unwrap();
        }
        let said: Vec<String> = lines.lock().unwrap().iter().map(|(_, line)| line.clone()).collect();
        assert_eq!(said, ["one (x2)", "two", ""]);
        assert_eq!(face.command("one"), OK);
        assert_eq!(face.command("two"), BUSY);
    }
}
