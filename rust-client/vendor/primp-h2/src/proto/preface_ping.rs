//! csqtt (card p3-request-shape-like-web): Chrome's preface PING.
//!
//! Chrome sends a PING with the first request it writes on a connection that has read nothing for more than 10 s
//! (net/spdy/spdy_session.cc, `MaybeSendPrefacePing`), unless a PING of its own is still unanswered, and numbers its
//! PINGs per connection from 1. Measured against real Chrome 155 and a local h2 server, 2026-12-08: a request after
//! 9 s of quiet went without a PING, one after 11 s with one; each connection's PINGs carried 1, then 2, as 8-byte
//! big-endian numbers; on the wire the request's HEADERS came first, then the PING, then the request's DATA. Real
//! Chrome Android 134 to VK sent its 8 PINGs the same way, each with the first request after a quiet spell.
//!
//! The connection is Chrome's when its pseudo-header order is Chrome's (`:method :authority :scheme :path`): primp
//! sets it for its Chromium profiles alone, and it is the one mark of the browser this layer is given. Firefox and
//! Safari connections send no such PING.

use crate::frame::{Ping, PseudoId, PseudoOrder};
use crate::proto::PingPayload;

use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, Instant};

/// Chrome's `connection_at_risk_of_loss_time`: a connection that has read nothing for longer is checked with a PING.
const QUIET: Duration = Duration::from_secs(10);

#[derive(Debug)]
pub(crate) struct PrefacePing {
    start: Instant,
    /// When a frame was last read, in milliseconds from `start`.
    last_read_ms: AtomicU64,
    /// The number of the PING not yet answered; 0 when none is.
    unanswered: AtomicU64,
    /// The number the next PING carries.
    next: AtomicU64,
}

impl PrefacePing {
    /// The state of a client connection whose pseudo-header order is Chrome's; `None` for any other connection.
    pub(crate) fn for_connection(is_client: bool, order: Option<&PseudoOrder>) -> Option<Self> {
        let chrome = [PseudoId::Method, PseudoId::Authority, PseudoId::Scheme, PseudoId::Path];
        let order = order?;
        let is_chrome = order.into_iter().take(chrome.len()).eq(chrome.iter());
        (is_client && is_chrome).then(|| PrefacePing {
            start: Instant::now(),
            last_read_ms: AtomicU64::new(0),
            unanswered: AtomicU64::new(0),
            next: AtomicU64::new(1),
        })
    }

    fn now_ms(&self) -> u64 {
        u64::try_from(self.start.elapsed().as_millis()).unwrap_or(u64::MAX)
    }

    /// A frame was read from the connection.
    pub(crate) fn read(&self) {
        self.last_read_ms.store(self.now_ms(), Ordering::Relaxed);
    }

    /// Called as a request's HEADERS are written: the PING to write right after them, when one is due.
    pub(crate) fn due(&self) -> Option<Ping> {
        let quiet = self.now_ms().saturating_sub(self.last_read_ms.load(Ordering::Relaxed));
        if quiet <= QUIET.as_millis() as u64 || self.unanswered.load(Ordering::Relaxed) != 0 {
            return None;
        }
        let number = self.next.fetch_add(1, Ordering::Relaxed);
        self.unanswered.store(number, Ordering::Relaxed);
        Some(Ping::new(number.to_be_bytes()))
    }

    /// A PING ACK was read: true when it answers this connection's PING, which is then no longer unanswered.
    pub(crate) fn acked(&self, payload: &PingPayload) -> bool {
        let number = u64::from_be_bytes(*payload);
        number != 0
            && self
                .unanswered
                .compare_exchange(number, 0, Ordering::Relaxed, Ordering::Relaxed)
                .is_ok()
    }
}
