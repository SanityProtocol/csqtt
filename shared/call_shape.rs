//! Card p3-rtcp-idle-like-call (csqtt P3 card 5): what a call carries beside its media, sent by both ends of a stream
//! whose run said it takes it (`c1` in GETCONF, `call-v1` in the connect line). A VK call at rest exchanges silent audio
//! (Opus DTX) and RTCP about a dozen times a second each way, and a busy one carries transport-wide feedback for the
//! packets it receives; a csqtt stream carried no RTCP at all and sent one packet in 10 s at rest.
//!
//! - **Silent audio:** Opus DTX as VK's Android app sends it (measured 2026-12-11, docs/VK-CALL-WIRE-MEASUREMENT.md §8):
//!   every ~400 ms a comfort-noise packet, then ~20 ms later a TOC-only one — RTP packets in the stream's own wrap (PT
//!   111, no padding) whose payloads are 20–42 and 1 byte of `0xff` (58–80 and 39 bytes on the wire under VK's 28-byte
//!   audio header, card p3-rtp-header-like-vk; VK's own payloads are 24–41 and 1). Every server since 2.5.0 takes any
//!   all-`0xff` payload as an idle keepalive; a new peer knows them by their length (the client's 10-s lease is 4 bytes).
//! - **RTCP:** shaped as SRTCP and sent raw, never in the stream's wrap — nothing reads it: the 8 clear bytes of one RTCP
//!   packet (its sender SSRC is the side's own RTP SSRC on the stream), random bytes for the encrypted rest, `E = 1` and
//!   a 31-bit index that counts up by one per RTCP packet the side sends on the stream, and a 10-byte random tag.
//! - **Nothing feeds itself:** RTCP is answered by nothing (both ends drop it before any key: [`is_rtcp`] on the server,
//!   the core's RTP test), so a decoy never brings another.
//!
//! Shared by both ends. It takes its random numbers from the caller ([`Draw`]): the two crates' `rand` differ.

/// RFC 5761 §4: RTCP on a muxed port — version 2 and a second byte of 192–223. csqtt's own RTP (PT 111, 96 or 6, with or
/// without M: 111, 239, 96, 224, 6, 134) never is; DTLS opens with 20–63, a «С сервера» request never with 128–191.
#[inline(always)]
pub fn is_rtcp(packet: &[u8]) -> bool {
    packet.len() >= 8 && packet[0] >> 6 == 2 && (192..=223).contains(&packet[1])
}

/// The DTX packet's payload: with the 28-byte audio header and the 10-byte tag, 39 bytes — VK's TOC-only packet.
pub const DTX_LEN: usize = 1;
/// The comfort-noise packet's payload: 58–80 bytes on the wire (VK's app: 58–75 from a phone, 79 from the emulator).
pub const COMFORT_NOISE_LEN: (u32, u32) = (20, 42);

/// Silent audio's payload: 1 or 20–42 bytes, all `0xff` (the client's 10-s lease is 4; a control word is text).
#[inline(always)]
pub fn is_silent_audio(payload: &[u8]) -> bool {
    (payload.len() == DTX_LEN || (COMFORT_NOISE_LEN.0 as usize..=COMFORT_NOISE_LEN.1 as usize).contains(&payload.len()))
        && payload.iter().all(|byte| *byte == 0xff)
}

/// The length of the silent-audio packet that answers one of `received` bytes: a DTX packet a DTX packet, a comfort
/// noise a comfort noise of its own length.
pub fn silent_answer_len(received: usize, draw: &mut impl Draw) -> usize {
    if received < COMFORT_NOISE_LEN.0 as usize {
        DTX_LEN
    } else {
        comfort_noise_len(draw)
    }
}

pub fn comfort_noise_len(draw: &mut impl Draw) -> usize {
    draw.draw(COMFORT_NOISE_LEN.0, COMFORT_NOISE_LEN.1) as usize
}

/// From one silent-audio pair's comfort noise to the next one's, drawn anew each time (VK: 390–420 ms). The client's.
#[allow(dead_code)]
pub const SILENT_PAIR_GAP_MS: (u32, u32) = (380, 420);
/// From a pair's comfort noise to its DTX packet (VK: 0–40 ms, RTP timestamp step 960 = 20 ms). The client's.
#[allow(dead_code)]
pub const SILENT_DTX_AFTER_MS: (u32, u32) = (15, 25);
/// At most one transport-wide feedback a stream this often, drawn anew each time (VK busy: p25–p50 51–113 ms; at rest
/// one a pair).
const TCC_GAP_MS: (u32, u32) = (50, 100);
/// A receiver report rides a transport-wide feedback that goes when this long has passed (VK: ~1 a second).
const RR_GAP_MS: (u32, u32) = (500, 1500);
/// A sender report likewise (VK's audio SSRC: 2.7–7.5 s).
const SR_GAP_MS: (u32, u32) = (2500, 7500);
/// At most one NACK a stream this often.
const NACK_GAP_MS: u64 = 100;
/// The packets one transport-wide feedback reports at most: a burst past it is reported as this many.
const TCC_MAX_REPORTED: u16 = 200;

/// The SRTCP trailer: `E || index` and the HMAC-SHA1-80 tag.
const SRTCP_TRAILER: usize = 4 + 10;
/// The largest decoy [`CallState::write`] makes: a transport-wide feedback that reports [`TCC_MAX_REPORTED`] packets.
pub const RTCP_MAX: usize = 20 + 2 + TCC_MAX_REPORTED as usize + 2 + SRTCP_TRAILER;

/// The caller's random numbers.
pub trait Draw {
    /// A number in `lo..=hi`.
    fn draw(&mut self, lo: u32, hi: u32) -> u32;
    fn fill(&mut self, bytes: &mut [u8]);
}

/// One RTCP packet a side sends.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Rtcp {
    /// Transport-wide congestion control feedback (PT 205, FMT 15) for this many received packets.
    TransportCc(u16),
    /// A sender report (PT 200) with no report block and an SDES after it, as VK's app sends it: compound, 70 bytes.
    Sr,
    /// A receiver report (PT 201) with one report block.
    Rr,
    /// A generic NACK (PT 205, FMT 1) with one FCI.
    Nack,
}

/// The decoys one received RTP packet brings: at most one of each kind.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Due {
    pub transport_cc: Option<u16>,
    pub sr: bool,
    pub rr: bool,
    pub nack: bool,
}

impl Due {
    /// In the order they go.
    pub fn each(self) -> impl Iterator<Item = Rtcp> {
        [
            self.transport_cc.map(Rtcp::TransportCc),
            self.sr.then_some(Rtcp::Sr),
            self.rr.then_some(Rtcp::Rr),
            self.nack.then_some(Rtcp::Nack),
        ]
        .into_iter()
        .flatten()
    }
}

/// A call-shaped stream's feedback state on one side: four deadlines (ms on the caller's monotonic clock), the SRTCP index
/// of the last RTCP packet each sender SSRC sent (libsrtp's: the first is 1; [audio, video]) and the packets received
/// since the last transport-wide feedback.
#[derive(Clone, Debug, Default)]
pub struct CallState {
    next_transport_cc: u64,
    next_sr: u64,
    next_rr: u64,
    next_nack: u64,
    index: [u32; 2],
    received: u16,
}

impl CallState {
    pub fn new() -> Self {
        Self::default()
    }

    /// R1–R3 for one authenticated RTP packet received at `now_ms`; `gap`: its sequence jumped past the highest seen + 1.
    /// R1: a transport-wide feedback for the packets since the last one, if 50–100 ms passed since it. R2: a receiver
    /// report rides it when its own 0.5–1.5 s passed, a sender report when its 2.5–7.5 s did. R3: a NACK on a gap, at
    /// most one a 100 ms.
    pub fn on_rtp(&mut self, now_ms: u64, gap: bool, draw: &mut impl Draw) -> Due {
        let mut due = Due::default();
        self.received = self.received.saturating_add(1);
        if now_ms >= self.next_transport_cc {
            due.transport_cc = Some(self.received.min(TCC_MAX_REPORTED));
            self.received = 0;
            self.next_transport_cc = now_ms + u64::from(draw.draw(TCC_GAP_MS.0, TCC_GAP_MS.1));
            if now_ms >= self.next_sr {
                due.sr = true;
                self.next_sr = now_ms + u64::from(draw.draw(SR_GAP_MS.0, SR_GAP_MS.1));
            }
            if now_ms >= self.next_rr {
                due.rr = true;
                self.next_rr = now_ms + u64::from(draw.draw(RR_GAP_MS.0, RR_GAP_MS.1));
            }
        }
        if gap && now_ms >= self.next_nack {
            due.nack = true;
            self.next_nack = now_ms + NACK_GAP_MS;
        }
        due
    }

    /// Writes `rtcp` as SRTCP into `out` (at least [`RTCP_MAX`] bytes) and returns its length; its sender's SRTCP index
    /// moves on by one first. The sender, as VK's app (docs/VK-CALL-WIRE-MEASUREMENT.md §8; card p3-rtp-header-like-vk):
    /// the SR from the audio SSRC, the rest from the video SSRC — `ssrcs` = [audio, video] — while the stream is split;
    /// the audio SSRC, the stream's one, while it is not.
    pub fn write(&mut self, rtcp: Rtcp, ssrcs: [u32; 2], split: bool, out: &mut [u8], draw: &mut impl Draw) -> usize {
        let sender = usize::from(split && !matches!(rtcp, Rtcp::Sr));
        let ssrc = ssrcs[sender];
        // (RC/FMT, PT, the first RTCP packet's length, the whole compound's)
        let (first, pt, length, body) = match rtcp {
            // header + media SSRC, base sequence, status count, reference time and feedback count (20), one run-length
            // status chunk, one 1-byte delta a packet, to 4
            Rtcp::TransportCc(packets) => {
                let length = (20 + 2 + usize::from(packets.max(1))).next_multiple_of(4);
                (15u8, 205u8, length, length)
            }
            // header and sender info (28), then an SDES of one 16-character CNAME (28), encrypted as the rest
            Rtcp::Sr => (0, 200, 8 + 20, 8 + 20 + 28),
            // header and one report block
            Rtcp::Rr => (1, 201, 8 + 24, 8 + 24),
            // header, media SSRC and one FCI
            Rtcp::Nack => (1, 205, 8 + 4 + 4, 8 + 4 + 4),
        };
        self.index[sender] = (self.index[sender] + 1) & 0x7fff_ffff;
        let index = self.index[sender];
        let total = body + SRTCP_TRAILER;
        let out = &mut out[..total];
        out[0] = 0x80 | first;
        out[1] = pt;
        out[2..4].copy_from_slice(&((length / 4 - 1) as u16).to_be_bytes());
        out[4..8].copy_from_slice(&ssrc.to_be_bytes());
        draw.fill(&mut out[8..body]);
        out[body..body + 4].copy_from_slice(&(0x8000_0000 | index).to_be_bytes());
        draw.fill(&mut out[body + 4..]);
        total
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A fixed sequence of numbers: each draw takes the next one, folded into the range (`u32::MAX`: the top).
    struct Seq(Vec<u32>, usize);

    impl Draw for Seq {
        fn draw(&mut self, lo: u32, hi: u32) -> u32 {
            let value = self.0[self.1 % self.0.len()];
            self.1 += 1;
            if value == u32::MAX { hi } else { lo + value % (hi - lo + 1) }
        }

        fn fill(&mut self, bytes: &mut [u8]) {
            bytes.fill(0xa5);
        }
    }

    fn lowest() -> Seq {
        Seq(vec![0], 0)
    }

    #[test]
    fn rtcp_is_told_from_everything_csqtt_sends() {
        for second in 192..=223u8 {
            assert!(is_rtcp(&[0x80, second, 0, 1, 1, 2, 3, 4]), "{second}");
        }
        // the tunnel's RTP, every PT with and without M, P and X set or not
        for first in [0x80u8, 0x90, 0xa0, 0xb0] {
            for second in [111u8, 239, 96, 224, 6, 134] {
                assert!(!is_rtcp(&[first, second, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0]), "{first:#x} {second}");
            }
        }
        // DTLS, STUN, ChannelData, raw IP, too short
        assert!(!is_rtcp(&[22, 0xfe, 0xfd, 0, 0, 0, 0, 0]));
        assert!(!is_rtcp(&[0, 1, 0, 0, 0x21, 0x12, 0xa4, 0x42]));
        assert!(!is_rtcp(&[0x40, 0, 0, 4, 0xff, 0xff, 0xff, 0xff]));
        assert!(!is_rtcp(&[0x45, 0, 0, 20, 0, 0, 0, 0]));
        assert!(!is_rtcp(&[0x80, 200, 0, 1]));
    }

    #[test]
    fn silent_audio_is_one_or_20_to_42_ff() {
        assert!(!is_silent_audio(&[0xff; 4]), "the client's 10-s lease");
        assert!(is_silent_audio(&[0xff]), "DTX");
        for n in 2..20 {
            assert!(!is_silent_audio(&vec![0xff; n]), "{n}");
        }
        for n in 20..=42 {
            assert!(is_silent_audio(&vec![0xff; n]), "{n}");
        }
        assert!(!is_silent_audio(&[0xff; 43]));
        assert!(!is_silent_audio(&[0xfe]));
        assert!(!is_silent_audio(&[0xff; 19].iter().chain(&[0xfe]).copied().collect::<Vec<_>>()));
        assert!(!is_silent_audio(b"\xffCSQTT_LEASE"));
        // on the wire, with VK's 28-byte audio header and the 10-byte tag: VK's DTX packet and its comfort noise
        assert_eq!(crate::rtp_shape::HEADER_MAX + DTX_LEN + 10, 39);
        assert_eq!(crate::rtp_shape::HEADER_MAX + COMFORT_NOISE_LEN.0 as usize + 10, 58);
        assert_eq!(crate::rtp_shape::HEADER_MAX + COMFORT_NOISE_LEN.1 as usize + 10, 80);
    }

    #[test]
    fn an_answer_is_of_the_kind_it_answers() {
        let mut draw = Seq(vec![0, u32::MAX, 7], 0);
        assert_eq!(silent_answer_len(DTX_LEN, &mut draw), DTX_LEN);
        assert_eq!(silent_answer_len(20, &mut draw), 20);
        assert_eq!(silent_answer_len(42, &mut draw), 42);
        assert_eq!(silent_answer_len(30, &mut draw), 27);
    }

    /// R1: one transport-wide feedback a 50–100 ms at most, reporting the packets since the last one.
    #[test]
    fn transport_cc_goes_once_a_gap_for_the_packets_since() {
        let mut state = CallState::new();
        let mut draw = lowest();
        assert_eq!(state.on_rtp(1_000, false, &mut draw).transport_cc, Some(1));
        for t in 1_001..1_050 {
            assert_eq!(state.on_rtp(t, false, &mut draw).transport_cc, None, "at {t}");
        }
        assert_eq!(state.on_rtp(1_050, false, &mut draw).transport_cc, Some(50));
        let mut high = Seq(vec![u32::MAX], 0);
        let mut state = CallState::new();
        state.on_rtp(0, false, &mut high);
        assert_eq!(state.on_rtp(99, false, &mut high).transport_cc, None, "a 100-ms draw");
        assert_eq!(state.on_rtp(100, false, &mut high).transport_cc, Some(2));
    }

    /// R2: RR and SR ride a transport-wide feedback, each on its own draw (0.5–1.5 s, 2.5–7.5 s).
    #[test]
    fn reports_ride_transport_cc_on_their_own_draws() {
        let mut state = CallState::new();
        // draws in order: tcc 50, sr 2500, rr 1500, then the lowest for the rest
        let mut draw = Seq(vec![0, 0, 1000, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 0);
        let first = state.on_rtp(0, false, &mut draw);
        assert!(first.sr && first.rr);
        let mut draw = lowest();
        let (mut srs, mut rrs) = (vec![], vec![]);
        let mut t = 50;
        while t <= 2_600 {
            let due = state.on_rtp(t, false, &mut draw);
            assert!(due.transport_cc.is_some() || (!due.sr && !due.rr), "a report without a feedback at {t}");
            if due.sr {
                srs.push(t);
            }
            if due.rr {
                rrs.push(t);
            }
            t += 50;
        }
        assert_eq!(rrs.first(), Some(&1_500));
        assert_eq!(rrs.get(1), Some(&2_000), "the next on the lowest draw, 500 ms");
        assert_eq!(srs.first(), Some(&2_500));
    }

    /// R3: a NACK only on a gap, at most one a 100 ms.
    #[test]
    fn nack_only_on_a_gap_once_a_100_ms() {
        let mut state = CallState::new();
        let mut draw = lowest();
        assert!(!state.on_rtp(0, false, &mut draw).nack);
        assert!(state.on_rtp(10, true, &mut draw).nack);
        assert!(!state.on_rtp(109, true, &mut draw).nack);
        assert!(state.on_rtp(110, true, &mut draw).nack);
        assert!(!state.on_rtp(500, false, &mut draw).nack);
    }

    #[test]
    fn writes_the_rfc_sizes_and_counts_the_index() {
        let mut state = CallState::new();
        let mut draw = lowest();
        let mut out = [0u8; RTCP_MAX];
        // VK's (docs/VK-CALL-WIRE-MEASUREMENT.md §8): SR 70 = 28 + SDES 28 + 14, RR 46, transport-cc 38 for 1–2
        // packets, NACK 30
        let cases = [
            (Rtcp::Sr, 70usize, 200u8, 0u8, 28usize),
            (Rtcp::Rr, 46, 201, 1, 32),
            (Rtcp::TransportCc(1), 38, 205, 15, 24),
            (Rtcp::TransportCc(2), 38, 205, 15, 24),
            (Rtcp::TransportCc(12), 50, 205, 15, 36),
            (Rtcp::Nack, 30, 205, 1, 16),
            (Rtcp::TransportCc(TCC_MAX_REPORTED), RTCP_MAX, 205, 15, RTCP_MAX - 14),
        ];
        for (index, (rtcp, size, pt, first, length)) in cases.into_iter().enumerate() {
            let n = state.write(rtcp, [0x0102_0304, 0x0506_0708], false, &mut out, &mut draw);
            assert_eq!(n, size, "{rtcp:?}");
            let wire = &out[..n];
            assert!(is_rtcp(wire), "{rtcp:?}");
            assert_eq!(wire[0], 0x80 | first);
            assert_eq!(wire[1], pt);
            assert_eq!((usize::from(u16::from_be_bytes([wire[2], wire[3]])) + 1) * 4, length, "{rtcp:?}");
            assert_eq!(&wire[4..8], &[1, 2, 3, 4]);
            let trailer = &wire[n - SRTCP_TRAILER..n - 10];
            assert_eq!(u32::from_be_bytes(trailer.try_into().unwrap()), 0x8000_0000 | (index as u32 + 1), "from 1");
        }
    }

    #[test]
    fn the_index_wraps_in_31_bits() {
        let mut state = CallState { index: [0x7fff_fffe, 0], ..CallState::new() };
        let mut out = [0u8; RTCP_MAX];
        let n = state.write(Rtcp::Rr, [1, 2], false, &mut out, &mut lowest());
        assert_eq!(&out[n - 14..n - 10], &[0xff, 0xff, 0xff, 0xff]);
        let n = state.write(Rtcp::Rr, [1, 2], false, &mut out, &mut lowest());
        assert_eq!(&out[n - 14..n - 10], &[0x80, 0, 0, 0]);
    }

    /// Card p3-rtp-header-like-vk: a split stream's SR goes from its audio SSRC and the rest from its video SSRC, as VK's
    /// app sends them, each sender with its own SRTCP index from 1.
    #[test]
    fn a_split_stream_sends_rtcp_from_both_ssrcs() {
        let mut state = CallState::new();
        let mut out = [0u8; RTCP_MAX];
        let mut sent = |rtcp| {
            let n = state.write(rtcp, [0x0a0a_0a0a, 0x0b0b_0b0b], true, &mut out, &mut lowest());
            (out[4], u32::from_be_bytes(out[n - 14..n - 10].try_into().unwrap()) & 0x7fff_ffff)
        };
        assert_eq!(sent(Rtcp::TransportCc(1)), (0x0b, 1));
        assert_eq!(sent(Rtcp::Sr), (0x0a, 1));
        assert_eq!(sent(Rtcp::Rr), (0x0b, 2));
        assert_eq!(sent(Rtcp::Nack), (0x0b, 3));
        assert_eq!(sent(Rtcp::Sr), (0x0a, 2));
    }
}
