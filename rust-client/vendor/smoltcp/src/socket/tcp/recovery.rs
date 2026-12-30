//! csqtt (card p3-proxy-core): which bytes are lost, by what the receiver says it has (RFC 2018, RFC 6675 in short), and one
//! packet of them sent again for each answer that comes. Off unless [Socket::set_loss_recovery] asks for it.
//!
//! [Socket::set_loss_recovery]: super::Socket::set_loss_recovery
use crate::time::{Duration, Instant};
use crate::wire::TcpSeqNumber;
use heapless::Vec;

/// Packets above a gap before it can be a loss: a tunnel's streams let packets overtake each other.
const APART: usize = 3;

#[derive(Debug, Default)]
pub(super) struct Recovery {
    pub(super) on: bool,
    /// What the receiver has above its first missing byte: from, to, in order, apart. The third: since when something above
    /// the gap before it is there.
    had: Vec<(TcpSeqNumber, TcpSeqNumber, Instant), 32>,
    /// Under way until everything sent when the loss was seen is confirmed.
    end: Option<TcpSeqNumber>,
    /// After the timer everything goes again anyway, up to here.
    all_again: Option<TcpSeqNumber>,
    /// The last answer's time, and how long a gap may be late before it is lost.
    at: Option<Instant>,
    late: Duration,
    /// Where the next gap to send again is looked for.
    next: TcpSeqNumber,
    /// The receiver names ranges: while it names none, nothing is missing and what is not confirmed is on its way.
    names: bool,
    /// Packets that may go again now.
    may: usize,
    /// The receiver's largest packet: [APART] is counted in it.
    mss: usize,
    pub(super) losses: u32,
}

/// An answer of the receiver's.
pub(super) struct Heard<'a> {
    pub(super) now: Instant,
    /// Everything below it is there.
    pub(super) first: TcpSeqNumber,
    /// The end of what was ever sent.
    pub(super) top: TcpSeqNumber,
    pub(super) ranges: &'a [Option<(u32, u32)>; 3],
    /// It confirms bytes not confirmed before.
    pub(super) advanced: bool,
    pub(super) mss: usize,
    pub(super) late: Duration,
}

impl Recovery {
    /// A new connection of the same socket.
    pub(super) fn reset(&mut self) {
        *self = Self { on: self.on, ..Self::default() };
    }

    pub(super) fn heard(&mut self, answer: Heard) {
        let Heard { now, first, top, ranges, advanced, mss, late } = answer;
        (self.mss, self.at, self.late) = (mss, Some(now), late);
        for (left, right) in ranges.iter().flatten() {
            let (left, right) = (TcpSeqNumber(*left as i32), TcpSeqNumber(*right as i32));
            if left < right && left >= first && right <= top {
                self.add(left, right, now);
                self.names = true;
            }
        }
        self.had.retain(|had| had.1 > first);
        if self.all_again.is_some_and(|end| first >= end) {
            self.all_again = None;
        }
        if self.end.is_some_and(|end| first >= end) {
            self.end = None;
        }
        if self.end.is_some() {
            self.may = (self.may + 1).min(32);
            // a receiver that names no ranges: the next gap begins where its answer stops
            if self.next < first || (advanced && self.had.is_empty()) {
                self.next = first;
            }
        } else if self.all_again.is_none() && self.had.first().is_some_and(|had| self.lost(first, had.2)) {
            self.begin(first, top);
        }
    }

    /// Three equal answers: a loss, if the receiver names no ranges.
    pub(super) fn thrice(&mut self, first: TcpSeqNumber, top: TcpSeqNumber) {
        if self.end.is_none() && self.all_again.is_none() && self.had.is_empty() {
            self.begin(first, top);
        }
    }

    /// The timer ran out: the receiver may take back what it named, so all goes again.
    pub(super) fn timer(&mut self, top: TcpSeqNumber) {
        self.had.clear();
        (self.end, self.all_again) = (None, Some(top));
        self.losses = self.losses.wrapping_add(1);
    }

    /// The next bytes to send again, now, `most` of them. Whether there are any does not depend on `most`.
    pub(super) fn gap(&self, first: TcpSeqNumber, most: usize) -> Option<(TcpSeqNumber, usize)> {
        let end = self.end.filter(|_| self.may > 0)?;
        if self.had.is_empty() {
            return (!self.names && self.next == first && first < end).then(|| (first, (end - first).min(most)));
        }
        let mut at = if self.next < first { first } else { self.next };
        for &(left, right, since) in &self.had {
            if at < left {
                return self.lost(at, since).then(|| (at, (left - at).min(most)));
            }
            if at < right {
                at = right;
            }
        }
        None
    }

    /// What [Self::gap] named is on its way, up to `end`.
    pub(super) fn sent(&mut self, end: TcpSeqNumber) {
        self.next = end;
        self.may -= 1;
    }

    /// The gap that begins at `at`: enough is above it, and it has had its time to come.
    fn lost(&self, at: TcpSeqNumber, since: Instant) -> bool {
        self.at.is_some_and(|now| now >= since + self.late)
            && self.had.last().is_some_and(|had| had.1 - at > APART * self.mss)
    }

    fn begin(&mut self, first: TcpSeqNumber, top: TcpSeqNumber) {
        (self.end, self.next, self.may) = (Some(top), first, 2);
        self.losses = self.losses.wrapping_add(1);
    }

    fn add(&mut self, mut left: TcpSeqNumber, mut right: TcpSeqNumber, now: Instant) {
        let since = self.had.iter().filter(|had| had.1 > left).fold(now, |least, had| least.min(had.2));
        self.had.retain(|had| {
            let apart = had.1 < left || right < had.0;
            if !apart {
                (left, right) = (if had.0 < left { had.0 } else { left }, if had.1 > right { had.1 } else { right });
            }
            apart
        });
        let at = self.had.iter().position(|had| left < had.0).unwrap_or(self.had.len());
        // full: the receiver names it again
        let _ = self.had.insert(at, (left, right, since));
    }
}
