//! Card p3-share-path («Раздать VPN»): the path of the phone's hotspot guests through the tunnel.
//!
//! Android sends what the guests send into a tun of its own beside the VPN's, already translated to that tun's address
//! ([SHARE_ADDRESS]). The server takes packets from the session's tunnel address only, so a guest's packet gets that
//! address and a port of a pool the phone itself seldom uses, and then goes the phone's own road (the dispatcher's
//! dispatch). On the way back a packet to a pool port a guest holds is the guest's; everything else is the phone's.
//!
//! The pool port is made from the guest's ([home]), so a restarted core, whose table is empty, gives a live connection
//! the port it had. An entry is one atomic, read by every stream's task and never half-written: the phone's packets take
//! no lock here, and with no sharing since the core's start they cost one load each way.
//!
//! A guest gets the internet only: IPv4, TCP, UDP and ping, no private address. The share tun names two resolvers of its
//! own ([SHARE_RESOLVERS]), which stand for whatever the tunnel's resolvers are now, for DNS alone.

use crate::{
    direct_relay::is_local_or_private_ip,
    ip_fragments::{DatagramId, ipv4_fragment},
    packet::PacketBuf,
};
use crossbeam_queue::ArrayQueue;
use std::{
    net::{IpAddr, Ipv4Addr},
    ops::Range,
    sync::{
        OnceLock,
        atomic::{AtomicBool, AtomicU16, AtomicU32, AtomicU64, Ordering::Relaxed},
    },
};
use tokio::sync::Notify;

/// The share tun's address and resolvers, of a documentation range no guest needs; the app sets the same ones.
const SHARE_ADDRESS: [u8; 4] = [192, 0, 2, 1];
const SHARE_RESOLVERS: [[u8; 4]; 2] = [[192, 0, 2, 2], [192, 0, 2, 3]];

/// Below 32768, where the phone's own ports begin on Linux. Nothing rests on that: a pool port the phone sends from is
/// the phone's ([Guests::phone_sends]).
const POOL: Range<u16> = 1024..32_768;
const POOL_LEN: u16 = POOL.end - POOL.start;

const TCP: usize = 0;
const UDP: usize = 1;
/// A ping's id is its port.
const PING: usize = 2;
/// How long an unused entry is held, by kind: RFC 5382's least for TCP, RFC 4787's 5 min for the others.
const IDLE_SECS: [u32; 3] = [2 * 3600 + 4 * 60, 300, 300];

/// Within the transport header, by kind: the sender's port, the receiver's port, the checksum.
const FROM_AT: [usize; 3] = [0, 0, 4];
const TO_AT: [usize; 3] = [2, 2, 4];
const SUM_AT: [usize; 3] = [16, 6, 2];
const L4_LEAST: [usize; 3] = [20, 8, 8];

const SOURCE: usize = 12;
const DESTINATION: usize = 16;
const IP_SUM: usize = 10;

const ECHO_REPLY: u8 = 0;
const ECHO_REQUEST: u8 = 8;

/// An entry: its owner, which of [SHARE_RESOLVERS] the guest asked through this port, the guest's port and the second
/// of its last use. 0 is free.
const GUEST: u64 = 1 << 63;
const PHONE: u64 = 1 << 62;
const ASKED: [u64; 2] = [1 << 48, 1 << 49];
const PORT_SHIFT: u32 = 32;

fn guest_entry(port: u16) -> u64 {
    GUEST | u64::from(port) << PORT_SHIFT
}

fn live(entry: u64, kind: usize, now: u32) -> bool {
    entry != 0 && now.saturating_sub(entry as u32) <= IDLE_SECS[kind]
}

/// The pool port a guest's port gets when it is free. 28 232 ports of Android's and Linux's range and 16 384 of iOS's
/// and Windows' each fit the pool with no two alike.
fn home(port: u16) -> u16 {
    POOL.start + port % POOL_LEN
}

/// The guest's port a pool port is the [home] of, among those devices send from: Android's and Linux's first, and iOS's and
/// Windows' where theirs have none.
fn lives_at(port: u16) -> u16 {
    let guest = port - POOL.start + POOL_LEN;
    if guest < 32_768 { guest + POOL_LEN } else { guest }
}

fn now() -> u32 {
    crate::clock::Instant::now().secs()
}

/// The dispatcher's part: the tunnel address, known with no sharing too, and the guests from the first sharing on.
#[derive(Default)]
pub(crate) struct Share {
    tunnel: AtomicU32,
    guests: OnceLock<Box<Guests>>,
}

impl Share {
    /// The address the server gave the session (TUNCONF).
    pub(crate) fn set_tunnel(&self, address: &str) {
        if let Ok(address) = address.trim().parse::<Ipv4Addr>() {
            self.tunnel.store(address.to_bits(), Relaxed);
        }
    }

    pub(crate) fn tunnel(&self) -> [u8; 4] {
        self.tunnel.load(Relaxed).to_be_bytes()
    }

    #[inline(always)]
    pub(crate) fn guests(&self) -> Option<&Guests> {
        self.guests.get().map(Box::as_ref)
    }

    /// The guests while something is shared.
    #[inline(always)]
    pub(crate) fn sharing(&self) -> Option<&Guests> {
        self.guests().filter(|guests| guests.open.load(Relaxed))
    }

    /// A share tun arrived with the tunnel's resolvers («10.66.67.1,1.1.1.1»). The table is kept from the last one: a
    /// changed DNS setting sends the tun again.
    pub(crate) fn open(&self, resolvers: &[u8], queue: usize) -> &Guests {
        let guests = self.guests.get_or_init(|| Box::new(Guests::new(queue)));
        let mut given = std::str::from_utf8(resolvers)
            .unwrap_or_default()
            .split(',')
            .filter_map(|address| address.trim().parse::<Ipv4Addr>().ok())
            .map(Ipv4Addr::to_bits);
        let first = given.next().unwrap_or(0);
        guests.resolvers[0].store(first, Relaxed);
        guests.resolvers[1].store(given.next().unwrap_or(first), Relaxed);
        guests.open.store(true, Relaxed);
        guests
    }

    /// The phone's own packet on its way out.
    #[inline(always)]
    pub(crate) fn phone_sends(&self, packet: &[u8]) {
        if let Some(guests) = self.sharing() {
            guests.phone_sends(packet);
        }
    }
}

#[derive(Default)]
struct Counts {
    out: AtomicU64,
    back: AtomicU64,
    /// from another address than the share tun's
    foreign: AtomicU64,
    private: AtomicU64,
    /// no IPv4, or neither TCP, UDP nor a ping
    other: AtomicU64,
    /// no tunnel address or no resolver yet, or every pool port the phone's
    no_way: AtomicU64,
}

pub(crate) struct Guests {
    open: AtomicBool,
    /// the tunnel's resolvers behind [SHARE_RESOLVERS], 0: none
    resolvers: [AtomicU32; 2],
    /// by kind and pool port
    entries: [Box<[AtomicU64]>; 3],
    /// by kind and guest port: the pool port it got last, 0: none. The entry says whether it still holds.
    ports: [Box<[AtomicU16]>; 3],
    fragments: [AtomicU64; 64],
    /// what goes back to the guests
    pub(crate) queue: ArrayQueue<PacketBuf>,
    pub(crate) wake: Notify,
    counts: Counts,
}

impl Guests {
    fn new(queue: usize) -> Self {
        Self {
            open: AtomicBool::new(false),
            resolvers: Default::default(),
            entries: std::array::from_fn(|_| (0..POOL.end).map(|_| AtomicU64::new(0)).collect()),
            ports: std::array::from_fn(|_| (0..=u16::MAX).map(|_| AtomicU16::new(0)).collect()),
            fragments: std::array::from_fn(|_| AtomicU64::new(0)),
            queue: ArrayQueue::new(queue),
            wake: Notify::new(),
            counts: Counts::default(),
        }
    }

    /// The share tun is gone: nothing is a guest's any more. Says what the sharing carried and refused.
    pub(crate) fn close(&self) {
        self.open.store(false, Relaxed);
        while self.queue.pop().is_some() {}
        let take = |count: &AtomicU64| count.swap(0, Relaxed);
        let counts = &self.counts;
        crate::log_error!(
            "[РАЗДАЧА] Закончена: пакетов от устройств {}, к ним {}; не пропущено: чужой адрес {}, частные сети {}, прочее {}, некуда {}",
            take(&counts.out),
            take(&counts.back),
            take(&counts.foreign),
            take(&counts.private),
            take(&counts.other),
            take(&counts.no_way)
        );
    }

    fn resolver(&self, index: usize) -> [u8; 4] {
        self.resolvers[index].load(Relaxed).to_be_bytes()
    }

    /// A packet of the share tun, whole by its header's lengths (the dispatcher's is_forwardable_packet): true when it may
    /// go into the tunnel, now as the phone's own.
    pub(crate) fn outbound(&self, packet: &mut [u8], tunnel: [u8; 4]) -> bool {
        let refuse = |count: &AtomicU64| {
            count.fetch_add(1, Relaxed);
            false
        };
        let counts = &self.counts;
        if packet[0] >> 4 != 4 {
            return refuse(&counts.other);
        }
        let source = address(packet, SOURCE);
        if source != SHARE_ADDRESS {
            let seen = counts.foreign.fetch_add(1, Relaxed) + 1;
            if seen == 1 || seen.is_multiple_of(1000) {
                crate::log_error!("[РАЗДАЧА] Пакет #{seen} с чужим адресом {} не пропущен", Ipv4Addr::from(source));
            }
            return false;
        }
        let Some(kind) = kind(packet[9]) else {
            return refuse(&counts.other);
        };
        let mut target = address(packet, DESTINATION);
        let asked = SHARE_RESOLVERS.iter().position(|resolver| *resolver == target);
        if let Some(index) = asked {
            target = self.resolver(index);
        } else if is_local_or_private_ip(&IpAddr::from(target)) {
            return refuse(&counts.private);
        }
        if tunnel == [0; 4] || target == [0; 4] {
            return refuse(&counts.no_way);
        }
        let mut sum = None;
        if ipv4_fragment(packet).is_none_or(|fragment| fragment.first) {
            let l4 = header_len(packet);
            if packet.len() < l4 + L4_LEAST[kind] || (kind == PING && packet[l4] != ECHO_REQUEST) {
                return refuse(&counts.other);
            }
            // the resolver may be the server itself, and a guest gets its DNS alone, not its panel
            if asked.is_some() && (kind == PING || word(packet, l4 + TO_AT[kind]) != 53) {
                return refuse(&counts.private);
            }
            let from = l4 + FROM_AT[kind];
            let Some(port) = self.port_for(kind, word(packet, from), asked, target) else {
                return refuse(&counts.no_way);
            };
            sum = transport_sum(packet, l4, kind);
            put(packet, from, &port.to_be_bytes(), [sum, None]);
        }
        set_address(packet, 0, SOURCE, tunnel, sum, kind);
        set_address(packet, 0, DESTINATION, target, sum, kind);
        no_zero_sum(packet, sum, kind);
        counts.out.fetch_add(1, Relaxed);
        true
    }

    /// The pool port of a guest's port: the one it holds, or a new one — its [home], the next free one after it, or with
    /// the pool full the guests' longest unused. Only the share tun's reader calls it.
    fn port_for(&self, kind: usize, guest: u16, asked: Option<usize>, target: [u8; 4]) -> Option<u16> {
        let now = now();
        let (entries, held) = (&self.entries[kind], &self.ports[kind][usize::from(guest)]);
        let mark = asked.map_or(0, |index| ASKED[index]);
        // asked by its real address, a resolver answers from that one
        let direct = asked.is_none() && (0..2).any(|index| self.resolver(index) == target);
        let used = |entry: u64| {
            let marks = if direct { 0 } else { entry & (ASKED[0] | ASKED[1]) };
            guest_entry(guest) | marks | mark | u64::from(now)
        };
        let own = |entry: u64| {
            let same = entry & (GUEST | u64::from(u16::MAX) << PORT_SHIFT) == guest_entry(guest);
            (same && live(entry, kind, now)).then(|| used(entry))
        };
        // its home is the guest's without a word from it when an answer came first ([Self::held])
        for port in [held.load(Relaxed), home(guest)] {
            if port != 0 && entries[usize::from(port)].fetch_update(Relaxed, Relaxed, own).is_ok() {
                held.store(port, Relaxed);
                return Some(port);
            }
        }
        let mut oldest: Option<(u32, u16, u64)> = None;
        let take = |port: u16, entry: u64| {
            let taken = entries[usize::from(port)].compare_exchange(entry, used(0), Relaxed, Relaxed).is_ok();
            taken.then(|| held.store(port, Relaxed)).map(|()| port)
        };
        for step in 0..POOL_LEN {
            let port = home(home(guest) - POOL.start + step);
            let entry = entries[usize::from(port)].load(Relaxed);
            if !live(entry, kind, now) {
                if let Some(port) = take(port, entry) {
                    return Some(port);
                }
            } else if entry & GUEST != 0 && oldest.is_none_or(|(last, ..)| (entry as u32) < last) {
                oldest = Some((entry as u32, port, entry));
            }
        }
        oldest.and_then(|(_, port, entry)| take(port, entry))
    }

    /// The entry of a pool port a guest holds, used now. A TCP or UDP port nobody holds is taken for the guest whose [home]
    /// it is: after a core restart a site may speak first, and the phone's kernel would reset the guest's connection.
    fn held(&self, kind: usize, port: u16) -> Option<u64> {
        if !POOL.contains(&port) {
            return None;
        }
        let slot = &self.entries[kind][usize::from(port)];
        let entry = slot.load(Relaxed);
        let now = now();
        if !live(entry, kind, now) {
            if kind == PING {
                return None;
            }
            let adopted = guest_entry(lives_at(port)) | u64::from(now);
            // lost to another task: that packet's entry is the port's
            let taken = slot.compare_exchange(entry, adopted, Relaxed, Relaxed);
            return Some(taken.map_or_else(|other| other, |_| adopted)).filter(|entry| entry & GUEST != 0);
        }
        if entry & GUEST == 0 {
            return None;
        }
        if entry as u32 != now {
            // lost to another task: that one used, moved or took it, and each is newer than this
            let _ = slot.compare_exchange(entry, entry >> 32 << 32 | u64::from(now), Relaxed, Relaxed);
        }
        Some(entry)
    }

    /// Which of [SHARE_RESOLVERS] the guest behind `entry` knows `resolver` by.
    fn asked_as(&self, entry: u64, resolver: [u8; 4]) -> Option<usize> {
        (0..2).find(|index| entry & ASKED[*index] != 0 && self.resolver(*index) == resolver)
    }

    /// Takes a packet on its way to the phone when it is a guest's: true, and it is translated for the share tun.
    pub(crate) fn inbound(&self, packet: &mut [u8], tunnel: [u8; 4]) -> bool {
        if packet.len() < 20 || packet[0] >> 4 != 4 {
            return false;
        }
        // before TUNCONF the address is not known yet, and all that comes down is this session's
        let to = address(packet, DESTINATION);
        if tunnel != [0; 4] && to != tunnel {
            return false;
        }
        let tunnel = to;
        let l4 = header_len(packet);
        let Some(kind) = kind(packet[9]).filter(|_| l4 >= 20) else {
            return false;
        };
        let fragment = ipv4_fragment(packet);
        if let Some(fragment) = fragment.filter(|fragment| !fragment.first) {
            let Some(asked) = self.follow(&fragment.datagram, kind) else {
                return false;
            };
            self.hand_back(packet, asked, None, kind);
            return true;
        }
        if packet.len() < l4 + L4_LEAST[kind] {
            return false;
        }
        if kind == PING && packet[l4] != ECHO_REPLY {
            return matches!(packet[l4], 3 | 11 | 12) && self.inbound_error(packet, l4, tunnel);
        }
        let to = l4 + TO_AT[kind];
        let Some(entry) = self.held(kind, word(packet, to)) else {
            return false;
        };
        let asked = self.asked_as(entry, address(packet, SOURCE));
        if let Some(fragment) = fragment {
            self.record(&fragment.datagram, kind, asked);
        }
        let sum = transport_sum(packet, l4, kind);
        put(packet, to, &((entry >> PORT_SHIFT) as u16).to_be_bytes(), [sum, None]);
        self.hand_back(packet, asked, sum, kind);
        true
    }

    fn hand_back(&self, packet: &mut [u8], asked: Option<usize>, sum: Option<usize>, kind: usize) {
        set_address(packet, 0, DESTINATION, SHARE_ADDRESS, sum, kind);
        if let Some(index) = asked {
            set_address(packet, 0, SOURCE, SHARE_RESOLVERS[index], sum, kind);
        }
        no_zero_sum(packet, sum, kind);
        self.counts.back.fetch_add(1, Relaxed);
    }

    /// An ICMP error (unreachable, time exceeded, a bad header) is about the packet it quotes: a guest's when that one
    /// left from a guest's pool port. The quote is turned back too, so the phone's kernel finds the guest by it.
    fn inbound_error(&self, packet: &mut [u8], l4: usize, tunnel: [u8; 4]) -> bool {
        let end = packet.len().min(usize::from(word(packet, 2)));
        let quote = l4 + 8;
        if end < quote + 20 || packet[quote] >> 4 != 4 {
            return false;
        }
        let quoted_l4 = quote + header_len(&packet[quote..]);
        let Some(kind) = kind(packet[quote + 9]) else {
            return false;
        };
        if quoted_l4 < quote + 20
            || end < quoted_l4 + 8
            || address(packet, quote + SOURCE) != tunnel
            || word(packet, quote + 6) & 0x1fff != 0
            || checksum(&packet[l4..end]) != 0
        {
            return false;
        }
        let from = quoted_l4 + FROM_AT[kind];
        let Some(entry) = self.held(kind, word(packet, from)) else {
            return false;
        };
        let sum = transport_sum(&packet[..end], quoted_l4, kind);
        put(packet, from, &((entry >> PORT_SHIFT) as u16).to_be_bytes(), [sum, None]);
        set_address(packet, quote, SOURCE, SHARE_ADDRESS, sum, kind);
        if let Some(index) = self.asked_as(entry, address(packet, quote + DESTINATION)) {
            set_address(packet, quote, DESTINATION, SHARE_RESOLVERS[index], sum, kind);
        }
        put(packet, l4 + SUM_AT[PING], &[0, 0], [None, None]);
        let sum = checksum(&packet[l4..end]);
        put(packet, l4 + SUM_AT[PING], &sum.to_be_bytes(), [None, None]);
        self.hand_back(packet, None, None, PING);
        true
    }

    /// The phone's own packet from a pool port makes the port the phone's, a guest's connection on it or not.
    fn phone_sends(&self, packet: &[u8]) {
        if packet[0] >> 4 != 4 || ipv4_fragment(packet).is_some_and(|fragment| !fragment.first) {
            return;
        }
        let l4 = header_len(packet);
        let Some(kind) = kind(packet[9]) else {
            return;
        };
        if packet.len() < l4 + L4_LEAST[kind] || (kind == PING && packet[l4] != ECHO_REQUEST) {
            return;
        }
        let port = word(packet, l4 + FROM_AT[kind]);
        if POOL.contains(&port) {
            self.entries[kind][usize::from(port)].store(PHONE | u64::from(now()), Relaxed);
        }
    }

    /// The first piece of a datagram to a guest: the later ones, which carry no ports, follow it for [FRAGMENT_SECS].
    /// A slot, by the datagram's id: its source, id and kind, how the guest knows the source, the second.
    fn record(&self, datagram: &DatagramId, kind: usize, asked: Option<usize>) {
        let asked = asked.map_or(0, |index| index as u64 + 1);
        self.fragments[usize::from(datagram.id) % 64]
            .store(datagram_key(datagram, kind) | asked << 12 | u64::from(now()) & 0xfff, Relaxed);
    }

    /// Whether a later piece is a guest's; inside, the resolver the guest knows its source by.
    fn follow(&self, datagram: &DatagramId, kind: usize) -> Option<Option<usize>> {
        let slot = self.fragments[usize::from(datagram.id) % 64].load(Relaxed);
        let age = now().wrapping_sub(slot as u32) & 0xfff;
        (slot & !0x3fff == datagram_key(datagram, kind) && age <= FRAGMENT_SECS)
            .then(|| (slot >> 12 & 3).checked_sub(1).map(|index| index as usize))
    }
}

const FRAGMENT_SECS: u32 = 30;

fn datagram_key(datagram: &DatagramId, kind: usize) -> u64 {
    u64::from(u32::from_be_bytes(datagram.src)) << 32 | u64::from(datagram.id) << 16 | (kind as u64) << 14
}

fn kind(protocol: u8) -> Option<usize> {
    match protocol {
        6 => Some(TCP),
        17 => Some(UDP),
        1 => Some(PING),
        _ => None,
    }
}

fn header_len(packet: &[u8]) -> usize {
    usize::from(packet[0] & 0x0f) * 4
}

fn word(packet: &[u8], at: usize) -> u16 {
    u16::from_be_bytes([packet[at], packet[at + 1]])
}

fn address(packet: &[u8], at: usize) -> [u8; 4] {
    [packet[at], packet[at + 1], packet[at + 2], packet[at + 3]]
}

/// Where the transport checksum is, when there is one to keep right: not past the end of a quote, not on a UDP datagram
/// sent without.
fn transport_sum(packet: &[u8], l4: usize, kind: usize) -> Option<usize> {
    let at = l4 + SUM_AT[kind];
    (packet.len() >= at + 2 && (kind != UDP || word(packet, at) != 0)).then_some(at)
}

/// Sets an address of the IPv4 packet that starts at `ip`. TCP's and UDP's checksum covers it, a ping's does not.
fn set_address(packet: &mut [u8], ip: usize, field: usize, address: [u8; 4], sum: Option<usize>, kind: usize) {
    put(packet, ip + field, &address, [Some(ip + IP_SUM), sum.filter(|_| kind != PING)]);
}

/// Writes whole 16-bit words and keeps the checksums that cover them right (RFC 1624, equation 3).
fn put(packet: &mut [u8], at: usize, value: &[u8], sums: [Option<usize>; 2]) {
    for (index, new) in value.chunks_exact(2).enumerate() {
        let at = at + index * 2;
        let old = word(packet, at);
        for sum_at in sums.into_iter().flatten() {
            let sum = u32::from(!word(packet, sum_at)) + u32::from(!old) + u32::from(word(new, 0));
            packet[sum_at..sum_at + 2].copy_from_slice(&(!fold(sum)).to_be_bytes());
        }
        packet[at..at + 2].copy_from_slice(new);
    }
}

/// A UDP checksum that comes out as 0 is sent as 0xffff: 0 says there is none.
fn no_zero_sum(packet: &mut [u8], sum: Option<usize>, kind: usize) {
    if let Some(at) = sum.filter(|at| kind == UDP && word(packet, *at) == 0) {
        packet[at..at + 2].copy_from_slice(&[0xff, 0xff]);
    }
}

fn fold(mut sum: u32) -> u16 {
    while sum > 0xffff {
        sum = (sum & 0xffff) + (sum >> 16);
    }
    sum as u16
}

/// The internet checksum of `bytes`: 0 over a message that carries its own right one.
fn checksum(bytes: &[u8]) -> u16 {
    let sum = bytes.chunks(2).map(|pair| u32::from(u16::from_be_bytes([pair[0], *pair.get(1).unwrap_or(&0)]))).sum();
    !fold(sum)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::clock::tests::sleep;
    use std::time::Duration;

    const TUNNEL: [u8; 4] = [10, 66, 67, 2];
    const SITE: [u8; 4] = [203, 0, 113, 7];
    const DNS: [[u8; 4]; 2] = [[10, 66, 67, 1], [1, 1, 1, 1]];

    fn sharing() -> Share {
        let share = Share::default();
        share.set_tunnel("10.66.67.2");
        share.open(b"10.66.67.1,1.1.1.1", 8);
        share
    }

    /// The checksum over a pseudo-header, written apart from the code under test.
    fn full_sum(packet: &[u8], l4: usize, pseudo: bool) -> u32 {
        let mut bytes = packet[l4..].to_vec();
        if pseudo {
            bytes.resize(bytes.len().next_multiple_of(2), 0);
            bytes.extend_from_slice(&packet[12..20]);
            bytes.extend_from_slice(&[0, packet[9]]);
            bytes.extend_from_slice(&((packet.len() - l4) as u16).to_be_bytes());
        }
        let mut sum = 0u64;
        for (index, byte) in bytes.iter().enumerate() {
            sum += u64::from(*byte) << if index % 2 == 0 { 8 } else { 0 };
        }
        (sum % 0xffff) as u32
    }

    fn assert_sums(packet: &[u8]) {
        let l4 = header_len(packet);
        assert_eq!(full_sum(&packet[..l4], 0, false), 0, "the IP header's checksum");
        assert_eq!(full_sum(packet, l4, packet[9] != 1), 0, "the transport checksum");
    }

    /// An IPv4 packet with its checksums right: `first` and `second` are its ports, or a ping's type and id.
    fn packet(protocol: u8, from: [u8; 4], to: [u8; 4], first: u16, second: u16, payload: &[u8]) -> Vec<u8> {
        let head = if protocol == 6 { 20 } else { 8 };
        let mut packet = vec![0u8; 20 + head + payload.len()];
        packet[0] = 0x45;
        let total = packet.len() as u16;
        packet[2..4].copy_from_slice(&total.to_be_bytes());
        packet[4..6].copy_from_slice(&0x1234u16.to_be_bytes());
        packet[8] = 64;
        packet[9] = protocol;
        packet[12..16].copy_from_slice(&from);
        packet[16..20].copy_from_slice(&to);
        if protocol == 1 {
            packet[20] = first as u8;
            packet[24..26].copy_from_slice(&second.to_be_bytes());
        } else {
            packet[20..22].copy_from_slice(&first.to_be_bytes());
            packet[22..24].copy_from_slice(&second.to_be_bytes());
        }
        if protocol == 6 {
            packet[32] = 0x50;
        } else if protocol == 17 {
            packet[24..26].copy_from_slice(&(total - 20).to_be_bytes());
        }
        packet[20 + head..].copy_from_slice(payload);
        let kind = kind(protocol).unwrap();
        let sum = (0xffff - full_sum(&packet, 20, protocol != 1)) as u16;
        packet[20 + SUM_AT[kind]..22 + SUM_AT[kind]].copy_from_slice(&sum.to_be_bytes());
        let sum = (0xffff - full_sum(&packet[..20], 0, false)) as u16;
        packet[10..12].copy_from_slice(&sum.to_be_bytes());
        assert_sums(&packet);
        packet
    }

    fn out(share: &Share, packet: &mut [u8]) -> bool {
        share.guests().unwrap().outbound(packet, share.tunnel())
    }

    fn back(share: &Share, packet: &mut [u8]) -> bool {
        share.sharing().is_some_and(|guests| guests.inbound(packet, share.tunnel()))
    }

    /// The pool port a guest's UDP port gets now.
    fn port_of(share: &Share, guest: u16) -> u16 {
        let mut sent = packet(17, SHARE_ADDRESS, SITE, guest, 443, b"x");
        assert!(out(share, &mut sent));
        word(&sent, 20)
    }

    #[test]
    fn tcp_udp_and_ping_go_out_as_the_phones_and_come_back_as_the_guests() {
        let share = sharing();
        for (protocol, payload) in [(6, &b"hello"[..]), (17, b"four"), (17, b""), (6, b"")] {
            let mut sent = packet(protocol, SHARE_ADDRESS, SITE, 40001, 443, payload);
            assert!(out(&share, &mut sent));
            assert_eq!((address(&sent, 12), address(&sent, 16)), (TUNNEL, SITE));
            let port = word(&sent, 20);
            assert!(POOL.contains(&port), "{port}");
            assert_eq!(&sent[sent.len() - payload.len()..], payload);
            assert_sums(&sent);
            let mut answer = packet(protocol, SITE, TUNNEL, 443, port, payload);
            assert!(back(&share, &mut answer));
            assert_eq!(answer, packet(protocol, SITE, SHARE_ADDRESS, 443, 40001, payload));
        }
        let mut ping = packet(1, SHARE_ADDRESS, SITE, 8, 40001, b"abc");
        assert!(out(&share, &mut ping));
        assert_eq!(address(&ping, 12), TUNNEL);
        assert_sums(&ping);
        let id = word(&ping, 24);
        assert!(POOL.contains(&id));
        let mut answer = packet(1, SITE, TUNNEL, 0, id, b"abc");
        assert!(back(&share, &mut answer));
        assert_eq!(answer, packet(1, SITE, SHARE_ADDRESS, 0, 40001, b"abc"));
    }

    #[test]
    fn a_udp_checksum_of_zero_stays_absent_and_none_is_made() {
        let share = sharing();
        let mut bare = packet(17, SHARE_ADDRESS, SITE, 40001, 443, b"data");
        bare[26..28].fill(0);
        assert!(out(&share, &mut bare));
        assert_eq!(word(&bare, 26), 0);
        // over every payload word one of them comes out as 0, which is written 0xffff
        let mut all_ones = 0;
        for value in 0..=u16::MAX {
            let mut sent = packet(17, SHARE_ADDRESS, SITE, 40001, 443, &value.to_be_bytes());
            if word(&sent, 26) == 0 {
                continue; // the builder's own 0
            }
            assert!(out(&share, &mut sent));
            assert_ne!(word(&sent, 26), 0);
            all_ones += u32::from(word(&sent, 26) == 0xffff);
        }
        assert!(all_ones > 0);
    }

    #[test]
    fn the_two_resolvers_are_the_tunnels_whatever_they_are_now() {
        let share = sharing();
        for (index, dns) in DNS.into_iter().enumerate() {
            let mut query = packet(17, SHARE_ADDRESS, SHARE_RESOLVERS[index], 50000, 53, b"query");
            assert!(out(&share, &mut query));
            assert_eq!(address(&query, 16), dns);
            assert_sums(&query);
            let mut answer = packet(17, dns, TUNNEL, 53, word(&query, 20), b"answer!");
            assert!(back(&share, &mut answer));
            assert_eq!(answer, packet(17, SHARE_RESOLVERS[index], SHARE_ADDRESS, 53, 50000, b"answer!"));
        }
        // the setting changed: the tun came again with one resolver, which stands behind both
        share.open(b"9.9.9.9", 8);
        for resolver in SHARE_RESOLVERS {
            let mut query = packet(17, SHARE_ADDRESS, resolver, 50001, 53, b"q");
            assert!(out(&share, &mut query));
            assert_eq!(address(&query, 16), [9, 9, 9, 9]);
        }
        // a guest that asks the same resolver by its real address hears from that address
        let mut query = packet(17, SHARE_ADDRESS, [9, 9, 9, 9], 50001, 53, b"q");
        assert!(out(&share, &mut query));
        let mut answer = packet(17, [9, 9, 9, 9], TUNNEL, 53, word(&query, 20), b"a");
        assert!(back(&share, &mut answer));
        assert_eq!(address(&answer, 12), [9, 9, 9, 9]);
        // and with none known the question goes nowhere
        share.open(b"", 8);
        assert!(!out(&share, &mut packet(17, SHARE_ADDRESS, SHARE_RESOLVERS[0], 50002, 53, b"q")));
    }

    #[test]
    fn a_guest_gets_the_internet_only() {
        let share = sharing();
        let count = |pick: fn(&Counts) -> &AtomicU64| pick(&share.guests().unwrap().counts).load(Relaxed);
        for private in [[10, 66, 67, 1], [172, 16, 0, 1], [172, 31, 9, 9], [192, 168, 1, 1], [100, 64, 0, 1], [169, 254, 1, 1]] {
            assert!(!out(&share, &mut packet(6, SHARE_ADDRESS, private, 40000, 80, b"")), "{private:?}");
        }
        assert_eq!(count(|counts| &counts.private), 6);
        // a resolver may be the server: its DNS alone, by UDP and TCP
        for (protocol, first, second) in [(6, 40000, 46002), (17, 40000, 123), (1, 8, 53)] {
            assert!(!out(&share, &mut packet(protocol, SHARE_ADDRESS, SHARE_RESOLVERS[0], first, second, b"")));
        }
        assert_eq!(count(|counts| &counts.private), 9);
        assert!(out(&share, &mut packet(6, SHARE_ADDRESS, SHARE_RESOLVERS[0], 40000, 53, b"")));
        assert!(out(&share, &mut packet(6, SHARE_ADDRESS, [172, 32, 0, 1], 40000, 80, b"")));
        // another source than the share tun's, IPv6, another protocol, a ping's answer, no tunnel address yet
        assert!(!out(&share, &mut packet(6, [192, 168, 43, 9], SITE, 40000, 80, b"")));
        assert_eq!(count(|counts| &counts.foreign), 1);
        let mut v6 = vec![0u8; 60];
        v6[0] = 0x60;
        assert!(!out(&share, &mut v6));
        let mut gre = packet(17, SHARE_ADDRESS, SITE, 1, 1, b"");
        gre[9] = 47;
        assert!(!out(&share, &mut gre));
        assert!(!out(&share, &mut packet(1, SHARE_ADDRESS, SITE, 0, 7, b"")));
        assert_eq!(count(|counts| &counts.other), 3);
        let early = Share::default();
        early.open(b"1.1.1.1", 8);
        assert!(!out(&early, &mut packet(6, SHARE_ADDRESS, SITE, 40000, 80, b"")));
    }

    #[test]
    fn an_icmp_error_finds_its_guest_by_the_packet_it_quotes() {
        let share = sharing();
        let error = |code: u8, quoted: &[u8]| {
            let mut error = packet(1, [198, 51, 100, 1], TUNNEL, 0, 0, quoted);
            error[20] = code;
            error[22..24].fill(0);
            let sum = (0xffff - full_sum(&error, 20, false)) as u16;
            error[22..24].copy_from_slice(&sum.to_be_bytes());
            assert_sums(&error);
            error
        };
        for (protocol, first, second, cut) in [(17, 40001, 33434, 4), (6, 40001, 443, 0), (1, 8, 40001, 3)] {
            let original = packet(protocol, SHARE_ADDRESS, SITE, first, second, b"probe");
            let mut sent = original.clone();
            assert!(out(&share, &mut sent));
            // a router quotes the header and 8 bytes more, a host the whole packet
            for quoted in [28, sent.len() - cut] {
                let mut answer = error(if protocol == 17 { 3 } else { 11 }, &sent[..quoted]);
                assert!(back(&share, &mut answer));
                assert_eq!(address(&answer, 16), SHARE_ADDRESS);
                assert_eq!(address(&answer, 12), [198, 51, 100, 1]);
                assert_eq!(answer[28..], original[..quoted], "the quote is what the guest's kernel sent");
                assert_sums(&answer);
            }
            // damaged on its way: left as it is for the phone's kernel to drop
            let mut damaged = error(3, &sent);
            damaged[23] ^= 1;
            let before = damaged.clone();
            assert!(!back(&share, &mut damaged));
            assert_eq!(damaged, before);
        }
        // the phone's own error stays the phone's
        assert!(!back(&share, &mut error(3, &packet(17, TUNNEL, SITE, 40001, 33434, b"probe"))));
        // a question to a resolver that is unreachable
        let original = packet(17, SHARE_ADDRESS, SHARE_RESOLVERS[1], 50000, 53, b"query");
        let mut query = original.clone();
        assert!(out(&share, &mut query));
        let mut answer = error(3, &query);
        assert!(back(&share, &mut answer));
        assert_eq!(answer[28..], original[..]);
        assert_sums(&answer);
    }

    /// A UDP datagram's two pieces, as a kernel cuts it.
    fn pieces(from: [u8; 4], to: [u8; 4], sport: u16, dport: u16) -> (Vec<u8>, Vec<u8>, Vec<u8>) {
        let payload: Vec<u8> = (0..200u8).collect();
        let whole = packet(17, from, to, sport, dport, &payload);
        let piece = |range: Range<usize>, flags: u16| {
            let mut piece = whole[..20].to_vec();
            piece.extend_from_slice(&whole[range]);
            let total = piece.len() as u16;
            piece[2..4].copy_from_slice(&total.to_be_bytes());
            piece[6..8].copy_from_slice(&flags.to_be_bytes());
            piece[10..12].fill(0);
            let sum = (0xffff - full_sum(&piece[..20], 0, false)) as u16;
            piece[10..12].copy_from_slice(&sum.to_be_bytes());
            piece
        };
        (piece(20..100, 0x2000), piece(100..228, 10), whole)
    }

    fn joined(first: &[u8], rest: &[u8], whole: &[u8]) {
        let mut datagram = first.to_vec();
        datagram.extend_from_slice(&rest[20..]);
        datagram[2..12].copy_from_slice(&whole[2..12]);
        assert_eq!(full_sum(&datagram, 20, true), 0, "the datagram's checksum");
        for piece in [first, rest] {
            assert_eq!(full_sum(&piece[..20], 0, false), 0, "a piece's IP header");
            assert_eq!(piece[12..20], first[12..20], "both pieces have the same addresses");
        }
    }

    #[test]
    fn the_pieces_of_a_datagram_follow_the_first() {
        let share = sharing();
        let (mut first, mut rest, whole) = pieces(SHARE_ADDRESS, SITE, 40001, 443);
        assert!(out(&share, &mut first) && out(&share, &mut rest));
        joined(&first, &rest, &whole);
        assert_eq!(address(&rest, 12), TUNNEL);
        // back, from a resolver: both pieces come from the address the guest asked
        let mut query = packet(17, SHARE_ADDRESS, SHARE_RESOLVERS[0], 50000, 53, b"query");
        assert!(out(&share, &mut query));
        let (mut first, mut rest, whole) = pieces(DNS[0], TUNNEL, 53, word(&query, 20));
        assert!(!back(&share, &mut rest.clone()), "a piece before its first is nobody's yet");
        assert!(back(&share, &mut first) && back(&share, &mut rest));
        joined(&first, &rest, &whole);
        assert_eq!((address(&rest, 12), address(&rest, 16)), (SHARE_RESOLVERS[0], SHARE_ADDRESS));
        // the phone's own pieces stay its own, and a guest's are forgotten after the reassembly time
        let (mut first, mut rest, _) = pieces(SITE, TUNNEL, 443, 40001);
        assert!(!back(&share, &mut first) && !back(&share, &mut rest));
        let (mut first, mut rest, _) = pieces(SITE, TUNNEL, 443, port_of(&share, 40002));
        assert!(back(&share, &mut first));
        sleep(Duration::from_secs(32));
        assert!(!back(&share, &mut rest));
    }

    #[test]
    fn a_restarted_core_gives_a_guest_the_port_it_had() {
        // no two ports of a phone's or a computer's own range share a pool port
        for range in [32_768..=60_999u16, 49_152..=u16::MAX] {
            let homes: std::collections::HashSet<u16> = range.clone().map(home).collect();
            assert_eq!(homes.len(), range.count());
            assert!(homes.iter().all(|port| POOL.contains(port)));
        }
        let (before, after) = (sharing(), sharing());
        for guest in [40001, 51515, 60999, 0, u16::MAX] {
            assert_eq!(port_of(&before, guest), port_of(&after, guest));
        }
        for guest in (32_768..=60_999u16).chain(63_488..=64_511) {
            assert_eq!(lives_at(home(guest)), guest);
        }
        // the site speaks first after a restart: the answer finds the guest, who goes on by the same port
        let restarted = sharing();
        for protocol in [6, 17] {
            let mut answer = packet(protocol, SITE, TUNNEL, 443, home(58720), b"x");
            assert!(back(&restarted, &mut answer));
            assert_eq!(answer, packet(protocol, SITE, SHARE_ADDRESS, 443, 58720, b"x"));
            let mut sent = packet(protocol, SHARE_ADDRESS, SITE, 58720, 443, b"x");
            assert!(out(&restarted, &mut sent));
            assert_eq!(word(&sent, 20), home(58720));
        }
        assert!(!back(&restarted, &mut packet(1, SITE, TUNNEL, 0, home(58720), b"x")), "a ping nobody sent");
        // two that do share one: the second takes the next, and keeps it
        let (one, two) = (32_768, 32_768 + POOL_LEN);
        assert_eq!(home(one), home(two));
        assert_eq!(port_of(&before, one), home(one));
        assert_eq!(port_of(&before, two), home(one) + 1);
        assert_eq!(port_of(&before, one), home(one));
        assert_eq!(port_of(&before, two), home(one) + 1);
    }

    #[test]
    fn a_port_the_phone_uses_is_the_phones() {
        let share = sharing();
        let port = port_of(&share, 40001);
        let answer = packet(17, SITE, TUNNEL, 443, port, b"x");
        assert!(back(&share, &mut answer.clone()));
        share.phone_sends(&packet(17, TUNNEL, SITE, port, 443, b"x"));
        assert!(!back(&share, &mut answer.clone()));
        assert_eq!(port_of(&share, 40001), port + 1, "the guest goes on by another port");
        // TCP on the same number is another port
        let mut tcp = packet(6, SHARE_ADDRESS, SITE, 40001, 443, b"");
        assert!(out(&share, &mut tcp));
        assert_eq!(word(&tcp, 20), port);
        // with every port the phone's there is none for a guest; unused, they are free again
        for port in POOL {
            share.phone_sends(&packet(17, TUNNEL, SITE, port, 443, b""));
        }
        assert!(!out(&share, &mut packet(17, SHARE_ADDRESS, SITE, 40001, 443, b"x")));
        sleep(Duration::from_secs(302));
        assert_eq!(port_of(&share, 40001), port);
    }

    #[test]
    fn a_full_pool_drops_the_longest_unused_guest() {
        let share = sharing();
        let guests = 0..POOL_LEN;
        for guest in guests.clone() {
            port_of(&share, guest);
        }
        sleep(Duration::from_secs(100));
        // every one but the 5 000th was used since: by an answer, or by the guest itself
        for guest in guests.filter(|guest| *guest != 5000) {
            if guest % 2 == 0 {
                assert!(back(&share, &mut packet(17, SITE, TUNNEL, 443, home(guest), b"x")));
            } else {
                assert_eq!(port_of(&share, guest), home(guest));
            }
        }
        assert_eq!(port_of(&share, 40000), home(5000));
        let mut answer = packet(17, SITE, TUNNEL, 443, home(5000), b"x");
        assert!(back(&share, &mut answer));
        assert_eq!(word(&answer, 22), 40000);
        assert_eq!(port_of(&share, 40000), home(5000));
    }

    #[test]
    fn an_unused_port_is_given_up_after_its_time() {
        for (protocol, idle) in [(6, 7440), (17, 300)] {
            let share = sharing();
            let mut sent = packet(protocol, SHARE_ADDRESS, SITE, 40001 - POOL_LEN, 443, b"x");
            assert!(out(&share, &mut sent));
            let answer = packet(protocol, SITE, TUNNEL, 443, word(&sent, 20), b"x");
            // an answer renews it; a second either way is the clock's
            for _ in 0..2 {
                sleep(Duration::from_secs(idle - 1));
                let mut renewed = answer.clone();
                assert!(back(&share, &mut renewed));
                assert_eq!(word(&renewed, 22), 40001 - POOL_LEN);
            }
            sleep(Duration::from_secs(idle + 1));
            let mut late = answer.clone();
            assert!(back(&share, &mut late));
            assert_eq!(word(&late, 22), 40001, "the port is its home's again");
        }
    }

    #[test]
    fn a_new_tunnel_address_and_the_end_of_sharing() {
        let share = sharing();
        let port = port_of(&share, 40001);
        share.set_tunnel("10.99.0.5");
        assert!(!back(&share, &mut packet(17, SITE, TUNNEL, 443, port, b"x")), "to the old address");
        let mut sent = packet(17, SHARE_ADDRESS, SITE, 40001, 443, b"x");
        assert!(out(&share, &mut sent));
        assert_eq!((address(&sent, 12), word(&sent, 20)), ([10, 99, 0, 5], port));
        assert_sums(&sent);
        let answer = packet(17, SITE, [10, 99, 0, 5], 443, port, b"x");
        assert!(back(&share, &mut answer.clone()));
        share.guests().unwrap().close();
        assert!(!back(&share, &mut answer.clone()));
        // shared again: the guest is still known
        share.open(b"1.1.1.1", 8);
        assert!(back(&share, &mut answer.clone()));
        // a port outside the pool, or one the phone sends from, is the phone's
        share.phone_sends(&packet(17, [10, 99, 0, 5], SITE, port + 1, 443, b"x"));
        assert!(!back(&share, &mut packet(17, SITE, [10, 99, 0, 5], 443, 45000, b"x")));
        assert!(!back(&share, &mut packet(17, SITE, [10, 99, 0, 5], 443, port + 1, b"x")));
    }

    #[test]
    fn no_packet_however_broken_panics() {
        use rand::RngExt;
        let share = sharing();
        let port = port_of(&share, 40001);
        let mut random = rand::rng();
        for round in 0..30_000 {
            let mut bytes = vec![0u8; random.random_range(20..90)];
            bytes.fill_with(|| random.random_range(0..=u8::MAX));
            // near enough to a guest's to go deep: the lengths and the protocol at random
            let header = random.random_range(5..=(bytes.len() / 4).min(15));
            bytes[0] = 0x40 | header as u8;
            bytes[6..8].fill(if round % 5 == 0 { 0x20 } else { 0 });
            bytes[9] = [6, 17, 1, 1][round % 4];
            let l4 = header * 4;
            if bytes.len() >= l4 + 32 {
                bytes[l4] = [3, 11, 0, 8][round / 4 % 4];
                bytes[l4 + 8] = 0x40 | random.random_range(0..16);
                bytes[l4 + 17] = [6, 17, 1][round % 3];
                bytes[l4 + 20..l4 + 24].copy_from_slice(&TUNNEL);
                bytes[l4 + 2..l4 + 4].fill(0);
                let sum = checksum(&bytes[l4..]);
                bytes[l4 + 2..l4 + 4].copy_from_slice(&sum.to_be_bytes());
            }
            bytes[2..4].copy_from_slice(&(random.random_range(0..120) as u16).to_be_bytes());
            bytes[12..16].copy_from_slice(&SHARE_ADDRESS);
            out(&share, &mut bytes.clone());
            share.phone_sends(&bytes);
            port_of(&share, 40001);
            bytes[16..20].copy_from_slice(&TUNNEL);
            back(&share, &mut bytes.clone());
            for cut in 0..bytes.len() {
                back(&share, &mut bytes[..cut].to_vec());
            }
        }
        assert!(POOL.contains(&port));
    }
}
