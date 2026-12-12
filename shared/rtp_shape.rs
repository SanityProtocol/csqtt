//! Card p3-rtp-header-like-vk (csqtt P3 card 4): the RTP header a stream's packets carry, shaped as VK's Android app
//! (VK 8.186, docs/VK-CALL-WIRE-MEASUREMENT.md §4 RTP rows and §8) shapes its own. Shared by both ends: the client's wrap
//! and the server's.
//!
//! - **No padding, P = 0 on every packet:** VK sets P only on its retransmission probes (PT 97), never on voice or video
//!   (the operator, 2026-12-12: «Drop the extra bytes»).
//! - **VK's extension map, in libwebrtc's order** (`RTPSender::AllocatePacket` reserves abs-send-time then
//!   transport-cc and sets mid while the SSRC is unacknowledged; the audio or video sender adds its own after):
//!   abs-send-time 2, transport-cc 3, mid 4 (the first 0.5–1.5 s of an SSRC), then audio-level 1 on audio, orientation
//!   13 on a video frame's last packet. Audio's header is 28 bytes, as VK's; video's 24, or 28 with mid or orientation —
//!   which go only where the datagram stays within 1 200 bytes. Video-timing (7, keyframes only) is left out: its 14 bytes
//!   would take a full segment past 1 200 bytes.
//! - **Audio on the 20-ms clock, one frame a packet:** +960 a packet in a burst, at most 1 s ahead of the wall clock, then
//!   with it (a 20-ms slot's packets on one timestamp) — so the timestamp never repeats with the sequence: the SRTP IV is
//!   SSRC ‖ sequence ‖ timestamp, and a frame a packet without the bound would bring both round together every 2^26
//!   packets; M never.
//! - **Video in frames:** k packets on one timestamp, M on the k-th; a lone packet is a frame of its own.
//! - **Audio and video on their own SSRCs, each numbered on its own** — only between ends that both said so (`r1` in
//!   GETCONF, `rtp-v1` in the connect line): an older end keeps one replay window a stream, keyed on the sequence alone,
//!   which two counters break (the card's T0: a third to over half of a stream dropped). Toward it video rides the audio
//!   SSRC and its counter, as before the card.
//!
//! The SSRCs are the caller's (the client's RTCP and the server's read them where they always did); the rest is here. No
//! allocation, a constant number of writes a packet.

use crate::call_shape::Draw;
use std::time::Duration;

pub const AUDIO_PT: u8 = 111;
pub const VIDEO_PT: u8 = 96;

/// The longest header: 12 bytes, the one-byte extension block's 4 and 12 bytes of elements.
pub const HEADER_MAX: usize = 28;
/// The largest payload whose packet takes the optional elements (mid, orientation): with the longest header, the SRTP
/// tag (10) and the ChannelData header (4), 1 200 bytes on the leg to VK's relay (the operator's D1; libwebrtc likewise
/// counts its extensions into its packet size). A full TCP segment at `TUNNEL_TCP_MSS` (1 156 bytes) takes them.
pub const OPTIONAL_FITS: usize = 1_200 - 4 - 10 - HEADER_MAX;

/// How far audio's frames may run ahead of the 20-ms clock in a burst: 1 s.
const AUDIO_AHEAD: u64 = 50;
/// A video packet this soon after the one before belongs to the same burst: it continues the open frame or opens one
/// of [`FRAME_PACKETS`] (VK's app: M on 23 % of its video packets, ~4.3 a frame).
const FRAME_GAP_MS: u64 = 10;
const FRAME_PACKETS: (u32, u32) = (2, 6);
/// How long an SSRC carries its mid: libwebrtc sends it until the peer's first receiver report for that SSRC (~1 a s).
const MID_MS: (u32, u32) = (500, 1500);
/// The mid of each SSRC: one character, as VK's (1 byte).
const AUDIO_MID: u8 = b'0';
const VIDEO_MID: u8 = b'1';
/// Orientation's byte: 270° (a front camera held upright), libwebrtc's `ConvertVideoRotationToCVOByte`.
const ORIENTATION: u8 = 0x03;
/// Audio-level's byte: silent audio says `V = 0, 127`; speech `V = 1` and a level (−dBov) that follows the payload's
/// size — an Opus VBR frame is bigger the louder it is — from 55 (the smallest) to 25 (240 bytes and up), moved by up to 3
/// with the transport-wide sequence so that equal sizes do not say one level.
const SILENCE_LEVEL: u8 = 0x7f;

#[inline(always)]
fn speech_level(payload_len: usize, transport: u16) -> u8 {
    0x80 | (55 - (payload_len / 8).min(30) as u8 + (transport & 3) as u8)
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    Audio,
    Video,
}

/// One packet's header and what its IV is made from.
pub struct Header {
    pub bytes: [u8; HEADER_MAX],
    pub len: usize,
    pub ssrc: u32,
    pub seq: u16,
    pub ts: u32,
}

impl Header {
    #[inline(always)]
    pub fn as_slice(&self) -> &[u8] {
        &self.bytes[..self.len]
    }
}

/// One SSRC's numbering: the next sequence (`None`: the video SSRC has sent nothing split yet) and until when it carries
/// its mid (`None`: it has sent nothing yet).
#[derive(Clone, Copy, Debug)]
struct Source {
    seq: Option<u16>,
    mid_until: Option<u64>,
}

/// A stream's RTP state on one end, for one direction.
#[derive(Clone, Debug)]
pub struct RtpShape {
    audio: Source,
    video: Source,
    audio_ts: u32,
    video_ts: u32,
    abs_send_time: u32,
    transport: u16,
    /// The last audio packet's frame, in 20-ms slots since the stream began (its timestamp `audio_ts + 960 × frame`).
    frame: Option<u64>,
    /// The open video frame: its 90-kHz tick since the stream began (its timestamp `video_ts + tick`), the packets it
    /// still takes, the last video packet's time.
    video_frame: Option<u64>,
    video_left: u32,
    video_last_ms: Option<u64>,
}

impl RtpShape {
    /// A fresh stream: random numbering and clock bases; abs-send-time from the wall clock (`wall_ms`, as libwebrtc's).
    pub fn new(wall_ms: u64, draw: &mut impl Draw) -> Self {
        let video_ts = draw.draw(0, u32::MAX);
        Self {
            audio: Source { seq: Some(draw.draw(0, u32::from(u16::MAX)) as u16), mid_until: None },
            video: Source { seq: None, mid_until: None },
            audio_ts: draw.draw(0, u32::MAX),
            video_ts,
            abs_send_time: ((wall_ms.wrapping_mul(262_144) / 1_000) as u32) & 0x00ff_ffff,
            transport: draw.draw(0, u32::from(u16::MAX)) as u16,
            frame: None,
            video_frame: None,
            video_left: 0,
            video_last_ms: None,
        }
    }

    /// Fixed bases, for wire fixtures.
    #[cfg(test)]
    pub fn fixed(seq: u16, audio_ts: u32, video_ts: u32, abs_send_time: u32, transport: u16) -> Self {
        Self {
            audio: Source { seq: Some(seq), mid_until: None },
            video: Source { seq: None, mid_until: None },
            audio_ts,
            video_ts,
            abs_send_time,
            transport,
            frame: None,
            video_frame: None,
            video_left: 0,
            video_last_ms: None,
        }
    }

    /// The header of the stream's next packet: of `kind`, `elapsed` since the stream began, `split` whether video goes
    /// on its own SSRC (both ends said so), `silent` whether it is silent audio (card 5's), `payload_len` its payload's
    /// length; `ssrcs` = [audio, video].
    #[allow(clippy::too_many_arguments)]
    pub fn next(
        &mut self,
        kind: Kind,
        elapsed: Duration,
        split: bool,
        silent: bool,
        payload_len: usize,
        ssrcs: [u32; 2],
        draw: &mut impl Draw,
    ) -> Header {
        let fits = payload_len <= OPTIONAL_FITS;
        let now_ms = u64::try_from(elapsed.as_millis()).unwrap_or(u64::MAX);
        let own = split && kind == Kind::Video;
        if own {
            if self.video.seq.is_none() {
                // one → split: ahead of every video packet the one counter numbered (the far end's video window may hold
                // some), not at the audio SSRC's own number
                let audio = self.audio.seq.unwrap_or_default();
                self.video.seq = Some(audio.wrapping_add(draw.draw(0, 16_383) as u16));
            }
        } else if !split && let Some(video) = self.video.seq.take() {
            // split → one (a server rolled back mid-run): the one counter goes on from the further ahead of the two, so an
            // older end's single window, which may hold the video counter's numbers, sees it move forward
            let audio = self.audio.seq.unwrap_or_default();
            if video.wrapping_sub(audio) < 32_768 {
                self.audio.seq = Some(video);
            }
        }
        let (source, ssrc, mid) = if own {
            (&mut self.video, ssrcs[1], VIDEO_MID)
        } else {
            (&mut self.audio, ssrcs[0], AUDIO_MID)
        };
        let seq = source.seq.unwrap_or_default();
        source.seq = Some(seq.wrapping_add(1));
        let with_mid = fits
            && match source.mid_until {
                None => {
                    source.mid_until = Some(now_ms + u64::from(draw.draw(MID_MS.0, MID_MS.1)));
                    true
                }
                Some(until) => now_ms < until,
            };
        let (payload_type, ts, marker) = match kind {
            Kind::Audio => {
                let slot = now_ms / 20;
                let frame = match self.frame {
                    None => slot,
                    Some(last) => (last + 1).max(slot).min(slot + AUDIO_AHEAD),
                };
                self.frame = Some(frame);
                (AUDIO_PT, self.audio_ts.wrapping_add((frame as u32).wrapping_mul(960)), false)
            }
            Kind::Video => {
                let quick = self.video_last_ms.is_some_and(|last| now_ms.saturating_sub(last) <= FRAME_GAP_MS);
                self.video_last_ms = Some(now_ms);
                if !quick || self.video_left == 0 {
                    // a frame opens: a burst's of 2–6 packets, a lone packet's of its own; its timestamp the 90-kHz clock,
                    // above the frame before (in 64 bits: however long video was quiet, the clock is never read as behind)
                    self.video_left = if quick { draw.draw(FRAME_PACKETS.0, FRAME_PACKETS.1) } else { 1 };
                    let clock = elapsed.as_secs() * 90_000 + u64::from(elapsed.subsec_nanos()) * 90_000 / 1_000_000_000;
                    self.video_frame = Some(self.video_frame.map_or(clock, |prev| clock.max(prev + 1)));
                }
                self.video_left -= 1;
                let tick = self.video_frame.unwrap_or_default() as u32;
                (VIDEO_PT, self.video_ts.wrapping_add(tick), self.video_left == 0)
            }
        };
        let transport = self.transport;
        self.transport = self.transport.wrapping_add(1);
        let abs = self.abs_send_time.wrapping_add(duration_ticks(elapsed, 262_144)) & 0x00ff_ffff;

        let mut bytes = [0u8; HEADER_MAX];
        bytes[0] = 0x90;
        bytes[1] = payload_type | if marker { 0x80 } else { 0 };
        bytes[2..4].copy_from_slice(&seq.to_be_bytes());
        bytes[4..8].copy_from_slice(&ts.to_be_bytes());
        bytes[8..12].copy_from_slice(&ssrc.to_be_bytes());
        bytes[12..14].copy_from_slice(&0xbedeu16.to_be_bytes());
        bytes[16] = 0x22;
        bytes[17..20].copy_from_slice(&abs.to_be_bytes()[1..]);
        bytes[20] = 0x31;
        bytes[21..23].copy_from_slice(&transport.to_be_bytes());
        let mut at = 23;
        if with_mid {
            bytes[at] = 0x40;
            bytes[at + 1] = mid;
            at += 2;
        }
        match kind {
            Kind::Audio => {
                bytes[at] = 0x10;
                bytes[at + 1] = if silent { SILENCE_LEVEL } else { speech_level(payload_len, transport) };
                at += 2;
            }
            Kind::Video if marker && fits => {
                bytes[at] = 0xd0;
                bytes[at + 1] = ORIENTATION;
                at += 2;
            }
            Kind::Video => {}
        }
        let len = at.next_multiple_of(4);
        bytes[14..16].copy_from_slice(&(((len - 16) / 4) as u16).to_be_bytes());
        Header { bytes, len, ssrc, seq, ts }
    }
}

/// `elapsed` in ticks of a `clock_rate` clock, wrapping.
#[inline(always)]
pub fn duration_ticks(elapsed: Duration, clock_rate: u32) -> u32 {
    let rate = u64::from(clock_rate);
    elapsed
        .as_secs()
        .wrapping_mul(rate)
        .wrapping_add(u64::from(elapsed.subsec_nanos()).wrapping_mul(rate) / 1_000_000_000) as u32
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Draws: every range's lowest value, or a fixed one folded into it.
    struct Fixed(u32);

    impl Draw for Fixed {
        fn draw(&mut self, lo: u32, hi: u32) -> u32 {
            if hi == u32::MAX { self.0 } else { lo + self.0 % (hi - lo + 1) }
        }

        fn fill(&mut self, bytes: &mut [u8]) {
            bytes.fill(0);
        }
    }

    const SSRCS: [u32; 2] = [0x1111_1111, 0x2222_2222];

    fn ms(n: u64) -> Duration {
        Duration::from_millis(n)
    }

    /// The one-byte extension elements of a header: (id, data).
    fn elements(header: &[u8]) -> Vec<(u8, Vec<u8>)> {
        assert_eq!(&header[12..14], &[0xbe, 0xde]);
        let end = 16 + usize::from(u16::from_be_bytes([header[14], header[15]])) * 4;
        assert_eq!(end, header.len(), "the block ends the header");
        let (mut out, mut at) = (Vec::new(), 16);
        while at < end {
            if header[at] == 0 {
                at += 1;
                continue;
            }
            let (id, len) = (header[at] >> 4, usize::from(header[at] & 0x0f) + 1);
            out.push((id, header[at + 1..at + 1 + len].to_vec()));
            at += 1 + len;
        }
        out
    }

    fn ids(header: &Header) -> Vec<u8> {
        elements(header.as_slice()).iter().map(|(id, _)| *id).collect()
    }

    /// VK's map in libwebrtc's order: audio 2 3 (4) 1, video 2 3 (4) (13); audio 28 bytes, video 24 or 28; P never, X
    /// always, version 2.
    #[test]
    fn extensions_are_vks_map_in_libwebrtcs_order() {
        let mut shape = RtpShape::new(0, &mut Fixed(7));
        let mut draw = Fixed(0);
        let audio = shape.next(Kind::Audio, ms(0), true, false, 100, SSRCS, &mut draw);
        assert_eq!(ids(&audio), [2, 3, 4, 1], "the first packets carry the mid");
        assert_eq!((audio.len, audio.bytes[0], audio.bytes[1]), (28, 0x90, 111));
        let video = shape.next(Kind::Video, ms(0), true, false, 100, SSRCS, &mut draw);
        assert_eq!(ids(&video), [2, 3, 4, 13], "a lone video packet is a frame: M and orientation");
        assert_eq!((video.len, video.bytes[1]), (28, 0x80 | 96));
        // past every mid's deadline (≤ 1.5 s)
        let audio = shape.next(Kind::Audio, ms(1_600), true, false, 100, SSRCS, &mut draw);
        assert_eq!((ids(&audio), audio.len), (vec![2, 3, 1], 28), "VK's audio header is 28 bytes");
        let lone = shape.next(Kind::Video, ms(1_600), true, false, 100, SSRCS, &mut draw);
        assert_eq!((ids(&lone), lone.len), (vec![2, 3, 13], 28));
        let open = shape.next(Kind::Video, ms(1_605), true, false, 100, SSRCS, &mut draw);
        assert_eq!((ids(&open), open.len, open.bytes[1]), (vec![2, 3], 24, 96), "inside a frame: no M, no orientation");
        let found = elements(audio.as_slice());
        assert_eq!(found[1].1.len(), 2, "transport-cc 2 bytes");
        assert_eq!(found[0].1.len(), 3, "abs-send-time 3 bytes");
        // the third packet (transport 7 + 2 = 9), 100 bytes: 55 − 12 + 9 % 4
        assert_eq!(found[2].1, [0x80 | 44], "speech: V = 1 and a level");
        assert_eq!(elements(lone.as_slice())[2].1, [ORIENTATION]);
    }

    /// Silent audio says silence; the mid is the SSRC's: "0" on audio, "1" on video, "0" on video riding the audio SSRC.
    #[test]
    fn audio_level_and_mid_say_what_they_carry() {
        let mut shape = RtpShape::new(0, &mut Fixed(7));
        let silent = shape.next(Kind::Audio, ms(0), true, true, 100, SSRCS, &mut Fixed(0));
        let found = elements(silent.as_slice());
        assert_eq!((found[2].clone(), found[3].clone()), ((4, b"0".to_vec()), (1, vec![SILENCE_LEVEL])));
        let video = shape.next(Kind::Video, ms(0), true, false, 100, SSRCS, &mut Fixed(0));
        assert_eq!(elements(video.as_slice())[2], (4, b"1".to_vec()));
        let mut one = RtpShape::new(0, &mut Fixed(7));
        let video = one.next(Kind::Video, ms(0), false, false, 100, SSRCS, &mut Fixed(0));
        assert_eq!((elements(video.as_slice())[2].clone(), video.ssrc), ((4, b"0".to_vec()), SSRCS[0]));
    }

    /// The mid goes after the SSRC's first 0.5–1.5 s, counted from that SSRC's first packet.
    #[test]
    fn the_mid_rides_an_ssrcs_first_moments_only() {
        let mut shape = RtpShape::new(0, &mut Fixed(7));
        let mut lowest = Fixed(0);
        assert!(ids(&shape.next(Kind::Audio, ms(1_000), true, false, 100, SSRCS, &mut lowest)).contains(&4));
        assert!(ids(&shape.next(Kind::Audio, ms(1_499), true, false, 100, SSRCS, &mut lowest)).contains(&4));
        assert!(!ids(&shape.next(Kind::Audio, ms(1_500), true, false, 100, SSRCS, &mut lowest)).contains(&4));
        // the video SSRC's own window starts with its own first packet
        assert!(ids(&shape.next(Kind::Video, ms(9_000), true, false, 100, SSRCS, &mut lowest)).contains(&4));
        assert!(!ids(&shape.next(Kind::Video, ms(9_500), true, false, 100, SSRCS, &mut lowest)).contains(&4));
    }

    /// Audio: +960 a packet in a burst, the wall clock's gap at rest (once a burst's lead is spent); M never.
    #[test]
    fn audio_moves_960_a_packet_and_the_clock_at_rest() {
        let mut shape = RtpShape::fixed(100, 5_000, 0, 0, 0);
        let mut draw = Fixed(0);
        let mut ts = |shape: &mut RtpShape, at: u64| {
            let header = shape.next(Kind::Audio, ms(at), true, false, 100, SSRCS, &mut draw);
            assert_eq!(header.bytes[1], 111, "M never on audio");
            header.ts
        };
        assert_eq!(ts(&mut shape, 40), 5_000 + 2 * 960, "the first on the clock");
        assert_eq!(ts(&mut shape, 41), 5_000 + 3 * 960, "a burst: +960");
        assert_eq!(ts(&mut shape, 42), 5_000 + 4 * 960);
        // 400 ms later (a DTX pair's gap): the clock's slot 22 — the burst ran 2 frames ahead of it, spent at rest
        assert_eq!(ts(&mut shape, 442), 5_000 + 22 * 960);
        assert_eq!(ts(&mut shape, 462), 5_000 + 23 * 960, "+960 20 ms on");
        assert_eq!(ts(&mut shape, 862), 5_000 + 43 * 960, "+19 200 400 ms on");
    }

    /// Video: a burst in frames of 2–6 on one timestamp, M on the last; a lone packet its own frame with M; a frame cut by
    /// a pause ends without M; every frame's timestamp above the one before.
    #[test]
    fn video_goes_in_frames_with_m_on_the_last() {
        let mut shape = RtpShape::fixed(0, 0, 1_000, 0, 0);
        let mut three = Fixed(1); // 2..=6 → 3
        let mut packet = |shape: &mut RtpShape, at: u64| {
            let header = shape.next(Kind::Video, ms(at), true, false, 100, SSRCS, &mut three);
            (header.ts, header.bytes[1] & 0x80 != 0)
        };
        let lone = packet(&mut shape, 0);
        assert_eq!(lone, (1_000, true), "a lone packet");
        let burst: Vec<_> = (1..=7).map(|at| packet(&mut shape, at)).collect();
        assert_eq!(burst.iter().map(|(_, m)| *m).collect::<Vec<_>>(), [false, false, true, false, false, true, false]);
        assert!(burst[0].0 > lone.0 && burst[0].0 == burst[2].0 && burst[3].0 > burst[2].0 && burst[3].0 == burst[5].0);
        // the burst stopped mid-frame (packet 7 had no M); the next, 50 ms on, opens a lone frame
        let after = packet(&mut shape, 57);
        assert!(after.1 && after.0 == 1_000 + 57 * 90, "{after:?}");
        // after 7 hours without video (past 2^31 ticks): its next frame on the clock, never one tick on (the review's F3)
        let late = packet(&mut shape, 7 * 3_600_000);
        assert_eq!(late, (1_000u32.wrapping_add((7 * 3_600_000u64 * 90) as u32), true));
        // two frames inside one 90-kHz tick still rise
        let mut fast = RtpShape::fixed(0, 0, 0, 0, 0);
        let a = fast.next(Kind::Video, Duration::ZERO, true, false, 100, SSRCS, &mut Fixed(0));
        let b = fast.next(Kind::Video, Duration::ZERO, true, false, 100, SSRCS, &mut Fixed(0));
        let c = fast.next(Kind::Video, Duration::ZERO, true, false, 100, SSRCS, &mut Fixed(0));
        assert_eq!((b.ts, c.ts), (a.ts.wrapping_add(1), a.ts.wrapping_add(1)), "frame [b c] above lone [a]");
    }

    /// Split: audio and video each on their SSRC, numbered on their own, one transport-wide sequence; one form: both on
    /// the audio SSRC's one counter.
    #[test]
    fn split_numbers_each_ssrc_on_its_own() {
        let kinds = [Kind::Audio, Kind::Video, Kind::Video, Kind::Audio, Kind::Video, Kind::Audio];
        let mut shape = RtpShape::fixed(500, 0, 0, 0, 9);
        let headers: Vec<_> =
            kinds.iter().map(|kind| shape.next(*kind, ms(0), true, false, 100, SSRCS, &mut Fixed(100))).collect();
        let of = |ssrc: u32| headers.iter().filter(|h| h.ssrc == ssrc).map(|h| h.seq).collect::<Vec<_>>();
        assert_eq!(of(SSRCS[0]), [500, 501, 502]);
        assert_eq!(of(SSRCS[1]), [601, 602, 603], "its own counter, ahead of audio's by the draw");
        let transport: Vec<_> = headers.iter().map(|h| u16::from_be_bytes([h.bytes[21], h.bytes[22]])).collect();
        assert_eq!(transport, [9, 10, 11, 12, 13, 14], "transport-wide");
        let mut one = RtpShape::fixed(500, 0, 0, 0, 9);
        let headers: Vec<_> =
            kinds.iter().map(|kind| one.next(*kind, ms(0), false, false, 100, SSRCS, &mut Fixed(100))).collect();
        assert!(headers.iter().all(|h| h.ssrc == SSRCS[0]));
        assert_eq!(headers.iter().map(|h| h.seq).collect::<Vec<_>>(), [500, 501, 502, 503, 504, 505]);
    }

    /// The form changing mid-stream never takes a counter backwards as a receiver's window sees it: one → split starts
    /// video ahead of the numbers the one counter gave it (a new server's window for the video SSRC is fresh anyway);
    /// split → one goes on from the further ahead of the two, for an older server's single window, which may have seen
    /// the video counter's numbers before the word turned (a server rolled back mid-run).
    #[test]
    fn a_change_of_form_keeps_every_window_moving_forward() {
        let mut shape = RtpShape::fixed(65_530, 0, 0, 0, 0);
        let mut draw = Fixed(3);
        // one form: audio and video share 65 530, 65 531
        assert_eq!(shape.next(Kind::Video, ms(0), false, false, 100, SSRCS, &mut draw).seq, 65_530);
        assert_eq!(shape.next(Kind::Audio, ms(0), false, false, 100, SSRCS, &mut draw).seq, 65_531);
        // split: video starts at audio's next (65 532) + 3, wrapping
        let video = shape.next(Kind::Video, ms(0), true, false, 100, SSRCS, &mut draw);
        assert_eq!((video.ssrc, video.seq), (SSRCS[1], 65_535));
        assert_eq!(shape.next(Kind::Video, ms(0), true, false, 100, SSRCS, &mut draw).seq, 0);
        assert_eq!(shape.next(Kind::Audio, ms(0), true, false, 100, SSRCS, &mut draw).seq, 65_532);
        // back to one form: video's next (1) is ahead of audio's (65 533), so the one counter goes on from 1
        let back = shape.next(Kind::Audio, ms(0), false, false, 100, SSRCS, &mut draw);
        assert_eq!((back.ssrc, back.seq), (SSRCS[0], 1));
        // and a second split starts video anew, ahead of the one counter
        assert_eq!(shape.next(Kind::Video, ms(0), true, false, 100, SSRCS, &mut draw).seq, 2 + 3);
        // audio ahead of video at the turn: the one counter keeps audio's
        let mut ahead = RtpShape::fixed(1_000, 0, 0, 0, 0);
        ahead.next(Kind::Video, ms(0), true, false, 100, SSRCS, &mut Fixed(0));
        for _ in 0..10 {
            ahead.next(Kind::Audio, ms(0), true, false, 100, SSRCS, &mut Fixed(0));
        }
        assert_eq!(ahead.next(Kind::Video, ms(0), false, false, 100, SSRCS, &mut Fixed(0)).seq, 1_010);
    }

    /// The optional elements go only where the datagram stays within 1 200 bytes: a full segment at the clamp takes them
    /// (1 156 + 28 + 10 + 4 = 1 198), a payload past it goes with the 24-byte video header (1 162 → 1 200).
    #[test]
    fn the_optional_elements_never_take_a_datagram_past_1200() {
        assert_eq!(OPTIONAL_FITS, 1_158);
        let mut shape = RtpShape::new(0, &mut Fixed(7));
        let lone = |shape: &mut RtpShape, at: u64, len: usize| shape.next(Kind::Video, ms(at), true, false, len, SSRCS, &mut Fixed(0));
        let fits = lone(&mut shape, 0, 1_156);
        assert_eq!((ids(&fits), fits.len), (vec![2, 3, 4, 13], 28), "a full segment: mid and orientation");
        let past = lone(&mut shape, 100, 1_162);
        assert_eq!((ids(&past), past.len, past.bytes[1]), (vec![2, 3], 24, 0x80 | 96), "M stays, the elements go");
        assert_eq!(1_162 + past.len + 10 + 4, 1_200);
        // audio-level is no option: VK's audio carries it on every packet
        let audio = shape.next(Kind::Audio, ms(0), true, false, 1_500, SSRCS, &mut Fixed(0));
        assert_eq!((ids(&audio), audio.len), (vec![2, 3, 1], 28));
    }

    /// The review's F2: a frame a packet in a burst would bring audio's timestamp round with its sequence every 2^26
    /// packets — two packets on one SSRC with one IV (SSRC ‖ sequence ‖ timestamp). Held here by its mechanism (a test of
    /// 2^26 packets would take minutes): audio's frames stay within 50 (1 s) of the 20-ms clock in a burst of 4 000
    /// packets a second for 75 s, so the timestamp's period is the clock's (~15.5 days) and a timestamp repeats only within
    /// one 20-ms slot; within the burst no (sequence, timestamp) comes twice.
    #[test]
    fn audio_frames_stay_within_a_second_of_the_clock() {
        let mut shape = RtpShape::fixed(0, 0, 0, 0, 0);
        let mut seen = std::collections::HashSet::new();
        for i in 0..300_000u64 {
            let at = Duration::from_micros(i * 250);
            let header = shape.next(Kind::Audio, at, true, false, 40, SSRCS, &mut Fixed(0));
            assert!(seen.insert((header.seq, header.ts)), "packet {i}: {} {}", header.seq, header.ts);
            assert!(shape.frame.unwrap() <= at.as_millis() as u64 / 20 + AUDIO_AHEAD);
        }
    }

    #[test]
    fn clocks_tick_at_their_rates() {
        assert_eq!(duration_ticks(ms(20), 48_000), 960);
        assert_eq!(duration_ticks(ms(20), 90_000), 1_800);
        assert_eq!(duration_ticks(Duration::from_secs(1), 262_144), 262_144);
    }
}
