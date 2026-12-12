use crate::{
    packet::{PACKET_CAPACITY, PacketBuf},
    wrap::WRAP_KEY_LEN,
};
use aes::cipher::{InnerIvInit, KeyInit, StreamCipher};
use anyhow::{Result, bail};
use hmac::{Hmac, Mac};
use rand::RngExt;
use rand::{Rng, SeedableRng, rngs::StdRng};
use sha1::Sha1;
use crate::rtp_shape::{HEADER_MAX, Kind, RtpShape};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Instant, SystemTime, UNIX_EPOCH};

type Aes128Ctr128BE = ctr::Ctr128BE<aes::Aes128>;
type Aes128CtrCore = ctr::CtrCore<aes::Aes128, ctr::flavors::Ctr128BE>;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ObfsMode {
    Audio,
    Video,
    Unified,
}

impl ObfsMode {
    pub fn parse(value: &str) -> Result<Self> {
        match value {
            "audio" => Ok(Self::Audio),
            "video" => Ok(Self::Video),
            "unified" => Ok(Self::Unified),
            _ => bail!("неподдерживаемый режим обфускации: {value}"),
        }
    }
}

#[derive(Clone, Copy, Debug)]
pub struct ObfsConfig {
    /// The stream's audio SSRC (and its only one toward a server that numbers one row: no `rtp-v1`).
    pub ssrc: u32,
    /// Card p3-rtp-header-like-vk: the stream's video SSRC, toward a server that said `rtp-v1`.
    pub video_ssrc: u32,
    pub mode: ObfsMode,
}

impl ObfsConfig {
    pub fn new(mode: ObfsMode) -> Self {
        let mut rng = seeded_rng();
        let ssrc = rng.next_u32();
        let mut video_ssrc = rng.next_u32();
        while video_ssrc == ssrc {
            video_ssrc = rng.next_u32();
        }
        Self { ssrc, video_ssrc, mode }
    }

    #[inline(always)]
    fn ssrcs(&self) -> [u32; 2] {
        [self.ssrc, self.video_ssrc]
    }
}

pub struct ObfsState {
    count: AtomicU64,
    /// Card p3-rtp-header-like-vk: the stream's RTP numbering and clocks; the dispatcher's tasks and the session's writer
    /// both wrap on a stream.
    shape: Mutex<RtpShape>,
    started: Instant,
}

impl Default for ObfsState {
    fn default() -> Self {
        Self::new()
    }
}

impl ObfsState {
    pub fn new() -> Self {
        let wall_ms = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_millis() as u64;
        Self::with_shape(RtpShape::new(wall_ms, &mut seeded_rng()))
    }

    fn with_shape(shape: RtpShape) -> Self {
        Self {
            count: AtomicU64::new(0),
            shape: Mutex::new(shape),
            started: Instant::now(),
        }
    }

    /// The RTP packets sent with this state so far (R4: a stream that sent none since its last tick is at rest).
    pub fn sent(&self) -> u64 {
        self.count.load(Ordering::Relaxed)
    }
}

pub struct ObfsCipher {
    aes: aes::Aes128,
    hmac: Hmac<Sha1>,
}

#[derive(Clone)]
pub enum SessionCipher {
    Obfs(Arc<ObfsCipher>),
    Plain,
}

impl SessionCipher {
    pub fn wrap(
        &self,
        packet: &mut PacketBuf,
        config: &ObfsConfig,
        state: &ObfsState,
    ) -> Result<()> {
        match self {
            Self::Obfs(cipher) => cipher.wrap(packet, config, state),
            Self::Plain => Ok(()),
        }
    }

    pub fn unwrap(&self, packet: &mut PacketBuf, mode: ObfsMode) -> Result<u16> {
        match self {
            Self::Obfs(cipher) => cipher.unwrap(packet, mode),
            Self::Plain => Ok(0),
        }
    }

    pub fn is_plain(&self) -> bool {
        matches!(self, Self::Plain)
    }
}

impl ObfsCipher {
    pub fn new(key: [u8; WRAP_KEY_LEN]) -> Result<Self> {
        Ok(Self {
            aes: aes::Aes128::new_from_slice(&key[..16])
                .map_err(|_| anyhow::anyhow!("AES key rejected"))?,
            hmac: <Hmac<Sha1> as hmac::digest::KeyInit>::new_from_slice(&key[16..])
                .map_err(|_| anyhow::anyhow!("HMAC key rejected"))?,
        })
    }

    /// Card p3-rtp-header-like-vk: the payload under VK's app's header — no padding, P = 0 ([`crate::rtp_shape`]); its
    /// kind by the mode and, unified, by its size (silent audio is audio in every mode, card p3-rtcp-idle-like-call);
    /// video on its own SSRC once the run's server said `rtp-v1`.
    pub fn wrap(
        &self,
        packet: &mut PacketBuf,
        config: &ObfsConfig,
        state: &ObfsState,
    ) -> Result<()> {
        if packet.is_empty() {
            bail!("obfs: empty payload");
        }
        let payload_len = packet.len();
        let silent = crate::call_shape::is_silent_audio(packet.as_slice());
        let kind = match config.mode {
            _ if silent => Kind::Audio,
            ObfsMode::Audio => Kind::Audio,
            ObfsMode::Video => Kind::Video,
            ObfsMode::Unified if payload_len <= 350 => Kind::Audio,
            ObfsMode::Unified => Kind::Video,
        };
        let range = packet.range();
        if range.start < HEADER_MAX || range.end.checked_add(10).is_none_or(|end| end > PACKET_CAPACITY) {
            bail!("obfs: packet exceeds buffer capacity");
        }
        let split = crate::call_traffic::server_splits();
        let header = {
            let mut shape = state.shape.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
            shape.next(kind, state.started.elapsed(), split, silent, payload_len, config.ssrcs(), &mut rand::rng())
        };
        state.count.fetch_add(1, Ordering::Relaxed);
        packet.prepend(header.len)?.copy_from_slice(header.as_slice());
        let range = packet.range();
        let payload_start = range.start + header.len;
        let tag_start = range.end;
        packet.extend_tail(10)?;
        let storage = packet.storage_mut();
        let iv = srtp_iv(header.ssrc, header.seq, header.ts);
        let mut cipher = aes_ctr(&self.aes, &iv);
        cipher.apply_keystream(&mut storage[payload_start..tag_start]);
        let mut mac = self.hmac.clone();
        mac.update(&storage[range.start..tag_start]);
        let tag = mac.finalize().into_bytes();
        storage[tag_start..tag_start + 10].copy_from_slice(&tag[..10]);
        Ok(())
    }

    pub fn unwrap(&self, packet: &mut PacketBuf, _mode: ObfsMode) -> Result<u16> {
        let range = packet.range();
        let wire = packet.as_slice();
        if wire.len() < 13 || wire[0] >> 6 != 2 {
            bail!("obfs: not RTP v2");
        }
        let payload_type = wire[1] & 0x7f;
        if !matches!(payload_type, 111 | 96 | 6) {
            bail!("obfs: unsupported payload type {payload_type}");
        }
        let sequence = u16::from_be_bytes([wire[2], wire[3]]);
        let timestamp = u32::from_be_bytes(wire[4..8].try_into()?);
        let ssrc = u32::from_be_bytes(wire[8..12].try_into()?);
        let mut header_len = 12usize;
        if wire[0] & 0x10 != 0 {
            if wire.len() < 16 {
                bail!("obfs: packet too short for extension header");
            }
            header_len += 4 + u16::from_be_bytes([wire[14], wire[15]]) as usize * 4;
        }
        if wire.len() < header_len {
            bail!("obfs: packet too short for calculated RTP header");
        }
        let storage = packet.storage_mut();
        if range.len() < header_len + 10 {
            bail!("obfs srtp: missing authentication tag");
        }
        let tag_start = range.end - 10;
        let mut mac = self.hmac.clone();
        mac.update(&storage[range.start..tag_start]);
        if mac
            .verify_truncated_left(&storage[tag_start..range.end])
            .is_err()
        {
            bail!("obfs srtp: authentication failed");
        }
        let payload_start = range.start + header_len;
        let iv = srtp_iv(ssrc, sequence, timestamp);
        let mut cipher = aes_ctr(&self.aes, &iv);
        cipher.apply_keystream(&mut storage[payload_start..tag_start]);
        let mut payload_end = tag_start;
        if storage[range.start] & 0x20 != 0 {
            let padding = storage[tag_start - 1] as usize;
            if padding == 0 || padding > tag_start - payload_start {
                bail!("obfs srtp: invalid padding length {padding}");
            }
            payload_end = tag_start - padding;
        }
        packet.set_range(payload_start..payload_end)?;
        Ok(sequence)
    }
}

#[inline(always)]
fn aes_ctr(cipher: &aes::Aes128, iv: &[u8; 16]) -> Aes128Ctr128BE {
    Aes128Ctr128BE::from_core(Aes128CtrCore::inner_iv_init(cipher.clone(), iv.into()))
}

pub(crate) fn seeded_rng() -> StdRng {
    static FALLBACK_SEQUENCE: AtomicU64 = AtomicU64::new(0);

    let mut seed = [0u8; 32];
    if getrandom::fill(&mut seed).is_err() {
        let sequence = FALLBACK_SEQUENCE.fetch_add(1, Ordering::Relaxed);
        let time = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos() as u64;
        let base = time ^ sequence.rotate_left(17) ^ u64::from(std::process::id());
        for (index, chunk) in seed.chunks_exact_mut(8).enumerate() {
            let value = base
                .wrapping_add((index as u64).wrapping_mul(0x9e37_79b9_7f4a_7c15))
                .rotate_left((index * 13) as u32);
            chunk.copy_from_slice(&value.to_le_bytes());
        }
    }
    StdRng::from_seed(seed)
}

impl crate::call_shape::Draw for StdRng {
    fn draw(&mut self, lo: u32, hi: u32) -> u32 {
        self.random_range(lo..=hi)
    }

    fn fill(&mut self, bytes: &mut [u8]) {
        self.fill_bytes(bytes);
    }
}

impl crate::call_shape::Draw for rand::rngs::ThreadRng {
    fn draw(&mut self, lo: u32, hi: u32) -> u32 {
        self.random_range(lo..=hi)
    }

    fn fill(&mut self, bytes: &mut [u8]) {
        self.fill_bytes(bytes);
    }
}

fn srtp_iv(ssrc: u32, sequence: u16, timestamp: u32) -> [u8; 16] {
    let mut value = [0u8; 16];
    value[..4].copy_from_slice(&ssrc.to_be_bytes());
    value[4..6].copy_from_slice(&sequence.to_be_bytes());
    value[8..12].copy_from_slice(&timestamp.to_be_bytes());
    value
}

pub fn is_rtp_packet(wire: &[u8]) -> bool {
    wire.len() >= 13 && wire[0] >> 6 == 2 && matches!(wire[1] & 0x7f, 111 | 96 | 6)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        packet::{PACKET_HEADROOM, PacketPool},
        wrap::derive_wrap_key,
    };
    use std::time::Duration;

    impl ObfsState {
        /// A fixed shape on a clock that reads zero for the test's length (a start a second ahead saturates).
        fn fixed(shape: RtpShape) -> Self {
            Self { started: Instant::now() + Duration::from_secs(1), ..Self::with_shape(shape) }
        }
    }
    use proptest::prelude::*;

    /// Card p3-rtcp-idle-like-call (C4), card p3-rtp-header-like-vk: silent audio goes at VK's sizes under VK's 28-byte
    /// audio header — its DTX packet 39 bytes, its comfort noise 58–80 — P = 0, PT 111, M = 0, in every mode; the client's
    /// 10-s lease (4 bytes, no silence) goes as its mode's other packets do: 42 bytes of audio but in `video`.
    #[test]
    fn silent_audio_and_the_lease_go_at_vks_sizes() {
        let cipher = ObfsCipher::new(derive_wrap_key("password").unwrap()).unwrap();
        for mode in [ObfsMode::Audio, ObfsMode::Video, ObfsMode::Unified] {
            let config = ObfsConfig::new(mode);
            let state = ObfsState::new();
            for (payload, wire) in [(1usize, 39usize), (20, 58), (42, 80), (4, 42)] {
                let pool = PacketPool::new(1);
                let mut packet = pool.acquire();
                packet.read_area()[..payload].fill(0xff);
                packet.set_read_len(payload).unwrap();
                cipher.wrap(&mut packet, &config, &state).unwrap();
                if payload == 4 && mode == ObfsMode::Video {
                    assert_eq!(packet.as_slice()[0], 0x90, "the lease in `video`: P = 0");
                } else {
                    assert_eq!(packet.len(), wire, "{mode:?} {payload}");
                    assert_eq!(packet.as_slice()[..2], [0x90, 111], "{mode:?}: P = 0, PT 111, M = 0");
                }
                cipher.unwrap(&mut packet, mode).unwrap();
                assert_eq!(packet.as_slice(), vec![0xff; payload]);
            }
            // R4 reads the stream's RTP count: every wrap moves it, silent audio's too
            assert_eq!(state.sent(), 4, "{mode:?}");
        }
    }

    fn roundtrip(mode: ObfsMode) {
        let pool = PacketPool::new(1);
        let mut packet = pool.acquire();
        let payload = b"GETCONF:9000|device|password|7|salt";
        packet.read_area()[..payload.len()].copy_from_slice(payload);
        packet.set_read_len(payload.len()).unwrap();
        let cipher = ObfsCipher::new(derive_wrap_key("password").unwrap()).unwrap();
        let config = ObfsConfig::new(mode);
        let state = ObfsState::new();
        cipher.wrap(&mut packet, &config, &state).unwrap();
        assert!(is_rtp_packet(packet.as_slice()));
        cipher.unwrap(&mut packet, mode).unwrap();
        assert_eq!(packet.as_slice(), payload);
    }

    fn roundtrip_sized_payload(mode: ObfsMode, length: usize, marker: u8) {
        let pool = PacketPool::new(1);
        let mut packet = pool.acquire();
        let payload = vec![marker; length];
        packet.read_area()[..payload.len()].copy_from_slice(&payload);
        packet.set_read_len(payload.len()).unwrap();
        let cipher = ObfsCipher::new(derive_wrap_key("sized-roundtrip-password").unwrap()).unwrap();
        let state = ObfsState::new();
        cipher
            .wrap(&mut packet, &ObfsConfig::new(mode), &state)
            .unwrap();
        assert!(is_rtp_packet(packet.as_slice()));
        cipher.unwrap(&mut packet, mode).unwrap();
        assert_eq!(packet.as_slice(), payload);
    }

    macro_rules! sized_roundtrip_case {
        ($name:ident, $mode:expr, $length:expr, $marker:expr) => {
            #[test]
            fn $name() {
                roundtrip_sized_payload($mode, $length, $marker);
            }
        };
    }

    sized_roundtrip_case!(audio_roundtrip_one_byte, ObfsMode::Audio, 1, 0x01);
    sized_roundtrip_case!(audio_roundtrip_fifteen_bytes, ObfsMode::Audio, 15, 0x0f);
    sized_roundtrip_case!(audio_roundtrip_sixty_four_bytes, ObfsMode::Audio, 64, 0x40);
    sized_roundtrip_case!(audio_roundtrip_255_bytes, ObfsMode::Audio, 255, 0xff);
    sized_roundtrip_case!(audio_roundtrip_512_bytes, ObfsMode::Audio, 512, 0x5a);
    sized_roundtrip_case!(audio_roundtrip_1024_bytes, ObfsMode::Audio, 1024, 0xa5);
    sized_roundtrip_case!(audio_roundtrip_1536_bytes, ObfsMode::Audio, 1536, 0x33);
    sized_roundtrip_case!(audio_roundtrip_1900_bytes, ObfsMode::Audio, 1900, 0xcc);
    sized_roundtrip_case!(video_roundtrip_one_byte, ObfsMode::Video, 1, 0x02);
    sized_roundtrip_case!(video_roundtrip_fifteen_bytes, ObfsMode::Video, 15, 0x10);
    sized_roundtrip_case!(video_roundtrip_sixty_four_bytes, ObfsMode::Video, 64, 0x41);
    sized_roundtrip_case!(video_roundtrip_255_bytes, ObfsMode::Video, 255, 0xfe);
    sized_roundtrip_case!(video_roundtrip_512_bytes, ObfsMode::Video, 512, 0x6b);
    sized_roundtrip_case!(video_roundtrip_1024_bytes, ObfsMode::Video, 1024, 0xb6);
    sized_roundtrip_case!(video_roundtrip_1536_bytes, ObfsMode::Video, 1536, 0x44);
    sized_roundtrip_case!(video_roundtrip_1900_bytes, ObfsMode::Video, 1900, 0xdd);
    sized_roundtrip_case!(unified_roundtrip_one_byte, ObfsMode::Unified, 1, 0x03);
    sized_roundtrip_case!(unified_roundtrip_fifteen_bytes, ObfsMode::Unified, 15, 0x11);
    sized_roundtrip_case!(
        unified_roundtrip_sixty_four_bytes,
        ObfsMode::Unified,
        64,
        0x42
    );
    sized_roundtrip_case!(unified_roundtrip_255_bytes, ObfsMode::Unified, 255, 0xfd);
    sized_roundtrip_case!(unified_roundtrip_512_bytes, ObfsMode::Unified, 512, 0x6c);
    sized_roundtrip_case!(unified_roundtrip_1024_bytes, ObfsMode::Unified, 1024, 0xb7);

    fn fixture_state() -> ObfsState {
        ObfsState::fixed(RtpShape::fixed(0x7788, 0x1122_3344, 0x0bad_cafe, 0x0055_6677, 0x99aa))
    }

    fn fixture_config(mode: ObfsMode) -> ObfsConfig {
        ObfsConfig { ssrc: 0x1020_3040, video_ssrc: 0x5060_7080, mode }
    }

    /// The server's contract test opens this fixture; the one a 2.5 client made (P = 1, ids 3 and 5) still opens here, as
    /// on the server.
    #[test]
    fn stable_getconf_audio_fixture_matches_server_contract() {
        let payload = b"GETCONF:46000|wire-device|wire-password|7|wire-salt|1|27|CSQTT-WIRE-2";
        let pool = PacketPool::new(2);
        let mut packet = pool.acquire();
        packet.read_area()[..payload.len()].copy_from_slice(payload);
        packet.set_read_len(payload.len()).unwrap();
        let cipher = ObfsCipher::new(derive_wrap_key("wire-password").unwrap()).unwrap();
        cipher.wrap(&mut packet, &fixture_config(ObfsMode::Audio), &fixture_state()).unwrap();
        assert_eq!(hex::encode(packet.as_slice()), crate::wire_protocol::CLIENT_GETCONF_AUDIO_FIXTURE);
        let old = hex::decode(crate::wire_protocol::CLIENT_GETCONF_AUDIO_FIXTURE_2_5).unwrap();
        let mut packet = pool.acquire();
        packet.read_area()[..old.len()].copy_from_slice(&old);
        packet.set_read_len(old.len()).unwrap();
        assert_eq!(old[0], 0xb0, "the 2.5 wrap padded");
        cipher.unwrap(&mut packet, ObfsMode::Audio).unwrap();
        assert_eq!(packet.as_slice(), payload);
    }

    #[test]
    fn audio_roundtrip() {
        roundtrip(ObfsMode::Audio);
    }

    #[test]
    fn video_roundtrip() {
        roundtrip(ObfsMode::Video);
    }

    /// Card p3-rtp-header-like-vk (the operator, 2026-12-12: «Drop the extra bytes»): no packet is padded — its length is
    /// its payload's, the header's (28 audio, 24 or 28 video) and the tag's, and P is never set, in every mode and size.
    #[test]
    fn no_packet_is_padded() {
        let cipher = ObfsCipher::new(derive_wrap_key("no-padding").unwrap()).unwrap();
        let pool = PacketPool::new(1);
        for mode in [ObfsMode::Audio, ObfsMode::Video, ObfsMode::Unified] {
            let config = ObfsConfig::new(mode);
            let state = ObfsState::new();
            for size in (1..=1_300).step_by(13) {
                let mut packet = pool.acquire();
                packet.read_area()[..size].fill(0x45);
                packet.set_read_len(size).unwrap();
                cipher.wrap(&mut packet, &config, &state).unwrap();
                let wire = packet.as_slice();
                let header = 16 + 4 * usize::from(u16::from_be_bytes([wire[14], wire[15]]));
                assert_eq!(wire[0], 0x90, "{mode:?} {size}: P = 0, X = 1");
                assert_eq!(wire.len(), size + header + 10, "{mode:?} {size}");
                let audio = wire[1] & 0x7f == 111;
                assert!(if audio { header == 28 } else { header == 24 || header == 28 }, "{mode:?} {size}: {header}");
            }
        }
    }

    #[test]
    fn wire_profiles_expose_only_expected_rtp_metadata() {
        let plaintext = b"GETCONF:46000|device-id|connection-password|9|session-salt";
        let cipher = ObfsCipher::new(derive_wrap_key("wire-profile-password").unwrap()).unwrap();
        for (mode, payload_type) in [(ObfsMode::Audio, 111u8), (ObfsMode::Video, 96u8)] {
            let pool = PacketPool::new(1);
            let mut packet = pool.acquire();
            packet.read_area()[..plaintext.len()].copy_from_slice(plaintext);
            packet.set_read_len(plaintext.len()).unwrap();
            cipher
                .wrap(&mut packet, &ObfsConfig::new(mode), &ObfsState::new())
                .unwrap();
            let wire = packet.as_slice();
            assert!(is_rtp_packet(wire));
            assert_eq!(wire[0] >> 6, 2);
            assert_eq!(wire[1] & 0x7f, payload_type);
            assert_eq!(&wire[12..14], &0xbedeu16.to_be_bytes());
            // card p3-rtp-header-like-vk: VK's abs-send-time 2 and transport-cc 3 lead every packet
            assert_eq!((wire[16], wire[20]), (0x22, 0x31));
            assert!(
                !wire
                    .windows(plaintext.len())
                    .any(|slice| slice == plaintext)
            );
            assert!(!wire.windows(b"CSQTT".len()).any(|slice| slice == b"CSQTT"));
            assert!(
                !wire
                    .windows(b"connection-password".len())
                    .any(|slice| slice == b"connection-password")
            );
        }
    }

    #[test]
    fn supported_modes_parse() {
        assert_eq!(ObfsMode::parse("audio").unwrap(), ObfsMode::Audio);
        assert_eq!(ObfsMode::parse("video").unwrap(), ObfsMode::Video);
        assert_eq!(ObfsMode::parse("unified").unwrap(), ObfsMode::Unified);
    }

    #[test]
    fn unknown_mode_returns_error() {
        assert!(ObfsMode::parse("invalid").is_err());
    }

    #[test]
    fn empty_payload_returns_error() {
        let pool = PacketPool::new(1);
        let mut packet = pool.acquire();
        let cipher = ObfsCipher::new(derive_wrap_key("password").unwrap()).unwrap();
        let state = ObfsState::new();
        assert!(
            cipher
                .wrap(&mut packet, &ObfsConfig::new(ObfsMode::Audio), &state)
                .is_err()
        );
    }

    #[test]
    fn unwraps_go_audio_and_video_vectors() {
        let cipher = ObfsCipher::new(derive_wrap_key("cross-language-password").unwrap()).unwrap();
        let pool = PacketPool::new(4);
        let payload = b"cross-language-payload";
        for mode in [ObfsMode::Audio, ObfsMode::Video] {
            let mut packet = pool.acquire();
            packet.read_area()[..payload.len()].copy_from_slice(payload);
            packet.set_read_len(payload.len()).unwrap();
            cipher.wrap(&mut packet, &fixture_config(mode), &fixture_state()).unwrap();
            let wire = packet.as_slice().to_vec();
            let mut packet = pool.acquire();
            packet.read_area()[..wire.len()].copy_from_slice(&wire);
            packet.set_read_len(wire.len()).unwrap();
            assert_eq!(cipher.unwrap(&mut packet, mode).unwrap(), 0x7788);
            assert_eq!(packet.as_slice(), b"cross-language-payload");
        }
    }

    /// Card p3-rtp-header-like-vk: a small payload goes at its own size, 38 bytes more (VK's 28-byte audio header and the
    /// tag) — 42–118 bytes, VK's voice range (39–112), where it was padded to 100–150.
    #[test]
    fn small_packets_go_at_their_own_size() {
        let cipher = ObfsCipher::new(derive_wrap_key("adaptive-pad-password").unwrap()).unwrap();
        let pool = PacketPool::new(1);
        let config = ObfsConfig::new(ObfsMode::Audio);
        for size in [4, 40, 52, 64, 80] {
            let payload = vec![0xaa; size];
            let mut packet = pool.acquire();
            packet.read_area()[..payload.len()].copy_from_slice(&payload);
            packet.set_read_len(payload.len()).unwrap();
            cipher
                .wrap(&mut packet, &config, &ObfsState::new())
                .unwrap();
            assert!(is_rtp_packet(packet.as_slice()));
            assert_eq!(packet.len(), size + 38);
            cipher.unwrap(&mut packet, ObfsMode::Audio).unwrap();
            assert_eq!(packet.as_slice(), payload.as_slice());
        }
    }

    #[test]
    fn large_packet_padding_respects_mtu_boundary() {
        let cipher = ObfsCipher::new(derive_wrap_key("mtu-boundary-password").unwrap()).unwrap();
        let pool = PacketPool::new(1);
        let config = ObfsConfig::new(ObfsMode::Video);
        let state = ObfsState::new();
        // card p3-rtp-header-like-vk: up to 1 162 bytes the datagram stays within 1 200 (the optional elements go only
        // where they fit), lone packets and frames alike
        for size in [1000, 1100, 1120, 1156, 1158, 1159, 1162] {
            for _ in 0..8 {
                let payload = vec![0xbb; size];
                let mut packet = pool.acquire();
                packet.read_area()[..payload.len()].copy_from_slice(&payload);
                packet.set_read_len(payload.len()).unwrap();
                cipher.wrap(&mut packet, &config, &state).unwrap();
                let wire = packet.as_slice();
                assert!(is_rtp_packet(wire));
                // the IPv4 datagram at most video's ceiling: 1 200 bytes of UDP payload (card p3-size-cap-backlog, B2)
                const OVERHEAD_OUTSIDE_RTP: usize = 4 + 8 + 20;
                let total_projected_wire = wire.len() + OVERHEAD_OUTSIDE_RTP;
                assert!(
                    total_projected_wire <= 1228,
                    "total wire {} exceeds 1228 for input size {}",
                    total_projected_wire,
                    size
                );
                cipher.unwrap(&mut packet, ObfsMode::Video).unwrap();
                assert_eq!(packet.as_slice(), payload.as_slice());
            }
        }
    }

    #[test]
    fn oversized_payload_returns_error() {
        let pool = PacketPool::new(1);
        let mut packet = pool.acquire();
        let length = packet.read_area().len();
        packet.set_read_len(length).unwrap();
        let cipher = ObfsCipher::new(derive_wrap_key("password").unwrap()).unwrap();
        let state = ObfsState::new();
        assert!(
            cipher
                .wrap(&mut packet, &ObfsConfig::new(ObfsMode::Video), &state)
                .is_err()
        );
    }

    #[test]
    fn authenticated_audio_region_rejects_every_single_byte_tamper() {
        let key = derive_wrap_key("tamper-password").unwrap();
        let cipher = ObfsCipher::new(key).unwrap();
        let config = ObfsConfig::new(ObfsMode::Audio);
        let pool = PacketPool::new(1);
        let payload = b"authenticated-audio-payload";
        let wire = {
            let mut packet = pool.acquire();
            packet.read_area()[..payload.len()].copy_from_slice(payload);
            packet.set_read_len(payload.len()).unwrap();
            cipher
                .wrap(&mut packet, &config, &ObfsState::new())
                .unwrap();
            packet.as_slice().to_vec()
        };
        for index in 0..wire.len() {
            let mut tampered = wire.clone();
            tampered[index] ^= 1;
            let mut packet = pool.acquire();
            packet.read_area()[..tampered.len()].copy_from_slice(&tampered);
            packet.set_read_len(tampered.len()).unwrap();
            assert!(
                cipher.unwrap(&mut packet, config.mode).is_err(),
                "tamper index {index}"
            );
        }
    }

    #[test]
    fn video_wire_rejects_every_single_byte_tamper() {
        let key = derive_wrap_key("tamper-password").unwrap();
        let cipher = ObfsCipher::new(key).unwrap();
        let config = ObfsConfig::new(ObfsMode::Video);
        let pool = PacketPool::new(1);
        let payload = b"authenticated-video-payload";
        let wire = {
            let mut packet = pool.acquire();
            packet.read_area()[..payload.len()].copy_from_slice(payload);
            packet.set_read_len(payload.len()).unwrap();
            cipher
                .wrap(&mut packet, &config, &ObfsState::new())
                .unwrap();
            packet.as_slice().to_vec()
        };
        for index in 0..wire.len() {
            let mut tampered = wire.clone();
            tampered[index] ^= 1;
            let mut packet = pool.acquire();
            packet.read_area()[..tampered.len()].copy_from_slice(&tampered);
            packet.set_read_len(tampered.len()).unwrap();
            assert!(
                cipher.unwrap(&mut packet, config.mode).is_err(),
                "tamper index {index}"
            );
        }
    }

    #[test]
    fn sixty_three_parallel_streams_survive_sustained_roundtrips() {
        let key = derive_wrap_key("parallel-stream-password").unwrap();
        std::thread::scope(|scope| {
            for stream in 0..63u8 {
                scope.spawn(move || {
                    let cipher = ObfsCipher::new(key).unwrap();
                    let config = ObfsConfig::new(if stream % 2 == 0 {
                        ObfsMode::Audio
                    } else {
                        ObfsMode::Video
                    });
                    let pool = PacketPool::new(1);
                    let state = ObfsState::new();
                    for sequence in 0..1_000u32 {
                        let payload = [stream, sequence as u8, (sequence >> 8) as u8, 0x5a];
                        let mut packet = pool.acquire();
                        packet.read_area()[..payload.len()].copy_from_slice(&payload);
                        packet.set_read_len(payload.len()).unwrap();
                        cipher.wrap(&mut packet, &config, &state).unwrap();
                        cipher.unwrap(&mut packet, config.mode).unwrap();
                        assert_eq!(packet.as_slice(), payload);
                    }
                });
            }
        });
    }

    #[test]
    fn unified_wire_strictly_bimodal_across_all_payload_sizes() {
        let key = derive_wrap_key("unified-bimodal-test-password").unwrap();
        let cipher = ObfsCipher::new(key).unwrap();
        let pool = PacketPool::new(1);
        let config = ObfsConfig::new(ObfsMode::Unified);
        let state = ObfsState::new();

        for size in (20..=1150).step_by(7) {
            let mut payload = vec![0u8; size];
            payload[0] = 0x45;
            payload[2..4].copy_from_slice(&(size as u16).to_be_bytes());
            for (i, b) in payload[20..].iter_mut().enumerate() {
                *b = ((i * 37 + size) % 256) as u8;
            }

            let mut packet = pool.acquire();
            packet.read_area()[..size].copy_from_slice(&payload);
            packet.set_read_len(size).unwrap();

            cipher.wrap(&mut packet, &config, &state).unwrap();
            let wire = packet.as_slice();

            assert!(is_rtp_packet(wire));
            let pt = wire[1] & 0x7f;
            const OVERHEAD_OUTSIDE_RTP: usize = 4 + 8 + 20;
            let total_wire = wire.len() + OVERHEAD_OUTSIDE_RTP;

            assert!(
                total_wire <= 1242,
                "total_wire {total_wire} exceeded 1242 for size {size}"
            );

            if size <= 350 {
                assert_eq!(pt, 111);
                assert!(
                    total_wire >= size + 67,
                    "audio total_wire {} < expected for size {}",
                    total_wire,
                    size
                );
            } else {
                assert_eq!(pt, 96);
            }
            assert_eq!(wire[0] & 0x20, 0, "P never (card p3-rtp-header-like-vk)");

            cipher.unwrap(&mut packet, ObfsMode::Unified).unwrap();
            assert_eq!(packet.as_slice(), payload.as_slice());
        }
    }

    #[test]
    fn thirty_six_streams_in_unified_mode_parallel_integrity() {
        let key = derive_wrap_key("thirty-six-streams-password").unwrap();
        std::thread::scope(|scope| {
            for stream in 0..36u8 {
                scope.spawn(move || {
                    let cipher = ObfsCipher::new(key).unwrap();
                    let config = ObfsConfig::new(ObfsMode::Unified);
                    let pool = PacketPool::new(1);
                    let state = ObfsState::new();
                    let test_sizes = [40, 80, 133, 134, 250, 600, 1000, 1120, 1160];

                    for seq in 0..500u32 {
                        let size = test_sizes[(seq as usize + stream as usize) % test_sizes.len()];
                        let mut payload = vec![0u8; size];
                        payload[0] = 0x45;
                        payload[2..4].copy_from_slice(&(size as u16).to_be_bytes());
                        payload[4] = stream;
                        payload[5] = seq as u8;
                        payload[6] = (seq >> 8) as u8;

                        let mut packet = pool.acquire();
                        packet.read_area()[..size].copy_from_slice(&payload);
                        packet.set_read_len(size).unwrap();

                        cipher.wrap(&mut packet, &config, &state).unwrap();
                        let total_wire = packet.len() + 32;
                        assert!(total_wire <= 1242);

                        cipher.unwrap(&mut packet, ObfsMode::Unified).unwrap();
                        assert_eq!(packet.as_slice(), payload.as_slice());
                    }
                });
            }
        });
    }

    #[test]
    fn a_full_segment_at_the_clamp_goes_as_no_more_than_1200_bytes() {
        // card p3-size-cap: a segment of TUNNEL_TCP_MSS bytes of payload (its IPv4 packet 40 bytes more), wrapped as the
        // app runs the core (unified) and framed in its 4-byte ChannelData (unpadded over UDP), is at most 1 200 bytes on
        // the leg to VK's relay; frames and the mid's first moments vary the header, so many packets (card
        // p3-rtp-header-like-vk: 1 194 or 1 198, unpadded). Card p3-size-cap-backlog (B2): the same in the CLI's
        // `--obfs video`. Here since card p3-server-mss-in-code, where the clamp moved to shared/ (the server has no obfs)
        let cipher = ObfsCipher::new(derive_wrap_key("size-cap").unwrap()).unwrap();
        let pool = PacketPool::new(1);
        let inner = usize::from(crate::wire_protocol::TUNNEL_TCP_MSS) + 40;
        for mode in [ObfsMode::Unified, ObfsMode::Video] {
            let config = ObfsConfig::new(mode);
            let state = ObfsState::new();
            let mut largest = 0;
            for _ in 0..500 {
                let mut packet = pool.acquire();
                packet.read_area()[..inner].fill(0x45);
                packet.set_read_len(inner).unwrap();
                cipher.wrap(&mut packet, &config, &state).unwrap();
                largest = largest.max(packet.len() + 4);
            }
            assert!(largest <= 1200, "{mode:?}: a full segment goes as {largest} bytes");
            assert!(largest > inner + 4, "{mode:?}: the wrap added nothing: {largest}");
        }
    }

    proptest! {
        #[test]
        fn arbitrary_wire_input_never_panics(wire in proptest::collection::vec(any::<u8>(), 0..=(PACKET_CAPACITY - PACKET_HEADROOM))) {
            let cipher = ObfsCipher::new([7u8; WRAP_KEY_LEN]).unwrap();
            for mode in [ObfsMode::Audio, ObfsMode::Video] {
                let pool = PacketPool::new(1);
                let mut packet = pool.acquire();
                packet.read_area()[..wire.len()].copy_from_slice(&wire);
                packet.set_read_len(wire.len()).unwrap();
                let _ = cipher.unwrap(&mut packet, mode);
            }
        }
    }
}
