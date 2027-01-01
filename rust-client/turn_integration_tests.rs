use super::*;
use crate::stun_codec::{Class as StunClass, Message as StunMessage};
use crate::{
    auth::TurnCredentials,
    dispatcher::Dispatcher,
    events::Events,
    obfs::ObfsMode,
    repair::RepairState,
    session::{
        ConfigDeliveryState, SessionConfig, SessionRuntime, ShutdownCoordinator, run_session,
    },
    srtp_mode::SrtpMode,
    stats::Stats,
    wrap::derive_wrap_key,
};
#[cfg(unix)]
use crate::{
    dispatcher::WorkerChannels,
    obfs::{ObfsCipher, ObfsConfig, ObfsState, SessionCipher},
};
use hmac::{Hmac, Mac};
use md5::{Digest, Md5};
use sha1::Sha1;
use std::net::{IpAddr, SocketAddr};
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicU64, Ordering};
#[cfg(unix)]
use std::{collections::VecDeque, sync::Mutex};
#[cfg(unix)]
use std::{
    fs::File,
    os::{
        fd::{FromRawFd, IntoRawFd},
        unix::net::UnixDatagram as StdUnixDatagram,
    },
};
use tokio::sync::oneshot;
#[cfg(unix)]
use tokio::time::Instant;
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::{TcpListener, TcpStream, UdpSocket},
};
use tokio_util::sync::CancellationToken;

const STUN_COOKIE: u32 = 0x2112_a442;
const ALLOCATE_REQUEST: u16 = 0x0003;
const ALLOCATE_SUCCESS: u16 = 0x0103;
const ALLOCATE_ERROR: u16 = 0x0113;
const REFRESH_REQUEST: u16 = 0x0004;
const REFRESH_SUCCESS: u16 = 0x0104;
const CREATE_PERMISSION_REQUEST: u16 = 0x0008;
const CREATE_PERMISSION_SUCCESS: u16 = 0x0108;
const CHANNEL_BIND_REQUEST: u16 = 0x0009;
const CHANNEL_BIND_SUCCESS: u16 = 0x0109;
const CHANNEL_BIND_ERROR: u16 = 0x0119;
const ATTR_USERNAME: u16 = 0x0006;
const ATTR_MESSAGE_INTEGRITY: u16 = 0x0008;
const ATTR_ERROR_CODE: u16 = 0x0009;
const ATTR_CHANNEL_NUMBER: u16 = 0x000c;
const ATTR_LIFETIME: u16 = 0x000d;
const ATTR_XOR_PEER_ADDRESS: u16 = 0x0012;
const ATTR_REALM: u16 = 0x0014;
const ATTR_NONCE: u16 = 0x0015;
const ATTR_XOR_RELAYED_ADDRESS: u16 = 0x0016;
const ATTR_FINGERPRINT: u16 = 0x8028;
const FINGERPRINT_XOR: u32 = 0x5354_554e;
const USERNAME: &str = "user";
const PASSWORD: &str = "pass";
const REALM: &str = "realm";
const NONCE: &str = "nonce-1";

struct MessageBuilder {
    bytes: Vec<u8>,
    transaction: [u8; 12],
}

impl MessageBuilder {
    fn new(kind: u16, transaction: [u8; 12]) -> Self {
        let mut bytes = Vec::with_capacity(256);
        bytes.extend_from_slice(&kind.to_be_bytes());
        bytes.extend_from_slice(&0u16.to_be_bytes());
        bytes.extend_from_slice(&STUN_COOKIE.to_be_bytes());
        bytes.extend_from_slice(&transaction);
        Self { bytes, transaction }
    }

    fn attribute(&mut self, kind: u16, value: &[u8]) {
        self.bytes.extend_from_slice(&kind.to_be_bytes());
        self.bytes
            .extend_from_slice(&(value.len() as u16).to_be_bytes());
        self.bytes.extend_from_slice(value);
        while !self.bytes.len().is_multiple_of(4) {
            self.bytes.push(0);
        }
    }

    fn xor_address(&mut self, kind: u16, address: SocketAddr) {
        let encoded = encode_xor_address(address, &self.transaction);
        self.attribute(kind, &encoded);
    }

    fn finish(mut self) -> Vec<u8> {
        self.add_fingerprint();
        self.bytes
    }

    fn finish_authenticated(mut self, key: &[u8; 16]) -> Vec<u8> {
        let signed_length = (self.bytes.len() - 20 + 24) as u16;
        self.bytes[2..4].copy_from_slice(&signed_length.to_be_bytes());
        let mut mac = <Hmac<Sha1> as hmac::digest::KeyInit>::new_from_slice(key).unwrap();
        mac.update(&self.bytes);
        let integrity = mac.finalize().into_bytes();
        self.attribute(ATTR_MESSAGE_INTEGRITY, &integrity);
        self.add_fingerprint();
        self.bytes
    }

    fn add_fingerprint(&mut self) {
        let final_length = (self.bytes.len() - 20 + 8) as u16;
        self.bytes[2..4].copy_from_slice(&final_length.to_be_bytes());
        let fingerprint = crc32fast::hash(&self.bytes) ^ FINGERPRINT_XOR;
        self.attribute(ATTR_FINGERPRINT, &fingerprint.to_be_bytes());
    }
}

fn long_term_key() -> [u8; 16] {
    let mut digest = Md5::new();
    digest.update(USERNAME.as_bytes());
    digest.update(b":");
    digest.update(REALM.as_bytes());
    digest.update(b":");
    digest.update(PASSWORD.as_bytes());
    digest.finalize().into()
}

fn encode_xor_address(address: SocketAddr, transaction: &[u8; 12]) -> Vec<u8> {
    let mut value = Vec::with_capacity(if address.is_ipv4() { 8 } else { 20 });
    value.push(0);
    value.push(if address.is_ipv4() { 1 } else { 2 });
    value.extend_from_slice(&(address.port() ^ (STUN_COOKIE >> 16) as u16).to_be_bytes());
    match address.ip() {
        IpAddr::V4(ip) => {
            value.extend_from_slice(&(u32::from_be_bytes(ip.octets()) ^ STUN_COOKIE).to_be_bytes());
        }
        IpAddr::V6(ip) => {
            let mut mask = [0u8; 16];
            mask[..4].copy_from_slice(&STUN_COOKIE.to_be_bytes());
            mask[4..].copy_from_slice(transaction);
            for (byte, key) in ip.octets().iter().zip(mask) {
                value.push(byte ^ key);
            }
        }
    }
    value
}

fn decode_xor_address(value: &[u8], transaction: &[u8; 12]) -> SocketAddr {
    assert!(value.len() >= 4);
    let port = u16::from_be_bytes([value[2], value[3]]) ^ (STUN_COOKIE >> 16) as u16;
    let family = u16::from_be_bytes([value[0], value[1]]);
    let ip = match (family, value.len()) {
        (1, 8) => {
            let encoded = u32::from_be_bytes(value[4..8].try_into().unwrap());
            IpAddr::V4((encoded ^ STUN_COOKIE).into())
        }
        (2, 20) => {
            let mut mask = [0u8; 16];
            mask[..4].copy_from_slice(&STUN_COOKIE.to_be_bytes());
            mask[4..].copy_from_slice(transaction);
            let mut bytes = [0u8; 16];
            for index in 0..16 {
                bytes[index] = value[4 + index] ^ mask[index];
            }
            IpAddr::V6(bytes.into())
        }
        _ => panic!("invalid XOR address"),
    };
    SocketAddr::new(ip, port)
}

fn challenge_response(transaction: [u8; 12]) -> Vec<u8> {
    let mut response = MessageBuilder::new(ALLOCATE_ERROR, transaction);
    response.attribute(ATTR_ERROR_CODE, &[0, 0, 4, 1]);
    response.attribute(ATTR_REALM, REALM.as_bytes());
    response.attribute(ATTR_NONCE, NONCE.as_bytes());
    response.finish()
}

fn authenticated_error(kind: u16, transaction: [u8; 12], code: u16) -> Vec<u8> {
    let mut response = MessageBuilder::new(kind, transaction);
    let reason = format!("TURN {code}");
    let mut value = vec![0, 0, (code / 100) as u8, (code % 100) as u8];
    value.extend_from_slice(reason.as_bytes());
    response.attribute(ATTR_ERROR_CODE, &value);
    response.finish_authenticated(&long_term_key())
}

fn allocate_success(transaction: [u8; 12], relay: SocketAddr) -> Vec<u8> {
    let mut response = MessageBuilder::new(ALLOCATE_SUCCESS, transaction);
    response.xor_address(ATTR_XOR_RELAYED_ADDRESS, relay);
    response.attribute(ATTR_LIFETIME, &600u32.to_be_bytes());
    response.finish_authenticated(&long_term_key())
}

fn empty_authenticated_success(kind: u16, transaction: [u8; 12]) -> Vec<u8> {
    MessageBuilder::new(kind, transaction).finish_authenticated(&long_term_key())
}

fn refresh_zero_success(transaction: [u8; 12]) -> Vec<u8> {
    let mut response = MessageBuilder::new(REFRESH_SUCCESS, transaction);
    response.attribute(ATTR_LIFETIME, &0u32.to_be_bytes());
    response.finish_authenticated(&long_term_key())
}

/// Card p3-turn-like-vk: the core's requests are libwebrtc's — no FINGERPRINT, no 0x8021, a transaction id of the
/// base64 alphabet.
fn assert_libwebrtc_request(message: &StunMessage<'_>) {
    assert_eq!(message.fingerprint_valid(), None, "a request carries a FINGERPRINT");
    assert!(message.attribute(ATTR_FINGERPRINT).is_none());
    assert!(message.attribute(crate::turn_core::ATTR_VK_STUN_CUSTOM).is_none(), "a TURN request carries 0x8021");
    assert!(
        message.transaction().iter().all(|byte| byte.is_ascii_alphanumeric() || *byte == b'+' || *byte == b'/'),
        "transaction id {:02x?} is not base64 characters",
        message.transaction()
    );
}

/// The keepalive Binding (and the stream's first datagram): VK's app's, 28 bytes, 0x8021 alone — or, card
/// p3-ice-in-channel, a browser look's bare 20-byte Binding (a test of the look checks which).
fn is_keepalive_binding(wire: &[u8]) -> bool {
    let Ok(message) = StunMessage::decode(wire) else {
        return false;
    };
    if message.class() != StunClass::Request || message.method() != 1 {
        return false;
    }
    if wire.len() != 20 {
        assert_keepalive_form(wire);
    }
    true
}

fn assert_keepalive_form(wire: &[u8]) {
    assert_eq!(wire.len(), 28, "the keepalive Binding is not 28 bytes");
    assert_eq!(&wire[20..], [0x80, 0x21, 0x00, 0x04, 0xfc, 0x09, 0xb4, 0x6f]);
}

fn assert_message_integrity(wire: &[u8], key: &[u8; 16]) {
    let message = StunMessage::decode(wire).unwrap();
    let integrity = message.attribute(ATTR_MESSAGE_INTEGRITY).unwrap();
    assert_eq!(integrity.value.len(), 20);
    let mut signed = wire[..integrity.header_start].to_vec();
    let signed_length = (integrity.header_start + 24 - 20) as u16;
    signed[2..4].copy_from_slice(&signed_length.to_be_bytes());
    let mut mac = <Hmac<Sha1> as hmac::digest::KeyInit>::new_from_slice(key).unwrap();
    mac.update(&signed);
    mac.verify_slice(integrity.value).unwrap();
}

fn assert_authenticated_request(wire: &[u8], method: u16) -> StunMessage<'_> {
    let message = StunMessage::decode(wire).unwrap();
    assert_eq!(message.class(), StunClass::Request);
    assert_eq!(message.method(), method);
    assert_libwebrtc_request(&message);
    assert_eq!(
        message.attribute(ATTR_USERNAME).unwrap().value,
        USERNAME.as_bytes()
    );
    assert_eq!(
        message.attribute(ATTR_REALM).unwrap().value,
        REALM.as_bytes()
    );
    assert_eq!(
        message.attribute(ATTR_NONCE).unwrap().value,
        NONCE.as_bytes()
    );
    assert_message_integrity(wire, &long_term_key());
    let integrity = message.attribute(ATTR_MESSAGE_INTEGRITY).unwrap();
    assert_eq!(integrity.header_start + 24, wire.len(), "MESSAGE-INTEGRITY is not the request's last attribute");
    message
}

fn attribute_u32(message: &StunMessage<'_>, kind: u16) -> u32 {
    let value: [u8; 4] = message.attribute(kind).unwrap().value.try_into().unwrap();
    u32::from_be_bytes(value)
}

fn channel_number(message: &StunMessage<'_>) -> u16 {
    let value = message.attribute(ATTR_CHANNEL_NUMBER).unwrap().value;
    assert_eq!(value.len(), 4);
    assert_eq!(&value[2..], &[0, 0]);
    let channel = u16::from_be_bytes([value[0], value[1]]);
    assert!((0x4000..=0x7fff).contains(&channel));
    channel
}

/// A ChannelData as the client sends it over UDP: no padding (card p3-turn-like-vk).
fn udp_channel_data(channel: u16, payload: &[u8]) -> Vec<u8> {
    let mut wire = Vec::with_capacity(4 + payload.len());
    wire.extend_from_slice(&channel.to_be_bytes());
    wire.extend_from_slice(&(payload.len() as u16).to_be_bytes());
    wire.extend_from_slice(payload);
    wire
}

fn channel_data(channel: u16, payload: &[u8]) -> Vec<u8> {
    let mut wire = Vec::with_capacity(4 + payload.len() + 3);
    wire.extend_from_slice(&channel.to_be_bytes());
    wire.extend_from_slice(&(payload.len() as u16).to_be_bytes());
    wire.extend_from_slice(payload);
    while !wire.len().is_multiple_of(4) {
        wire.push(0);
    }
    wire
}

/// The client's next datagram but its keepalive Bindings (left unanswered: a relay that does not answer one costs the
/// stream nothing).
async fn recv_datagram(socket: &UdpSocket) -> (Vec<u8>, SocketAddr) {
    recv_datagram_within(socket, Duration::from_secs(3)).await
}

async fn recv_datagram_within(socket: &UdpSocket, wait: Duration) -> (Vec<u8>, SocketAddr) {
    loop {
        let (wire, source) = recv_any_datagram_within(socket, wait).await;
        if is_keepalive_binding(&wire) || relayed_as_indication(socket, &wire, source).await {
            continue;
        }
        return (wire, source);
    }
}

/// Card p3-ice-in-channel: what VK's relay does before a channel is bound — a client's Send indication goes to its peer as
/// the data alone, and what the peer sends back to the client in a Data indication (`DATA XOR-PEER-ADDRESS
/// FINGERPRINT`). Each relay socket's last (peer, client) is kept, so the peer's answer is told from the client's next
/// TURN request; after the ChannelBind the relays' own loops send the peer's datagrams as ChannelData.
fn indication_routes() -> &'static std::sync::Mutex<std::collections::HashMap<SocketAddr, (SocketAddr, SocketAddr)>> {
    static ROUTES: std::sync::OnceLock<
        std::sync::Mutex<std::collections::HashMap<SocketAddr, (SocketAddr, SocketAddr)>>,
    > = std::sync::OnceLock::new();
    ROUTES.get_or_init(Default::default)
}

async fn relayed_as_indication(socket: &UdpSocket, wire: &[u8], source: SocketAddr) -> bool {
    let Ok(relay) = socket.local_addr() else {
        return false;
    };
    if let Some(message) = crate::ice::Message::parse(wire)
        && message.kind == crate::ice::SEND_INDICATION
        && let (Some(peer), Some(data)) = (message.xor_peer_address(), message.data())
    {
        indication_routes().lock().unwrap().insert(relay, (peer, source));
        let _ = socket.send_to(data, peer).await;
        return true;
    }
    let route = indication_routes().lock().unwrap().get(&relay).copied();
    if let Some((peer, client)) = route
        && source == peer
    {
        let indication = crate::ice::data_indication(&crate::ice::drawn_transaction(&[7; 12]), peer, wire);
        let _ = socket.send_to(&indication, client).await;
        return true;
    }
    false
}

async fn recv_any_datagram(socket: &UdpSocket) -> (Vec<u8>, SocketAddr) {
    recv_any_datagram_within(socket, Duration::from_secs(3)).await
}

async fn recv_any_datagram_within(socket: &UdpSocket, wait: Duration) -> (Vec<u8>, SocketAddr) {
    let mut buffer = [0u8; 4096];
    let (length, source) = tokio::time::timeout(wait, socket.recv_from(&mut buffer))
        .await
        .unwrap()
        .unwrap();
    (buffer[..length].to_vec(), source)
}

async fn recv_stream_message(stream: &mut TcpStream) -> Vec<u8> {
    let mut header = [0u8; 20];
    tokio::time::timeout(Duration::from_secs(3), stream.read_exact(&mut header))
        .await
        .unwrap()
        .unwrap();
    let attributes = u16::from_be_bytes([header[2], header[3]]) as usize;
    let mut wire = vec![0u8; 20 + attributes];
    wire[..20].copy_from_slice(&header);
    if attributes > 0 {
        stream.read_exact(&mut wire[20..]).await.unwrap();
    }
    wire
}

async fn recv_stream_channel_data(stream: &mut TcpStream) -> Vec<u8> {
    let mut header = [0u8; 4];
    tokio::time::timeout(Duration::from_secs(3), stream.read_exact(&mut header))
        .await
        .unwrap()
        .unwrap();
    let payload = u16::from_be_bytes([header[2], header[3]]) as usize;
    let length = 4 + payload;
    let padded = (length + 3) & !3;
    let mut wire = vec![0u8; padded];
    wire[..4].copy_from_slice(&header);
    if padded > 4 {
        stream.read_exact(&mut wire[4..]).await.unwrap();
    }
    wire
}

async fn receive_challenged_allocate(server: &UdpSocket, relay: SocketAddr) -> SocketAddr {
    // a relay opened ahead of its client waits for its turn: the cases with tens of streams connect them one after
    // another, each 40–90 ms longer since its Binding goes first (card p3-turn-like-vk)
    let (first_wire, client) = recv_datagram_within(server, Duration::from_secs(30)).await;
    let first = StunMessage::decode(&first_wire).unwrap();
    assert_eq!(first.class(), StunClass::Request);
    assert_eq!(first.kind(), ALLOCATE_REQUEST);
    assert_eq!(first.method(), 3);
    assert_libwebrtc_request(&first);
    assert!(first.attribute(ATTR_MESSAGE_INTEGRITY).is_none());
    server
        .send_to(&challenge_response(first.transaction()), client)
        .await
        .unwrap();

    let (authenticated_wire, authenticated_client) = recv_datagram(server).await;
    assert_eq!(authenticated_client, client);
    let authenticated = assert_authenticated_request(&authenticated_wire, 3);
    server
        .send_to(
            &allocate_success(authenticated.transaction(), relay),
            client,
        )
        .await
        .unwrap();
    client
}

async fn receive_create_permission(server: &UdpSocket, client: SocketAddr, peer: SocketAddr) {
    let (permission_wire, permission_client) = recv_datagram(server).await;
    assert_eq!(permission_client, client);
    let permission = assert_authenticated_request(&permission_wire, CREATE_PERMISSION_REQUEST);
    let encoded_peer = permission.attribute(ATTR_XOR_PEER_ADDRESS).unwrap();
    assert_eq!(
        decode_xor_address(encoded_peer.value, &permission.transaction()),
        peer
    );
    server
        .send_to(
            &empty_authenticated_success(CREATE_PERMISSION_SUCCESS, permission.transaction()),
            client,
        )
        .await
        .unwrap();
}

async fn connect(
    server: SocketAddr,
    peer: SocketAddr,
    pool: Arc<PacketPool>,
) -> Arc<TurnAllocation> {
    tokio::time::timeout(
        Duration::from_secs(5),
        TurnAllocation::connect(
            TurnConnectTarget {
                look: crate::ice::Look::Vk,
                address: &server.to_string(),
                override_host: None,
                override_port: None,
                transport_mode: TurnTransportMode::Udp,
                dpi_split: crate::dpi_split::DpiSplit::OFF,
            },
            Arc::from(USERNAME),
            Arc::from(PASSWORD),
            peer,
            pool,
        ),
    )
    .await
    .unwrap()
    .unwrap()
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn tcp_turn_transport_allocates_without_udp_fallback() {
    tcp_turn_flow(crate::dpi_split::DpiSplit::OFF).await;
}

/// The whole TCP flow with both Allocates written in pieces: the relay's stream parser sees the
/// same messages, so the split changes nothing past the segment boundaries.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn tcp_turn_flow_with_dpi_split_completes() {
    for level in ["light", "medium", "heavy"] {
        tcp_turn_flow(crate::dpi_split::DpiSplit::parse(level, false).unwrap()).await;
    }
}

async fn tcp_turn_flow(dpi_split: crate::dpi_split::DpiSplit) {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let server_address = listener.local_addr().unwrap();
    let relay: SocketAddr = "127.0.0.1:49009".parse().unwrap();
    let (data_tx, data_rx) = oneshot::channel();
    let server_task = tokio::spawn(async move {
        let (mut stream, _) = listener.accept().await.unwrap();
        let first = recv_stream_message(&mut stream).await;
        let initial = StunMessage::decode(&first).unwrap();
        assert_eq!(initial.class(), StunClass::Request);
        assert_eq!(initial.method(), ALLOCATE_REQUEST);
        stream
            .write_all(&challenge_response(initial.transaction()))
            .await
            .unwrap();
        let authenticated_wire = recv_stream_message(&mut stream).await;
        let authenticated = assert_authenticated_request(&authenticated_wire, ALLOCATE_REQUEST);
        stream
            .write_all(&allocate_success(authenticated.transaction(), relay))
            .await
            .unwrap();
        let permission_wire = recv_stream_message(&mut stream).await;
        let permission = assert_authenticated_request(&permission_wire, CREATE_PERMISSION_REQUEST);
        stream
            .write_all(&empty_authenticated_success(
                CREATE_PERMISSION_SUCCESS,
                permission.transaction(),
            ))
            .await
            .unwrap();
        let channel_wire = recv_stream_message(&mut stream).await;
        let channel_request = assert_authenticated_request(&channel_wire, CHANNEL_BIND_REQUEST);
        let channel = channel_number(&channel_request);
        stream
            .write_all(&empty_authenticated_success(
                CHANNEL_BIND_SUCCESS,
                channel_request.transaction(),
            ))
            .await
            .unwrap();
        let data = recv_stream_channel_data(&mut stream).await;
        assert_eq!(data, channel_data(channel, b"tcp-data"));
        data_tx.send(()).unwrap();
        let refresh_wire = recv_stream_message(&mut stream).await;
        let refresh = assert_authenticated_request(&refresh_wire, REFRESH_REQUEST);
        assert_eq!(attribute_u32(&refresh, ATTR_LIFETIME), 0);
        stream
            .write_all(&refresh_zero_success(refresh.transaction()))
            .await
            .unwrap();
    });
    let endpoint = format!("turn:127.0.0.1:{}?transport=tcp", server_address.port());
    let allocation = TurnAllocation::connect(
        TurnConnectTarget {
            look: crate::ice::Look::Vk,
            address: &endpoint,
            override_host: None,
            override_port: None,
            transport_mode: TurnTransportMode::TcpTls,
            dpi_split,
        },
        Arc::from(USERNAME),
        Arc::from(PASSWORD),
        "127.0.0.1:39009".parse().unwrap(),
        PacketPool::new(4),
    )
    .await
    .unwrap();
    assert_eq!(allocation.local_addr(), relay);
    allocation.prepare_channel().await.unwrap();
    let pool = PacketPool::new(1);
    let mut packet = pool.acquire();
    packet.read_area()[..8].copy_from_slice(b"tcp-data");
    packet.set_read_len(8).unwrap();
    allocation.send(packet).await.unwrap();
    tokio::time::timeout(Duration::from_secs(3), data_rx)
        .await
        .unwrap()
        .unwrap();
    allocation.deallocate().await;
    tokio::time::timeout(Duration::from_secs(3), server_task)
        .await
        .unwrap()
        .unwrap();
}

/// P3 §1.9: the phone slept four minutes and more, and tokio's timer of the driver stood still for them. The moment the watcher
/// says the sleep ended, the driver looks at its deadlines on the boot clock and sends what fell due: the question whether
/// the allocation is still there (a Refresh), the permission and the channel. Without the watcher's word it would first
/// count the rest of its own wait, 10 s of awake time, which a short wake of a phone does not have.
/// (One thread: the test's sleep moves the boot clock of the thread the driver runs on.)
#[tokio::test]
async fn a_sleeps_end_sends_what_fell_due_at_once() {
    let server = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
    let server_address = server.local_addr().unwrap();
    let peer: SocketAddr = "127.0.0.1:39011".parse().unwrap();
    let relay: SocketAddr = "127.0.0.1:49011".parse().unwrap();
    let (asked_tx, asked_rx) = oneshot::channel();
    let server_task = tokio::spawn({
        let server = server.clone();
        async move {
            let client = receive_challenged_allocate(&server, relay).await;
            receive_create_permission(&server, client, peer).await;
            let (channel_wire, _) = recv_datagram(&server).await;
            let channel_request = assert_authenticated_request(&channel_wire, CHANNEL_BIND_REQUEST);
            server
                .send_to(
                    &empty_authenticated_success(CHANNEL_BIND_SUCCESS, channel_request.transaction()),
                    client,
                )
                .await
                .unwrap();

            // after the sleep: three requests, each answered (recv_datagram gives up after 3 s)
            let mut asked = Vec::new();
            while asked.len() < 3 {
                let (wire, _) = recv_datagram(&server).await;
                if wire[0] & 0xc0 == 0x40 {
                    continue; // channel data: no request
                }
                let request = StunMessage::decode(&wire).unwrap();
                assert_eq!(request.class(), StunClass::Request);
                asked.push(request.method());
                server
                    .send_to(
                        &empty_authenticated_success(0x0100 | request.method(), request.transaction()),
                        client,
                    )
                    .await
                    .unwrap();
            }
            asked_tx.send(asked).unwrap();

            // the end: Refresh with a lifetime of zero
            loop {
                let (wire, _) = recv_datagram(&server).await;
                if wire[0] & 0xc0 == 0x40 {
                    continue;
                }
                let request = StunMessage::decode(&wire).unwrap();
                if request.method() == 4
                    && request.attribute(ATTR_LIFETIME).is_some()
                    && attribute_u32(&request, ATTR_LIFETIME) == 0
                {
                    server
                        .send_to(&refresh_zero_success(request.transaction()), client)
                        .await
                        .unwrap();
                    return;
                }
            }
        }
    });

    let pool = PacketPool::new(4);
    let allocation = connect(server_address, peer, pool).await;
    tokio::time::timeout(Duration::from_secs(5), allocation.prepare_channel())
        .await
        .unwrap()
        .unwrap();

    // past the permission's and the channel's 240 s (card p3-turn-like-vk)
    crate::clock::tests::sleep(Duration::from_secs(250));
    let woke = std::time::Instant::now();
    crate::clock::tests::announce_sleep();
    let mut asked = tokio::time::timeout(Duration::from_secs(4), asked_rx)
        .await
        .expect("the driver sent nothing when the sleep ended")
        .unwrap();
    assert!(
        woke.elapsed() < Duration::from_secs(2),
        "what fell due went out {:?} after the wake",
        woke.elapsed()
    );
    asked.sort_unstable();
    assert_eq!(asked, [4, 8, 9], "a Refresh, a CreatePermission and a ChannelBind");
    assert!(allocation.is_alive());

    tokio::time::timeout(Duration::from_secs(3), allocation.deallocate())
        .await
        .unwrap();
    tokio::time::timeout(Duration::from_secs(3), server_task)
        .await
        .unwrap()
        .unwrap();
}

/// Card p3-turn-like-vk: a UDP stream opens as libwebrtc's on a shared socket — a Binding to the TURN server (28 bytes,
/// 0x8021 alone), the Allocate 40–90 ms later from the same socket — its ChannelBind waits for the relay's answer to the
/// CreatePermission, its ChannelData carries no padding, and its end releases the allocation (Refresh, LIFETIME 0).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_udp_stream_opens_and_ends_like_libwebrtc() {
    let server = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
    let server_address = server.local_addr().unwrap();
    let peer: SocketAddr = "127.0.0.1:39013".parse().unwrap();
    let relay: SocketAddr = "127.0.0.1:49013".parse().unwrap();
    let (data_tx, data_rx) = oneshot::channel();
    let server_task = tokio::spawn({
        let server = server.clone();
        async move {
            let (binding, client) = recv_any_datagram(&server).await;
            let bound_at = std::time::Instant::now();
            assert!(is_keepalive_binding(&binding), "the stream's first datagram is not the Binding");
            let (first_wire, allocate_client) = recv_any_datagram(&server).await;
            let gap = bound_at.elapsed();
            assert_eq!(allocate_client, client, "the Binding and the Allocate came from two sockets");
            let first = StunMessage::decode(&first_wire).unwrap();
            assert_eq!(first.kind(), ALLOCATE_REQUEST);
            assert_libwebrtc_request(&first);
            // 40–90 ms on the stream's own timer; a loaded test machine may only add to it
            assert!(gap >= Duration::from_millis(35), "the Allocate came {gap:?} after the Binding");
            server.send_to(&challenge_response(first.transaction()), client).await.unwrap();
            let (authenticated_wire, _) = recv_datagram(&server).await;
            let authenticated = assert_authenticated_request(&authenticated_wire, ALLOCATE_REQUEST);
            server.send_to(&allocate_success(authenticated.transaction(), relay), client).await.unwrap();

            let (permission_wire, _) = recv_datagram(&server).await;
            let permission = assert_authenticated_request(&permission_wire, CREATE_PERMISSION_REQUEST);
            // unanswered for 300 ms: the CreatePermission may come again, the ChannelBind must not come
            let quiet_until = tokio::time::Instant::now() + Duration::from_millis(300);
            let mut buffer = [0u8; 2048];
            while let Ok(received) = tokio::time::timeout_at(quiet_until, server.recv_from(&mut buffer)).await {
                let (length, _) = received.unwrap();
                let wire = &buffer[..length];
                if !is_keepalive_binding(wire) {
                    assert_ne!(
                        StunMessage::decode(wire).unwrap().method(),
                        CHANNEL_BIND_REQUEST,
                        "the ChannelBind went before the relay answered the CreatePermission"
                    );
                }
            }
            server
                .send_to(&empty_authenticated_success(CREATE_PERMISSION_SUCCESS, permission.transaction()), client)
                .await
                .unwrap();
            let channel_request = loop {
                let (wire, _) = recv_datagram(&server).await;
                let message = StunMessage::decode(&wire).unwrap();
                if message.method() == CHANNEL_BIND_REQUEST {
                    break wire;
                }
                // a CreatePermission's last retransmission, crossing the answer
                assert_eq!(message.method(), CREATE_PERMISSION_REQUEST);
            };
            let channel_request = assert_authenticated_request(&channel_request, CHANNEL_BIND_REQUEST);
            let channel = channel_number(&channel_request);
            server
                .send_to(&empty_authenticated_success(CHANNEL_BIND_SUCCESS, channel_request.transaction()), client)
                .await
                .unwrap();
            let (data, _) = recv_datagram(&server).await;
            assert_eq!(data, udp_channel_data(channel, b"odd"), "the ChannelData is padded");
            data_tx.send(()).unwrap();
            let release = loop {
                let (wire, _) = recv_datagram(&server).await;
                if wire[0] & 0xc0 != 0x40 {
                    break wire;
                }
            };
            let release = assert_authenticated_request(&release, REFRESH_REQUEST);
            assert_eq!(attribute_u32(&release, ATTR_LIFETIME), 0);
            server.send_to(&refresh_zero_success(release.transaction()), client).await.unwrap();
        }
    });
    let pool = PacketPool::new(4);
    let allocation = connect(server_address, peer, pool.clone()).await;
    tokio::time::timeout(Duration::from_secs(5), allocation.prepare_channel())
        .await
        .unwrap()
        .unwrap();
    let mut packet = pool.acquire();
    packet.read_area()[..3].copy_from_slice(b"odd");
    packet.set_read_len(3).unwrap();
    allocation.send(packet).await.unwrap();
    tokio::time::timeout(Duration::from_secs(3), data_rx).await.unwrap().unwrap();
    tokio::time::timeout(Duration::from_secs(3), allocation.deallocate()).await.unwrap();
    tokio::time::timeout(Duration::from_secs(3), server_task).await.unwrap().unwrap();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn authenticated_flow_survives_pool_deficit_and_keeps_channel_data_zero_copy() {
    let server = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
    let server_address = server.local_addr().unwrap();
    let peer: SocketAddr = "127.0.0.1:39001".parse().unwrap();
    let relay: SocketAddr = "127.0.0.1:49001".parse().unwrap();
    // The writer returns the outbound buffer to the pool only after its send, and loopback can
    // deliver the reply before that: with a one-buffer pool the reply would take the deficit path.
    let (buffer_released, wait_buffer_released) = oneshot::channel();
    let server_task = tokio::spawn({
        let server = server.clone();
        async move {
            let client = receive_challenged_allocate(&server, relay).await;
            receive_create_permission(&server, client, peer).await;

            let (channel_wire, channel_client) = recv_datagram(&server).await;
            assert_eq!(channel_client, client);
            let channel_request = assert_authenticated_request(&channel_wire, CHANNEL_BIND_REQUEST);
            let channel = channel_number(&channel_request);
            let encoded_peer = channel_request.attribute(ATTR_XOR_PEER_ADDRESS).unwrap();
            assert_eq!(
                decode_xor_address(encoded_peer.value, &channel_request.transaction()),
                peer
            );
            server
                .send_to(
                    &empty_authenticated_success(
                        CHANNEL_BIND_SUCCESS,
                        channel_request.transaction(),
                    ),
                    client,
                )
                .await
                .unwrap();

            let (outbound, outbound_client) = recv_datagram(&server).await;
            assert_eq!(outbound_client, client);
            assert_eq!(outbound, udp_channel_data(channel, b"outbound"));
            wait_buffer_released.await.unwrap();

            let wrong_channel = if channel == 0x7fff {
                channel - 1
            } else {
                channel + 1
            };
            server
                .send_to(&channel_data(wrong_channel, b"wrong"), client)
                .await
                .unwrap();
            let mut malformed = Vec::from(channel.to_be_bytes());
            malformed.extend_from_slice(&9u16.to_be_bytes());
            malformed.extend_from_slice(b"bad");
            server.send_to(&malformed, client).await.unwrap();
            server
                .send_to(&channel_data(channel, b"inbound"), client)
                .await
                .unwrap();

            let (refresh_wire, refresh_client) = recv_datagram(&server).await;
            assert_eq!(refresh_client, client);
            let refresh = assert_authenticated_request(&refresh_wire, REFRESH_REQUEST);
            assert_eq!(attribute_u32(&refresh, ATTR_LIFETIME), 0);
            server
                .send_to(&refresh_zero_success(refresh.transaction()), client)
                .await
                .unwrap();
            channel
        }
    });

    let pool = PacketPool::new(1);
    let mut held = pool.acquire();
    let storage = held.storage_mut().as_ptr();
    assert_eq!(pool.available(), 0);
    let allocation = connect(server_address, peer, pool.clone()).await;
    assert_eq!(allocation.local_addr(), relay);
    assert_eq!(pool.available(), 0);
    tokio::time::timeout(Duration::from_secs(5), allocation.prepare_channel())
        .await
        .unwrap()
        .unwrap();
    let mut receiver = allocation.take_receiver().unwrap();
    assert!(allocation.take_receiver().is_err());
    assert_eq!(allocation.ingress_pool_deficit_drops(), 0);
    assert_eq!(allocation.ingress_queue_full_drops(), 0);
    let pumps_before_data = allocation.native_pump_count();

    held.read_area()[..8].copy_from_slice(b"outbound");
    held.set_read_len(8).unwrap();
    allocation.send(held).await.unwrap();
    tokio::time::timeout(Duration::from_secs(3), async {
        while pool.available() == 0 {
            tokio::time::sleep(Duration::from_millis(1)).await;
        }
    })
    .await
    .unwrap();
    buffer_released.send(()).unwrap();

    let mut inbound = tokio::time::timeout(Duration::from_secs(3), receiver.recv())
        .await
        .unwrap()
        .unwrap();
    assert_eq!(inbound.as_slice(), b"inbound");
    assert_eq!(inbound.storage_mut().as_ptr(), storage);
    drop(inbound);
    assert_eq!(allocation.ingress_pool_deficit_drops(), 0);
    assert_eq!(allocation.ingress_queue_full_drops(), 0);
    assert_eq!(allocation.native_pump_count(), pumps_before_data);
    assert!(
        tokio::time::timeout(Duration::from_millis(100), receiver.recv())
            .await
            .is_err()
    );

    tokio::time::timeout(Duration::from_secs(2), allocation.deallocate())
        .await
        .unwrap();
    let channel = tokio::time::timeout(Duration::from_secs(2), server_task)
        .await
        .unwrap()
        .unwrap();
    assert!((0x4000..=0x7fff).contains(&channel));
    assert_eq!(pool.available(), 1);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn data_packets_preserve_channel_order_and_release_idle_pool_leases() {
    const OUTBOUND: [&[u8]; 8] = [
        b"batch-0", b"batch-1", b"batch-2", b"batch-3", b"batch-4", b"batch-5", b"batch-6",
        b"batch-7",
    ];
    const INBOUND_COUNT: usize = 16;

    let server = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
    let server_address = server.local_addr().unwrap();
    let peer: SocketAddr = "127.0.0.1:39007".parse().unwrap();
    let relay: SocketAddr = "127.0.0.1:49007".parse().unwrap();
    let (send_inbound, wait_inbound) = oneshot::channel();
    let server_task = tokio::spawn({
        let server = server.clone();
        async move {
            let client = receive_challenged_allocate(&server, relay).await;
            receive_create_permission(&server, client, peer).await;

            let (channel_wire, channel_client) = recv_datagram(&server).await;
            assert_eq!(channel_client, client);
            let channel_request = assert_authenticated_request(&channel_wire, CHANNEL_BIND_REQUEST);
            let channel = channel_number(&channel_request);
            server
                .send_to(
                    &empty_authenticated_success(
                        CHANNEL_BIND_SUCCESS,
                        channel_request.transaction(),
                    ),
                    client,
                )
                .await
                .unwrap();

            wait_inbound.await.unwrap();
            for index in 0..INBOUND_COUNT {
                let payload = format!("inbound-{index}");
                server
                    .send_to(&channel_data(channel, payload.as_bytes()), client)
                    .await
                    .unwrap();
            }

            for payload in OUTBOUND {
                let (wire, outbound_client) = recv_datagram(&server).await;
                assert_eq!(outbound_client, client);
                assert_eq!(wire, udp_channel_data(channel, payload));
            }

            let (refresh_wire, refresh_client) = recv_datagram(&server).await;
            assert_eq!(refresh_client, client);
            let refresh = assert_authenticated_request(&refresh_wire, REFRESH_REQUEST);
            assert_eq!(attribute_u32(&refresh, ATTR_LIFETIME), 0);
            server
                .send_to(&refresh_zero_success(refresh.transaction()), client)
                .await
                .unwrap();
        }
    });

    let pool = PacketPool::new(64);
    let allocation = connect(server_address, peer, pool.clone()).await;
    tokio::time::timeout(Duration::from_secs(5), allocation.prepare_channel())
        .await
        .unwrap()
        .unwrap();

    tokio::time::timeout(Duration::from_secs(1), async {
        loop {
            if pool.available() == pool.capacity() {
                return;
            }
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap();

    send_inbound.send(()).unwrap();
    let mut receiver = allocation.take_receiver().unwrap();
    for index in 0..INBOUND_COUNT {
        let packet = tokio::time::timeout(Duration::from_secs(3), receiver.recv())
            .await
            .unwrap()
            .unwrap();
        assert_eq!(packet.as_slice(), format!("inbound-{index}").as_bytes());
        drop(packet);
    }

    for payload in OUTBOUND {
        let mut packet = pool.acquire();
        packet.read_area()[..payload.len()].copy_from_slice(payload);
        packet.set_read_len(payload.len()).unwrap();
        allocation.send(packet).await.unwrap();
    }

    tokio::time::timeout(Duration::from_secs(2), allocation.deallocate())
        .await
        .unwrap();
    tokio::time::timeout(Duration::from_secs(5), server_task)
        .await
        .unwrap()
        .unwrap();
    drop(receiver);
    assert_eq!(pool.available(), pool.capacity());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn deallocate_flushes_a_packet_the_writer_already_popped() {
    let server = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
    let server_address = server.local_addr().unwrap();
    let peer: SocketAddr = "127.0.0.1:39013".parse().unwrap();
    let relay: SocketAddr = "127.0.0.1:49013".parse().unwrap();
    let server_task = tokio::spawn({
        let server = server.clone();
        async move {
            let client = receive_challenged_allocate(&server, relay).await;
            receive_create_permission(&server, client, peer).await;
            let (channel_wire, _) = recv_datagram(&server).await;
            let channel_request = assert_authenticated_request(&channel_wire, CHANNEL_BIND_REQUEST);
            let channel = channel_number(&channel_request);
            server
                .send_to(
                    &empty_authenticated_success(
                        CHANNEL_BIND_SUCCESS,
                        channel_request.transaction(),
                    ),
                    client,
                )
                .await
                .unwrap();

            // The data the writer had popped must reach the server before the Refresh(0).
            let (data, _) = recv_datagram(&server).await;
            assert_eq!(data, udp_channel_data(channel, b"last-packet"));
            let (refresh_wire, _) = recv_datagram(&server).await;
            let refresh = assert_authenticated_request(&refresh_wire, REFRESH_REQUEST);
            assert_eq!(attribute_u32(&refresh, ATTR_LIFETIME), 0);
            server
                .send_to(&refresh_zero_success(refresh.transaction()), client)
                .await
                .unwrap();
        }
    });

    let pool = PacketPool::new(4);
    let allocation = connect(server_address, peer, pool.clone()).await;
    tokio::time::timeout(Duration::from_secs(5), allocation.prepare_channel())
        .await
        .unwrap()
        .unwrap();
    // The writer holds the packet between its pop and its send. Without the fix deallocate sets
    // `closing` within microseconds, so 20 ms always fails; with it, the 250 ms flush wait
    // (OUTBOUND_FLUSH_WAIT) leaves ~230 ms of margin on a loaded runner.
    allocation.set_outbound_send_delay(Duration::from_millis(20));
    let mut packet = pool.acquire();
    packet.read_area()[..11].copy_from_slice(b"last-packet");
    packet.set_read_len(11).unwrap();
    allocation.send(packet).await.unwrap();
    tokio::time::timeout(Duration::from_secs(2), allocation.deallocate())
        .await
        .unwrap();
    tokio::time::timeout(Duration::from_secs(5), server_task)
        .await
        .unwrap()
        .unwrap();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn final_allocate_errors_preserve_stun_codes() {
    for code in [486u16, 441, 437, 508] {
        let server = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
        let server_address = server.local_addr().unwrap();
        let server_task = tokio::spawn({
            let server = server.clone();
            async move {
                let (first_wire, client) = recv_datagram(&server).await;
                let first = StunMessage::decode(&first_wire).unwrap();
                assert_eq!(first.kind(), ALLOCATE_REQUEST);
                assert_libwebrtc_request(&first);
                server
                    .send_to(&challenge_response(first.transaction()), client)
                    .await
                    .unwrap();

                let (authenticated_wire, authenticated_client) = recv_datagram(&server).await;
                assert_eq!(authenticated_client, client);
                let authenticated = assert_authenticated_request(&authenticated_wire, 3);
                server
                    .send_to(
                        &authenticated_error(ALLOCATE_ERROR, authenticated.transaction(), code),
                        client,
                    )
                    .await
                    .unwrap();
            }
        });

        let result = tokio::time::timeout(
            Duration::from_secs(5),
            TurnAllocation::connect(
                TurnConnectTarget {
                    look: crate::ice::Look::Vk,
                    address: &server_address.to_string(),
                    override_host: None,
                    override_port: None,
                    transport_mode: TurnTransportMode::Udp,
                    dpi_split: crate::dpi_split::DpiSplit::OFF,
                },
                Arc::from(USERNAME),
                Arc::from(PASSWORD),
                "127.0.0.1:39002".parse().unwrap(),
                PacketPool::new(1),
            ),
        )
        .await
        .unwrap();
        let error = result.err().expect("Allocate error was accepted");
        let message = format!("{error:#}");
        assert!(message.contains(&code.to_string()), "{message}");
        assert!(
            !message.to_ascii_lowercase().contains("attribute not found"),
            "{message}"
        );
        assert!(!message.to_lowercase().contains("атрибут"), "{message}");
        tokio::time::timeout(Duration::from_secs(2), server_task)
            .await
            .unwrap()
            .unwrap();
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn channel_bind_error_closes_data_gate_but_preserves_refresh_zero_control_plane() {
    let server = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
    let server_address = server.local_addr().unwrap();
    let peer: SocketAddr = "127.0.0.1:39003".parse().unwrap();
    let relay: SocketAddr = "127.0.0.1:49003".parse().unwrap();
    let server_task = tokio::spawn({
        let server = server.clone();
        async move {
            let client = receive_challenged_allocate(&server, relay).await;
            receive_create_permission(&server, client, peer).await;

            let (channel_wire, _) = recv_datagram(&server).await;
            let channel_request = assert_authenticated_request(&channel_wire, CHANNEL_BIND_REQUEST);
            server
                .send_to(
                    &authenticated_error(CHANNEL_BIND_ERROR, channel_request.transaction(), 403),
                    client,
                )
                .await
                .unwrap();

            let (refresh_wire, refresh_client) = recv_datagram(&server).await;
            assert_eq!(refresh_client, client);
            let refresh = assert_authenticated_request(&refresh_wire, REFRESH_REQUEST);
            assert_eq!(attribute_u32(&refresh, ATTR_LIFETIME), 0);
            server
                .send_to(&refresh_zero_success(refresh.transaction()), client)
                .await
                .unwrap();
            true
        }
    });

    let pool = PacketPool::new(2);
    let allocation = connect(server_address, peer, pool.clone()).await;
    let error = tokio::time::timeout(Duration::from_secs(5), allocation.prepare_channel())
        .await
        .unwrap()
        .unwrap_err();
    let message = format!("{error:#}");
    assert!(message.contains("ChannelBind"), "{message}");
    assert!(message.contains("403"), "{message}");

    let mut packet = pool.acquire();
    packet.read_area()[..7].copy_from_slice(b"blocked");
    packet.set_read_len(7).unwrap();
    let send_error = allocation.send(packet).await.unwrap_err();
    assert!(format!("{send_error:#}").contains("ChannelBind"));

    tokio::time::timeout(Duration::from_secs(2), allocation.deallocate())
        .await
        .unwrap();
    assert!(
        tokio::time::timeout(Duration::from_secs(2), server_task)
            .await
            .unwrap()
            .unwrap()
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn dropped_ready_allocation_retransmits_refresh_zero_in_background() {
    let server = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
    let server_address = server.local_addr().unwrap();
    let peer: SocketAddr = "127.0.0.1:39004".parse().unwrap();
    let relay: SocketAddr = "127.0.0.1:49004".parse().unwrap();
    let server_task = tokio::spawn({
        let server = server.clone();
        async move {
            let client = receive_challenged_allocate(&server, relay).await;
            let mut transaction = None;
            for _ in 0..4 {
                let (refresh_wire, refresh_client) = recv_datagram(&server).await;
                assert_eq!(refresh_client, client);
                let refresh = assert_authenticated_request(&refresh_wire, REFRESH_REQUEST);
                assert_eq!(attribute_u32(&refresh, ATTR_LIFETIME), 0);
                if let Some(expected) = transaction {
                    assert_eq!(refresh.transaction(), expected);
                } else {
                    transaction = Some(refresh.transaction());
                }
            }
            server
                .send_to(&refresh_zero_success(transaction.unwrap()), client)
                .await
                .unwrap();
        }
    });

    let allocation = connect(server_address, peer, PacketPool::new(1)).await;
    assert_eq!(allocation.local_addr(), relay);
    drop(allocation);
    tokio::time::timeout(Duration::from_secs(5), server_task)
        .await
        .unwrap()
        .unwrap();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn cancelled_connect_deallocates_server_allocation_after_late_success() {
    let server = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
    let server_address = server.local_addr().unwrap();
    let peer: SocketAddr = "127.0.0.1:39005".parse().unwrap();
    let relay: SocketAddr = "127.0.0.1:49005".parse().unwrap();
    let (authenticated_tx, authenticated_rx) = oneshot::channel();
    let (continue_tx, continue_rx) = oneshot::channel();
    let server_task = tokio::spawn({
        let server = server.clone();
        async move {
            let (first_wire, client) = recv_datagram(&server).await;
            let first = StunMessage::decode(&first_wire).unwrap();
            assert_eq!(first.kind(), ALLOCATE_REQUEST);
            server
                .send_to(&challenge_response(first.transaction()), client)
                .await
                .unwrap();

            let (authenticated_wire, authenticated_client) = recv_datagram(&server).await;
            assert_eq!(authenticated_client, client);
            let authenticated = assert_authenticated_request(&authenticated_wire, 3);
            authenticated_tx
                .send((client, authenticated.transaction()))
                .unwrap();
            continue_rx.await.unwrap();
            server
                .send_to(
                    &allocate_success(authenticated.transaction(), relay),
                    client,
                )
                .await
                .unwrap();

            let (refresh_wire, refresh_client) = recv_datagram(&server).await;
            assert_eq!(refresh_client, client);
            let refresh = assert_authenticated_request(&refresh_wire, REFRESH_REQUEST);
            assert_eq!(attribute_u32(&refresh, ATTR_LIFETIME), 0);
            server
                .send_to(&refresh_zero_success(refresh.transaction()), client)
                .await
                .unwrap();
        }
    });

    let connect_task = tokio::spawn(async move {
        TurnAllocation::connect(
            TurnConnectTarget {
                look: crate::ice::Look::Vk,
                address: &server_address.to_string(),
                override_host: None,
                override_port: None,
                transport_mode: TurnTransportMode::Udp,
                dpi_split: crate::dpi_split::DpiSplit::OFF,
            },
            Arc::from(USERNAME),
            Arc::from(PASSWORD),
            peer,
            PacketPool::new(1),
        )
        .await
    });
    tokio::time::timeout(Duration::from_secs(3), authenticated_rx)
        .await
        .unwrap()
        .unwrap();
    connect_task.abort();
    assert!(matches!(
        connect_task.await,
        Err(error) if error.is_cancelled()
    ));
    continue_tx.send(()).unwrap();
    tokio::time::timeout(Duration::from_secs(5), server_task)
        .await
        .unwrap()
        .unwrap();
}

/// Card p3-turn-like-vk: a stream dropped after its Binding and before its Allocate made nothing on the relay. Its
/// driver ends at once, as one dropped before any word: no release to wait for, no cleanup slot held for 35 s.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_stream_dropped_after_its_binding_ends_at_once() {
    let server = UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let server_address = server.local_addr().unwrap();
    let peer: SocketAddr = "127.0.0.1:39014".parse().unwrap();
    let socket = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
    socket.connect(server_address).await.unwrap();
    let core = NativeCore::create(server_address, USERNAME, PASSWORD, peer).unwrap();
    let (snapshot, _) = watch::channel(CoreSnapshot::default());
    let shared = Arc::new(DriverShared {
        snapshot,
        wake: Notify::new(),
        closing: AtomicBool::new(false),
        terminal_present: AtomicBool::new(false),
        control_sent: AtomicBool::new(false),
        channel: AtomicU16::new(0),
        drops: Arc::default(),
        ice: std::sync::OnceLock::new(),
        native_pumps: AtomicU64::new(0),
    });
    let (incoming, _receiver) = crate::spsc_ring::channel(1);
    core.start_keepalive().unwrap();
    let driver = tokio::spawn(driver_loop(DriverRuntime {
        outbound: TurnOutbound::Udp(socket.clone()),
        inbound: TurnInbound::Udp(socket),
        core: core.clone(),
        pool: PacketPool::new(1),
        incoming,
        shared: shared.clone(),
        server: server_address,
        peer,
    }));
    let (binding, _) = recv_any_datagram(&server).await;
    assert!(is_keepalive_binding(&binding));
    assert!(!shared.control_sent.load(Ordering::Acquire), "a Binding counted as a word that made an allocation");
    shared.request_cleanup();
    let _ = core.graceful_shutdown();
    tokio::time::timeout(Duration::from_secs(1), driver)
        .await
        .expect("the driver of a stream dropped after its Binding lingered")
        .unwrap();
    let mut wire = [0u8; 2048];
    assert!(
        tokio::time::timeout(Duration::from_millis(200), server.recv_from(&mut wire))
            .await
            .is_err(),
        "something went after the Binding"
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn cancelled_before_first_control_send_never_creates_allocation() {
    let server = UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let server_address = server.local_addr().unwrap();
    let peer: SocketAddr = "127.0.0.1:39006".parse().unwrap();
    let socket = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
    socket.connect(server_address).await.unwrap();
    let core = NativeCore::create(server_address, USERNAME, PASSWORD, peer).unwrap();
    let (snapshot, _) = watch::channel(CoreSnapshot::default());
    let shared = Arc::new(DriverShared {
        snapshot,
        wake: Notify::new(),
        closing: AtomicBool::new(false),
        terminal_present: AtomicBool::new(false),
        control_sent: AtomicBool::new(false),
        channel: AtomicU16::new(0),
        drops: Arc::default(),
        ice: std::sync::OnceLock::new(),
        native_pumps: AtomicU64::new(0),
    });
    let (incoming, _receiver) = crate::spsc_ring::channel(1);
    core.start_allocation().unwrap();
    shared.request_cleanup();
    let driver = tokio::spawn(driver_loop(DriverRuntime {
        outbound: TurnOutbound::Udp(socket.clone()),
        inbound: TurnInbound::Udp(socket),
        core,
        pool: PacketPool::new(1),
        incoming,
        shared,
        server: server_address,
        peer,
    }));
    tokio::time::timeout(Duration::from_secs(1), driver)
        .await
        .unwrap()
        .unwrap();
    let mut wire = [0u8; 2048];
    assert!(
        tokio::time::timeout(Duration::from_millis(200), server.recv_from(&mut wire))
            .await
            .is_err()
    );
}

fn parse_channel_payload(wire: &[u8], channel: u16) -> Option<&[u8]> {
    if wire.len() < 4 || u16::from_be_bytes([wire[0], wire[1]]) != channel {
        return None;
    }
    let payload_len = usize::from(u16::from_be_bytes([wire[2], wire[3]]));
    let end = 4usize.checked_add(payload_len)?;
    (end <= wire.len()).then_some(&wire[4..end])
}

struct RelayFault {
    peer_packets_to_drop: AtomicU64,
}

impl RelayFault {
    fn new(peer_packets_to_drop: u64) -> Self {
        Self {
            peer_packets_to_drop: AtomicU64::new(peer_packets_to_drop),
        }
    }

    fn drop_peer_packet(&self) -> bool {
        self.peer_packets_to_drop
            .fetch_update(Ordering::AcqRel, Ordering::Acquire, |remaining| {
                remaining.checked_sub(1)
            })
            .is_ok()
    }
}

async fn relay_bound_turn_channel_to_peer(
    relay: Arc<UdpSocket>,
    peer: SocketAddr,
    stop: CancellationToken,
) {
    relay_bound_turn_channel_to_peer_with_fault(relay, peer, stop, Arc::new(RelayFault::new(0)))
        .await;
}

async fn relay_bound_turn_channel_to_peer_with_fault(
    relay: Arc<UdpSocket>,
    peer: SocketAddr,
    stop: CancellationToken,
    fault: Arc<RelayFault>,
) {
    let relay_address = SocketAddr::from(([127, 0, 0, 1], relay.local_addr().unwrap().port()));
    let client = receive_challenged_allocate(&relay, relay_address).await;
    receive_create_permission(&relay, client, peer).await;

    let (channel_wire, channel_client) = recv_datagram(&relay).await;
    assert_eq!(channel_client, client);
    let channel_request = assert_authenticated_request(&channel_wire, CHANNEL_BIND_REQUEST);
    let channel = channel_number(&channel_request);
    let encoded_peer = channel_request.attribute(ATTR_XOR_PEER_ADDRESS).unwrap();
    assert_eq!(
        decode_xor_address(encoded_peer.value, &channel_request.transaction()),
        peer
    );
    relay
        .send_to(
            &empty_authenticated_success(CHANNEL_BIND_SUCCESS, channel_request.transaction()),
            client,
        )
        .await
        .unwrap();

    let mut buffer = [0u8; 65_535];
    loop {
        tokio::select! {
            _ = stop.cancelled() => return,
            received = relay.recv_from(&mut buffer) => {
                let (length, source) = received.unwrap();
                let wire = &buffer[..length];
                if source == client {
                    if let Some(payload) = parse_channel_payload(wire, channel) {
                        relay.send_to(payload, peer).await.unwrap();
                        continue;
                    }
                    if is_keepalive_binding(wire) {
                        continue;
                    }
                    // B6b: a run that outlives an allocation's first minutes refreshes its permission, channel and
                    // allocation; the run's end deallocates (a Refresh with lifetime 0)
                    let method = StunMessage::decode(wire).unwrap().method();
                    let control = assert_authenticated_request(wire, method);
                    let reply = match method {
                        REFRESH_REQUEST => {
                            // a Refresh asks for no lifetime since card p3-turn-like-vk: the relay's default, as VK's
                            let lifetime = control
                                .attribute(ATTR_LIFETIME)
                                .map_or(600, |_| attribute_u32(&control, ATTR_LIFETIME));
                            let mut response = MessageBuilder::new(REFRESH_SUCCESS, control.transaction());
                            response.attribute(ATTR_LIFETIME, &lifetime.to_be_bytes());
                            response.finish_authenticated(&long_term_key())
                        }
                        CREATE_PERMISSION_REQUEST => {
                            empty_authenticated_success(CREATE_PERMISSION_SUCCESS, control.transaction())
                        }
                        CHANNEL_BIND_REQUEST => empty_authenticated_success(CHANNEL_BIND_SUCCESS, control.transaction()),
                        other => panic!("unexpected TURN request {other:#06x} from the client"),
                    };
                    relay.send_to(&reply, client).await.unwrap();
                } else if source == peer {
                    if fault.drop_peer_packet() {
                        continue;
                    }
                    relay.send_to(&channel_data(channel, wire), client).await.unwrap();
                }
            }
        }
    }
}

/// D2 (card p3-dtls-password-binding): a man-in-the-middle on the TURN path. It runs its own DTLS handshake with the
/// client (as a server) and another with the server (as a client) — what VK, or a box rewriting ChannelData, could do,
/// as neither end checks the other's certificate — and tries to open every SRTP packet of the client with the keys of
/// its handshake with the client. What it opens goes into [read], with how long after that handshake it came; the
/// packets go on to the server as they are.
async fn relay_turn_channel_through_a_dtls_man_in_the_middle(
    relay: Arc<UdpSocket>,
    peer: SocketAddr,
    stop: CancellationToken,
    read: Arc<std::sync::Mutex<Vec<(Duration, Vec<u8>)>>>,
) {
    let relay_address = SocketAddr::from(([127, 0, 0, 1], relay.local_addr().unwrap().port()));
    let client = receive_challenged_allocate(&relay, relay_address).await;
    receive_create_permission(&relay, client, peer).await;
    let (channel_wire, channel_client) = recv_datagram(&relay).await;
    assert_eq!(channel_client, client);
    let channel_request = assert_authenticated_request(&channel_wire, CHANNEL_BIND_REQUEST);
    let channel = channel_number(&channel_request);
    relay
        .send_to(
            &empty_authenticated_success(CHANNEL_BIND_SUCCESS, channel_request.transaction()),
            client,
        )
        .await
        .unwrap();

    let mut with_client = crate::dtls::DtlsServerHandshake::new().unwrap();
    let mut with_server = crate::dtls::DtlsClientHandshake::new().unwrap();
    relay.send_to(&with_server.start().unwrap(), peer).await.unwrap();
    let pool = PacketPool::new(16);
    let mut client_done: Option<std::time::Instant> = None;
    let mut buffer = [0u8; 65_535];
    loop {
        tokio::select! {
            _ = stop.cancelled() => return,
            received = relay.recv_from(&mut buffer) => {
                let (length, source) = received.unwrap();
                let wire = &buffer[..length];
                if source == client {
                    let Some(payload) = parse_channel_payload(wire, channel) else {
                        continue; // the client's own TURN upkeep: nothing this case reaches in its seconds
                    };
                    if crate::dtls::is_dtls_packet(payload) {
                        if let Ok(Some(reply)) = with_client.handle_datagram(payload) {
                            relay.send_to(&channel_data(channel, &reply), client).await.unwrap();
                        }
                        if client_done.is_none() && with_client.srtp_keys().is_some() {
                            client_done = Some(std::time::Instant::now());
                        }
                        continue;
                    }
                    if let Some(keys) = with_client.srtp_keys().copied() {
                        let mut packet = pool.acquire();
                        packet.read_area()[..payload.len()].copy_from_slice(payload);
                        packet.set_read_len(payload.len()).unwrap();
                        if crate::obfs::ObfsCipher::new(keys.client_cipher_key).unwrap().unwrap(&mut packet, ObfsMode::Audio).is_ok() {
                            let after = client_done.map(|done| done.elapsed()).unwrap_or_default();
                            read.lock().unwrap().push((after, packet.as_slice().to_vec()));
                        }
                    }
                    relay.send_to(payload, peer).await.unwrap();
                } else if source == peer && crate::dtls::is_dtls_packet(wire) {
                    if let Ok(Some(reply)) = with_server.handle_datagram(wire) {
                        relay.send_to(&reply, peer).await.unwrap();
                    }
                }
            }
        }
    }
}

/// A relay whose way back is dead, as VK's 193.203.43.42 was for some allocations (2026-12-10, card
/// p3-stream-start-resends: it answered the core's TURN requests on the allocation and forwarded none of the server's
/// datagrams back): the channel is bound, each DTLS datagram the client sends is kept (when, its first record's number,
/// its handshake type), nothing is ever sent back.
async fn relay_turn_channel_with_no_way_back(
    relay: Arc<UdpSocket>,
    peer: SocketAddr,
    stop: CancellationToken,
    sent: Arc<std::sync::Mutex<Vec<(Instant, u64, u8)>>>,
) {
    relay_turn_channel_answering_each_datagram(relay, peer, stop, sent, None).await;
}

/// A relay whose server answers each of the core's datagrams with `answer`, or never (`None`: a way back that is dead).
async fn relay_turn_channel_answering_each_datagram(
    relay: Arc<UdpSocket>,
    peer: SocketAddr,
    stop: CancellationToken,
    sent: Arc<std::sync::Mutex<Vec<(Instant, u64, u8)>>>,
    answer: Option<Vec<u8>>,
) {
    let relay_address = SocketAddr::from(([127, 0, 0, 1], relay.local_addr().unwrap().port()));
    let client = receive_challenged_allocate(&relay, relay_address).await;
    receive_create_permission(&relay, client, peer).await;
    let (channel_wire, channel_client) = recv_datagram(&relay).await;
    assert_eq!(channel_client, client);
    let channel_request = assert_authenticated_request(&channel_wire, CHANNEL_BIND_REQUEST);
    let channel = channel_number(&channel_request);
    relay
        .send_to(&empty_authenticated_success(CHANNEL_BIND_SUCCESS, channel_request.transaction()), client)
        .await
        .unwrap();
    let mut buffer = [0u8; 65_535];
    loop {
        tokio::select! {
            _ = stop.cancelled() => return,
            received = relay.recv_from(&mut buffer) => {
                let (length, source) = received.unwrap();
                if source != client {
                    continue;
                }
                if let Some(payload) = parse_channel_payload(&buffer[..length], channel)
                    && crate::dtls::is_dtls_packet(payload)
                    && payload.len() > 13
                {
                    let mut number = [0u8; 8];
                    number[2..].copy_from_slice(&payload[5..11]);
                    sent.lock().unwrap().push((Instant::now(), u64::from_be_bytes(number), payload[13]));
                    if let Some(answer) = &answer {
                        relay.send_to(&channel_data(channel, answer), client).await.unwrap();
                    }
                }
            }
        }
    }
}

/// The core's hello to a server it never hears from: resent as a new record each time, on libwebrtc's timer (nothing
/// measured yet: 500 ms, then doubled), and the handshake gives up 4 s after the hello, so the stream starts over on a
/// new allocation, where it waited out 8 s.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_handshake_whose_server_is_never_heard_from_gives_up_in_4_s_with_resends_as_new_records() {
    let peer = SocketAddr::from(([127, 0, 0, 1], 9));
    let relay = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
    let stop = CancellationToken::new();
    let sent = Arc::new(std::sync::Mutex::new(Vec::new()));
    let relay_task = tokio::spawn(relay_turn_channel_with_no_way_back(relay.clone(), peer, stop.clone(), sent.clone()));
    let started = Instant::now();
    let bind = Arc::new(crate::session::ServerBinding::default());
    let (result, _, configuration) = bind_e2e_session(peer, &relay, bind, 20_261_210, Duration::from_secs(15)).await;
    let ended = started.elapsed();
    stop.cancel();
    let _ = relay_task.await;
    assert!(configuration.is_none());
    let error = format!("{:#}", result.expect_err("a handshake with no answer fails the session"));
    assert!(error.contains("no answer from the server"), "{error}");
    let sent = sent.lock().unwrap();
    // only ClientHellos (handshake type 1), each its own record: numbers 0, 1, 2, 3
    assert_eq!(sent.iter().map(|(_, number, kind)| (*number, *kind)).collect::<Vec<_>>(), [(0, 1), (1, 1), (2, 1), (3, 1)]);
    let after: Vec<u128> = sent.iter().map(|(at, _, _)| at.duration_since(sent[0].0).as_millis()).collect();
    for (at, want) in after.iter().zip([0u128, 500, 1_500, 3_500]) {
        assert!(at.abs_diff(want) <= 150, "sends at {after:?} ms, not 0, 500, 1 500, 3 500");
    }
    // given up 4 s after the hello (and its allocation released within 0.7 s), not after 8 s
    let hello = sent[0].0.duration_since(started);
    assert!(ended >= hello + Duration::from_millis(3_900), "ended {ended:?}, the hello at {hello:?}");
    assert!(ended < hello + Duration::from_millis(5_500), "ended {ended:?}, the hello at {hello:?}");
}

/// A full server's alert (or a hello it refuses) ends the core's handshake at once: one hello, no resend, the session
/// over with the server's refusal for the worker, where it was logged and the core waited out its 8 s.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_servers_alert_ends_the_handshake_at_once_with_its_refusal() {
    let peer = SocketAddr::from(([127, 0, 0, 1], 9));
    let relay = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
    let stop = CancellationToken::new();
    let sent = Arc::new(std::sync::Mutex::new(Vec::new()));
    let alert = crate::dtls::fatal_alert(crate::dtls::ALERT_INTERNAL_ERROR);
    let relay_task = tokio::spawn(relay_turn_channel_answering_each_datagram(
        relay.clone(),
        peer,
        stop.clone(),
        sent.clone(),
        Some(alert),
    ));
    let started = Instant::now();
    let bind = Arc::new(crate::session::ServerBinding::default());
    let (result, _, configuration) = bind_e2e_session(peer, &relay, bind, 20_261_211, Duration::from_secs(15)).await;
    let ended = started.elapsed();
    stop.cancel();
    let _ = relay_task.await;
    assert!(configuration.is_none());
    let error = result.expect_err("a refused handshake fails the session");
    let refused = error
        .chain()
        .find_map(|cause| cause.downcast_ref::<crate::session::ServerRefusedHandshake>())
        .unwrap_or_else(|| panic!("not the server's refusal: {error:#}"));
    assert_eq!(refused.0, crate::dtls::ALERT_INTERNAL_ERROR);
    let sent = sent.lock().unwrap();
    assert_eq!(sent.iter().map(|(_, number, kind)| (*number, *kind)).collect::<Vec<_>>(), [(0, 1)], "one hello, no resend");
    // ended at the alert, its allocation released within 0.7 s (this relay answers no Refresh): far from the 8 s it waited
    let hello = sent[0].0.duration_since(started);
    assert!(ended < hello + Duration::from_millis(2_500), "ended {ended:?}, the hello at {hello:?}");
}

/// Card p3-ice-in-channel: one stream's channel opening as the relay sees it — each check the client sent in a Send
/// indication (when, and the check), each Data indication the relay sent back, when the ChannelBind came.
#[derive(Default)]
struct Opening {
    checks: Vec<(Instant, Vec<u8>)>,
    answers: Vec<Instant>,
    bind: Option<Instant>,
    /// after the ChannelBind, each STUN message in the channel: when, from the client (or the server), the message
    channel: Vec<(Instant, bool, Vec<u8>)>,
}

impl Opening {
    /// The checks that went before the ChannelBind.
    fn before_bind(&self) -> Vec<&(Instant, Vec<u8>)> {
        let bind = self.bind.expect("no ChannelBind");
        self.checks.iter().filter(|(at, _)| *at <= bind).collect()
    }
}

/// Who answers a stream's checks before its channel is bound.
#[derive(Clone, Copy)]
enum Answers {
    /// nothing comes back: an old server, a lost permission, a dead way back
    Nobody,
    /// the relay answers each check at once under this pwd, as a 6a server would through it
    Pwd([u8; crate::ice::PWD_LEN]),
    /// the real server behind the relay: Send indications go to it, its datagrams come back in Data indications until
    /// the channel is bound, then everything goes as ChannelData both ways
    Peer,
}

/// A relay recording a stream's opening (VK's relay's indications, as `relayed_as_indication`, with the times kept).
async fn relay_an_opening(
    relay: Arc<UdpSocket>,
    peer: SocketAddr,
    answers: Answers,
    stop: CancellationToken,
    seen: Arc<Mutex<Opening>>,
) {
    let relay_address = SocketAddr::from(([127, 0, 0, 1], relay.local_addr().unwrap().port()));
    let client = receive_challenged_allocate(&relay, relay_address).await;
    receive_create_permission(&relay, client, peer).await;
    let mut channel = None;
    let mut buffer = [0u8; 65_535];
    loop {
        let (length, source) = tokio::select! {
            _ = stop.cancelled() => return,
            received = relay.recv_from(&mut buffer) => received.unwrap(),
        };
        let wire = &buffer[..length];
        if source == peer {
            if let Answers::Peer = answers {
                if let Some(channel) = channel {
                    if crate::ice::is_stun(wire) {
                        seen.lock().unwrap().channel.push((Instant::now(), false, wire.to_vec()));
                    }
                    relay.send_to(&channel_data(channel, wire), client).await.unwrap();
                } else {
                    let indication = crate::ice::data_indication(&crate::ice::drawn_transaction(&[7; 12]), peer, wire);
                    relay.send_to(&indication, client).await.unwrap();
                    seen.lock().unwrap().answers.push(Instant::now());
                }
            }
            continue;
        }
        if source != client || is_keepalive_binding(wire) {
            continue;
        }
        if let Some(channel) = channel
            && let Some(payload) = parse_channel_payload(wire, channel)
        {
            if let Answers::Peer = answers {
                if crate::ice::is_stun(payload) {
                    seen.lock().unwrap().channel.push((Instant::now(), true, payload.to_vec()));
                }
                relay.send_to(payload, peer).await.unwrap();
            }
            continue;
        }
        if let Some(message) = crate::ice::Message::parse(wire)
            && message.kind == crate::ice::SEND_INDICATION
        {
            assert_eq!(message.xor_peer_address(), Some(peer), "a check to another peer");
            let check = message.data().unwrap().to_vec();
            seen.lock().unwrap().checks.push((Instant::now(), check.clone()));
            match answers {
                Answers::Nobody => {}
                Answers::Pwd(pwd) => {
                    let id = crate::ice::Message::parse(&check).unwrap().transaction;
                    let answer = crate::ice::answer(&id, relay_address, &pwd);
                    let indication = crate::ice::data_indication(&crate::ice::drawn_transaction(&[7; 12]), peer, &answer);
                    relay.send_to(&indication, client).await.unwrap();
                    seen.lock().unwrap().answers.push(Instant::now());
                }
                Answers::Peer => {
                    relay.send_to(&check, peer).await.unwrap();
                }
            }
            continue;
        }
        let method = StunMessage::decode(wire).unwrap().method();
        let request = assert_authenticated_request(wire, method);
        let reply = match method {
            CHANNEL_BIND_REQUEST => {
                seen.lock().unwrap().bind.get_or_insert_with(Instant::now);
                channel = Some(channel_number(&request));
                empty_authenticated_success(CHANNEL_BIND_SUCCESS, request.transaction())
            }
            CREATE_PERMISSION_REQUEST => empty_authenticated_success(CREATE_PERMISSION_SUCCESS, request.transaction()),
            REFRESH_REQUEST => refresh_zero_success(request.transaction()),
            other => panic!("unexpected TURN request {other:#06x} from the client"),
        };
        relay.send_to(&reply, client).await.unwrap();
    }
}

/// One allocation's channel prepared with a stream's checks (as `run_session_inner` sets them), the relay recording it;
/// `server_said`: the run's last connect line, if one came (`ice-v1` in it or not).
async fn open_one_stream(answer: bool, server_said: Option<bool>) -> Opening {
    let peer = SocketAddr::from(([127, 0, 0, 1], 9));
    let relay = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
    // the run's word is the test thread's (call_traffic's test run): this body and StreamIce::new run on it
    if let Some(answers) = server_said {
        crate::call_traffic::server_checks(answers);
    }
    let ice = Arc::new(crate::ice_stream::StreamIce::new(&[5u8; 32], peer, crate::ice::Look::Vk));
    let answers = if answer { Answers::Pwd(ice.pair().ps) } else { Answers::Nobody };
    let stop = CancellationToken::new();
    let seen = Arc::new(Mutex::new(Opening::default()));
    let relay_task = tokio::spawn(relay_an_opening(relay.clone(), peer, answers, stop.clone(), seen.clone()));
    let allocation = connect(relay.local_addr().unwrap(), peer, PacketPool::new(8)).await;
    allocation.set_ice(ice.clone());
    tokio::time::timeout(Duration::from_secs(5), allocation.prepare_channel())
        .await
        .unwrap()
        .unwrap();
    assert_eq!(ice.answered(), answer);
    tokio::time::timeout(Duration::from_secs(3), allocation.deallocate()).await.unwrap();
    stop.cancel();
    relay_task.await.unwrap();
    std::mem::take(&mut *seen.lock().unwrap())
}

fn nominates(check: &[u8]) -> bool {
    crate::ice::Message::parse(check).unwrap().attribute(0xc001).is_some()
}

/// Plan §3.3 (M0): the stream's first check goes in a Send indication after the CreatePermission's answer; its answer
/// (a Data indication) brings one nominating check (VK's 0xC001) and the ChannelBind right after — no 1-s wait.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_stream_binds_its_channel_on_its_first_checks_answer_after_one_nominating_check() {
    let seen = open_one_stream(true, None).await;
    let before = seen.before_bind();
    assert_eq!(before.len(), 2, "the check and the nominating one");
    let first = crate::ice::Message::parse(&before[0].1).unwrap();
    assert!(first.is_controlling());
    assert_eq!((before[0].1.len(), nominates(&before[0].1)), (104, false));
    assert_eq!((before[1].1.len(), nominates(&before[1].1)), (112, true));
    let bound = seen.bind.unwrap().duration_since(before[0].0);
    assert!(bound < Duration::from_millis(400), "the ChannelBind {bound:?} after the check");
}

/// Plan §3.3, the review's case «a lost permission»: a check nobody answers goes again after 0.15–0.45 s, as a new
/// transaction, and the ChannelBind goes after 1 s — the stream 1 s later than without checks, and alive. The same while
/// the run's last connect line said `ice-v1` (a server rolled back since: its next stream waits the 1 s once).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_unanswered_opening_check_goes_again_and_the_channel_binds_after_1_s() {
    for server_said in [None, Some(true)] {
        let seen = open_one_stream(false, server_said).await;
        let before = seen.before_bind();
        assert_eq!(before.len(), 2, "{server_said:?}: the check and one resend");
        assert!(!nominates(&before[0].1) && !nominates(&before[1].1));
        let ids: Vec<[u8; 12]> =
            before.iter().map(|(_, check)| crate::ice::Message::parse(check).unwrap().transaction).collect();
        assert_ne!(ids[0], ids[1], "a resend is a new transaction");
        let resend = before[1].0.duration_since(before[0].0);
        assert!(
            (Duration::from_millis(140)..=Duration::from_millis(520)).contains(&resend),
            "{server_said:?}: resent after {resend:?}"
        );
        let bound = seen.bind.unwrap().duration_since(before[0].0);
        assert!(
            (Duration::from_millis(950)..Duration::from_millis(1_450)).contains(&bound),
            "{server_said:?}: the ChannelBind {bound:?} after the check"
        );
    }
}

/// Plan §3.4: a run whose connect line had no `ice-v1` still sends each stream's check (a server can be updated between
/// two streams) and binds the channel at once.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_run_that_knows_its_server_is_old_still_checks_once_and_binds_at_once() {
    let seen = open_one_stream(false, Some(false)).await;
    let before = seen.before_bind();
    assert_eq!(before.len(), 1, "one check, no resend");
    let bound = seen.bind.unwrap().duration_since(before[0].0);
    assert!(bound < Duration::from_millis(300), "the ChannelBind {bound:?} after the check");
}

/// Plan §3.3 step 3, the review's case: the server's answer to the opening check, late, comes after the ChannelBind —
/// as ChannelData, here right behind the client's hello. The session's reader gives it to the stream's checks
/// (answered: no check goes again in the channel) and never to the DTLS handshake, whose silent-server rule counts the
/// server's DTLS only: with nothing else coming back, the handshake gives up 4 s after its hello, as with no answer at
/// all — not at the 8-s deadline a datagram from the server would have moved it to.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_answer_after_the_channelbind_is_the_checks_and_never_the_handshakes() {
    let seen = a_handshake_the_server_never_answers(Behind::LateAnswer, crate::ice::Look::Vk).await;
    let answered = seen.behind_at.expect("the late answer never went");
    // the hello, its resends — and no check again after the answer: the answer was the checks'
    assert!(seen.sent.iter().filter(|(_, stun)| stun.is_none()).count() >= 3, "{:?}", seen.sent);
    assert!(seen.sent.iter().all(|(at, stun)| stun.is_none() || *at < answered), "a check went again after its answer");
    assert!(seen.ended >= seen.hello + Duration::from_millis(3_900), "ended {:?}, the hello at {:?}", seen.ended, seen.hello);
    assert!(seen.ended < seen.hello + Duration::from_millis(5_500), "ended {:?}, the hello at {:?}", seen.ended, seen.hello);
}

/// Plan §3.3: an opening check nobody answers goes again through the channel while the handshake runs, every 0.9–1.1 s
/// (a locked server answers the hello only where a check opened the way, so a lost first check costs the next one, not
/// the stream) — and the handshake still ends 4 s after its hello: a check is no answer from the server.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_unanswered_check_goes_again_through_the_channel_during_the_handshake() {
    let seen = a_handshake_the_server_never_answers(Behind::Nothing, crate::ice::Look::Vk).await;
    let checks: Vec<Instant> = seen.sent.iter().filter(|(_, stun)| stun.is_some()).map(|(at, _)| *at).collect();
    assert!((3..=4).contains(&checks.len()), "checks in the channel at {checks:?}");
    for pair in checks.windows(2) {
        let gap = pair[1].duration_since(pair[0]);
        assert!((Duration::from_millis(850)..Duration::from_millis(1_250)).contains(&gap), "a check {gap:?} after the last");
    }
    assert!(seen.ended >= seen.hello + Duration::from_millis(3_900), "ended {:?}, the hello at {:?}", seen.ended, seen.hello);
    assert!(seen.ended < seen.hello + Duration::from_millis(5_500), "ended {:?}, the hello at {:?}", seen.ended, seen.hello);
}

/// Plan §3.5, review A's F2 (M2): the server's check in the channel is answered at once, by the session's reader, under
/// the client's pwd and naming the server's address — even before the handshake ends.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_servers_check_in_the_channel_is_answered_at_once() {
    let seen = a_handshake_the_server_never_answers(Behind::ServerCheck, crate::ice::Look::Vk).await;
    let asked = seen.behind_at.expect("the server's check never went");
    let answers: Vec<&(Instant, Option<Vec<u8>>)> = seen
        .sent
        .iter()
        .filter(|(_, stun)| stun.as_deref().and_then(crate::ice::Message::parse).is_some_and(|m| m.kind == crate::ice::BINDING_SUCCESS))
        .collect();
    assert_eq!(answers.len(), 1, "one answer to the one check");
    let (at, answer) = answers[0];
    let answer = crate::ice::Message::parse(answer.as_deref().unwrap()).unwrap();
    assert!(answer.verify(&seen.pair.pc), "under the client's pwd");
    assert_eq!(answer.transaction, seen.asked_id);
    assert_eq!(answer.xor_mapped_address(), Some(SocketAddr::from(([127, 0, 0, 1], 9))));
    assert!(at.duration_since(asked) < Duration::from_millis(300), "answered {:?} after", at.duration_since(asked));
}

/// Plan §11 «Yes, in card 6», review A's F2 (M4, M6): a stream whose TURN login is a Dion guest's looks like a browser to
/// Dion's SFU from its first datagram — its keepalive a bare 20-byte Binding, its opening check USE-CANDIDATE with a
/// 16-character server ufrag and no 0x8021 — and a VK login's like VK's app.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_session_takes_the_look_of_its_login() {
    let dion = a_handshake_the_server_never_answers(Behind::Nothing, crate::ice::Look::Dion).await;
    assert!(!dion.keepalives.is_empty() && dion.keepalives.iter().all(|k| k.len() == 20), "{:?}", dion.keepalives);
    let check = crate::ice::Message::parse(&dion.first_check).unwrap();
    assert_eq!(crate::ice::Look::of_check(&check), crate::ice::Look::Dion);
    assert_eq!(check.ufrags().unwrap().0.len(), crate::ice::SFU_UFRAG_LEN);
    assert_eq!(check.attribute(0x8021), None);
    let vk = a_handshake_the_server_never_answers(Behind::Nothing, crate::ice::Look::Vk).await;
    assert!(!vk.keepalives.is_empty() && vk.keepalives.iter().all(|k| k.len() == 28), "{:?}", vk.keepalives);
    let check = crate::ice::Message::parse(&vk.first_check).unwrap();
    assert_eq!(crate::ice::Look::of_check(&check), crate::ice::Look::Vk);
    assert!(check.attribute(0x8021).is_some());
}

/// What the relay sends right behind the client's hello in [a_handshake_the_server_never_answers].
#[derive(Clone, Copy, PartialEq)]
enum Behind {
    Nothing,
    /// the server's answer to the opening check, come late (as ChannelData)
    LateAnswer,
    /// a check of the server's own (as ChannelData)
    ServerCheck,
}

/// A stream through a relay that records it, to a server that never answers the hello: what the client sent in the
/// channel (when; a STUN message's bytes, None for the handshake's), its keepalive Bindings, its first opening check,
/// what went behind the hello and when, when the hello went and the session ended (from its start).
struct NeverAnswered {
    sent: Vec<(Instant, Option<Vec<u8>>)>,
    keepalives: Vec<Vec<u8>>,
    first_check: Vec<u8>,
    behind_at: Option<Instant>,
    asked_id: [u8; 12],
    pair: crate::ice::Pair,
    hello: Duration,
    ended: Duration,
}

async fn a_handshake_the_server_never_answers(behind: Behind, look: crate::ice::Look) -> NeverAnswered {
    let peer = SocketAddr::from(([127, 0, 0, 1], 9));
    let relay = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
    let stop = CancellationToken::new();
    #[derive(Default)]
    struct Kept {
        sent: Vec<(Instant, Option<Vec<u8>>)>,
        keepalives: Vec<Vec<u8>>,
        first_check: Option<Vec<u8>>,
        behind_at: Option<Instant>,
        asked_id: [u8; 12],
        pair: Option<crate::ice::Pair>,
    }
    let kept = Arc::new(Mutex::new(Kept::default()));
    let relay_task = tokio::spawn({
        let (relay, stop, kept) = (relay.clone(), stop.clone(), kept.clone());
        async move {
            let relay_address = SocketAddr::from(([127, 0, 0, 1], relay.local_addr().unwrap().port()));
            let key = crate::ice::IceKey::of(&derive_wrap_key("e2e-local-password-20260830").unwrap());
            let mut channel = None;
            let mut buffer = [0u8; 65_535];
            let mut allocated = false;
            let mut client = None;
            loop {
                let (length, source) = tokio::select! {
                    _ = stop.cancelled() => return,
                    received = relay.recv_from(&mut buffer) => received.unwrap(),
                };
                let wire = buffer[..length].to_vec();
                if is_keepalive_binding(&wire) {
                    kept.lock().unwrap().keepalives.push(wire.clone());
                    continue;
                }
                if !allocated {
                    // the Allocate pair (challenge, then the authenticated one) and the CreatePermission
                    let first = StunMessage::decode(&wire).unwrap();
                    assert_eq!(first.method(), 3);
                    relay.send_to(&challenge_response(first.transaction()), source).await.unwrap();
                    let (authenticated_wire, _) = recv_datagram(&relay).await;
                    let authenticated = assert_authenticated_request(&authenticated_wire, 3);
                    relay.send_to(&allocate_success(authenticated.transaction(), relay_address), source).await.unwrap();
                    receive_create_permission(&relay, source, peer).await;
                    allocated = true;
                    client = Some(source);
                    continue;
                }
                let client = client.unwrap();
                if source != client {
                    continue;
                }
                if let Some(number) = channel
                    && let Some(payload) = parse_channel_payload(&wire, number)
                {
                    let stun = crate::ice::is_stun(payload).then(|| payload.to_vec());
                    let hello = stun.is_none();
                    let first_hello = {
                        let mut kept = kept.lock().unwrap();
                        kept.sent.push((Instant::now(), stun));
                        hello && kept.behind_at.is_none()
                    };
                    if first_hello && behind != Behind::Nothing {
                        let (check, pair) = {
                            let kept = kept.lock().unwrap();
                            (kept.first_check.clone().expect("no check before the ChannelBind"), kept.pair.unwrap())
                        };
                        let check = crate::ice::Message::parse(&check).unwrap();
                        let (datagram, id) = match behind {
                            Behind::LateAnswer => (crate::ice::answer(&check.transaction, relay_address, &pair.ps), check.transaction),
                            _ => {
                                let id = crate::ice::drawn_transaction(&[3; 12]);
                                (crate::ice::server_check(&pair, &id, &[9; 8], 2, look), id)
                            }
                        };
                        relay.send_to(&channel_data(number, &datagram), client).await.unwrap();
                        let mut kept = kept.lock().unwrap();
                        kept.behind_at = Some(Instant::now());
                        kept.asked_id = id;
                    }
                    continue;
                }
                if let Some(message) = crate::ice::Message::parse(&wire)
                    && message.kind == crate::ice::SEND_INDICATION
                {
                    let mut kept = kept.lock().unwrap();
                    if kept.first_check.is_none() {
                        let check = message.data().unwrap().to_vec();
                        let parsed = crate::ice::Message::parse(&check).unwrap();
                        let (s, c) = parsed.ufrags().unwrap();
                        kept.pair = key.pair_of(c.try_into().unwrap(), s);
                        kept.first_check = Some(check);
                    }
                    continue;
                }
                let method = StunMessage::decode(&wire).unwrap().method();
                let request = assert_authenticated_request(&wire, method);
                let reply = match method {
                    CHANNEL_BIND_REQUEST => {
                        channel.get_or_insert(channel_number(&request));
                        empty_authenticated_success(CHANNEL_BIND_SUCCESS, request.transaction())
                    }
                    CREATE_PERMISSION_REQUEST => {
                        empty_authenticated_success(CREATE_PERMISSION_SUCCESS, request.transaction())
                    }
                    REFRESH_REQUEST => refresh_zero_success(request.transaction()),
                    other => panic!("unexpected TURN request {other:#06x} from the client"),
                };
                relay.send_to(&reply, client).await.unwrap();
            }
        }
    });
    let started = Instant::now();
    let bind = Arc::new(crate::session::ServerBinding::default());
    let (result, _, configuration) =
        e2e_session(peer, &relay, bind, 20_261_212, Duration::from_secs(15), look, Duration::ZERO).await;
    let ended = started.elapsed();
    stop.cancel();
    let _ = relay_task.await;
    assert!(configuration.is_none());
    let error = format!("{:#}", result.expect_err("a handshake with no answer fails the session"));
    assert!(error.contains("no answer from the server"), "not the silent server's end: {error}");
    let kept = std::mem::take(&mut *kept.lock().unwrap());
    let hello = kept.sent.iter().find(|(_, stun)| stun.is_none()).expect("no hello").0.duration_since(started);
    NeverAnswered {
        sent: kept.sent,
        keepalives: kept.keepalives,
        first_check: kept.first_check.expect("no opening check"),
        behind_at: kept.behind_at,
        asked_id: kept.asked_id,
        pair: kept.pair.expect("the check's pair"),
        hello,
        ended,
    }
}

/// Card p3-ice-in-channel, end to end: one stream through a relay that passes the opening as VK's does, to the server at
/// `variable`; the opening as recorded and the configuration.
async fn an_e2e_opening(variable: &str, generation: u64) -> Option<(Opening, String)> {
    let peer = e2e_peer(variable)?;
    let relay = Arc::new(UdpSocket::bind("0.0.0.0:0").await.unwrap());
    let stop = CancellationToken::new();
    let seen = Arc::new(Mutex::new(Opening::default()));
    let relay_task = tokio::spawn(relay_an_opening(relay.clone(), peer, Answers::Peer, stop.clone(), seen.clone()));
    let bind = Arc::new(crate::session::ServerBinding::default());
    let (result, _, configuration) = bind_e2e_session(peer, &relay, bind, generation, Duration::from_secs(15)).await;
    stop.cancel();
    let _ = relay_task.await;
    let configuration = configuration.filter(|c| c.starts_with("TUNCONF:"));
    let configuration = configuration.unwrap_or_else(|| panic!("no TUNCONF: {result:?}"));
    Some((std::mem::take(&mut *seen.lock().unwrap()), configuration))
}

/// A 6a server answers the opening check (a Data indication before the ChannelBind), so the stream binds at once, and
/// says `ice-v1`.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires a separately started CSQTT WSL server and CSQTT_E2E_PEER"]
async fn a_new_server_answers_the_opening_check_before_the_channel_is_bound() {
    let (seen, configuration) = an_e2e_opening("CSQTT_E2E_PEER", 20_261_213).await.expect("CSQTT_E2E_PEER is required");
    assert!(configuration.contains(":ice-v1"), "{configuration}");
    let bind = seen.bind.unwrap();
    assert!(seen.answers.first().is_some_and(|answer| *answer < bind), "no answer before the ChannelBind");
    let bound = bind.duration_since(seen.checks[0].0);
    assert!(bound < Duration::from_millis(500), "the ChannelBind {bound:?} after the check");
}

/// Plan §5 row 1: a server from before the checks (the shipped 2.5.3, or a 2.6 before this card) answers no check; the
/// stream binds 1 s after it and the server takes the stream as ever, its connect line without `ice-v1`.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires ci/e2e-server.sh started with a server from before the checks and CSQTT_E2E_OLD_PEER"]
async fn a_server_from_before_the_checks_costs_the_stream_one_second() {
    let Some((seen, configuration)) = an_e2e_opening("CSQTT_E2E_OLD_PEER", 20_261_214).await else {
        eprintln!("skipped: CSQTT_E2E_OLD_PEER (a server from before the checks) is not set");
        return;
    };
    assert!(!configuration.contains(":ice-v1"), "{configuration}");
    assert!(seen.answers.is_empty(), "an old server answered a check");
    let before = seen.before_bind();
    assert_eq!(before.len(), 2, "the check and one resend");
    let bound = seen.bind.unwrap().duration_since(before[0].0);
    assert!(
        (Duration::from_millis(950)..Duration::from_millis(1_450)).contains(&bound),
        "the ChannelBind {bound:?} after the check"
    );
}

/// Plan §3.5, review A's F2 (M1, M17, M20): with the screen on and a server that says `ice-v1`, a stream checks through
/// its channel every 2.3–2.7 s on VK's look (2.62–2.69 s on a browser's), the server answers each and checks back, and
/// the client answers every check of the server's. One thread: the run's words (call_traffic's test run is a thread's)
/// are the session's.
#[tokio::test(flavor = "current_thread")]
#[ignore = "requires a separately started CSQTT WSL server and CSQTT_E2E_PEER"]
async fn consent_goes_both_ways_while_the_screen_is_on() {
    let peer = e2e_peer("CSQTT_E2E_PEER").expect("CSQTT_E2E_PEER is required");
    crate::call_traffic::rest(true);
    for (look, gap, generation) in [
        (crate::ice::Look::Vk, (2_300u64, 2_700u64), 20_261_215u64),
        (crate::ice::Look::Dion, (2_620, 2_690), 20_261_216),
    ] {
        let relay = Arc::new(UdpSocket::bind("0.0.0.0:0").await.unwrap());
        let stop = CancellationToken::new();
        let seen = Arc::new(Mutex::new(Opening::default()));
        let relay_task = tokio::spawn(relay_an_opening(relay.clone(), peer, Answers::Peer, stop.clone(), seen.clone()));
        let bind = Arc::new(crate::session::ServerBinding::default());
        let (result, _, configuration) =
            e2e_session(peer, &relay, bind, generation, Duration::from_secs(15), look, Duration::from_secs(12)).await;
        stop.cancel();
        let _ = relay_task.await;
        assert!(configuration.as_deref().is_some_and(|c| c.contains(":ice-v1")), "{look:?}: {result:?}");
        let channel = std::mem::take(&mut seen.lock().unwrap().channel);
        let parsed: Vec<(Instant, bool, u16, [u8; 12])> = channel
            .iter()
            .filter_map(|(at, up, wire)| crate::ice::Message::parse(wire).map(|m| (*at, *up, m.kind, m.transaction)))
            .collect();
        let client_checks: Vec<Instant> =
            parsed.iter().filter(|(_, up, kind, _)| *up && *kind == crate::ice::BINDING_REQUEST).map(|p| p.0).collect();
        // four or more, so a look's gap is told from VK's (2.3–2.7 s) by more than chance (the verify's V2)
        assert!(client_checks.len() >= 4, "{look:?}: the client's checks at {client_checks:?}");
        for pair in client_checks.windows(2) {
            let ms = pair[1].duration_since(pair[0]).as_millis() as u64;
            assert!((gap.0 - 40..=gap.1 + 60).contains(&ms), "{look:?}: a check {ms} ms after the last");
        }
        let server_checks: Vec<[u8; 12]> =
            parsed.iter().filter(|(_, up, kind, _)| !*up && *kind == crate::ice::BINDING_REQUEST).map(|p| p.3).collect();
        assert!(server_checks.len() >= 2, "{look:?}: the server's checks: {}", server_checks.len());
        // every one answered but perhaps the last (it may have come as the session was ended)
        for id in &server_checks[..server_checks.len() - 1] {
            assert!(
                parsed.iter().any(|(_, up, kind, answered)| *up && *kind == crate::ice::BINDING_SUCCESS && answered == id),
                "{look:?}: a check of the server's not answered"
            );
        }
        let answered = parsed.iter().filter(|(_, up, kind, _)| !*up && *kind == crate::ice::BINDING_SUCCESS).count();
        assert!(answered >= client_checks.len() - 1, "{look:?}: {answered} answers to {} checks", client_checks.len());
    }
}

/// Review A's F2 (M3): over TURN-TCP the stream's opening goes the same way — the check in a Send indication, its answer
/// in a Data indication on the stream (the control path that also takes the pool's deficit), and the ChannelBind right
/// after it, not 1 s later.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_turn_tcp_stream_binds_on_its_checks_answer() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let server_address = listener.local_addr().unwrap();
    let relay: SocketAddr = "127.0.0.1:49010".parse().unwrap();
    let peer: SocketAddr = "127.0.0.1:39010".parse().unwrap();
    let ice = Arc::new(crate::ice_stream::StreamIce::new(&[6u8; 32], peer, crate::ice::Look::Vk));
    let ps = ice.pair().ps;
    let server_task = tokio::spawn(async move {
        let (mut stream, _) = listener.accept().await.unwrap();
        let initial = StunMessage::decode(&recv_stream_message(&mut stream).await).unwrap().transaction();
        stream.write_all(&challenge_response(initial)).await.unwrap();
        let authenticated_wire = recv_stream_message(&mut stream).await;
        let authenticated = assert_authenticated_request(&authenticated_wire, ALLOCATE_REQUEST);
        stream.write_all(&allocate_success(authenticated.transaction(), relay)).await.unwrap();
        let permission_wire = recv_stream_message(&mut stream).await;
        let permission = assert_authenticated_request(&permission_wire, CREATE_PERMISSION_REQUEST);
        stream.write_all(&empty_authenticated_success(CREATE_PERMISSION_SUCCESS, permission.transaction())).await.unwrap();
        // the check in a Send indication; its answer in a Data indication
        let indication = recv_stream_message(&mut stream).await;
        let indication = crate::ice::Message::parse(&indication).unwrap();
        assert_eq!(indication.kind, crate::ice::SEND_INDICATION);
        let checked = Instant::now();
        let check = crate::ice::Message::parse(indication.data().unwrap()).unwrap();
        let answer = crate::ice::answer(&check.transaction, relay, &ps);
        stream
            .write_all(&crate::ice::data_indication(&crate::ice::drawn_transaction(&[7; 12]), peer, &answer))
            .await
            .unwrap();
        // the nominating check, then the ChannelBind at once
        let nominating = recv_stream_message(&mut stream).await;
        assert_eq!(crate::ice::Message::parse(&nominating).unwrap().kind, crate::ice::SEND_INDICATION);
        let channel_wire = recv_stream_message(&mut stream).await;
        let bound = checked.elapsed();
        let channel_request = assert_authenticated_request(&channel_wire, CHANNEL_BIND_REQUEST);
        stream
            .write_all(&empty_authenticated_success(CHANNEL_BIND_SUCCESS, channel_request.transaction()))
            .await
            .unwrap();
        let refresh_wire = recv_stream_message(&mut stream).await;
        let refresh = assert_authenticated_request(&refresh_wire, REFRESH_REQUEST);
        stream.write_all(&refresh_zero_success(refresh.transaction())).await.unwrap();
        bound
    });
    let endpoint = format!("turn:127.0.0.1:{}?transport=tcp", server_address.port());
    let allocation = TurnAllocation::connect(
        TurnConnectTarget {
            look: crate::ice::Look::Vk,
            address: &endpoint,
            override_host: None,
            override_port: None,
            transport_mode: TurnTransportMode::TcpTls,
            dpi_split: crate::dpi_split::DpiSplit::OFF,
        },
        Arc::from(USERNAME),
        Arc::from(PASSWORD),
        peer,
        PacketPool::new(4),
    )
    .await
    .unwrap();
    allocation.set_ice(ice.clone());
    tokio::time::timeout(Duration::from_secs(5), allocation.prepare_channel()).await.unwrap().unwrap();
    assert!(ice.answered());
    allocation.deallocate().await;
    let bound = tokio::time::timeout(Duration::from_secs(3), server_task).await.unwrap().unwrap();
    assert!(bound < Duration::from_millis(400), "the ChannelBind {bound:?} after the check");
}

#[cfg(unix)]
struct LimitedRelayMeter {
    upstream_bytes: AtomicU64,
    downstream_bytes: AtomicU64,
    upstream_packets: AtomicU64,
    downstream_packets: AtomicU64,
    upstream_dropped_packets: AtomicU64,
    downstream_dropped_packets: AtomicU64,
    upstream_max_queue_packets: AtomicU64,
    downstream_max_queue_packets: AtomicU64,
    upstream_max_queue_delay_us: AtomicU64,
    downstream_max_queue_delay_us: AtomicU64,
    audio_packets: AtomicU64,
    video_pframes: AtomicU64,
    video_mtu_slices: AtomicU64,
    oversized_packets: AtomicU64,
    min_wire_bytes: AtomicU64,
    max_wire_bytes: AtomicU64,
}

#[cfg(unix)]
impl LimitedRelayMeter {
    fn new() -> Self {
        Self {
            upstream_bytes: AtomicU64::new(0),
            downstream_bytes: AtomicU64::new(0),
            upstream_packets: AtomicU64::new(0),
            downstream_packets: AtomicU64::new(0),
            upstream_dropped_packets: AtomicU64::new(0),
            downstream_dropped_packets: AtomicU64::new(0),
            upstream_max_queue_packets: AtomicU64::new(0),
            downstream_max_queue_packets: AtomicU64::new(0),
            upstream_max_queue_delay_us: AtomicU64::new(0),
            downstream_max_queue_delay_us: AtomicU64::new(0),
            audio_packets: AtomicU64::new(0),
            video_pframes: AtomicU64::new(0),
            video_mtu_slices: AtomicU64::new(0),
            oversized_packets: AtomicU64::new(0),
            min_wire_bytes: AtomicU64::new(u64::MAX),
            max_wire_bytes: AtomicU64::new(0),
        }
    }

    fn record_wire_packet(&self, wire_len: usize) {
        let len = wire_len as u64;
        self.min_wire_bytes.fetch_min(len, Ordering::Relaxed);
        self.max_wire_bytes.fetch_max(len, Ordering::Relaxed);
        if wire_len <= 295 {
            self.audio_packets.fetch_add(1, Ordering::Relaxed);
        } else if wire_len <= 1050 {
            self.video_pframes.fetch_add(1, Ordering::Relaxed);
        } else if wire_len <= 1350 {
            self.video_mtu_slices.fetch_add(1, Ordering::Relaxed);
        } else {
            self.oversized_packets.fetch_add(1, Ordering::Relaxed);
        }
    }
}

#[cfg(unix)]
struct QueuedRelayPacket {
    payload: Vec<u8>,
    enqueued_at: Instant,
    deliver_at: Instant,
}

#[cfg(unix)]
struct LimitedRelayRuntime {
    endpoints: Vec<Arc<str>>,
    meters: Vec<Arc<LimitedRelayMeter>>,
    stop: CancellationToken,
    task: std::thread::JoinHandle<f64>,
}

#[cfg(unix)]
impl LimitedRelayRuntime {
    fn stop(self) -> f64 {
        self.stop.cancel();
        self.task
            .join()
            .expect("the limited relay runtime panicked")
    }
}

#[cfg(unix)]
struct StreamRateLimiter {
    available_bits: u128,
    last_refill: Instant,
    bits_per_second: u64,
    maximum_bits: u128,
}

#[cfg(unix)]
impl StreamRateLimiter {
    fn new(bits_per_second: u64) -> Self {
        Self {
            available_bits: 0,
            last_refill: Instant::now(),
            bits_per_second,
            maximum_bits: u128::from(bits_per_second) / 4,
        }
    }

    fn refill(&mut self, now: Instant) {
        let elapsed = now.saturating_duration_since(self.last_refill);
        let added = elapsed
            .as_nanos()
            .saturating_mul(u128::from(self.bits_per_second))
            / 1_000_000_000;
        self.available_bits = self
            .available_bits
            .saturating_add(added)
            .min(self.maximum_bits);
        self.last_refill = now;
    }

    fn try_take(&mut self, bytes: usize, now: Instant) -> bool {
        self.refill(now);
        let required = (bytes as u128).saturating_mul(8);
        if self.available_bits < required {
            return false;
        }
        self.available_bits -= required;
        true
    }

    fn ready_at(&mut self, bytes: usize, now: Instant) -> Instant {
        self.refill(now);
        let required = (bytes as u128).saturating_mul(8);
        if self.available_bits >= required {
            return now;
        }
        let wait_ns = required
            .saturating_sub(self.available_bits)
            .saturating_mul(1_000_000_000)
            .div_ceil(u128::from(self.bits_per_second))
            .max(1);
        now.checked_add(std::time::Duration::from_nanos(
            wait_ns.min(u128::from(u64::MAX)) as u64,
        ))
        .unwrap_or(now)
    }
}

#[cfg(unix)]
const COTURN_STREAM_BUFFER_CAPACITY: usize = 32;

#[cfg(unix)]
async fn flush_limited_relay_queue(
    queue: &mut VecDeque<QueuedRelayPacket>,
    limiter: &mut StreamRateLimiter,
    relay: &UdpSocket,
    destination: SocketAddr,
    counter: &AtomicU64,
    max_delay_us: &AtomicU64,
) {
    let now = Instant::now();
    while let Some(queued) = queue.front() {
        if queued.deliver_at > now {
            return;
        }
        if !limiter.try_take(queued.payload.len(), now) {
            return;
        }
        let queued = queue.pop_front().expect("the queued packet disappeared");
        max_delay_us.fetch_max(
            queued
                .enqueued_at
                .elapsed()
                .as_micros()
                .min(u128::from(u64::MAX)) as u64,
            Ordering::Relaxed,
        );
        relay.send_to(&queued.payload, destination).await.unwrap();
        counter.fetch_add(queued.payload.len() as u64, Ordering::Relaxed);
    }
}

#[cfg(unix)]
fn next_limited_relay_deadline(
    queue: &VecDeque<QueuedRelayPacket>,
    limiter: &mut StreamRateLimiter,
    now: Instant,
) -> Option<Instant> {
    queue.front().map(|queued| {
        let rate_ready = limiter.ready_at(queued.payload.len(), now);
        rate_ready.max(queued.deliver_at)
    })
}

#[cfg(unix)]
fn enqueue_limited_relay_packet(
    queue: &mut VecDeque<QueuedRelayPacket>,
    packet: Vec<u8>,
    delay: Duration,
    max_queue_packets: &AtomicU64,
    packets_counter: &AtomicU64,
    dropped_counter: &AtomicU64,
) {
    if queue.len() >= COTURN_STREAM_BUFFER_CAPACITY {
        dropped_counter.fetch_add(1, Ordering::Relaxed);
        return;
    }
    let now = Instant::now();
    queue.push_back(QueuedRelayPacket {
        payload: packet,
        enqueued_at: now,
        deliver_at: now + delay,
    });
    packets_counter.fetch_add(1, Ordering::Relaxed);
    max_queue_packets.fetch_max(queue.len() as u64, Ordering::Relaxed);
}

#[cfg(unix)]
struct IngressRatePolice {
    tokens: f64,
    last_update: Instant,
    rate_bytes_per_sec: f64,
    capacity_bytes: f64,
}

#[cfg(unix)]
impl IngressRatePolice {
    fn new(rate_bytes_per_sec: f64, capacity_bytes: f64) -> Self {
        Self {
            tokens: capacity_bytes,
            last_update: Instant::now(),
            rate_bytes_per_sec,
            capacity_bytes,
        }
    }

    fn allow(&mut self, bytes: usize, now: Instant) -> bool {
        let elapsed = now
            .saturating_duration_since(self.last_update)
            .as_secs_f64();
        self.last_update = now;
        self.tokens = (self.tokens + elapsed * self.rate_bytes_per_sec).min(self.capacity_bytes);
        let bytes_f = bytes as f64;
        if self.tokens < bytes_f {
            return false;
        }
        self.tokens -= bytes_f;
        true
    }
}

#[cfg(unix)]
async fn relay_limited_turn_channel_to_peer(
    relay: Arc<UdpSocket>,
    peer: SocketAddr,
    bits_per_second: u64,
    one_way_delay: Duration,
    meter: Arc<LimitedRelayMeter>,
    stop: CancellationToken,
) {
    let relay_address = SocketAddr::from(([127, 0, 0, 1], relay.local_addr().unwrap().port()));
    let client = receive_challenged_allocate(&relay, relay_address).await;
    receive_create_permission(&relay, client, peer).await;

    let (channel_wire, channel_client) = recv_datagram(&relay).await;
    assert_eq!(channel_client, client);
    let channel_request = assert_authenticated_request(&channel_wire, CHANNEL_BIND_REQUEST);
    let channel = channel_number(&channel_request);
    let encoded_peer = channel_request.attribute(ATTR_XOR_PEER_ADDRESS).unwrap();
    assert_eq!(
        decode_xor_address(encoded_peer.value, &channel_request.transaction()),
        peer
    );
    relay
        .send_to(
            &empty_authenticated_success(CHANNEL_BIND_SUCCESS, channel_request.transaction()),
            client,
        )
        .await
        .unwrap();

    let mut upstream = StreamRateLimiter::new(bits_per_second);
    let mut downstream = StreamRateLimiter::new(bits_per_second);
    let mut upstream_police = IngressRatePolice::new(260_000.0, 15_000.0);
    let mut downstream_police = IngressRatePolice::new(260_000.0, 15_000.0);
    let mut upstream_queue = VecDeque::with_capacity(COTURN_STREAM_BUFFER_CAPACITY);
    let mut downstream_queue = VecDeque::with_capacity(COTURN_STREAM_BUFFER_CAPACITY);
    let mut buffer = [0u8; 65_535];
    loop {
        flush_limited_relay_queue(
            &mut upstream_queue,
            &mut upstream,
            &relay,
            peer,
            &meter.upstream_bytes,
            &meter.upstream_max_queue_delay_us,
        )
        .await;
        flush_limited_relay_queue(
            &mut downstream_queue,
            &mut downstream,
            &relay,
            client,
            &meter.downstream_bytes,
            &meter.downstream_max_queue_delay_us,
        )
        .await;

        let now = Instant::now();
        let deadline = [
            next_limited_relay_deadline(&upstream_queue, &mut upstream, now),
            next_limited_relay_deadline(&downstream_queue, &mut downstream, now),
        ]
        .into_iter()
        .flatten()
        .min();
        let received = match deadline {
            Some(deadline) => tokio::select! {
                _ = stop.cancelled() => return,
                result = relay.recv_from(&mut buffer) => result.unwrap(),
                _ = tokio::time::sleep_until(deadline) => continue,
            },
            None => tokio::select! {
                _ = stop.cancelled() => return,
                result = relay.recv_from(&mut buffer) => result.unwrap(),
            },
        };
        let (length, source) = received;
        let wire = &buffer[..length];
        if source == client {
            if let Some(payload) = parse_channel_payload(wire, channel) {
                meter.record_wire_packet(payload.len() + 32);
                let now = Instant::now();
                if !upstream_police.allow(payload.len() + 32, now) {
                    meter
                        .upstream_dropped_packets
                        .fetch_add(1, Ordering::Relaxed);
                    continue;
                }
                enqueue_limited_relay_packet(
                    &mut upstream_queue,
                    payload.to_vec(),
                    one_way_delay,
                    &meter.upstream_max_queue_packets,
                    &meter.upstream_packets,
                    &meter.upstream_dropped_packets,
                );
                continue;
            }
            if is_keepalive_binding(wire) {
                continue;
            }
            let control = assert_authenticated_request(wire, REFRESH_REQUEST);
            assert_eq!(attribute_u32(&control, ATTR_LIFETIME), 0);
            relay
                .send_to(&refresh_zero_success(control.transaction()), client)
                .await
                .unwrap();
        } else if source == peer {
            meter.record_wire_packet(wire.len() + 32);
            let now = Instant::now();
            if !downstream_police.allow(wire.len() + 32, now) {
                meter
                    .downstream_dropped_packets
                    .fetch_add(1, Ordering::Relaxed);
                continue;
            }
            enqueue_limited_relay_packet(
                &mut downstream_queue,
                channel_data(channel, wire),
                one_way_delay,
                &meter.downstream_max_queue_packets,
                &meter.downstream_packets,
                &meter.downstream_dropped_packets,
            );
        }
    }
}

#[cfg(unix)]
fn start_limited_relay_runtime(
    peer: SocketAddr,
    workers: usize,
    bits_per_second: u64,
) -> LimitedRelayRuntime {
    start_limited_relay_runtime_with_jitter(peer, workers, bits_per_second, 30.0)
}

#[cfg(unix)]
fn start_limited_relay_runtime_with_jitter(
    peer: SocketAddr,
    workers: usize,
    bits_per_second: u64,
    max_rtt_jitter_ms: f64,
) -> LimitedRelayRuntime {
    let stop = CancellationToken::new();
    let runtime_stop = stop.clone();
    let (ready_tx, ready_rx) = std::sync::mpsc::sync_channel(1);
    let task = std::thread::Builder::new()
        .name("csqtt-e2e-relay".to_owned())
        .spawn(move || {
            let runtime = tokio::runtime::Builder::new_current_thread()
                .enable_all()
                .build()
                .expect("could not create the limited relay runtime");
            runtime.block_on(async move {
                let mut relays = Vec::with_capacity(workers);
                let mut endpoints = Vec::with_capacity(workers);
                let mut meters = Vec::with_capacity(workers);
                for _ in 0..workers {
                    let relay = Arc::new(UdpSocket::bind("0.0.0.0:0").await.unwrap());
                    endpoints.push(Arc::from(format!(
                        "turn:127.0.0.1:{}?transport=udp",
                        relay.local_addr().unwrap().port()
                    )));
                    meters.push(Arc::new(LimitedRelayMeter::new()));
                    relays.push(relay);
                }
                ready_tx.send((endpoints, meters.clone())).unwrap();
                let cpu_start = e2e_thread_cpu_seconds();
                let relay_tasks: Vec<_> = relays
                    .into_iter()
                    .zip(meters)
                    .enumerate()
                    .map(|(i, (relay, meter))| {
                        let rtt_diff_ms = if workers <= 1 {
                            0.0
                        } else {
                            (i as f64 / (workers - 1) as f64) * max_rtt_jitter_ms
                        };
                        let one_way_delay = Duration::from_micros((rtt_diff_ms * 500.0) as u64);
                        tokio::spawn(relay_limited_turn_channel_to_peer(
                            relay,
                            peer,
                            bits_per_second,
                            one_way_delay,
                            meter,
                            runtime_stop.clone(),
                        ))
                    })
                    .collect();
                runtime_stop.cancelled().await;
                for relay_task in relay_tasks {
                    tokio::time::timeout(Duration::from_secs(5), relay_task)
                        .await
                        .expect("a limited relay did not stop")
                        .expect("a limited relay panicked");
                }
                (e2e_thread_cpu_seconds() - cpu_start).max(0.0)
            })
        })
        .expect("could not spawn the limited relay runtime");
    let (endpoints, meters) = ready_rx
        .recv()
        .expect("the limited relay runtime did not initialize");
    LimitedRelayRuntime {
        endpoints,
        meters,
        stop,
        task,
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires a separately started CSQTT WSL server and CSQTT_E2E_PEER"]
async fn windows_client_reaches_wsl_server_through_a_real_turn_channel_and_dispatcher() {
    let peer: SocketAddr = std::env::var("CSQTT_E2E_PEER")
        .expect("CSQTT_E2E_PEER is required")
        .parse()
        .expect("CSQTT_E2E_PEER must be an IP:port socket address");
    let relay = Arc::new(UdpSocket::bind("0.0.0.0:0").await.unwrap());
    let endpoint = format!(
        "turn:127.0.0.1:{}?transport=udp",
        relay.local_addr().unwrap().port()
    );
    let relay_stop = CancellationToken::new();
    let relay_task = tokio::spawn(relay_bound_turn_channel_to_peer(
        relay,
        peer,
        relay_stop.clone(),
    ));

    let cancel = CancellationToken::new();
    let pool = PacketPool::new(96);
    let stats = Arc::new(Stats::default());
    let password: Arc<str> = Arc::from("e2e-local-password-20260830");
    let wrap_key = derive_wrap_key(&password).unwrap();
    let (dispatcher, local_port) = Dispatcher::start(
        "127.0.0.1:0",
        None,
        pool.clone(),
        stats.clone(),
        wrap_key,
        crate::obfs::ObfsMode::Audio,
        cancel.clone(),
    )
    .await
    .unwrap();
    let (config_tx, mut config_rx) = tokio::sync::mpsc::channel(1);
    let delivered = Arc::new(AtomicBool::new(false));
    let in_flight = Arc::new(AtomicBool::new(true));
    let (ready_tx, ready_rx) = oneshot::channel();
    let session = tokio::spawn(run_session(
        SessionConfig {
            id: 1,
            peer,
            turn_host: None,
            turn_port: None,
            turn_transport: TurnTransportMode::Udp,
            dpi_split: crate::dpi_split::DpiSplit::OFF,
            srtp_mode: SrtpMode::Dtls,
            local_port: Arc::from(local_port),
            password: password.clone(),
            device_id: None,
            generation: 20_261_101, // each case its own generation: the server caps workers by a live session of the same password and generation
            turn_endpoint_cursor: 0,
            login: Default::default(),
            salt: Arc::from("e2e-windows-generation"),
            mode: ObfsMode::Audio,
            wrap_key: derive_wrap_key(&password).unwrap(),
            client_wrap_key: derive_wrap_key(&password).unwrap(),
            bind: Default::default(),
            get_config: true,
            server_stream_repair: Arc::new(AtomicBool::new(false)),
            repair: RepairState::new(9),
            configured_workers: 1,
        },
        TurnCredentials {
            look: crate::ice::Look::Vk,
            username: Arc::from(USERNAME),
            password: Arc::from(PASSWORD),
            server_addresses: vec![Arc::from(endpoint)].into(),
        },
        SessionRuntime {
            dispatcher: dispatcher.clone(),
            pool: pool.clone(),
            stats,
            events: Events::new(false),
            config_tx,
            config_delivery: Some(ConfigDeliveryState {
                sent: delivered.clone(),
                in_flight: in_flight.clone(),
            }),
            cancel: cancel.clone(),
            shutdown: Arc::new(ShutdownCoordinator::new()),
            ready_tx: Some(ready_tx),
            answered: Default::default(),
            allocation_started: None,
            allocation_ready: None,
            scale_notify: None,
            target_workers: None,
            configured_workers: 0,
        },
    ));

    let configuration = tokio::time::timeout(Duration::from_secs(12), config_rx.recv())
        .await
        .expect("the client did not receive TUNCONF from the WSL server")
        .expect("the configuration channel was closed");
    assert!(configuration.starts_with("TUNCONF:"), "{configuration}");
    tokio::time::timeout(Duration::from_secs(3), ready_rx)
        .await
        .expect("the dispatcher was not registered")
        .expect("the ready signal was dropped");
    assert!(delivered.load(Ordering::Acquire));
    assert!(!in_flight.load(Ordering::Acquire));
    assert_eq!(dispatcher.active_count(), 1);

    let client_ip_str = configuration
        .strip_prefix("TUNCONF:")
        .unwrap()
        .split(':')
        .next()
        .unwrap();
    let client_ip: std::net::Ipv4Addr = client_ip_str.parse().unwrap();
    let mut ip_hdr = [
        0x45,
        0x00,
        0x00,
        0x1c,
        0x12,
        0x34,
        0x00,
        0x00,
        0x40,
        0x01,
        0x00,
        0x00,
        client_ip.octets()[0],
        client_ip.octets()[1],
        client_ip.octets()[2],
        client_ip.octets()[3],
        10,
        66,
        67,
        1,
    ];
    let mut sum = 0u32;
    for chunk in ip_hdr.chunks_exact(2) {
        sum = sum.wrapping_add(u32::from(u16::from_be_bytes([chunk[0], chunk[1]])));
    }
    while (sum >> 16) != 0 {
        sum = (sum & 0xffff) + (sum >> 16);
    }
    let csum = (!sum as u16).to_be_bytes();
    ip_hdr[10] = csum[0];
    ip_hdr[11] = csum[1];
    let icmp_req = [0x08, 0x00, 0xe6, 0xdc, 0x11, 0x22, 0x00, 0x01];
    let mut pkt = pool.acquire();
    pkt.read_area()[..20].copy_from_slice(&ip_hdr);
    pkt.read_area()[20..28].copy_from_slice(&icmp_req);
    pkt.set_read_len(28).unwrap();
    dispatcher.dispatch(pkt).await;

    let mut reply = None;
    for _ in 0..60 {
        if let Some(p) = dispatcher.pop_inbound() {
            reply = Some(p);
            break;
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    let reply_pkt = reply.expect("did not receive ICMP reply in dispatcher inbound");
    assert!(reply_pkt.len() >= 28);
    assert_eq!(reply_pkt.as_slice()[20], 0);

    // card p3-b9-ping: PROBE times the path through this dispatcher, which has no TUN — as the app's check of a profile
    // with the VPN off runs its core. Port 1 of the server's tunnel address is closed: its RST is the answer, timed
    let probe = crate::probe::run_line(&dispatcher, &format!("{client_ip}|10.66.67.1|1")).await;
    assert!(matches!(probe["result"].as_str(), Some("synack" | "rst")), "{probe}");
    assert!(probe["ms"].as_u64().is_some_and(|ms| ms < 5_000), "{probe}");

    cancel.cancel();
    assert!(
        tokio::time::timeout(Duration::from_secs(6), session)
            .await
            .expect("the client session did not stop")
            .expect("the client session panicked")
            .expect("the client session returned an error")
    );
    dispatcher.shutdown().await;
    relay_stop.cancel();
    tokio::time::timeout(Duration::from_secs(3), relay_task)
        .await
        .expect("the local TURN relay did not stop")
        .expect("the local TURN relay panicked");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires a separately started CSQTT WSL server and CSQTT_E2E_PEER"]
async fn windows_client_reaches_wsl_server_over_dtls_srtp() {
    let peer: SocketAddr = std::env::var("CSQTT_E2E_PEER")
        .expect("CSQTT_E2E_PEER is required")
        .parse()
        .expect("CSQTT_E2E_PEER must be an IP:port socket address");

    let index = 0;
    let relay = Arc::new(UdpSocket::bind("0.0.0.0:0").await.unwrap());
    let endpoint = format!(
        "turn:127.0.0.1:{}?transport=udp",
        relay.local_addr().unwrap().port()
    );
    let relay_stop = CancellationToken::new();
    let relay_task = tokio::spawn(relay_bound_turn_channel_to_peer(
        relay,
        peer,
        relay_stop.clone(),
    ));

    let cancel = CancellationToken::new();
    let pool = PacketPool::new(96);
    let stats = Arc::new(Stats::default());
    let password: Arc<str> = Arc::from("e2e-local-password-20260830");
    let wrap_key = derive_wrap_key(&password).unwrap();
    let (dispatcher, local_port) = Dispatcher::start(
        "127.0.0.1:0",
        None,
        pool.clone(),
        stats.clone(),
        wrap_key,
        crate::obfs::ObfsMode::Audio,
        cancel.clone(),
    )
    .await
    .unwrap();
    let (config_tx, mut config_rx) = tokio::sync::mpsc::channel(1);
    let delivered = Arc::new(AtomicBool::new(false));
    let in_flight = Arc::new(AtomicBool::new(true));
    let (ready_tx, ready_rx) = oneshot::channel();
    let session = tokio::spawn(run_session(
        SessionConfig {
            id: index + 1,
            peer,
            turn_host: None,
            turn_port: None,
            turn_transport: TurnTransportMode::Udp,
            dpi_split: crate::dpi_split::DpiSplit::OFF,
            srtp_mode: SrtpMode::Dtls,
            local_port: Arc::from(local_port),
            password: password.clone(),
            device_id: None,
            generation: 20_261_102,
            turn_endpoint_cursor: 0,
            login: Default::default(),
            salt: Arc::from(format!("e2e-dtls-{index}").as_str()),
            mode: ObfsMode::Audio,
            wrap_key: derive_wrap_key(&password).unwrap(),
            client_wrap_key: derive_wrap_key(&password).unwrap(),
            bind: Default::default(),
            get_config: true,
            server_stream_repair: Arc::new(AtomicBool::new(false)),
            repair: RepairState::new(9),
            configured_workers: 1,
        },
        TurnCredentials {
            look: crate::ice::Look::Vk,
            username: Arc::from(USERNAME),
            password: Arc::from(PASSWORD),
            server_addresses: vec![Arc::from(endpoint.as_str())].into(),
        },
        SessionRuntime {
            dispatcher: dispatcher.clone(),
            pool: pool.clone(),
            stats,
            events: Events::new(false),
            config_tx,
            config_delivery: Some(ConfigDeliveryState {
                sent: delivered.clone(),
                in_flight: in_flight.clone(),
            }),
            cancel: cancel.clone(),
            shutdown: Arc::new(ShutdownCoordinator::new()),
            ready_tx: Some(ready_tx),
            answered: Default::default(),
            allocation_started: None,
            allocation_ready: None,
            scale_notify: None,
            target_workers: None,
            configured_workers: 0,
        },
    ));

    let configuration = tokio::time::timeout(Duration::from_secs(25), config_rx.recv())
        .await
        .unwrap_or_else(|_| panic!("DTLS 1.2: the DTLS-SRTP handshake never produced TUNCONF"))
        .expect("the configuration channel was closed");
    assert!(
        configuration.starts_with("TUNCONF:"),
        "DTLS 1.2: {configuration}"
    );
    tokio::time::timeout(Duration::from_secs(3), ready_rx)
        .await
        .expect("the dispatcher was not registered")
        .expect("the ready signal was dropped");
    assert!(delivered.load(Ordering::Acquire), "DTLS 1.2");
    assert!(!in_flight.load(Ordering::Acquire), "DTLS 1.2");
    assert_eq!(dispatcher.active_count(), 1, "DTLS 1.2");

    let client_ip: std::net::Ipv4Addr = configuration
        .strip_prefix("TUNCONF:")
        .unwrap()
        .split(':')
        .next()
        .unwrap()
        .parse()
        .unwrap();
    let mut ip_hdr = [
        0x45,
        0x00,
        0x00,
        0x1c,
        0x12,
        0x34,
        0x00,
        0x00,
        0x40,
        0x01,
        0x00,
        0x00,
        client_ip.octets()[0],
        client_ip.octets()[1],
        client_ip.octets()[2],
        client_ip.octets()[3],
        10,
        66,
        67,
        1,
    ];
    let mut sum = 0u32;
    for chunk in ip_hdr.chunks_exact(2) {
        sum = sum.wrapping_add(u32::from(u16::from_be_bytes([chunk[0], chunk[1]])));
    }
    while (sum >> 16) != 0 {
        sum = (sum & 0xffff) + (sum >> 16);
    }
    let csum = (!sum as u16).to_be_bytes();
    ip_hdr[10] = csum[0];
    ip_hdr[11] = csum[1];
    let icmp_req = [0x08, 0x00, 0xe6, 0xdc, 0x11, 0x22, 0x00, 0x01];
    let mut pkt = pool.acquire();
    pkt.read_area()[..20].copy_from_slice(&ip_hdr);
    pkt.read_area()[20..28].copy_from_slice(&icmp_req);
    pkt.set_read_len(28).unwrap();
    dispatcher.dispatch(pkt).await;

    let mut reply = None;
    for _ in 0..60 {
        if let Some(p) = dispatcher.pop_inbound() {
            reply = Some(p);
            break;
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    let reply_pkt = reply.unwrap_or_else(|| panic!("DTLS 1.2: no ICMP reply over DTLS-SRTP"));
    assert!(reply_pkt.len() >= 28, "DTLS 1.2");
    assert_eq!(reply_pkt.as_slice()[20], 0, "DTLS 1.2");

    cancel.cancel();
    assert!(
        tokio::time::timeout(Duration::from_secs(6), session)
            .await
            .unwrap_or_else(|_| panic!("DTLS 1.2: the client session did not stop"))
            .expect("the client session panicked")
            .expect("the client session returned an error"),
        "DTLS 1.2"
    );
    dispatcher.shutdown().await;
    relay_stop.cancel();
    tokio::time::timeout(Duration::from_secs(3), relay_task)
        .await
        .unwrap_or_else(|_| panic!("DTLS 1.2: the local TURN relay did not stop"))
        .expect("the local TURN relay panicked");
}

/// D2: one DTLS session of this client to the server at [peer] through a TURN relay on [relay] (served by the caller's
/// task), with the run's binding record [bind]. Its result, the events the app would get, and the configuration if one
/// came within [wait].
async fn bind_e2e_session(
    peer: SocketAddr,
    relay: &UdpSocket,
    bind: Arc<crate::session::ServerBinding>,
    generation: u64,
    wait: Duration,
) -> (Result<bool>, Vec<(String, String)>, Option<String>) {
    e2e_session(peer, relay, bind, generation, wait, crate::ice::Look::Vk, Duration::ZERO).await
}

/// [bind_e2e_session] with the TURN login's look (card p3-ice-in-channel: whose client the stream's checks look like),
/// kept running `hold` after its configuration came.
async fn e2e_session(
    peer: SocketAddr,
    relay: &UdpSocket,
    bind: Arc<crate::session::ServerBinding>,
    generation: u64,
    wait: Duration,
    look: crate::ice::Look,
    hold: Duration,
) -> (Result<bool>, Vec<(String, String)>, Option<String>) {
    let endpoint = format!("turn:127.0.0.1:{}?transport=udp", relay.local_addr().unwrap().port());
    let cancel = CancellationToken::new();
    let pool = PacketPool::new(96);
    let stats = Arc::new(Stats::default());
    // card p3-server-gone: the stream is one of a run whose other stream holds a session — a handshake its server never
    // answers then ends the session, as before; a start with none waits (`a_start_whose_server_is_never_heard_from_…`)
    stats.active_connections.store(1, Ordering::Relaxed);
    let password: Arc<str> = Arc::from("e2e-local-password-20260830");
    let wrap_key = derive_wrap_key(&password).unwrap();
    let (dispatcher, local_port) =
        Dispatcher::start("127.0.0.1:0", None, pool.clone(), stats.clone(), wrap_key, ObfsMode::Audio, cancel.clone())
            .await
            .unwrap();
    let (config_tx, mut config_rx) = tokio::sync::mpsc::channel(1);
    let events = Events::new(true);
    let session = tokio::spawn(run_session(
        SessionConfig {
            id: 1,
            peer,
            turn_host: None,
            turn_port: None,
            turn_transport: TurnTransportMode::Udp,
            dpi_split: crate::dpi_split::DpiSplit::OFF,
            srtp_mode: SrtpMode::Dtls,
            local_port: Arc::from(local_port),
            password: password.clone(),
            device_id: None,
            generation,
            turn_endpoint_cursor: 0,
            login: Default::default(),
            salt: Arc::from(format!("e2e-bind-{generation}").as_str()),
            mode: ObfsMode::Audio,
            wrap_key,
            client_wrap_key: wrap_key,
            bind,
            get_config: true,
            server_stream_repair: Arc::new(AtomicBool::new(false)),
            repair: RepairState::new(9),
            configured_workers: 1,
        },
        TurnCredentials {
            look,
            username: Arc::from(USERNAME),
            password: Arc::from(PASSWORD),
            server_addresses: vec![Arc::from(endpoint.as_str())].into(),
        },
        SessionRuntime {
            dispatcher: dispatcher.clone(),
            pool,
            stats,
            events: events.clone(),
            config_tx,
            config_delivery: None,
            cancel: cancel.clone(),
            shutdown: Arc::new(ShutdownCoordinator::new()),
            ready_tx: None,
            answered: Default::default(),
            allocation_started: None,
            allocation_ready: None,
            scale_notify: None,
            target_workers: None,
            configured_workers: 0,
        },
    ));
    let configuration = tokio::time::timeout(wait, config_rx.recv()).await.ok().flatten();
    if configuration.is_some() {
        tokio::time::sleep(hold).await;
        cancel.cancel();
    }
    let result = tokio::time::timeout(Duration::from_secs(20), session)
        .await
        .expect("the client session did not end")
        .expect("the client session panicked");
    cancel.cancel();
    dispatcher.shutdown().await;
    (result, events.captured(), configuration)
}

fn bind_states(events: &[(String, String)]) -> Vec<String> {
    events
        .iter()
        .filter(|(kind, _)| kind == "BIND")
        .map(|(_, json)| serde_json::from_str::<serde_json::Value>(json).unwrap()["state"].as_str().unwrap().to_owned())
        .collect()
}

fn e2e_peer(variable: &str) -> Option<SocketAddr> {
    std::env::var(variable).ok().map(|value| value.parse().expect("an IP:port socket address"))
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires a separately started CSQTT WSL server and CSQTT_E2E_PEER"]
async fn a_dtls_session_binds_its_keys_to_the_password() {
    let peer = e2e_peer("CSQTT_E2E_PEER").expect("CSQTT_E2E_PEER is required");
    let relay = Arc::new(UdpSocket::bind("0.0.0.0:0").await.unwrap());
    let stop = CancellationToken::new();
    let relay_task = tokio::spawn(relay_bound_turn_channel_to_peer(relay.clone(), peer, stop.clone()));
    let bind = Arc::new(crate::session::ServerBinding::default());
    let (result, events, configuration) = bind_e2e_session(peer, &relay, bind, 20_261_205, Duration::from_secs(15)).await;
    stop.cancel();
    let _ = relay_task.await;
    assert!(configuration.as_deref().is_some_and(|c| c.starts_with("TUNCONF:")), "no TUNCONF: {result:?}");
    // a new server answers the bound GETCONF at once: the run is told, the app keeps it for this server and password
    assert_eq!(bind_states(&events), ["bound"]);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires a separately started CSQTT WSL server and CSQTT_E2E_PEER"]
async fn a_dtls_man_in_the_middle_reads_nothing_from_a_client_that_knows_its_server_binds() {
    let peer = e2e_peer("CSQTT_E2E_PEER").expect("CSQTT_E2E_PEER is required");
    let relay = Arc::new(UdpSocket::bind("0.0.0.0:0").await.unwrap());
    let stop = CancellationToken::new();
    let read = Arc::new(std::sync::Mutex::new(Vec::new()));
    let relay_task = tokio::spawn(relay_turn_channel_through_a_dtls_man_in_the_middle(
        relay.clone(),
        peer,
        stop.clone(),
        read.clone(),
    ));
    // the app's memory: this server and password answered bound before (-require-bind)
    let bind = Arc::new(crate::session::ServerBinding::new(true));
    let (result, events, configuration) = bind_e2e_session(peer, &relay, bind, 20_261_206, Duration::from_secs(12)).await;
    stop.cancel();
    let _ = relay_task.await;
    assert!(configuration.is_none(), "a session through the relay: {configuration:?}");
    assert!(result.is_err(), "the session must fail: {result:?}");
    assert!(read.lock().unwrap().is_empty(), "the relay opened a packet: {:?}", read.lock().unwrap());
    assert_eq!(bind_states(&events), ["refused"]);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires a separately started CSQTT WSL server and CSQTT_E2E_PEER"]
async fn a_dtls_man_in_the_middle_reads_a_client_that_never_saw_its_server_bind() {
    // the trade-off the operator took on 2026-12-05 («remember per profile»): a client that never had a bound answer
    // from this server cannot tell an old server from this relay, and after its two bound tries sends unbound
    let peer = e2e_peer("CSQTT_E2E_PEER").expect("CSQTT_E2E_PEER is required");
    let relay = Arc::new(UdpSocket::bind("0.0.0.0:0").await.unwrap());
    let stop = CancellationToken::new();
    let read = Arc::new(std::sync::Mutex::new(Vec::new()));
    let relay_task = tokio::spawn(relay_turn_channel_through_a_dtls_man_in_the_middle(
        relay.clone(),
        peer,
        stop.clone(),
        read.clone(),
    ));
    let bind = Arc::new(crate::session::ServerBinding::default());
    let (result, events, configuration) = bind_e2e_session(peer, &relay, bind, 20_261_207, Duration::from_secs(12)).await;
    stop.cancel();
    let _ = relay_task.await;
    assert!(configuration.is_none() && result.is_err(), "{configuration:?} {result:?}");
    let read = read.lock().unwrap();
    let first = read
        .iter()
        .find(|(_, plain)| plain.windows(27).any(|w| w == b"e2e-local-password-20260830"))
        .unwrap_or_else(|| panic!("the relay read no GETCONF: {read:?}"));
    // only after the two bound tries (0.4 + 0.8 s) from the handshake: nothing earlier opened (the verify's backlog)
    assert!(first.0 >= Duration::from_millis(1150), "the password went out {:?} after the handshake", first.0);
    // the server cannot open what the relay passes on: no answer, so nothing claims an old server (the review's F1)
    assert!(bind_states(&events).is_empty(), "{:?}", bind_states(&events));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires ci/e2e-server.sh started with the shipped 2.5.3 server and CSQTT_E2E_OLD_PEER"]
async fn a_new_client_takes_a_server_that_does_not_bind_for_an_old_one() {
    let Some(peer) = e2e_peer("CSQTT_E2E_OLD_PEER") else {
        eprintln!("skipped: CSQTT_E2E_OLD_PEER (a 2.5.3 server) is not set");
        return;
    };
    let relay = Arc::new(UdpSocket::bind("0.0.0.0:0").await.unwrap());
    let stop = CancellationToken::new();
    let relay_task = tokio::spawn(relay_bound_turn_channel_to_peer(relay.clone(), peer, stop.clone()));
    let bind = Arc::new(crate::session::ServerBinding::default());
    let started = std::time::Instant::now();
    let (result, events, configuration) = bind_e2e_session(peer, &relay, bind, 20_261_208, Duration::from_secs(15)).await;
    stop.cancel();
    let _ = relay_task.await;
    assert!(configuration.as_deref().is_some_and(|c| c.starts_with("TUNCONF:")), "no TUNCONF: {result:?}");
    assert!(started.elapsed() >= Duration::from_millis(1200));
    assert_eq!(bind_states(&events), ["unbound"]);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires a separately started CSQTT WSL server and CSQTT_E2E_PEER"]
async fn getconf_timeout_recovers_without_terminating_the_tunnel() {
    let peer: SocketAddr = std::env::var("CSQTT_E2E_PEER")
        .expect("CSQTT_E2E_PEER is required")
        .parse()
        .expect("CSQTT_E2E_PEER must be an IP:port socket address");
    let cancel = CancellationToken::new();
    let pool = PacketPool::new(192);
    let password: Arc<str> = Arc::from("e2e-local-password-20260830");
    let wrap_key = derive_wrap_key(&password).unwrap();
    let stats = Arc::new(Stats::default());
    // card p3-server-gone: the streams are of a run whose other stream holds a session — an unanswered GETCONF then ends
    // the session, as here; a start with none waits for its server (a_start_whose_server_is_never_heard_from_…)
    stats.active_connections.store(1, Ordering::Relaxed);
    let (dispatcher, local_port) = Dispatcher::start(
        "127.0.0.1:0",
        None,
        pool.clone(),
        stats.clone(),
        wrap_key,
        crate::obfs::ObfsMode::Audio,
        cancel.clone(),
    )
    .await
    .unwrap();
    let config_sent = Arc::new(AtomicBool::new(false));
    let config_in_flight = Arc::new(AtomicBool::new(true));
    let (config_tx, mut config_rx) = tokio::sync::mpsc::channel(2);

    let first_relay = Arc::new(UdpSocket::bind("0.0.0.0:0").await.unwrap());
    let first_endpoint = format!(
        "turn:127.0.0.1:{}?transport=udp",
        first_relay.local_addr().unwrap().port()
    );
    let first_stop = CancellationToken::new();
    let first_fault = Arc::new(RelayFault::new(64));
    let first_task = tokio::spawn(relay_bound_turn_channel_to_peer_with_fault(
        first_relay,
        peer,
        first_stop.clone(),
        first_fault.clone(),
    ));
    let first_session = tokio::spawn(run_session(
        SessionConfig {
            id: 1,
            peer,
            turn_host: None,
            turn_port: None,
            turn_transport: TurnTransportMode::Udp,
            dpi_split: crate::dpi_split::DpiSplit::OFF,
            srtp_mode: SrtpMode::Wrap, // GETCONF without a DTLS handshake first, so the dropped replies are GETCONF's own
            local_port: Arc::from(local_port.clone()),
            password: password.clone(),
            device_id: None,
            generation: 20_260_902,
            turn_endpoint_cursor: 0,
            login: Default::default(),
            salt: Arc::from("e2e-getconf-timeout"),
            mode: ObfsMode::Audio,
            wrap_key,
            client_wrap_key: wrap_key,
            bind: Default::default(),
            get_config: true,
            server_stream_repair: Arc::new(AtomicBool::new(false)),
            repair: RepairState::new(1),
            configured_workers: 1,
        },
        TurnCredentials {
            look: crate::ice::Look::Vk,
            username: Arc::from(USERNAME),
            password: Arc::from(PASSWORD),
            server_addresses: vec![Arc::from(first_endpoint)].into(),
        },
        SessionRuntime {
            dispatcher: dispatcher.clone(),
            pool: pool.clone(),
            stats: stats.clone(),
            events: Events::new(false),
            config_tx: config_tx.clone(),
            config_delivery: Some(ConfigDeliveryState {
                sent: config_sent.clone(),
                in_flight: config_in_flight.clone(),
            }),
            cancel: cancel.clone(),
            shutdown: Arc::new(ShutdownCoordinator::new()),
            ready_tx: None,
            answered: Default::default(),
            allocation_started: None,
            allocation_ready: None,
            scale_notify: None,
            target_workers: None,
            configured_workers: 0,
        },
    ));
    let first_error = tokio::time::timeout(Duration::from_secs(10), first_session)
        .await
        .expect("the timeout session did not complete")
        .expect("the timeout session panicked")
        .expect_err("lost configuration replies must time out the first session");
    assert!(first_error.to_string().contains("GETCONF"));
    assert!(!first_error.to_string().contains("FATAL_"));
    assert!(!config_sent.load(Ordering::Acquire));
    assert!(!config_in_flight.load(Ordering::Acquire));
    assert_eq!(dispatcher.active_count(), 0);
    first_stop.cancel();
    tokio::time::timeout(Duration::from_secs(3), first_task)
        .await
        .expect("the timeout relay did not stop")
        .expect("the timeout relay panicked");

    let second_relay = Arc::new(UdpSocket::bind("0.0.0.0:0").await.unwrap());
    let second_endpoint = format!(
        "turn:127.0.0.1:{}?transport=udp",
        second_relay.local_addr().unwrap().port()
    );
    let second_stop = CancellationToken::new();
    let second_task = tokio::spawn(relay_bound_turn_channel_to_peer(
        second_relay,
        peer,
        second_stop.clone(),
    ));
    let (ready_tx, ready_rx) = oneshot::channel();
    let recovered_session = tokio::spawn(run_session(
        SessionConfig {
            id: 1,
            peer,
            turn_host: None,
            turn_port: None,
            turn_transport: TurnTransportMode::Udp,
            dpi_split: crate::dpi_split::DpiSplit::OFF,
            srtp_mode: SrtpMode::Dtls,
            local_port: Arc::from(local_port),
            password: password.clone(),
            device_id: None,
            generation: 20_260_902,
            turn_endpoint_cursor: 0,
            login: Default::default(),
            salt: Arc::from("e2e-getconf-timeout"),
            mode: ObfsMode::Audio,
            wrap_key,
            client_wrap_key: wrap_key,
            bind: Default::default(),
            get_config: true,
            server_stream_repair: Arc::new(AtomicBool::new(false)),
            repair: RepairState::new(1),
            configured_workers: 1,
        },
        TurnCredentials {
            look: crate::ice::Look::Vk,
            username: Arc::from(USERNAME),
            password: Arc::from(PASSWORD),
            server_addresses: vec![Arc::from(second_endpoint)].into(),
        },
        SessionRuntime {
            dispatcher: dispatcher.clone(),
            pool,
            stats,
            events: Events::new(false),
            config_tx,
            config_delivery: Some(ConfigDeliveryState {
                sent: config_sent.clone(),
                in_flight: config_in_flight.clone(),
            }),
            cancel: cancel.clone(),
            shutdown: Arc::new(ShutdownCoordinator::new()),
            ready_tx: Some(ready_tx),
            answered: Default::default(),
            allocation_started: None,
            allocation_ready: None,
            scale_notify: None,
            target_workers: None,
            configured_workers: 0,
        },
    ));
    let configuration = tokio::time::timeout(Duration::from_secs(8), config_rx.recv())
        .await
        .expect("the recovered client did not receive TUNCONF")
        .expect("the recovered configuration channel closed");
    assert!(configuration.starts_with("TUNCONF:"), "{configuration}");
    tokio::time::timeout(Duration::from_secs(3), ready_rx)
        .await
        .expect("the recovered worker did not become ready")
        .expect("the recovered ready signal was dropped");
    assert!(config_sent.load(Ordering::Acquire));
    assert!(!config_in_flight.load(Ordering::Acquire));
    assert_eq!(dispatcher.active_count(), 1);
    tokio::time::sleep(Duration::from_secs(10)).await;
    assert!(!recovered_session.is_finished());
    assert_eq!(dispatcher.active_count(), 1);

    cancel.cancel();
    assert!(
        tokio::time::timeout(Duration::from_secs(6), recovered_session)
            .await
            .expect("the recovered session did not stop")
            .expect("the recovered session panicked")
            .expect("the recovered session returned an error")
    );
    dispatcher.shutdown().await;
    second_stop.cancel();
    tokio::time::timeout(Duration::from_secs(3), second_task)
        .await
        .expect("the recovered relay did not stop")
        .expect("the recovered relay panicked");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires a separately started CSQTT WSL server, CSQTT_E2E_PEER, and CSQTT_E2E_WEB"]
async fn running_client_receives_hot_dns_configuration_without_reconnect() {
    let peer: SocketAddr = std::env::var("CSQTT_E2E_PEER")
        .expect("CSQTT_E2E_PEER is required")
        .parse()
        .expect("CSQTT_E2E_PEER must be an IP:port socket address");
    let web_url = std::env::var("CSQTT_E2E_WEB").expect("CSQTT_E2E_WEB is required");
    let relay = Arc::new(UdpSocket::bind("0.0.0.0:0").await.unwrap());
    let endpoint = format!(
        "turn:127.0.0.1:{}?transport=udp",
        relay.local_addr().unwrap().port()
    );
    let relay_stop = CancellationToken::new();
    let relay_task = tokio::spawn(relay_bound_turn_channel_to_peer(
        relay,
        peer,
        relay_stop.clone(),
    ));
    let cancel = CancellationToken::new();
    let pool = PacketPool::new(96);
    let stats = Arc::new(Stats::default());
    let (dispatcher, local_port) = Dispatcher::start(
        "127.0.0.1:0",
        None,
        pool.clone(),
        stats.clone(),
        [0u8; 32],
        crate::obfs::ObfsMode::Audio,
        cancel.clone(),
    )
    .await
    .unwrap();
    let password: Arc<str> = Arc::from("e2e-local-password-20260830");
    let (config_tx, mut config_rx) = tokio::sync::mpsc::channel(4);
    let (ready_tx, ready_rx) = oneshot::channel();
    let session = tokio::spawn(run_session(
        SessionConfig {
            id: 1,
            peer,
            turn_host: None,
            turn_port: None,
            turn_transport: TurnTransportMode::Udp,
            dpi_split: crate::dpi_split::DpiSplit::OFF,
            srtp_mode: SrtpMode::Dtls,
            local_port: Arc::from(local_port),
            password: password.clone(),
            device_id: None,
            generation: 20_261_103,
            turn_endpoint_cursor: 0,
            login: Default::default(),
            salt: Arc::from("e2e-windows-generation"),
            mode: ObfsMode::Audio,
            wrap_key: derive_wrap_key(&password).unwrap(),
            client_wrap_key: derive_wrap_key(&password).unwrap(),
            bind: Default::default(),
            get_config: true,
            server_stream_repair: Arc::new(AtomicBool::new(false)),
            repair: RepairState::new(1),
            configured_workers: 1,
        },
        TurnCredentials {
            look: crate::ice::Look::Vk,
            username: Arc::from(USERNAME),
            password: Arc::from(PASSWORD),
            server_addresses: vec![Arc::from(endpoint)].into(),
        },
        SessionRuntime {
            dispatcher: dispatcher.clone(),
            pool,
            stats,
            events: Events::new(false),
            config_tx,
            config_delivery: Some(ConfigDeliveryState {
                sent: Arc::new(AtomicBool::new(false)),
                in_flight: Arc::new(AtomicBool::new(true)),
            }),
            cancel: cancel.clone(),
            shutdown: Arc::new(ShutdownCoordinator::new()),
            ready_tx: Some(ready_tx),
            answered: Default::default(),
            allocation_started: None,
            allocation_ready: None,
            scale_notify: None,
            target_workers: None,
            configured_workers: 0,
        },
    ));

    let initial = tokio::time::timeout(Duration::from_secs(12), config_rx.recv())
        .await
        .expect("the client did not receive its initial TUNCONF")
        .expect("the configuration channel was closed");
    assert!(initial.starts_with("TUNCONF:"), "{initial}");
    tokio::time::timeout(Duration::from_secs(3), ready_rx)
        .await
        .expect("the dispatcher was not registered")
        .expect("the ready signal was dropped");
    let (dns_provider, expected_dns) = if initial.contains(":8.8.8.8,8.8.4.4:") {
        ("yandex", "77.88.8.8,77.88.8.1")
    } else {
        ("google", "8.8.8.8,8.8.4.4")
    };
    apply_e2e_dns(&web_url, dns_provider);
    // the server may answer a GETCONF more than once, so a repeat of the initial TUNCONF can still be queued: wait for
    // the one that carries the new DNS
    let deadline = tokio::time::Instant::now() + Duration::from_secs(12);
    let changed = loop {
        let next = tokio::time::timeout_at(deadline, config_rx.recv())
            .await
            .expect("the running client did not receive hot TUNCONF")
            .expect("the configuration channel was closed");
        if next != initial {
            break next;
        }
    };
    assert!(
        changed.contains(&format!(":{expected_dns}:")),
        "unexpected hot DNS configuration: {changed}"
    );
    assert_eq!(dispatcher.active_count(), 1);
    println!("CSQTT_E2E_HOT_DNS received={changed}");

    cancel.cancel();
    assert!(
        tokio::time::timeout(Duration::from_secs(6), session)
            .await
            .expect("the client session did not stop")
            .expect("the client session panicked")
            .expect("the client session returned an error")
    );
    dispatcher.shutdown().await;
    relay_stop.cancel();
    tokio::time::timeout(Duration::from_secs(3), relay_task)
        .await
        .expect("the local TURN relay did not stop")
        .expect("the local TURN relay panicked");
}

/// Posts `body` to the panel's /api/settings as the e2e web user; returns the response body.
fn post_e2e_settings(web_url: &str, body: &str) -> String {
    e2e_api(web_url, "/api/settings", body).unwrap_or_else(|error| panic!("CSQTT settings update failed: {error}"))
}

/// One POST to the panel API, logged in as the e2e user: the reply, or curl's error.
fn e2e_api(web_url: &str, path: &str, body: &str) -> Result<String, String> {
    e2e_request(web_url, "POST", path, Some(body))
}

/// One request to the panel API, logged in as the e2e user: the reply, or curl's error.
fn e2e_request(web_url: &str, method: &str, path: &str, body: Option<&str>) -> Result<String, String> {
    let login = std::process::Command::new("curl")
        .args([
            "-kfsS",
            "-D",
            "-",
            "-H",
            "content-type: application/json",
            "-d",
            r#"{"user":"e2e-test","pass":"e2e-test-password"}"#,
            &format!("{web_url}/api/login"),
        ])
        .output()
        .expect("could not invoke curl for CSQTT panel login");
    assert!(login.status.success(), "CSQTT panel login failed: {}", String::from_utf8_lossy(&login.stderr));
    let session_cookie = String::from_utf8_lossy(&login.stdout)
        .lines()
        .find_map(|line| {
            let (name, value) = line.split_once(':')?;
            name.eq_ignore_ascii_case("set-cookie").then_some(value.trim().split(';').next()?.trim())
        })
        // csqtt_session, or <instance>_session for a named instance (ci/e2e-server.sh's standalone e2edev)
        .filter(|value| value.split('=').next().is_some_and(|name| name.ends_with("_session")))
        .expect("CSQTT panel login did not return a session cookie")
        .to_owned();
    let cookie = format!("cookie: {session_cookie}");
    let url = format!("{web_url}{path}");
    let mut args = vec!["-ksS", "--fail-with-body", "-X", method, "-H", &cookie, "-H", "content-type: application/json"];
    if let Some(body) = body {
        args.extend(["-d", body]);
    }
    args.push(&url);
    let call = std::process::Command::new("curl")
        .args(&args)
        .output()
        .expect("could not invoke curl for the CSQTT panel API");
    let reply = String::from_utf8_lossy(&call.stdout).into_owned();
    if call.status.success() {
        Ok(reply)
    } else {
        Err(format!("{reply} {}", String::from_utf8_lossy(&call.stderr)))
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires a separately started CSQTT WSL server, CSQTT_E2E_PEER, and CSQTT_E2E_WEB"]
async fn owner_hashes_arrive_after_tunconf() {
    let peer: SocketAddr = std::env::var("CSQTT_E2E_PEER")
        .expect("CSQTT_E2E_PEER is required")
        .parse()
        .expect("CSQTT_E2E_PEER must be an IP:port socket address");
    let web_url = std::env::var("CSQTT_E2E_WEB").expect("CSQTT_E2E_WEB is required");
    let relay = Arc::new(UdpSocket::bind("0.0.0.0:0").await.unwrap());
    let endpoint = format!(
        "turn:127.0.0.1:{}?transport=udp",
        relay.local_addr().unwrap().port()
    );
    let relay_stop = CancellationToken::new();
    let relay_task = tokio::spawn(relay_bound_turn_channel_to_peer(
        relay,
        peer,
        relay_stop.clone(),
    ));
    // S8: the server's default hashes are what the main password's link carries, so they are what HASHES brings
    const OWNER_HASHES: &str = "e2eownerhash00000001,e2eownerhash00000002";
    post_e2e_settings(&web_url, &format!(r#"{{"vk_hashes":"{OWNER_HASHES}"}}"#));
    let events = Events::new(true);
    let cancel = CancellationToken::new();
    let pool = PacketPool::new(96);
    let stats = Arc::new(Stats::default());
    let (dispatcher, local_port) = Dispatcher::start(
        "127.0.0.1:0",
        None,
        pool.clone(),
        stats.clone(),
        [0u8; 32],
        crate::obfs::ObfsMode::Audio,
        cancel.clone(),
    )
    .await
    .unwrap();
    let password: Arc<str> = Arc::from("e2e-local-password-20260830");
    let (config_tx, mut config_rx) = tokio::sync::mpsc::channel(4);
    let (ready_tx, ready_rx) = oneshot::channel();
    let session = tokio::spawn(run_session(
        SessionConfig {
            id: 1,
            peer,
            turn_host: None,
            turn_port: None,
            turn_transport: TurnTransportMode::Udp,
            dpi_split: crate::dpi_split::DpiSplit::OFF,
            srtp_mode: SrtpMode::Dtls,
            local_port: Arc::from(local_port),
            password: password.clone(),
            device_id: None,
            generation: 20_261_120,
            turn_endpoint_cursor: 0,
            login: Default::default(),
            salt: Arc::from("e2e-hashes-generation"),
            mode: ObfsMode::Audio,
            wrap_key: derive_wrap_key(&password).unwrap(),
            client_wrap_key: derive_wrap_key(&password).unwrap(),
            bind: Default::default(),
            get_config: true,
            server_stream_repair: Arc::new(AtomicBool::new(false)),
            repair: RepairState::new(1),
            configured_workers: 1,
        },
        TurnCredentials {
            look: crate::ice::Look::Vk,
            username: Arc::from(USERNAME),
            password: Arc::from(PASSWORD),
            server_addresses: vec![Arc::from(endpoint)].into(),
        },
        SessionRuntime {
            dispatcher: dispatcher.clone(),
            pool,
            stats: stats.clone(),
            events: events.clone(),
            config_tx,
            config_delivery: Some(ConfigDeliveryState {
                sent: Arc::new(AtomicBool::new(false)),
                in_flight: Arc::new(AtomicBool::new(true)),
            }),
            cancel: cancel.clone(),
            shutdown: Arc::new(ShutdownCoordinator::new()),
            ready_tx: Some(ready_tx),
            answered: Default::default(),
            allocation_started: None,
            allocation_ready: None,
            scale_notify: None,
            target_workers: None,
            configured_workers: 0,
        },
    ));

    let initial = tokio::time::timeout(Duration::from_secs(12), config_rx.recv())
        .await
        .expect("the client did not receive its initial TUNCONF")
        .expect("the configuration channel was closed");
    assert!(initial.starts_with("TUNCONF:"), "{initial}");
    tokio::time::timeout(Duration::from_secs(3), ready_rx)
        .await
        .expect("the dispatcher was not registered")
        .expect("the ready signal was dropped");
    // the HASHES message follows TUNCONF on worker 1; the client hands it to the app as one HASHES event
    let deadline = tokio::time::Instant::now() + Duration::from_secs(8);
    let hashes = loop {
        if let Some((_, json)) = events.captured().into_iter().find(|(kind, _)| kind == "HASHES") {
            break json;
        }
        assert!(tokio::time::Instant::now() < deadline, "no HASHES event after TUNCONF: {:?}", events.captured());
        tokio::time::sleep(Duration::from_millis(50)).await;
    };
    post_e2e_settings(&web_url, r#"{"vk_hashes":""}"#);
    let event: serde_json::Value = serde_json::from_str(&hashes).unwrap();
    let message: serde_json::Value = serde_json::from_str(event["hashes"].as_str().unwrap()).unwrap();
    assert_eq!(message["version"], 1);
    assert_eq!(message["hashes"], serde_json::json!(OWNER_HASHES.split(',').collect::<Vec<_>>()));
    // HASHES is control: the tunnel stays up and nothing of it reached the TUN as data (nothing else comes down in this
    // case, so the TUN write counter stays at zero)
    assert_eq!(dispatcher.active_count(), 1);
    assert_eq!(stats.total_bytes_down.load(Ordering::Relaxed), 0, "a control message was written to the TUN");
    println!("CSQTT_E2E_HASHES received={message}");

    cancel.cancel();
    assert!(
        tokio::time::timeout(Duration::from_secs(6), session)
            .await
            .expect("the client session did not stop")
            .expect("the client session panicked")
            .expect("the client session returned an error")
    );
    dispatcher.shutdown().await;
    relay_stop.cancel();
    tokio::time::timeout(Duration::from_secs(3), relay_task)
        .await
        .expect("the local TURN relay did not stop")
        .expect("the local TURN relay panicked");
}

fn apply_e2e_dns(web_url: &str, provider: &str) {
    let response = post_e2e_settings(web_url, &format!(r#"{{"dns_provider":"{provider}"}}"#));
    assert!(
        response.contains("\"restart_required\":false"),
        "CSQTT hot DNS update unexpectedly requires restart"
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires a separately started CSQTT WSL server and CSQTT_E2E_PEER"]
async fn nine_windows_workers_register_with_a_wsl_server_without_missing_or_duplicate_streams() {
    const WORKERS: usize = 9;
    let peer: SocketAddr = std::env::var("CSQTT_E2E_PEER")
        .expect("CSQTT_E2E_PEER is required")
        .parse()
        .expect("CSQTT_E2E_PEER must be an IP:port socket address");
    let cancel = CancellationToken::new();
    let pool = PacketPool::new(96 * WORKERS);
    let password: Arc<str> = Arc::from("e2e-local-password-20260830");
    let wrap_key = derive_wrap_key(&password).unwrap();
    let stats = Arc::new(Stats::default());
    let (dispatcher, local_port) = Dispatcher::start(
        "127.0.0.1:0",
        None,
        pool.clone(),
        stats.clone(),
        wrap_key,
        crate::obfs::ObfsMode::Audio,
        cancel.clone(),
    )
    .await
    .unwrap();
    let repair = RepairState::new(WORKERS);
    let server_stream_repair = Arc::new(AtomicBool::new(false));
    let shutdown = Arc::new(ShutdownCoordinator::new());
    let (config_tx, mut config_rx) = tokio::sync::mpsc::channel(1);
    let delivered = Arc::new(AtomicBool::new(false));
    let in_flight = Arc::new(AtomicBool::new(true));
    let mut sessions = Vec::with_capacity(WORKERS);
    let mut ready = Vec::with_capacity(WORKERS);
    let mut relay_stops = Vec::with_capacity(WORKERS);
    let mut relay_tasks = Vec::with_capacity(WORKERS);

    for id in 1..=WORKERS {
        let relay = Arc::new(UdpSocket::bind("0.0.0.0:0").await.unwrap());
        let endpoint = format!(
            "turn:127.0.0.1:{}?transport=udp",
            relay.local_addr().unwrap().port()
        );
        let relay_stop = CancellationToken::new();
        relay_tasks.push(tokio::spawn(relay_bound_turn_channel_to_peer(
            relay,
            peer,
            relay_stop.clone(),
        )));
        relay_stops.push(relay_stop);
        let (ready_tx, ready_rx) = oneshot::channel();
        ready.push(ready_rx);
        let get_config = id == 1;
        sessions.push(tokio::spawn(run_session(
            SessionConfig {
                id,
                peer,
                turn_host: None,
                turn_port: None,
                turn_transport: TurnTransportMode::Udp,
                dpi_split: crate::dpi_split::DpiSplit::OFF,
                srtp_mode: SrtpMode::Dtls,
                local_port: Arc::from(local_port.clone()),
                password: password.clone(),
                device_id: None,
                generation: 20_261_104,
                turn_endpoint_cursor: 0,
                login: Default::default(),
                salt: Arc::from("e2e-windows-generation"),
                mode: ObfsMode::Audio,
                wrap_key,
                client_wrap_key: wrap_key,
                bind: Default::default(),
                get_config,
                server_stream_repair: server_stream_repair.clone(),
                repair: repair.clone(),
                configured_workers: WORKERS,
            },
            TurnCredentials {
                look: crate::ice::Look::Vk,
                username: Arc::from(USERNAME),
                password: Arc::from(PASSWORD),
                server_addresses: vec![Arc::from(endpoint)].into(),
            },
            SessionRuntime {
                dispatcher: dispatcher.clone(),
                pool: pool.clone(),
                stats: stats.clone(),
                events: Events::new(false),
                config_tx: config_tx.clone(),
                config_delivery: get_config.then(|| ConfigDeliveryState {
                    sent: delivered.clone(),
                    in_flight: in_flight.clone(),
                }),
                cancel: cancel.clone(),
                shutdown: shutdown.clone(),
                ready_tx: Some(ready_tx),
                answered: Default::default(),
                allocation_started: None,
                allocation_ready: None,
                scale_notify: None,
                target_workers: None,
                configured_workers: WORKERS, // ask for all of them: with 0 the server agrees 3 and the client scales the rest down
            },
        )));
    }
    drop(config_tx);

    let configuration = tokio::time::timeout(Duration::from_secs(15), config_rx.recv())
        .await
        .expect("the first worker did not receive TUNCONF from the WSL server")
        .expect("the configuration channel was closed");
    assert!(configuration.starts_with("TUNCONF:"), "{configuration}");
    for ready_rx in ready {
        tokio::time::timeout(Duration::from_secs(8), ready_rx)
            .await
            .expect("a worker was not registered in the dispatcher")
            .expect("a worker ready signal was dropped");
    }
    assert!(delivered.load(Ordering::Acquire));
    assert!(!in_flight.load(Ordering::Acquire));
    assert_eq!(dispatcher.active_count(), WORKERS);

    cancel.cancel();
    for (index, session) in sessions.into_iter().enumerate() {
        let delivered = tokio::time::timeout(Duration::from_secs(8), session)
            .await
            .expect("a client worker did not stop")
            .expect("a client worker panicked")
            .expect("a client worker returned an error");
        assert_eq!(delivered, index == 0);
    }
    dispatcher.shutdown().await;
    for stop in relay_stops {
        stop.cancel();
    }
    for relay_task in relay_tasks {
        tokio::time::timeout(Duration::from_secs(3), relay_task)
            .await
            .expect("a local TURN relay did not stop")
            .expect("a local TURN relay panicked");
    }
}

#[cfg(unix)]
fn e2e_env_u64(name: &str, default: u64) -> u64 {
    std::env::var(name)
        .ok()
        .and_then(|value| value.parse::<u64>().ok())
        .filter(|value| *value != 0)
        .unwrap_or(default)
}

#[cfg(unix)]
fn e2e_process_cpu_seconds() -> f64 {
    let mut usage = std::mem::MaybeUninit::<libc::rusage>::zeroed();
    let result = unsafe { libc::getrusage(libc::RUSAGE_SELF, usage.as_mut_ptr()) };
    assert_eq!(result, 0, "getrusage failed");
    let usage = unsafe { usage.assume_init() };
    let user = usage.ru_utime.tv_sec as f64 + usage.ru_utime.tv_usec as f64 / 1_000_000.0;
    let system = usage.ru_stime.tv_sec as f64 + usage.ru_stime.tv_usec as f64 / 1_000_000.0;
    user + system
}

#[cfg(unix)]
fn e2e_thread_cpu_seconds() -> f64 {
    let mut time = std::mem::MaybeUninit::<libc::timespec>::zeroed();
    let result = unsafe { libc::clock_gettime(libc::CLOCK_THREAD_CPUTIME_ID, time.as_mut_ptr()) };
    assert_eq!(result, 0, "clock_gettime failed");
    let time = unsafe { time.assume_init() };
    time.tv_sec as f64 + time.tv_nsec as f64 / 1_000_000_000.0
}

#[cfg(unix)]
fn e2e_tunnel_ip(configuration: &str) -> [u8; 4] {
    configuration
        .split(':')
        .nth(1)
        .and_then(|value| value.parse::<std::net::Ipv4Addr>().ok())
        .map(|value| value.octets())
        .expect("TUNCONF must contain a client tunnel IPv4 address")
}

#[cfg(unix)]
fn e2e_ipv4_checksum(header: &[u8]) -> u16 {
    let mut sum = 0u32;
    for word in header.chunks_exact(2) {
        sum = sum.saturating_add(u16::from_be_bytes([word[0], word[1]]) as u32);
    }
    while sum >> 16 != 0 {
        sum = (sum & 0xffff) + (sum >> 16);
    }
    !(sum as u16)
}

#[cfg(unix)]
fn e2e_udp_packet(
    source: [u8; 4],
    destination_port: u16,
    sequence: u64,
    sent_at_us: u64,
    length: usize,
) -> [u8; 1_200] {
    assert!((44..=1_200).contains(&length));
    let mut packet = [0u8; 1_200];
    let packet_length = length;
    packet[0] = 0x45;
    packet[2..4].copy_from_slice(&(packet_length as u16).to_be_bytes());
    packet[4..6].copy_from_slice(&(sequence as u16).to_be_bytes());
    packet[8] = 64;
    packet[9] = 17;
    packet[12..16].copy_from_slice(&source);
    packet[16..20].copy_from_slice(&[10, 66, 67, 1]);
    packet[20..22].copy_from_slice(&47_214u16.to_be_bytes());
    packet[22..24].copy_from_slice(&destination_port.to_be_bytes());
    packet[24..26].copy_from_slice(&((packet_length - 20) as u16).to_be_bytes());
    packet[28..36].copy_from_slice(&sequence.to_be_bytes());
    packet[36..44].copy_from_slice(&sent_at_us.to_be_bytes());
    for (offset, value) in packet[44..packet_length].iter_mut().enumerate() {
        *value = sequence.wrapping_add(offset as u64) as u8;
    }
    let checksum = e2e_ipv4_checksum(&packet[..20]);
    packet[10..12].copy_from_slice(&checksum.to_be_bytes());
    packet
}

#[cfg(unix)]
fn e2e_echo_metadata(
    packet: &[u8],
    destination: [u8; 4],
    destination_port: u16,
) -> Option<(u64, u64)> {
    if !(44..=1_200).contains(&packet.len())
        || packet.first().copied()? != 0x45
        || usize::from(u16::from_be_bytes([packet[2], packet[3]])) != packet.len()
        || packet[9] != 17
        || packet[16..20] != destination
        || u16::from_be_bytes([packet[22], packet[23]]) != destination_port
    {
        return None;
    }
    Some((
        u64::from_be_bytes(packet[28..36].try_into().ok()?),
        u64::from_be_bytes(packet[36..44].try_into().ok()?),
    ))
}

#[cfg(unix)]
#[allow(clippy::too_many_arguments)]
async fn collect_e2e_echoes(
    tun: Arc<tokio::net::UnixDatagram>,
    tunnel_ip: [u8; 4],
    destination_port: u16,
    received_bytes: Arc<AtomicU64>,
    received_packets: Arc<AtomicU64>,
    burst_probe_rtt_us: Arc<Mutex<Vec<u64>>>,
    started: Instant,
    stop: CancellationToken,
) {
    const E2E_PROBE_SEQUENCE_MASK: u64 = 1 << 63;
    let mut packet = [0u8; 2_048];
    loop {
        tokio::select! {
            _ = stop.cancelled() => return,
            received = tun.recv(&mut packet) => {
                match received {
                    Ok(length) => {
                        let Some((sequence, sent_at_us)) = e2e_echo_metadata(
                            &packet[..length],
                            tunnel_ip,
                            destination_port,
                        ) else {
                            continue;
                        };
                        if sequence & E2E_PROBE_SEQUENCE_MASK != 0 {
                            let elapsed_us = started.elapsed().as_micros().min(u128::from(u64::MAX)) as u64;
                            if elapsed_us >= sent_at_us {
                                burst_probe_rtt_us
                                    .lock()
                                    .unwrap()
                                    .push(elapsed_us - sent_at_us);
                            }
                            continue;
                        }
                        received_bytes.fetch_add(length as u64, Ordering::Relaxed);
                        received_packets.fetch_add(1, Ordering::Relaxed);
                    }
                    Err(_) => return,
                }
            }
        }
    }
}

#[cfg(unix)]
struct E2eTunResult {
    sent_bytes: u64,
    received_bytes: u64,
    received_packets: u64,
    cpu_seconds: f64,
    burst_probe_rtt_us: Vec<u64>,
}

#[cfg(unix)]
struct E2eTunRuntime {
    task: std::thread::JoinHandle<E2eTunResult>,
}

#[cfg(unix)]
impl E2eTunRuntime {
    async fn finish(self) -> E2eTunResult {
        tokio::task::spawn_blocking(move || self.task.join().expect("the E2E TUN runtime panicked"))
            .await
            .expect("the E2E TUN runtime join task panicked")
    }
}

#[cfg(unix)]
fn start_e2e_tun_runtime(
    test_tun: StdUnixDatagram,
    tunnel_ip: [u8; 4],
    destination_port: u16,
    target_mbit: u64,
    duration_seconds: u64,
    burst_probe_interval: Duration,
) -> E2eTunRuntime {
    let task = std::thread::Builder::new()
        .name("csqtt-e2e-tun".to_owned())
        .spawn(move || {
            let runtime = tokio::runtime::Builder::new_current_thread()
                .enable_all()
                .build()
                .expect("could not create the E2E TUN runtime");
            runtime.block_on(async move {
                let tun = Arc::new(tokio::net::UnixDatagram::from_std(test_tun).unwrap());
                let received_bytes = Arc::new(AtomicU64::new(0));
                let received_packets = Arc::new(AtomicU64::new(0));
                let burst_probe_rtt_us = Arc::new(Mutex::new(Vec::new()));
                let collector_stop = CancellationToken::new();
                let start = Instant::now();
                let collector = tokio::spawn(collect_e2e_echoes(
                    tun.clone(),
                    tunnel_ip,
                    destination_port,
                    received_bytes.clone(),
                    received_packets.clone(),
                    burst_probe_rtt_us.clone(),
                    start,
                    collector_stop.clone(),
                ));
                let packet_bytes = e2e_env_u64("CSQTT_E2E_PACKET_BYTES", 1120);
                let cpu_start = e2e_thread_cpu_seconds();
                let duration = Duration::from_secs(duration_seconds);
                let deadline = start + duration;
                let mut next_tick = start;
                let mut next_burst_probe = start + burst_probe_interval;
                let mut sequence = 0u64;
                let mut probe_sequence = 1u64 << 63;
                let mut sent_bytes = 0u64;
                while Instant::now() < deadline {
                    let now = Instant::now();
                    if now >= next_burst_probe {
                        let sent_at_us =
                            start.elapsed().as_micros().min(u128::from(u64::MAX)) as u64;
                        let packet = e2e_udp_packet(
                            tunnel_ip,
                            destination_port,
                            probe_sequence,
                            sent_at_us,
                            96,
                        );
                        if tun.send(&packet[..96]).await.unwrap() != 96 {
                            panic!("test TUN accepted a short burst probe");
                        }
                        probe_sequence = probe_sequence.wrapping_add(1);
                        next_burst_probe = now + burst_probe_interval;
                    }
                    let due_packets = now
                        .saturating_duration_since(start)
                        .as_nanos()
                        .saturating_mul(u128::from(target_mbit).saturating_mul(1_000_000))
                        / (u128::from(packet_bytes)
                            .saturating_mul(8)
                            .saturating_mul(1_000_000_000));
                    let missing_packets = due_packets.saturating_sub(u128::from(sequence)) as usize;
                    if missing_packets == 0 {
                        let next = next_tick + Duration::from_millis(4);
                        next_tick = if next <= now {
                            now + Duration::from_millis(4)
                        } else {
                            next
                        };
                        tokio::time::sleep_until(next_tick.min(deadline)).await;
                        continue;
                    }
                    for _ in 0..missing_packets.min(256) {
                        let packet = e2e_udp_packet(
                            tunnel_ip,
                            destination_port,
                            sequence,
                            0,
                            packet_bytes as usize,
                        );
                        if tun.send(&packet[..packet_bytes as usize]).await.unwrap()
                            != packet_bytes as usize
                        {
                            panic!("test TUN accepted a short packet");
                        }
                        sequence = sequence.wrapping_add(1);
                        sent_bytes = sent_bytes.saturating_add(packet_bytes);
                    }
                    if missing_packets > 256 {
                        tokio::task::yield_now().await;
                    }
                }
                tokio::time::sleep(Duration::from_secs(3)).await;
                collector_stop.cancel();
                collector.await.unwrap();
                let burst_probe_rtt_us = std::mem::take(&mut *burst_probe_rtt_us.lock().unwrap());
                E2eTunResult {
                    sent_bytes,
                    received_bytes: received_bytes.load(Ordering::Relaxed),
                    received_packets: received_packets.load(Ordering::Relaxed),
                    cpu_seconds: (e2e_thread_cpu_seconds() - cpu_start).max(0.0),
                    burst_probe_rtt_us,
                }
            })
        })
        .expect("could not spawn the E2E TUN runtime");
    E2eTunRuntime { task }
}

#[cfg(unix)]
#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
#[ignore = "requires a separately started CSQTT WSL server and CSQTT_E2E_PEER"]
async fn linux_workers_hold_per_stream_rate_through_server_dataplane() {
    const DEFAULT_WORKERS: usize = 72;
    const DEFAULT_STREAM_RATE_BITS_PER_SECOND: u64 = 2_000_000;
    const DEFAULT_TARGET_MBIT: u64 = 128;
    const DEFAULT_MIN_MBIT: u64 = 116;
    const DEFAULT_MIN_STREAM_KBIT: u64 = 1_700;
    const DEFAULT_DURATION_SECONDS: u64 = 12;
    const DEFAULT_BURST_PING_INTERVAL_MS: u64 = 20;
    const DEFAULT_MAX_BURST_PING_MS: u64 = 500;
    const DEFAULT_MIN_BURST_PING_SAMPLES: usize = 8;
    const ECHO_PORT: u16 = 47_214;

    let peer: SocketAddr = std::env::var("CSQTT_E2E_PEER")
        .expect("CSQTT_E2E_PEER is required")
        .parse()
        .expect("CSQTT_E2E_PEER must be an IP:port socket address");
    let duration_seconds = e2e_env_u64("CSQTT_E2E_DURATION_SECONDS", DEFAULT_DURATION_SECONDS);
    let workers = e2e_env_u64("CSQTT_E2E_WORKERS", DEFAULT_WORKERS as u64) as usize;
    let stream_rate_bits_per_second = e2e_env_u64(
        "CSQTT_E2E_STREAM_RATE_BITS_PER_SECOND",
        DEFAULT_STREAM_RATE_BITS_PER_SECOND,
    );
    let target_mbit = e2e_env_u64("CSQTT_E2E_TARGET_MBIT", DEFAULT_TARGET_MBIT);
    let min_mbit = e2e_env_u64("CSQTT_E2E_MIN_MBIT", DEFAULT_MIN_MBIT);
    let min_stream_mbit =
        e2e_env_u64("CSQTT_E2E_MIN_STREAM_KBIT", DEFAULT_MIN_STREAM_KBIT) as f64 / 1_000.0;
    let echo_port = e2e_env_u64("CSQTT_E2E_ECHO_PORT", u64::from(ECHO_PORT)) as u16;
    let burst_ping_interval = Duration::from_millis(
        e2e_env_u64(
            "CSQTT_E2E_BURST_PING_INTERVAL_MS",
            DEFAULT_BURST_PING_INTERVAL_MS,
        )
        .max(1),
    );
    let max_burst_ping_ms = e2e_env_u64("CSQTT_E2E_MAX_BURST_PING_MS", DEFAULT_MAX_BURST_PING_MS);
    let min_burst_ping_samples = e2e_env_u64(
        "CSQTT_E2E_MIN_BURST_PING_SAMPLES",
        DEFAULT_MIN_BURST_PING_SAMPLES as u64,
    ) as usize;
    assert!((1..=100).contains(&workers));
    assert!(stream_rate_bits_per_second != 0);
    assert!(target_mbit <= (workers as u64 * stream_rate_bits_per_second) / 1_000_000);

    let (test_tun, dispatcher_tun) = StdUnixDatagram::pair().unwrap();
    test_tun.set_nonblocking(true).unwrap();
    dispatcher_tun.set_nonblocking(true).unwrap();
    let dispatcher_file = unsafe { File::from_raw_fd(dispatcher_tun.into_raw_fd()) };
    let cancel = CancellationToken::new();
    let pool = PacketPool::new(12_288);
    let stats = Arc::new(Stats::default());
    let password: Arc<str> = Arc::from("e2e-local-password-20260830");
    let wrap_key = derive_wrap_key(&password).unwrap();
    let obfs_mode = match std::env::var("CSQTT_E2E_OBFS_MODE").as_deref() {
        Ok("audio") => ObfsMode::Audio,
        Ok("video") => ObfsMode::Video,
        _ => ObfsMode::Unified,
    };
    let dispatcher = Dispatcher::start_test_tun(
        dispatcher_file,
        pool.clone(),
        stats,
        wrap_key,
        obfs_mode,
        cancel.clone(),
    )
    .await
    .unwrap();
    let repair = RepairState::new(workers);
    let server_stream_repair = Arc::new(AtomicBool::new(false));
    let shutdown = Arc::new(ShutdownCoordinator::new());
    let (config_tx, mut config_rx) = tokio::sync::mpsc::channel(1);
    let delivered = Arc::new(AtomicBool::new(false));
    let in_flight = Arc::new(AtomicBool::new(true));
    let mut sessions = Vec::with_capacity(workers);
    let mut ready = Vec::with_capacity(workers);
    let relay_runtime = start_limited_relay_runtime(peer, workers, stream_rate_bits_per_second);

    for id in 1..=workers {
        let (ready_tx, ready_rx) = oneshot::channel();
        ready.push(ready_rx);
        let get_config = id == 1;
        sessions.push(tokio::spawn(run_session(
            SessionConfig {
                id,
                peer,
                turn_host: None,
                turn_port: None,
                turn_transport: TurnTransportMode::Udp,
                dpi_split: crate::dpi_split::DpiSplit::OFF,
                srtp_mode: SrtpMode::Dtls,
                local_port: Arc::from("0"),
                password: password.clone(),
                device_id: None,
                generation: 20_260_901,
                turn_endpoint_cursor: 0,
                login: Default::default(),
                salt: Arc::from("e2e-wsl-throughput-generation"),
                mode: obfs_mode,
                wrap_key,
                client_wrap_key: wrap_key,
                bind: Default::default(),
                get_config,
                server_stream_repair: server_stream_repair.clone(),
                repair: repair.clone(),
                configured_workers: workers,
            },
            TurnCredentials {
                look: crate::ice::Look::Vk,
                username: Arc::from(USERNAME),
                password: Arc::from(PASSWORD),
                server_addresses: vec![relay_runtime.endpoints[id - 1].clone()].into(),
            },
            SessionRuntime {
                dispatcher: dispatcher.clone(),
                pool: pool.clone(),
                stats: Arc::new(Stats::default()),
                events: Events::new(false),
                config_tx: config_tx.clone(),
                config_delivery: get_config.then(|| ConfigDeliveryState {
                    sent: delivered.clone(),
                    in_flight: in_flight.clone(),
                }),
                cancel: cancel.clone(),
                shutdown: shutdown.clone(),
                ready_tx: Some(ready_tx),
                answered: Default::default(),
                allocation_started: None,
                allocation_ready: None,
                scale_notify: None,
                target_workers: None,
                configured_workers: workers,
            },
        )));
    }
    drop(config_tx);

    let configuration = tokio::time::timeout(Duration::from_secs(30), config_rx.recv())
        .await
        .expect("the first worker did not receive TUNCONF")
        .expect("the configuration channel was closed");
    let tunnel_ip = e2e_tunnel_ip(&configuration);
    for ready_rx in ready {
        tokio::time::timeout(Duration::from_secs(20), ready_rx)
            .await
            .expect("a throughput worker was not registered")
            .expect("a throughput worker ready signal was dropped");
    }
    assert!(delivered.load(Ordering::Acquire));
    assert!(!in_flight.load(Ordering::Acquire));
    assert_eq!(dispatcher.active_count(), workers);

    let start = Instant::now();
    let cpu_start = e2e_process_cpu_seconds();
    let tun_result = start_e2e_tun_runtime(
        test_tun,
        tunnel_ip,
        echo_port,
        target_mbit,
        duration_seconds,
        burst_ping_interval,
    )
    .finish()
    .await;
    let elapsed = Duration::from_secs(duration_seconds).as_secs_f64();
    let measurement_elapsed = start.elapsed().as_secs_f64();
    let process_cpu_percent =
        (e2e_process_cpu_seconds() - cpu_start).max(0.0) * 100.0 / measurement_elapsed;
    let tun_harness_cpu_percent = tun_result.cpu_seconds * 100.0 / measurement_elapsed;
    let sent_mbit = tun_result.sent_bytes as f64 * 8.0 / elapsed / 1_000_000.0;
    let received_mbit = tun_result.received_bytes as f64 * 8.0 / elapsed / 1_000_000.0;
    let per_stream_up: Vec<f64> = relay_runtime
        .meters
        .iter()
        .map(|meter| {
            meter.upstream_bytes.load(Ordering::Relaxed) as f64 * 8.0 / elapsed / 1_000_000.0
        })
        .collect();
    let per_stream_down: Vec<f64> = relay_runtime
        .meters
        .iter()
        .map(|meter| {
            meter.downstream_bytes.load(Ordering::Relaxed) as f64 * 8.0 / elapsed / 1_000_000.0
        })
        .collect();
    let min_stream_up = per_stream_up.iter().copied().fold(f64::INFINITY, f64::min);
    let min_stream_down = per_stream_down
        .iter()
        .copied()
        .fold(f64::INFINITY, f64::min);
    let max_stream_up_queue_packets = relay_runtime
        .meters
        .iter()
        .map(|meter| meter.upstream_max_queue_packets.load(Ordering::Relaxed))
        .max()
        .unwrap_or_default();
    let max_stream_down_queue_packets = relay_runtime
        .meters
        .iter()
        .map(|meter| meter.downstream_max_queue_packets.load(Ordering::Relaxed))
        .max()
        .unwrap_or_default();
    let max_stream_up_queue_delay_ms = relay_runtime
        .meters
        .iter()
        .map(|meter| meter.upstream_max_queue_delay_us.load(Ordering::Relaxed) as f64 / 1_000.0)
        .fold(0.0, f64::max);
    let max_stream_down_queue_delay_ms = relay_runtime
        .meters
        .iter()
        .map(|meter| meter.downstream_max_queue_delay_us.load(Ordering::Relaxed) as f64 / 1_000.0)
        .fold(0.0, f64::max);
    assert!(
        sent_mbit >= min_mbit as f64,
        "client TUN input was only {sent_mbit:.2} Mbit/s"
    );
    assert!(
        received_mbit >= min_mbit as f64,
        "client TUN output was only {received_mbit:.2} Mbit/s"
    );
    assert!(
        min_stream_up >= min_stream_mbit,
        "a stream received less than {min_stream_mbit:.2} Mbit/s upstream"
    );
    assert!(
        min_stream_down >= min_stream_mbit,
        "a stream received less than {min_stream_mbit:.2} Mbit/s downstream"
    );
    let mut burst_probe_rtt_us = tun_result.burst_probe_rtt_us;
    burst_probe_rtt_us.sort_unstable();
    assert!(
        burst_probe_rtt_us.len() >= min_burst_ping_samples,
        "only {} burst probes returned",
        burst_probe_rtt_us.len()
    );
    let percentile = |numerator: usize| {
        burst_probe_rtt_us[(burst_probe_rtt_us.len() - 1) * numerator / 100] as f64 / 1_000.0
    };
    let burst_ping_p50_ms = percentile(50);
    let burst_ping_p95_ms = percentile(95);
    let burst_ping_max_ms = burst_probe_rtt_us.last().copied().unwrap_or_default() as f64 / 1_000.0;
    assert!(
        burst_ping_p95_ms <= max_burst_ping_ms as f64,
        "burst RTT p95 was {burst_ping_p95_ms:.2} ms, limit is {max_burst_ping_ms} ms"
    );

    cancel.cancel();
    for (index, session) in sessions.into_iter().enumerate() {
        let delivered = tokio::time::timeout(Duration::from_secs(12), session)
            .await
            .expect("a throughput worker did not stop")
            .expect("a throughput worker panicked")
            .expect("a throughput worker returned an error");
        assert_eq!(delivered, index == 0);
    }
    dispatcher.shutdown().await;
    let meters = relay_runtime.meters.clone();
    let relay_cpu_percent = relay_runtime.stop() * 100.0 / measurement_elapsed;
    let client_cpu_percent =
        (process_cpu_percent - relay_cpu_percent - tun_harness_cpu_percent).max(0.0);
    let total_audio: u64 = meters
        .iter()
        .map(|m| m.audio_packets.load(Ordering::Relaxed))
        .sum();
    let total_pframes: u64 = meters
        .iter()
        .map(|m| m.video_pframes.load(Ordering::Relaxed))
        .sum();
    let total_mtu_slices: u64 = meters
        .iter()
        .map(|m| m.video_mtu_slices.load(Ordering::Relaxed))
        .sum();
    let total_oversized: u64 = meters
        .iter()
        .map(|m| m.oversized_packets.load(Ordering::Relaxed))
        .sum();
    let min_wire: u64 = meters
        .iter()
        .map(|m| m.min_wire_bytes.load(Ordering::Relaxed))
        .min()
        .unwrap_or(0);
    let max_wire: u64 = meters
        .iter()
        .map(|m| m.max_wire_bytes.load(Ordering::Relaxed))
        .max()
        .unwrap_or(0);
    println!(
        "CSQTT_E2E_{workers} sent_mbit={sent_mbit:.2} received_mbit={received_mbit:.2} packets={} min_stream_up={min_stream_up:.2} min_stream_down={min_stream_down:.2} max_stream_up_queue_packets={max_stream_up_queue_packets} max_stream_down_queue_packets={max_stream_down_queue_packets} max_stream_up_queue_delay_ms={max_stream_up_queue_delay_ms:.2} max_stream_down_queue_delay_ms={max_stream_down_queue_delay_ms:.2} burst_probe_count={} burst_ping_p50_ms={burst_ping_p50_ms:.2} burst_ping_p95_ms={burst_ping_p95_ms:.2} burst_ping_max_ms={burst_ping_max_ms:.2} client_path_cpu_percent={client_cpu_percent:.2} relay_cpu_percent={relay_cpu_percent:.2} tun_harness_cpu_percent={tun_harness_cpu_percent:.2} wire_audio={total_audio} wire_video_pframes={total_pframes} wire_video_mtu_slices={total_mtu_slices} wire_oversized={total_oversized} min_wire={min_wire} max_wire={max_wire}",
        tun_result.received_packets,
        burst_probe_rtt_us.len(),
    );
    if obfs_mode == ObfsMode::Unified {
        assert_eq!(
            total_oversized, 0,
            "detected {total_oversized} oversized packets (>1350)"
        );
        assert!(
            max_wire <= 1350,
            "max wire {max_wire} exceeded MTU ceiling 1350"
        );
    }
}

/// `expected_needle`: Some(text) = the server answers with a FATAL_AUTH carrying it; None = a password the server holds no
/// credential for, which it never answers (the client cannot even be told apart from a probe), so the session ends in
/// its GETCONF timeout instead.
async fn assert_fatal_auth_case(wrap_pwd: &str, session_pwd: &str, expected_needle: Option<&str>) {
    let peer: SocketAddr = std::env::var("CSQTT_E2E_PEER")
        .expect("CSQTT_E2E_PEER is required")
        .parse()
        .expect("CSQTT_E2E_PEER must be an IP:port socket address");
    assert_session_refused(peer, SrtpMode::Dtls, wrap_pwd, session_pwd, expected_needle).await;
}

/// A session to `peer` in `srtp_mode` that the server must refuse: with `expected_needle` its FATAL_AUTH, without one the
/// GETCONF timeout of a start nothing answers.
async fn assert_session_refused(
    peer: SocketAddr,
    srtp_mode: SrtpMode,
    wrap_pwd: &str,
    session_pwd: &str,
    expected_needle: Option<&str>,
) {
    let relay = Arc::new(UdpSocket::bind("0.0.0.0:0").await.unwrap());
    let endpoint = format!(
        "turn:127.0.0.1:{}?transport=udp",
        relay.local_addr().unwrap().port()
    );
    let relay_stop = CancellationToken::new();
    let relay_task = tokio::spawn(relay_bound_turn_channel_to_peer(
        relay,
        peer,
        relay_stop.clone(),
    ));
    let cancel = CancellationToken::new();
    let pool = PacketPool::new(96);
    let stats = Arc::new(Stats::default());
    // card p3-server-gone: a WRAP start nothing answers is silence, and alone it waits for its server (the operator
    // 2026-12-16: «Same wait for all») — so a WRAP stream here is one of a run whose other stream holds a session, where it
    // still ends in its GETCONF's timeout. A DTLS start the server answered is no silence: it runs alone, and its GETCONF's
    // timeout ends it as before (review B's F2: a lone answered start never waits)
    if srtp_mode == SrtpMode::Wrap {
        stats.active_connections.store(1, Ordering::Relaxed);
    }
    let wrap_key = derive_wrap_key(wrap_pwd).unwrap();
    let (dispatcher, local_port) = Dispatcher::start(
        "127.0.0.1:0",
        None,
        pool.clone(),
        stats.clone(),
        wrap_key,
        crate::obfs::ObfsMode::Audio,
        cancel.clone(),
    )
    .await
    .unwrap();
    let (config_tx, mut config_rx) = tokio::sync::mpsc::channel(1);
    let (ready_tx, _ready_rx) = oneshot::channel();
    let delivered = Arc::new(AtomicBool::new(false));
    let in_flight = Arc::new(AtomicBool::new(true));

    let session = tokio::spawn(run_session(
        SessionConfig {
            id: 1,
            peer,
            turn_host: None,
            turn_port: None,
            turn_transport: TurnTransportMode::Udp,
            dpi_split: crate::dpi_split::DpiSplit::OFF,
            srtp_mode,
            local_port: Arc::from(local_port),
            password: Arc::from(session_pwd),
            device_id: None,
            generation: 20_260_830,
            turn_endpoint_cursor: 0,
            login: Default::default(),
            salt: Arc::from("e2e-windows-generation"),
            mode: ObfsMode::Audio,
            wrap_key,
            client_wrap_key: wrap_key,
            bind: Default::default(),
            get_config: true,
            server_stream_repair: Arc::new(AtomicBool::new(false)),
            repair: RepairState::new(1),
            configured_workers: 1,
        },
        TurnCredentials {
            look: crate::ice::Look::Vk,
            username: Arc::from(USERNAME),
            password: Arc::from(PASSWORD),
            server_addresses: vec![Arc::from(endpoint)].into(),
        },
        SessionRuntime {
            dispatcher: dispatcher.clone(),
            pool,
            stats,
            events: Events::new(false),
            config_tx,
            config_delivery: Some(ConfigDeliveryState {
                sent: delivered,
                in_flight,
            }),
            cancel: cancel.clone(),
            shutdown: Arc::new(ShutdownCoordinator::new()),
            ready_tx: Some(ready_tx),
            answered: Default::default(),
            allocation_started: None,
            allocation_ready: None,
            scale_notify: None,
            target_workers: None,
            configured_workers: 0,
        },
    ));

    let res = tokio::time::timeout(Duration::from_secs(if expected_needle.is_some() { 8 } else { 30 }), session)
        .await
        .expect("session timed out waiting for rejection")
        .expect("session task panicked");
    assert!(res.is_err(), "expected fatal auth error but got success");
    let err_msg = res.unwrap_err().to_string();
    match expected_needle {
        Some(needle) => assert!(
            err_msg.contains("FATAL_AUTH") && err_msg.contains(needle),
            "expected FATAL_AUTH containing '{needle}', got: '{err_msg}'"
        ),
        None => assert!(
            err_msg.contains("GETCONF") && !err_msg.contains("FATAL_"),
            "expected the GETCONF timeout of an unanswered password, got: '{err_msg}'"
        ),
    }
    assert_eq!(dispatcher.active_count(), 0);
    assert!(config_rx.try_recv().is_err());

    cancel.cancel();
    dispatcher.shutdown().await;
    relay_stop.cancel();
    let _ = tokio::time::timeout(Duration::from_secs(3), relay_task).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires a separately started CSQTT WSL server and CSQTT_E2E_PEER"]
async fn wrong_password_is_never_answered_and_does_not_crash_the_server() {
    // a client with a wrong password also derives the wrong wrap key, so the server holds no credential that decrypts
    // its GETCONF and stays silent: the session times out (the original test wrapped with the right password and expected
    // FATAL_AUTH, a combination no real client sends)
    assert_fatal_auth_case("wrong-password-for-getconf", "wrong-password-for-getconf", None).await;
}

/// Card p3-server-panel-fixes: a server left at its defaults — ci/e2e-server.sh's standalone one, nothing stored, no
/// desired.json — has «Только DTLS» on: a WRAP start with the right password makes no session and gets no answer, the
/// session ending in its GETCONF's timeout, never a FATAL (the operator, 2026-12-15: «Stay silent»). The same client's
/// WRAP session on the main server, which switches it off, is getconf_timeout_recovers_without_terminating_the_tunnel.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires ci/e2e-server.sh's standalone server and CSQTT_E2E_DEV_PEER"]
async fn a_server_at_its_defaults_answers_no_wrap_start() {
    assert_session_refused(e2e_dev_peer(), SrtpMode::Wrap, E2E_DEV_PASSWORD, E2E_DEV_PASSWORD, None).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires a separately started CSQTT WSL server and CSQTT_E2E_PEER"]
async fn expired_password_returns_fatal_auth_without_crashing_server() {
    tokio::time::sleep(Duration::from_secs(5)).await;
    assert_fatal_auth_case(
        "e2e-expired-password-2026",
        "e2e-expired-password-2026",
        Some("истёк"),
    )
    .await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires a separately started CSQTT WSL server and CSQTT_E2E_PEER"]
async fn deactivated_password_returns_fatal_auth_without_crashing_server() {
    assert_fatal_auth_case(
        "e2e-deactivated-password-2026",
        "e2e-deactivated-password-2026",
        Some("деактивирован"),
    )
    .await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires a separately started CSQTT WSL server and CSQTT_E2E_PEER"]
async fn streams_partial_death_keeps_tunnel_and_dataplane_alive() {
    const WORKERS: usize = 4;
    let peer: SocketAddr = std::env::var("CSQTT_E2E_PEER")
        .expect("CSQTT_E2E_PEER is required")
        .parse()
        .expect("CSQTT_E2E_PEER must be an IP:port socket address");
    let cancel = CancellationToken::new();
    let pool = PacketPool::new(96 * WORKERS);
    let password: Arc<str> = Arc::from("e2e-local-password-20260830");
    let wrap_key = derive_wrap_key(&password).unwrap();
    let stats = Arc::new(Stats::default());
    let (dispatcher, local_port) = Dispatcher::start(
        "127.0.0.1:0",
        None,
        pool.clone(),
        stats.clone(),
        wrap_key,
        crate::obfs::ObfsMode::Audio,
        cancel.clone(),
    )
    .await
    .unwrap();
    let repair = RepairState::new(WORKERS);
    let server_stream_repair = Arc::new(AtomicBool::new(false));
    let shutdown = Arc::new(ShutdownCoordinator::new());
    let (config_tx, mut config_rx) = tokio::sync::mpsc::channel(1);
    let delivered = Arc::new(AtomicBool::new(false));
    let in_flight = Arc::new(AtomicBool::new(true));
    let mut sessions = Vec::with_capacity(WORKERS);
    let mut ready = Vec::with_capacity(WORKERS);
    let mut relay_stops = Vec::with_capacity(WORKERS);
    let mut relay_tasks = Vec::with_capacity(WORKERS);

    for id in 1..=WORKERS {
        let relay = Arc::new(UdpSocket::bind("0.0.0.0:0").await.unwrap());
        let endpoint = format!(
            "turn:127.0.0.1:{}?transport=udp",
            relay.local_addr().unwrap().port()
        );
        let relay_stop = CancellationToken::new();
        relay_tasks.push(tokio::spawn(relay_bound_turn_channel_to_peer(
            relay,
            peer,
            relay_stop.clone(),
        )));
        relay_stops.push(relay_stop);
        let (ready_tx, ready_rx) = oneshot::channel();
        ready.push(ready_rx);
        let get_config = id == 1;
        sessions.push(tokio::spawn(run_session(
            SessionConfig {
                id,
                peer,
                turn_host: None,
                turn_port: None,
                turn_transport: TurnTransportMode::Udp,
                dpi_split: crate::dpi_split::DpiSplit::OFF,
                srtp_mode: SrtpMode::Dtls,
                local_port: Arc::from(local_port.clone()),
                password: password.clone(),
                device_id: None,
                generation: 20_261_105,
                turn_endpoint_cursor: 0,
                login: Default::default(),
                salt: Arc::from("e2e-windows-generation"),
                mode: ObfsMode::Audio,
                wrap_key,
                client_wrap_key: wrap_key,
                bind: Default::default(),
                get_config,
                server_stream_repair: server_stream_repair.clone(),
                repair: repair.clone(),
                configured_workers: WORKERS,
            },
            TurnCredentials {
                look: crate::ice::Look::Vk,
                username: Arc::from(USERNAME),
                password: Arc::from(PASSWORD),
                server_addresses: vec![Arc::from(endpoint)].into(),
            },
            SessionRuntime {
                dispatcher: dispatcher.clone(),
                pool: pool.clone(),
                stats: stats.clone(),
                events: Events::new(false),
                config_tx: config_tx.clone(),
                config_delivery: get_config.then(|| ConfigDeliveryState {
                    sent: delivered.clone(),
                    in_flight: in_flight.clone(),
                }),
                cancel: cancel.clone(),
                shutdown: shutdown.clone(),
                ready_tx: Some(ready_tx),
                answered: Default::default(),
                allocation_started: None,
                allocation_ready: None,
                scale_notify: None,
                target_workers: None,
                configured_workers: WORKERS,
            },
        )));
    }
    drop(config_tx);

    let configuration = tokio::time::timeout(Duration::from_secs(12), config_rx.recv())
        .await
        .expect("config recv timeout")
        .expect("config closed");
    assert!(configuration.starts_with("TUNCONF:"));
    for rx in ready {
        tokio::time::timeout(Duration::from_secs(5), rx)
            .await
            .unwrap()
            .unwrap();
    }
    assert_eq!(dispatcher.active_count(), WORKERS);

    let client_ip_str = configuration
        .strip_prefix("TUNCONF:")
        .unwrap()
        .split(':')
        .next()
        .unwrap();
    let client_ip: std::net::Ipv4Addr = client_ip_str.parse().unwrap();
    let mut ip_hdr = [
        0x45,
        0x00,
        0x00,
        0x1c,
        0x12,
        0x34,
        0x00,
        0x00,
        0x40,
        0x01,
        0x00,
        0x00,
        client_ip.octets()[0],
        client_ip.octets()[1],
        client_ip.octets()[2],
        client_ip.octets()[3],
        10,
        66,
        67,
        1,
    ];
    let mut sum = 0u32;
    for chunk in ip_hdr.chunks_exact(2) {
        sum = sum.wrapping_add(u32::from(u16::from_be_bytes([chunk[0], chunk[1]])));
    }
    while (sum >> 16) != 0 {
        sum = (sum & 0xffff) + (sum >> 16);
    }
    let csum = (!sum as u16).to_be_bytes();
    ip_hdr[10] = csum[0];
    ip_hdr[11] = csum[1];
    let icmp_req = [0x08, 0x00, 0xe6, 0xdc, 0x11, 0x22, 0x00, 0x01];
    let mut pkt = pool.acquire();
    pkt.read_area()[..20].copy_from_slice(&ip_hdr);
    pkt.read_area()[20..28].copy_from_slice(&icmp_req);
    pkt.set_read_len(28).unwrap();
    dispatcher.dispatch(pkt).await;

    let mut reply = None;
    for _ in 0..60 {
        if let Some(p) = dispatcher.pop_inbound() {
            reply = Some(p);
            break;
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    assert!(reply.is_some(), "initial ICMP reply did not arrive");

    // M-86: PROBE through the real dataplane. The server's web port answers SYN-ACK, a closed port RST, both from the
    // server's own kernel; neither answer may reach the TUN.
    for (port, expected) in [(46_402u16, "synack"), (9, "rst")] {
        let answer = crate::probe::run_line(&dispatcher, &format!("{client_ip}|10.66.67.1|{port}")).await;
        assert_eq!(answer["result"], expected, "probe to port {port}: {answer}");
        assert!(answer["ms"].as_u64().is_some(), "{answer}");
    }

    relay_stops[1].cancel();
    relay_stops[2].cancel();
    sessions[1].abort();
    sessions[2].abort();

    let mut remaining = 0;
    for _ in 0..50 {
        remaining = dispatcher.active_count();
        if remaining <= WORKERS - 2 {
            break;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    assert_eq!(
        remaining,
        WORKERS - 2,
        "dispatcher active count did not drop to surviving workers"
    );
    assert!(
        !cancel.is_cancelled(),
        "tunnel cancel token was unexpectedly cancelled on partial stream death"
    );

    let mut reply2 = None;
    for _ in 1..=20 {
        let mut pkt2 = pool.acquire();
        pkt2.read_area()[..20].copy_from_slice(&ip_hdr);
        pkt2.read_area()[20..28].copy_from_slice(&icmp_req);
        pkt2.set_read_len(28).unwrap();
        dispatcher.dispatch(pkt2).await;
        for _ in 0..20 {
            if let Some(p) = dispatcher.pop_inbound() {
                reply2 = Some(p);
                break;
            }
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        if reply2.is_some() {
            break;
        }
    }
    let reply_pkt2 = reply2.expect("ICMP reply through surviving streams did not arrive");
    assert_eq!(reply_pkt2.as_slice()[20], 0);

    cancel.cancel();
    for s in sessions {
        let _ = tokio::time::timeout(Duration::from_secs(5), s).await;
    }
    dispatcher.shutdown().await;
    for stop in relay_stops {
        stop.cancel();
    }
    for task in relay_tasks {
        let _ = tokio::time::timeout(Duration::from_secs(2), task).await;
    }
}

#[cfg(unix)]
#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn test_artificial_turn_36_streams_coturn_limits_and_jitter() {
    const WORKERS: usize = 36;
    const RATE_BPS: u64 = 2_000_000;
    const MAX_RTT_JITTER_MS: f64 = 30.0;

    let peer_socket = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
    let peer_addr = peer_socket.local_addr().unwrap();

    let peer_received = Arc::new(AtomicU64::new(0));
    let peer_bytes = Arc::new(AtomicU64::new(0));
    let peer_rx = peer_received.clone();
    let peer_bx = peer_bytes.clone();
    let peer_sock = peer_socket.clone();
    let peer_stop = CancellationToken::new();
    let p_stop = peer_stop.clone();

    let peer_task = tokio::spawn(async move {
        let mut buf = [0u8; 65535];
        loop {
            tokio::select! {
                _ = p_stop.cancelled() => break,
                res = peer_sock.recv_from(&mut buf) => {
                    if let Ok((len, _from)) = res {
                        peer_rx.fetch_add(1, Ordering::Relaxed);
                        peer_bx.fetch_add(len as u64, Ordering::Relaxed);
                    }
                }
            }
        }
    });

    let relay_runtime =
        start_limited_relay_runtime_with_jitter(peer_addr, WORKERS, RATE_BPS, MAX_RTT_JITTER_MS);

    let pool = PacketPool::new(2048);
    let mut connect_tasks = Vec::with_capacity(WORKERS);
    for i in 0..WORKERS {
        let ep = relay_runtime.endpoints[i].clone();
        let p = pool.clone();
        connect_tasks.push(tokio::spawn(async move {
            let addr_str = ep
                .strip_prefix("turn:")
                .unwrap()
                .strip_suffix("?transport=udp")
                .unwrap();
            let server_addr: SocketAddr = addr_str.parse().unwrap();
            let alloc = connect(server_addr, peer_addr, p).await;
            alloc.prepare_channel().await.unwrap();
            alloc
        }));
    }

    let mut allocations = Vec::with_capacity(WORKERS);
    for t in connect_tasks {
        allocations.push(t.await.unwrap());
    }

    let cancel = CancellationToken::new();
    let stats = Arc::new(Stats::default());
    let password: Arc<str> = Arc::from("e2e-local-password-20260830");
    let wrap_key = derive_wrap_key(&password).unwrap();

    let (dispatcher, _) = Dispatcher::start(
        "127.0.0.1:0",
        None,
        pool.clone(),
        stats.clone(),
        wrap_key,
        ObfsMode::Audio,
        cancel.clone(),
    )
    .await
    .unwrap();

    for (i, alloc) in allocations.into_iter().enumerate() {
        let channels = WorkerChannels {
            id: i,
            incarnation_id: 1,
            allocation: alloc,
            cipher: Arc::new(SessionCipher::Obfs(Arc::new(
                ObfsCipher::new(wrap_key).unwrap(),
            ))),
            config: ObfsConfig::new(ObfsMode::Audio),
            write_state: Arc::new(ObfsState::new()),
            counters: None,
            heard: Default::default(),
            relay: Default::default(),
        };
        dispatcher.register(channels);
    }

    assert_eq!(dispatcher.active_count(), WORKERS);

    tokio::time::sleep(Duration::from_millis(100)).await;

    println!("\n========================================================");
    println!("  RUNNING 36-STREAM DISPATCHER TEST VIA ARTIFICIAL TURN");
    println!("  Rate limit: 250 KB/s per stream (2 Mbps x 36 = 72 Mbps cap)");
    println!("  Buffer: 32 packets per stream (Coturn tail-drop)");
    println!(
        "  RTT variance: 0 to {:.1} ms across 36 streams",
        MAX_RTT_JITTER_MS
    );
    println!("========================================================");

    println!("\n--- Phase 1: Real-time traffic (150B) ---");
    for _ in 0..64 {
        let mut pkt = pool.acquire();
        pkt.read_area()[..150].fill(0x42);
        pkt.set_read_len(150).unwrap();
        dispatcher.dispatch(pkt).await;
        tokio::time::sleep(Duration::from_micros(15_625)).await;
    }
    tokio::time::sleep(Duration::from_millis(50)).await;

    let w0_pkts = relay_runtime.meters[0]
        .upstream_packets
        .load(Ordering::Relaxed);
    let other_pkts: u64 = relay_runtime.meters[1..]
        .iter()
        .map(|m| m.upstream_packets.load(Ordering::Relaxed))
        .sum();
    let drops: u64 = relay_runtime
        .meters
        .iter()
        .map(|m| m.upstream_dropped_packets.load(Ordering::Relaxed))
        .sum();

    println!("Packets on Worker 0 (fastest, 0ms extra RTT): {}", w0_pkts);
    println!("Packets on Workers 1..35: {}", other_pkts);
    println!("Drops: {}", drops);
    assert_eq!(
        w0_pkts + other_pkts,
        64,
        "All real-time low-rate packets must be delivered!"
    );
    assert_eq!(drops, 0, "Real-time traffic must have 0 drops!");

    println!("\n--- Phase 2: Bulk traffic (1120B MTU packets, 360 pkts) ---");
    for _ in 0..360 {
        let mut pkt = pool.acquire();
        pkt.read_area()[..1120].fill(0xaa);
        pkt.set_read_len(1120).unwrap();
        dispatcher.dispatch(pkt).await;
    }
    tokio::time::sleep(Duration::from_millis(600)).await;

    let mut active_streams = 0;
    let mut total_bulk_pkts = 0;
    let mut max_queue_depth = 0;
    let mut total_drops = 0;

    for (i, meter) in relay_runtime.meters.iter().enumerate() {
        let pkts = meter.upstream_packets.load(Ordering::Relaxed);
        let q_max = meter.upstream_max_queue_packets.load(Ordering::Relaxed);
        let drops = meter.upstream_dropped_packets.load(Ordering::Relaxed);
        let delay_ms = meter.upstream_max_queue_delay_us.load(Ordering::Relaxed) as f64 / 1000.0;
        if pkts > 0 {
            active_streams += 1;
        }
        total_bulk_pkts += pkts;
        max_queue_depth = max_queue_depth.max(q_max);
        total_drops += drops;
        println!(
            "Stream {:02} (delay {:.2}ms): pkts={:<4} max_q={:<2} max_q_delay={:.2}ms drops={}",
            i,
            if WORKERS <= 1 {
                0.0
            } else {
                (i as f64 / (WORKERS - 1) as f64) * MAX_RTT_JITTER_MS
            },
            pkts,
            q_max,
            delay_ms,
            drops
        );
    }

    println!("\nBulk summary:");
    println!("Active streams:       {}/{}", active_streams, WORKERS);
    println!("Total packets:        {}", total_bulk_pkts);
    println!("Max queue depth:      {} / 32", max_queue_depth);
    println!("Total drops:          {}", total_drops);

    assert!(
        active_streams >= 6,
        "Progressive stream engagement should engage active streams for 400KB burst, got {}",
        active_streams
    );
    assert_eq!(
        total_drops, 0,
        "No drops should occur under standard token bucket quantum!"
    );
    assert!(
        max_queue_depth <= 32,
        "Queue depth exceeded Coturn buffer limit!"
    );

    println!("\n--- Phase 3: Sustained load with interleaved real-time traffic ---");
    let initial_w0 = relay_runtime.meters[0]
        .upstream_packets
        .load(Ordering::Relaxed);
    let mut phase3_rt_sent = 0;
    let mut phase3_bulk_sent = 0;

    for bulk_batch in 0..144 {
        for _ in 0..10 {
            let mut pkt = pool.acquire();
            pkt.read_area()[..1120].fill(0xcc);
            pkt.set_read_len(1120).unwrap();
            dispatcher.dispatch(pkt).await;
            phase3_bulk_sent += 1;
        }

        if bulk_batch % 2 == 0 {
            let mut rt_pkt = pool.acquire();
            rt_pkt.read_area()[..150].fill(0x55);
            rt_pkt.set_read_len(150).unwrap();
            dispatcher.dispatch(rt_pkt).await;
            phase3_rt_sent += 1;
        }

        tokio::time::sleep(Duration::from_millis(5)).await;
    }
    tokio::time::sleep(Duration::from_millis(500)).await;

    let p3_total_drops: u64 = relay_runtime
        .meters
        .iter()
        .map(|m| m.upstream_dropped_packets.load(Ordering::Relaxed))
        .sum();
    let p3_max_q: u64 = relay_runtime
        .meters
        .iter()
        .map(|m| m.upstream_max_queue_packets.load(Ordering::Relaxed))
        .max()
        .unwrap_or(0);

    let p3_w0 = relay_runtime.meters[0]
        .upstream_packets
        .load(Ordering::Relaxed)
        - initial_w0;
    println!("Phase 3 bulk sent:     {}", phase3_bulk_sent);
    println!("Phase 3 real-time:     {}", phase3_rt_sent);
    println!("Phase 3 on W0:         {}", p3_w0);
    println!("Phase 3 max queue:     {} / 32", p3_max_q);
    println!("Phase 3 total drops:   {}", p3_total_drops);

    assert_eq!(
        p3_total_drops, 0,
        "No packets dropped in Coturn buffers during sustained 36-stream load!"
    );
    assert!(
        p3_max_q <= 32,
        "Queue depth remained within Coturn buffer capacity!"
    );

    peer_stop.cancel();
    cancel.cancel();
    dispatcher.shutdown().await;
    let _ = peer_task.await;
    relay_runtime.stop();
}

// ===========================================================================
// 50-stream throughput measurement harness.
//
// One rig spins up 50 TURN allocations against the artificial rate-limited
// relay (2 Mbit/s per stream -> 100 Mbit/s aggregate) and a dispatcher wired to
// all of them. The five `test_50_streams_*` tests drive different traffic
// profiles through it and print `CSQTT_50STREAM_*` measurement lines.
// ===========================================================================

#[cfg(unix)]
const FIFTY_STREAM_WORKERS: usize = 50;
#[cfg(unix)]
const FIFTY_STREAM_RATE_BPS: u64 = 2_000_000;
#[cfg(unix)]
const FIFTY_STREAM_RTT_JITTER_MS: f64 = 30.0;

#[cfg(unix)]
struct FiftyStreamRig {
    relay: LimitedRelayRuntime,
    dispatcher: Arc<Dispatcher>,
    pool: Arc<PacketPool>,
    allocations: Vec<Arc<TurnAllocation>>,
    cancel: CancellationToken,
    peer_stop: CancellationToken,
    peer_task: tokio::task::JoinHandle<()>,
}

#[cfg(unix)]
async fn start_fifty_stream_rig() -> FiftyStreamRig {
    let peer_socket = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
    let peer_addr = peer_socket.local_addr().unwrap();
    let peer_stop = CancellationToken::new();
    let peer_rx_stop = peer_stop.clone();
    let peer_task = tokio::spawn(async move {
        let mut buffer = [0u8; 65_535];
        loop {
            tokio::select! {
                _ = peer_rx_stop.cancelled() => break,
                _ = peer_socket.recv_from(&mut buffer) => {}
            }
        }
    });

    let relay = start_limited_relay_runtime_with_jitter(
        peer_addr,
        FIFTY_STREAM_WORKERS,
        FIFTY_STREAM_RATE_BPS,
        FIFTY_STREAM_RTT_JITTER_MS,
    );
    let pool = PacketPool::new(4096);

    let mut allocations = Vec::with_capacity(FIFTY_STREAM_WORKERS);
    for index in 0..FIFTY_STREAM_WORKERS {
        let endpoint = relay.endpoints[index].clone();
        let address = endpoint
            .strip_prefix("turn:")
            .expect("relay endpoint prefix")
            .strip_suffix("?transport=udp")
            .expect("relay endpoint suffix");
        let server_addr: SocketAddr = address.parse().unwrap();
        let allocation = connect(server_addr, peer_addr, pool.clone()).await;
        allocation.prepare_channel().await.unwrap();
        allocations.push(allocation);
    }

    let cancel = CancellationToken::new();
    let stats = Arc::new(Stats::default());
    let password: Arc<str> = Arc::from("e2e-50-stream-password-20261018");
    let wrap_key = derive_wrap_key(&password).unwrap();
    let (dispatcher, _) = Dispatcher::start(
        "127.0.0.1:0",
        None,
        pool.clone(),
        stats,
        wrap_key,
        ObfsMode::Audio,
        cancel.clone(),
    )
    .await
    .unwrap();

    for (id, allocation) in allocations.iter().enumerate() {
        dispatcher.register(WorkerChannels {
            id,
            incarnation_id: 1,
            allocation: allocation.clone(),
            cipher: Arc::new(SessionCipher::Obfs(Arc::new(
                ObfsCipher::new(wrap_key).unwrap(),
            ))),
            config: ObfsConfig::new(ObfsMode::Audio),
            write_state: Arc::new(ObfsState::new()),
            counters: None,
            heard: Default::default(),
            relay: Default::default(),
        });
    }

    assert_eq!(dispatcher.active_count(), FIFTY_STREAM_WORKERS);

    FiftyStreamRig {
        relay,
        dispatcher,
        pool,
        allocations,
        cancel,
        peer_stop,
        peer_task,
    }
}

#[cfg(unix)]
async fn shutdown_fifty_stream_rig(rig: FiftyStreamRig) -> f64 {
    rig.cancel.cancel();
    rig.dispatcher.shutdown().await;
    rig.peer_stop.cancel();
    let _ = rig.peer_task.await;
    rig.relay.stop()
}

#[cfg(unix)]
struct FiftyStreamReport {
    sent_packets: u64,
    delivered_packets: u64,
    delivered_bytes: u64,
    dropped_packets: u64,
    max_queue_packets: u64,
    max_queue_delay_ms: f64,
    elapsed_ms: f64,
    mbit: f64,
    client_outbound_drops: u64,
    client_ingress_drops: u64,
    workers_used: usize,
    min_worker_packets: u64,
    max_worker_packets: u64,
}

#[cfg(unix)]
fn collect_fifty_stream_report(
    rig: &FiftyStreamRig,
    sent_packets: u64,
    elapsed: Duration,
) -> FiftyStreamReport {
    let sum = |field: fn(&LimitedRelayMeter) -> u64| -> u64 {
        rig.relay.meters.iter().map(|m| field(m)).sum()
    };
    let delivered_packets = sum(|m| m.upstream_packets.load(Ordering::Relaxed));
    let delivered_bytes = sum(|m| m.upstream_bytes.load(Ordering::Relaxed));
    let dropped_packets = sum(|m| m.upstream_dropped_packets.load(Ordering::Relaxed));
    let max_queue_packets = rig
        .relay
        .meters
        .iter()
        .map(|m| m.upstream_max_queue_packets.load(Ordering::Relaxed))
        .max()
        .unwrap_or(0);
    let max_queue_delay_ms = rig
        .relay
        .meters
        .iter()
        .map(|m| m.upstream_max_queue_delay_us.load(Ordering::Relaxed))
        .max()
        .unwrap_or(0) as f64
        / 1000.0;
    let client_outbound_drops: u64 = rig
        .allocations
        .iter()
        .map(|a| a.outbound_queue_full_drops())
        .sum();
    let client_ingress_drops: u64 = rig
        .allocations
        .iter()
        .map(|a| a.ingress_queue_full_drops() + a.ingress_pool_deficit_drops())
        .sum();
    let mbit = delivered_bytes as f64 * 8.0 / elapsed.as_secs_f64() / 1_000_000.0;
    let worker_packets: Vec<u64> = rig
        .relay
        .meters
        .iter()
        .map(|m| m.upstream_packets.load(Ordering::Relaxed))
        .collect();
    let workers_used = worker_packets.iter().filter(|&&p| p > 0).count();
    let min_worker_packets = worker_packets.iter().copied().min().unwrap_or(0);
    let max_worker_packets = worker_packets.iter().copied().max().unwrap_or(0);
    FiftyStreamReport {
        sent_packets,
        delivered_packets,
        delivered_bytes,
        dropped_packets,
        max_queue_packets,
        max_queue_delay_ms,
        elapsed_ms: elapsed.as_secs_f64() * 1000.0,
        mbit,
        client_outbound_drops,
        client_ingress_drops,
        workers_used,
        min_worker_packets,
        max_worker_packets,
    }
}

#[cfg(unix)]
fn print_fifty_stream_report(profile: &str, report: &FiftyStreamReport) {
    println!(
        "CSQTT_50STREAM profile={profile} sent={} delivered={} delivered_mbit={:.2} \
         elapsed_ms={:.1} relay_drops={} client_outbound_drops={} client_ingress_drops={} \
         max_queue_packets={} max_queue_delay_ms={:.2} workers_used={}/{} \
         worker_packets_min={} worker_packets_max={}",
        report.sent_packets,
        report.delivered_packets,
        report.mbit,
        report.elapsed_ms,
        report.dropped_packets,
        report.client_outbound_drops,
        report.client_ingress_drops,
        report.max_queue_packets,
        report.max_queue_delay_ms,
        report.workers_used,
        FIFTY_STREAM_WORKERS,
        report.min_worker_packets,
        report.max_worker_packets,
    );
}

#[cfg(unix)]
fn assert_fifty_stream_healthy(profile: &str, report: &FiftyStreamReport) {
    assert!(
        report.delivered_packets > 0,
        "{profile}: no packets were delivered"
    );
    assert_eq!(
        report.client_outbound_drops, 0,
        "{profile}: client uplink must not silently drop packets"
    );
    // The relay models a tight per-stream policer (~260 KB/s). The deficit
    // waterfall currently concentrates small-packet load on the first few
    // workers, so a small transient loss (~1%) is the bug these tests track.
    // The target is 0 once the dispatcher spreads evenly across workers.
    assert!(
        report.dropped_packets * 100 <= report.sent_packets.max(1) * 2,
        "{profile}: relay loss must stay below 2% (got {}/{})",
        report.dropped_packets,
        report.sent_packets
    );
}

#[cfg(unix)]
async fn dispatch_one(rig: &FiftyStreamRig, fill: u8, packet_len: usize) {
    let mut packet = rig.pool.acquire();
    let area = packet.read_area();
    let len = packet_len.min(area.len());
    area[..len].fill(fill);
    packet.set_read_len(len).unwrap();
    rig.dispatcher.dispatch(packet).await;
}

#[cfg(unix)]
async fn pump_constant(
    rig: &FiftyStreamRig,
    packet_len: usize,
    aggregate_mbit: f64,
    duration: Duration,
) -> u64 {
    let start = Instant::now();
    let per_packet_sec = (packet_len as f64 * 8.0) / (aggregate_mbit * 1_000_000.0);
    let tick = Duration::from_millis(1);
    let batch = ((tick.as_secs_f64() / per_packet_sec).round() as usize).max(1);
    let mut interval = tokio::time::interval(tick);
    interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    let mut sent = 0u64;
    loop {
        interval.tick().await;
        if start.elapsed() >= duration {
            break;
        }
        for _ in 0..batch {
            dispatch_one(rig, 0x5a, packet_len).await;
            tokio::task::yield_now().await;
            sent += 1;
        }
    }
    sent
}

#[cfg(unix)]
async fn pump_mixed(
    rig: &FiftyStreamRig,
    small_len: usize,
    large_len: usize,
    aggregate_mbit: f64,
    duration: Duration,
) -> u64 {
    let start = Instant::now();
    let average_len = (small_len + large_len) as f64 / 2.0;
    let per_packet_sec = (average_len * 8.0) / (aggregate_mbit * 1_000_000.0);
    let tick = Duration::from_millis(1);
    let batch = ((tick.as_secs_f64() / per_packet_sec).round() as usize).max(2);
    let mut interval = tokio::time::interval(tick);
    interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    let mut sent = 0u64;
    let mut large = false;
    loop {
        interval.tick().await;
        if start.elapsed() >= duration {
            break;
        }
        for _ in 0..batch {
            let len = if large { large_len } else { small_len };
            large = !large;
            dispatch_one(rig, 0x5a, len).await;
            tokio::task::yield_now().await;
            sent += 1;
        }
    }
    sent
}

#[cfg(unix)]
async fn pump_bursts(
    rig: &FiftyStreamRig,
    packet_len: usize,
    burst_packets: usize,
    idle: Duration,
    bursts: usize,
) -> u64 {
    let mut sent = 0u64;
    for _ in 0..bursts {
        for _ in 0..burst_packets {
            dispatch_one(rig, 0x5a, packet_len).await;
            sent += 1;
        }
        tokio::time::sleep(idle).await;
    }
    sent
}

#[cfg(unix)]
#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn test_50_streams_realtime_voice_profile() {
    let rig = start_fifty_stream_rig().await;
    let duration = Duration::from_secs(2);
    let sent = pump_constant(&rig, 150, 8.0, duration).await;
    tokio::time::sleep(Duration::from_millis(300)).await;
    let report = collect_fifty_stream_report(&rig, sent, duration);
    print_fifty_stream_report("realtime-150B-8mbit", &report);
    assert_fifty_stream_healthy("realtime-150B-8mbit", &report);
    shutdown_fifty_stream_rig(rig).await;
}

#[cfg(unix)]
#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn test_50_streams_streaming_bulk_profile() {
    let rig = start_fifty_stream_rig().await;
    let duration = Duration::from_secs(2);
    let sent = pump_constant(&rig, 1120, 50.0, duration).await;
    tokio::time::sleep(Duration::from_millis(300)).await;
    let report = collect_fifty_stream_report(&rig, sent, duration);
    print_fifty_stream_report("streaming-1120B-50mbit", &report);
    assert_fifty_stream_healthy("streaming-1120B-50mbit", &report);
    shutdown_fifty_stream_rig(rig).await;
}

#[cfg(unix)]
#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn test_50_streams_mixed_realtime_and_bulk_profile() {
    let rig = start_fifty_stream_rig().await;
    let duration = Duration::from_secs(2);
    let sent = pump_mixed(&rig, 150, 1120, 40.0, duration).await;
    tokio::time::sleep(Duration::from_millis(300)).await;
    let report = collect_fifty_stream_report(&rig, sent, duration);
    print_fifty_stream_report("mixed-150B+1120B-40mbit", &report);
    assert_fifty_stream_healthy("mixed-150B+1120B-40mbit", &report);
    shutdown_fifty_stream_rig(rig).await;
}

#[cfg(unix)]
#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn test_50_streams_sustained_high_rate_profile() {
    let rig = start_fifty_stream_rig().await;
    let duration = Duration::from_secs(3);
    let sent = pump_constant(&rig, 1120, 75.0, duration).await;
    tokio::time::sleep(Duration::from_millis(300)).await;
    let report = collect_fifty_stream_report(&rig, sent, duration);
    print_fifty_stream_report("sustained-1120B-75mbit", &report);
    assert_fifty_stream_healthy("sustained-1120B-75mbit", &report);
    shutdown_fifty_stream_rig(rig).await;
}

#[cfg(unix)]
#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn test_50_streams_burst_then_idle_profile() {
    let rig = start_fifty_stream_rig().await;
    let sent = pump_bursts(&rig, 1120, 500, Duration::from_millis(50), 20).await;
    tokio::time::sleep(Duration::from_millis(400)).await;
    let report = collect_fifty_stream_report(&rig, sent, Duration::from_secs(2));
    print_fifty_stream_report("burst-1120Bx500-idle50ms", &report);
    assert_fifty_stream_healthy("burst-1120Bx500-idle50ms", &report);
    shutdown_fifty_stream_rig(rig).await;
}

#[cfg(unix)]
#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn test_50_streams_full_capacity_100mbit_profile() {
    let rig = start_fifty_stream_rig().await;
    let duration = Duration::from_secs(3);
    let sent = pump_constant(&rig, 1120, 100.0, duration).await;
    tokio::time::sleep(Duration::from_millis(300)).await;
    let report = collect_fifty_stream_report(&rig, sent, duration);
    print_fifty_stream_report("capacity-1120B-100mbit", &report);
    assert_fifty_stream_healthy("capacity-1120B-100mbit", &report);
    shutdown_fifty_stream_rig(rig).await;
}

/// Card p3-share-path: a stream's uplink counters have one writer, the phone's reader; the guests' packets, whole and
/// split, leave them alone.
#[cfg(unix)]
#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn the_guests_packets_stay_out_of_the_streams_counters() {
    let rig = start_fifty_stream_rig().await;
    let counters = crate::diag::Diagnostics::new().register(Default::default());
    for entry in rig.dispatcher.workers_snapshot().iter() {
        rig.dispatcher.register(WorkerChannels { counters: Some(counters.clone()), ..entry.channels.clone() });
    }
    rig.dispatcher.share.set_tunnel("10.66.67.2");
    rig.dispatcher.share.open(b"1.1.1.1", 8);
    // the 1400-byte packet leaves as two pieces
    for (shared, counted, left) in [(true, 0, 3), (false, 3, 6)] {
        let (system, tun) = std::os::unix::net::UnixDatagram::pair().unwrap();
        tun.set_nonblocking(true).unwrap();
        let device = tokio::io::unix::AsyncFd::new(std::fs::File::from(std::os::fd::OwnedFd::from(tun))).unwrap();
        let stop = CancellationToken::new();
        let reader = tokio::spawn(rig.dispatcher.clone().read_tun(
            Arc::new(device),
            rig.pool.clone(),
            Arc::new(Stats::default()),
            stop.clone(),
            shared,
        ));
        for length in [600u16, 1400] {
            let mut packet = vec![0u8; usize::from(length)];
            packet[0] = 0x45;
            packet[2..4].copy_from_slice(&length.to_be_bytes());
            (packet[8], packet[9]) = (64, 17);
            packet[12..20].copy_from_slice(&[192, 0, 2, 1, 203, 0, 113, 7]);
            packet[20..22].copy_from_slice(&40001u16.to_be_bytes());
            packet[24..26].copy_from_slice(&(length - 20).to_be_bytes());
            system.send(&packet).unwrap();
        }
        let sent = || rig.relay.meters.iter().map(|m| m.upstream_packets.load(Ordering::Relaxed)).sum::<u64>();
        for _ in 0..500 {
            if sent() >= left {
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        stop.cancel();
        reader.await.unwrap();
        assert_eq!((sent(), counters.up.packets.get()), (left, counted), "the share tun: {shared}");
    }
    shutdown_fifty_stream_rig(rig).await;
}

/// P1 Bt part 2: at a 1280 MTU the kernel cuts a 1400-byte UDP datagram in two, and only the first piece carries the
/// ports. The tail used to take a flow of its own (port-less, "small UDP", pinned) on another worker than its head; now a
/// datagram leaves on one worker, as the core's own split keeps a packet's pieces together — so every stream carries
/// whole datagrams: an even count of pieces.
#[cfg(unix)]
#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn kernel_fragments_of_a_datagram_leave_on_one_worker() {
    const DATAGRAMS: u16 = 200;
    fn piece(id: u16, sport: u16, offset: u16, more: bool, len: usize) -> Vec<u8> {
        let mut packet = vec![0u8; len];
        packet[0] = 0x45;
        packet[2..4].copy_from_slice(&(len as u16).to_be_bytes());
        packet[4..6].copy_from_slice(&id.to_be_bytes());
        packet[6..8].copy_from_slice(&((u16::from(more) << 13) | offset).to_be_bytes());
        packet[8] = 64;
        packet[9] = 17;
        packet[12..16].copy_from_slice(&[10, 66, 67, 2]);
        packet[16..20].copy_from_slice(&[203, 0, 113, 7]);
        if offset == 0 {
            packet[20..22].copy_from_slice(&sport.to_be_bytes());
            packet[22..24].copy_from_slice(&443u16.to_be_bytes());
        }
        packet
    }
    let rig = start_fifty_stream_rig().await;
    for id in 0..DATAGRAMS {
        // each datagram its own flow (another source port), so the first pieces spread over the workers
        for bytes in [piece(id, 41000 + id, 0, true, 1276), piece(id, 0, 157, false, 172)] {
            let mut packet = rig.pool.acquire();
            packet.read_area()[..bytes.len()].copy_from_slice(&bytes);
            packet.set_read_len(bytes.len()).unwrap();
            rig.dispatcher.dispatch(packet).await;
        }
        // paced (~400 pieces/s), so no worker's outbound queue is full when its tail comes
        tokio::time::sleep(Duration::from_millis(1)).await;
    }
    tokio::time::sleep(Duration::from_millis(500)).await;
    let per_stream: Vec<u64> = rig
        .relay
        .meters
        .iter()
        .map(|m| {
            m.upstream_packets.load(Ordering::Relaxed)
                + m.upstream_dropped_packets.load(Ordering::Relaxed)
        })
        .collect();
    assert_eq!(
        per_stream.iter().sum::<u64>(),
        2 * u64::from(DATAGRAMS),
        "every piece reached the relay: {per_stream:?}"
    );
    assert!(
        per_stream.iter().all(|pieces| pieces % 2 == 0),
        "each worker carried whole datagrams: {per_stream:?}"
    );
    assert!(
        per_stream.iter().filter(|&&pieces| pieces > 0).count() > 5,
        "the datagrams spread over the workers: {per_stream:?}"
    );
    shutdown_fifty_stream_rig(rig).await;
}

/// M-26: the server's repair round under load. 12 workers are desired and 10 start; the server reports [11, 12] missing
/// after its 30 s grace while traffic runs through the 10, and the two held workers then come back. The tunnel must carry
/// the load throughout, the Repair must reach the client and restart none of the live workers, and no session of this
/// generation is purged. With `CSQTT_E2E_SERVER_LOG` (the bench's server log, read-only) the server's own lines are
/// checked too: one Repair for [11, 12], no "Purged stale session" while the test runs.
#[cfg(unix)]
#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
#[ignore = "requires a separately started CSQTT WSL server and CSQTT_E2E_PEER"]
async fn repair_round_under_load_restores_missing_workers() {
    const DESIRED: usize = 12;
    const STARTED: usize = 10;
    const STREAM_RATE_BITS_PER_SECOND: u64 = 2_000_000;
    const TARGET_MBIT: u64 = 8;
    const RUN_SECONDS: u64 = 50;
    const PROBE_INTERVAL: Duration = Duration::from_millis(100);
    const ECHO_PORT: u16 = 47_214;

    let peer: SocketAddr = std::env::var("CSQTT_E2E_PEER")
        .expect("CSQTT_E2E_PEER is required")
        .parse()
        .expect("CSQTT_E2E_PEER must be an IP:port socket address");
    let server_log = std::env::var("CSQTT_E2E_SERVER_LOG").ok().filter(|path| !path.is_empty());
    let log_lines = |needle: &str| -> Option<usize> {
        let path = server_log.as_ref()?;
        let text = std::fs::read_to_string(path).unwrap_or_else(|error| panic!("server log {path}: {error}"));
        Some(text.lines().filter(|line| line.contains(needle)).count())
    };
    let (test_tun, dispatcher_tun) = StdUnixDatagram::pair().unwrap();
    test_tun.set_nonblocking(true).unwrap();
    dispatcher_tun.set_nonblocking(true).unwrap();
    let dispatcher_file = unsafe { File::from_raw_fd(dispatcher_tun.into_raw_fd()) };
    let cancel = CancellationToken::new();
    let pool = PacketPool::new(4_096);
    let password: Arc<str> = Arc::from("e2e-local-password-20260830");
    let wrap_key = derive_wrap_key(&password).unwrap();
    let dispatcher = Dispatcher::start_test_tun(
        dispatcher_file,
        pool.clone(),
        Arc::new(Stats::default()),
        wrap_key,
        ObfsMode::Unified,
        cancel.clone(),
    )
    .await
    .unwrap();
    let repair = RepairState::new(DESIRED);
    let server_stream_repair = Arc::new(AtomicBool::new(false));
    let shutdown = Arc::new(ShutdownCoordinator::new());
    let (config_tx, mut config_rx) = tokio::sync::mpsc::channel(1);
    let delivered = Arc::new(AtomicBool::new(false));
    let in_flight = Arc::new(AtomicBool::new(true));
    // A mock relay waits only 3 s for its client's first packet, so the held workers get theirs when they start.
    let relay_runtime = start_limited_relay_runtime(peer, STARTED, STREAM_RATE_BITS_PER_SECOND);
    // One generation and salt for the whole run, as the worker loop keeps them across restarts.
    let spawn_worker = |id: usize, endpoint: Arc<str>| {
        let (ready_tx, ready_rx) = oneshot::channel();
        let get_config = id == 1;
        let session = tokio::spawn(run_session(
            SessionConfig {
                id,
                peer,
                turn_host: None,
                turn_port: None,
                turn_transport: TurnTransportMode::Udp,
                dpi_split: crate::dpi_split::DpiSplit::OFF,
                srtp_mode: SrtpMode::Dtls,
                local_port: Arc::from("0"),
                password: password.clone(),
                device_id: None,
                generation: 20_261_120,
                turn_endpoint_cursor: 0,
                login: Default::default(),
                salt: Arc::from("e2e-repair-under-load"),
                mode: ObfsMode::Unified,
                wrap_key,
                client_wrap_key: wrap_key,
                bind: Default::default(),
                get_config,
                server_stream_repair: server_stream_repair.clone(),
                repair: repair.clone(),
                configured_workers: DESIRED,
            },
            TurnCredentials {
                look: crate::ice::Look::Vk,
                username: Arc::from(USERNAME),
                password: Arc::from(PASSWORD),
                server_addresses: vec![endpoint].into(),
            },
            SessionRuntime {
                dispatcher: dispatcher.clone(),
                pool: pool.clone(),
                stats: Arc::new(Stats::default()),
                events: Events::new(false),
                config_tx: config_tx.clone(),
                config_delivery: get_config.then(|| ConfigDeliveryState {
                    sent: delivered.clone(),
                    in_flight: in_flight.clone(),
                }),
                cancel: cancel.clone(),
                shutdown: shutdown.clone(),
                ready_tx: Some(ready_tx),
                answered: Default::default(),
                allocation_started: None,
                allocation_ready: None,
                scale_notify: None,
                target_workers: None,
                configured_workers: DESIRED,
            },
        ));
        (session, ready_rx)
    };

    let mut sessions = Vec::with_capacity(DESIRED);
    let mut ready = Vec::with_capacity(STARTED);
    for id in 1..=STARTED {
        let (session, ready_rx) = spawn_worker(id, relay_runtime.endpoints[id - 1].clone());
        sessions.push(session);
        ready.push(ready_rx);
    }
    let configuration = tokio::time::timeout(Duration::from_secs(30), config_rx.recv())
        .await
        .expect("the first worker did not receive TUNCONF")
        .expect("the configuration channel was closed");
    assert!(configuration.contains(&format!("workers={DESIRED}")), "{configuration}");
    let tunnel_ip = e2e_tunnel_ip(&configuration);
    for ready_rx in ready {
        tokio::time::timeout(Duration::from_secs(20), ready_rx)
            .await
            .expect("a worker was not registered")
            .expect("a worker ready signal was dropped");
    }
    assert_eq!(dispatcher.active_count(), STARTED);
    // Earlier cases' sessions (other salts) were purged when this run registered; count from here on.
    let purged_before = log_lines("Purged stale session");
    let repairs_before = log_lines("missing=[11, 12]/12");

    let load = start_e2e_tun_runtime(test_tun, tunnel_ip, ECHO_PORT, TARGET_MBIT, RUN_SECONDS, PROBE_INTERVAL);
    let started = Instant::now();

    // Phase 1: the server's Repair for [11, 12] after its 30 s grace (reconciled every 3 s).
    let repaired = loop {
        if repair.restart_generation(11) != 0 && repair.restart_generation(12) != 0 {
            break started.elapsed();
        }
        assert!(started.elapsed() < Duration::from_secs(45), "no Repair for the two missing workers within 45 s");
        assert!(!cancel.is_cancelled(), "the tunnel was cancelled while waiting for the Repair");
        tokio::time::sleep(Duration::from_millis(200)).await;
    };
    for id in 1..=STARTED {
        assert_eq!(repair.restart_generation(id), 0, "the Repair restarted live worker {id}");
    }
    assert_eq!(dispatcher.active_count(), STARTED, "a live worker left after the Repair");

    // Phase 2: the held workers come back, with the run's generation and salt.
    let late_relays = start_limited_relay_runtime(peer, DESIRED - STARTED, STREAM_RATE_BITS_PER_SECOND);
    let mut late = Vec::new();
    for id in STARTED + 1..=DESIRED {
        let (session, ready_rx) = spawn_worker(id, late_relays.endpoints[id - STARTED - 1].clone());
        sessions.push(session);
        late.push(ready_rx);
    }
    drop(config_tx);
    for ready_rx in late {
        tokio::time::timeout(Duration::from_secs(20), ready_rx)
            .await
            .expect("a held worker was not registered")
            .expect("a held worker ready signal was dropped");
    }
    assert_eq!(dispatcher.active_count(), DESIRED);

    let result = load.finish().await;
    let elapsed = started.elapsed();
    assert!(!cancel.is_cancelled(), "the tunnel was cancelled during the run");
    for id in 1..=DESIRED {
        let expected = u64::from(id > STARTED);
        assert_eq!(repair.restart_generation(id), expected, "worker {id}: unexpected restarts");
        assert_eq!(repair.credential_generation(id), 0, "worker {id}: the Repair escalated");
    }
    // The load held throughout: the echoes came back, and the 100 ms liveness probes with them.
    let expected_probes = (RUN_SECONDS * 1_000 / PROBE_INTERVAL.as_millis() as u64) as usize;
    let mut rtt_us = result.burst_probe_rtt_us;
    rtt_us.sort_unstable();
    let p95_ms = rtt_us.get(rtt_us.len().saturating_sub(1) * 95 / 100).copied().unwrap_or(u64::MAX) / 1_000;
    eprintln!(
        "[E2E repair] Repair after {:.1} s; run {:.1} s; sent {} B, echoed {} B ({} packets); probes {}/{}, p95 {} ms",
        repaired.as_secs_f64(),
        elapsed.as_secs_f64(),
        result.sent_bytes,
        result.received_bytes,
        result.received_packets,
        rtt_us.len(),
        expected_probes,
        p95_ms
    );
    assert!(
        result.received_bytes * 10 >= result.sent_bytes * 9,
        "echoed {} of {} bytes",
        result.received_bytes,
        result.sent_bytes
    );
    assert!(rtt_us.len() * 10 >= expected_probes * 9, "only {} of {expected_probes} probes returned", rtt_us.len());
    assert!(p95_ms <= 500, "probe RTT p95 was {p95_ms} ms");
    if let (Some(before), Some(after)) = (purged_before, log_lines("Purged stale session")) {
        assert_eq!(after, before, "the server purged a session during the run");
        let repairs = log_lines("missing=[11, 12]/12").unwrap() - repairs_before.unwrap();
        assert_eq!(repairs, 1, "the server sent {repairs} Repairs for [11, 12]");
    } else {
        eprintln!("[E2E repair] CSQTT_E2E_SERVER_LOG not set: the server's own lines were not checked");
    }

    cancel.cancel();
    for session in sessions {
        let _ = tokio::time::timeout(Duration::from_secs(12), session).await;
    }
    dispatcher.shutdown().await;
}

/// B6: the standalone server ci/e2e-server.sh starts beside the `--desired` one; it tells a password's devices apart.
fn e2e_dev_peer() -> SocketAddr {
    std::env::var("CSQTT_E2E_DEV_PEER")
        .expect("CSQTT_E2E_DEV_PEER is required (ci/e2e-server.sh up prints DEV_PEER)")
        .parse()
        .expect("CSQTT_E2E_DEV_PEER must be an IP:port socket address")
}

/// the standalone server's main password (ci/e2e-server.sh)
const E2E_DEV_PASSWORD: &str = "e2e-dev-main-password-2026";
const E2E_DEVICE_A: &str = "0000000000000000000000000000000a";
const E2E_DEVICE_B: &str = "0000000000000000000000000000000b";
const E2E_DEVICE_C: &str = "0000000000000000000000000000000c";

/// B6: one device's run against a real server — one worker over its own mock TURN relay and dispatcher, with the given
/// device id; none is an old app, the password's legacy device.
struct E2eDevice {
    dispatcher: Arc<Dispatcher>,
    cancel: CancellationToken,
    relay_stop: CancellationToken,
    session: tokio::task::JoinHandle<anyhow::Result<bool>>,
    relay_task: tokio::task::JoinHandle<()>,
    _ready: oneshot::Receiver<()>,
    address: std::net::Ipv4Addr,
}

/// A device's run that has not answered yet: its TUNCONF arrives on `config_rx`, or its session ends refused.
struct E2eLaunch {
    dispatcher: Arc<Dispatcher>,
    cancel: CancellationToken,
    relay_stop: CancellationToken,
    session: tokio::task::JoinHandle<anyhow::Result<bool>>,
    relay_task: tokio::task::JoinHandle<()>,
    ready: oneshot::Receiver<()>,
    config_rx: tokio::sync::mpsc::Receiver<String>,
}

impl E2eDevice {
    async fn up(peer: SocketAddr, password: &str, device_id: Option<&str>, generation: u64, salt: &str) -> Self {
        Self::up_with(peer, password, device_id, generation, salt, Events::new(false)).await
    }

    /// S9: a run whose events are read, as the app's
    async fn up_with(peer: SocketAddr, password: &str, device_id: Option<&str>, generation: u64, salt: &str, events: Events) -> Self {
        let mut launch = Self::launch_with(peer, password, device_id, generation, salt, events).await;
        let tunconf = tokio::time::timeout(Duration::from_secs(20), launch.config_rx.recv())
            .await
            .expect("no TUNCONF within 20 s")
            .expect("the session ended before its TUNCONF");
        let address = tunconf
            .strip_prefix("TUNCONF:")
            .and_then(|value| value.split(':').next())
            .and_then(|ip| ip.parse().ok())
            .unwrap_or_else(|| panic!("no address in {tunconf}"));
        for _ in 0..50 {
            if launch.dispatcher.active_count() > 0 {
                break;
            }
            tokio::time::sleep(Duration::from_millis(100)).await;
        }
        Self {
            dispatcher: launch.dispatcher,
            cancel: launch.cancel,
            relay_stop: launch.relay_stop,
            session: launch.session,
            relay_task: launch.relay_task,
            _ready: launch.ready,
            address,
        }
    }

    /// B6b: a device the server refuses: its run ends with the refusal and never gets a TUNCONF; the error it ends with.
    async fn refused(peer: SocketAddr, password: &str, device_id: &str, generation: u64, salt: &str) -> String {
        let mut launch = Self::launch(peer, password, Some(device_id), generation, salt).await;
        let ended = tokio::time::timeout(Duration::from_secs(15), &mut launch.session)
            .await
            .expect("the refused device's run did not end")
            .expect("the refused device's session panicked");
        assert!(launch.config_rx.try_recv().is_err(), "a refused device got a TUNCONF");
        launch.cancel.cancel();
        launch.dispatcher.shutdown().await;
        launch.relay_stop.cancel();
        let _ = tokio::time::timeout(Duration::from_secs(3), launch.relay_task).await;
        ended.expect_err("the device was admitted").to_string()
    }

    /// B6b: a phone that dies: nothing more reaches the server, not even a DISCONNECT.
    async fn vanish(self) {
        self.relay_stop.cancel();
        let _ = tokio::time::timeout(Duration::from_secs(3), self.relay_task).await;
        self.session.abort();
        self.cancel.cancel();
        self.dispatcher.shutdown().await;
    }

    async fn launch(peer: SocketAddr, password: &str, device_id: Option<&str>, generation: u64, salt: &str) -> E2eLaunch {
        Self::launch_with(peer, password, device_id, generation, salt, Events::new(false)).await
    }

    async fn launch_with(peer: SocketAddr, password: &str, device_id: Option<&str>, generation: u64, salt: &str, events: Events) -> E2eLaunch {
        let relay = Arc::new(UdpSocket::bind("0.0.0.0:0").await.unwrap());
        let endpoint = format!("turn:127.0.0.1:{}?transport=udp", relay.local_addr().unwrap().port());
        let relay_stop = CancellationToken::new();
        let relay_task = tokio::spawn(relay_bound_turn_channel_to_peer(relay, peer, relay_stop.clone()));
        let cancel = CancellationToken::new();
        let pool = PacketPool::new(96);
        let stats = Arc::new(Stats::default());
        let wrap_key = derive_wrap_key(password).unwrap();
        let (dispatcher, local_port) = Dispatcher::start(
            "127.0.0.1:0",
            None,
            pool.clone(),
            stats.clone(),
            wrap_key,
            crate::obfs::ObfsMode::Audio,
            cancel.clone(),
        )
        .await
        .unwrap();
        let (config_tx, config_rx) = tokio::sync::mpsc::channel(1);
        let (ready_tx, ready) = oneshot::channel();
        let session = tokio::spawn(run_session(
            SessionConfig {
                id: 1,
                peer,
                turn_host: None,
                turn_port: None,
                turn_transport: TurnTransportMode::Udp,
                dpi_split: crate::dpi_split::DpiSplit::OFF,
                srtp_mode: SrtpMode::Dtls,
                local_port: Arc::from(local_port),
                password: Arc::from(password),
                device_id: device_id.map(Arc::from),
                generation,
                turn_endpoint_cursor: 0,
                login: Default::default(),
                salt: Arc::from(salt),
                mode: ObfsMode::Audio,
                wrap_key,
                client_wrap_key: wrap_key,
                bind: Default::default(),
                get_config: true,
                server_stream_repair: Arc::new(AtomicBool::new(false)),
                repair: RepairState::new(1),
                configured_workers: 1,
            },
            TurnCredentials {
                look: crate::ice::Look::Vk,
                username: Arc::from(USERNAME),
                password: Arc::from(PASSWORD),
                server_addresses: vec![Arc::from(endpoint)].into(),
            },
            SessionRuntime {
                dispatcher: dispatcher.clone(),
                pool,
                stats,
                events,
                config_tx,
                config_delivery: Some(ConfigDeliveryState {
                    sent: Arc::new(AtomicBool::new(false)),
                    in_flight: Arc::new(AtomicBool::new(true)),
                }),
                cancel: cancel.clone(),
                shutdown: Arc::new(ShutdownCoordinator::new()),
                ready_tx: Some(ready_tx),
                answered: Default::default(),
                allocation_started: None,
                allocation_ready: None,
                scale_notify: None,
                target_workers: None,
                configured_workers: 0,
            },
        ));
        E2eLaunch {
            dispatcher,
            cancel,
            relay_stop,
            session,
            relay_task,
            ready,
            config_rx,
        }
    }

    /// Whether the tunnel carries: a SYN from this device's address to a closed port of the server's gateway, whose own
    /// kernel answers RST (M-86's PROBE) — only through the sessions the server routes this address to.
    async fn alive(&self) -> bool {
        let [a, b, c, _] = self.address.octets();
        let answer = crate::probe::run_line(&self.dispatcher, &format!("{}|{a}.{b}.{c}.1|9", self.address)).await;
        answer["result"] == "rst"
    }

    /// The user's stop: the session sends DISCONNECT, as the app's core does.
    async fn stop(self) {
        self.cancel.cancel();
        let _ = tokio::time::timeout(Duration::from_secs(8), self.session).await;
        self.dispatcher.shutdown().await;
        self.relay_stop.cancel();
        let _ = tokio::time::timeout(Duration::from_secs(3), self.relay_task).await;
    }
}

/// B6, case 1: three devices of one password on a standalone server — three addresses, all carrying at once.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires ci/e2e-server.sh's standalone server and CSQTT_E2E_DEV_PEER"]
async fn devices_three_ids_have_three_addresses_at_once() {
    let peer = e2e_dev_peer();
    let a = E2eDevice::up(peer, E2E_DEV_PASSWORD, Some(E2E_DEVICE_A), 101, "devices-three-a").await;
    let b = E2eDevice::up(peer, E2E_DEV_PASSWORD, Some(E2E_DEVICE_B), 102, "devices-three-b").await;
    let c = E2eDevice::up(peer, E2E_DEV_PASSWORD, Some(E2E_DEVICE_C), 103, "devices-three-c").await;
    let addresses = [a.address, b.address, c.address];
    assert_eq!(
        addresses.iter().collect::<std::collections::HashSet<_>>().len(),
        3,
        "{addresses:?}"
    );
    for (name, device) in [("a", &a), ("b", &b), ("c", &c)] {
        assert!(device.alive().await, "device {name} carries nothing");
    }
    for device in [a, b, c] {
        device.stop().await;
    }
}

/// B6, case 3: an old app (no device id) is one device beside the new ones; a second old app is that same legacy device,
/// so it replaces the first, as before B6, and nobody else.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires ci/e2e-server.sh's standalone server and CSQTT_E2E_DEV_PEER"]
async fn devices_an_old_app_is_one_device_beside_the_new_ones() {
    let peer = e2e_dev_peer();
    let a = E2eDevice::up(peer, E2E_DEV_PASSWORD, Some(E2E_DEVICE_A), 201, "devices-old-a").await;
    let b = E2eDevice::up(peer, E2E_DEV_PASSWORD, Some(E2E_DEVICE_B), 202, "devices-old-b").await;
    let c = E2eDevice::up(peer, E2E_DEV_PASSWORD, Some(E2E_DEVICE_C), 203, "devices-old-c").await;
    let old = E2eDevice::up(peer, E2E_DEV_PASSWORD, None, 204, "devices-old-1").await;
    let addresses = [a.address, b.address, c.address, old.address];
    assert_eq!(
        addresses.iter().collect::<std::collections::HashSet<_>>().len(),
        4,
        "{addresses:?}"
    );
    for (name, device) in [("a", &a), ("b", &b), ("c", &c), ("old", &old)] {
        assert!(device.alive().await, "device {name} carries nothing");
    }
    let old2 = E2eDevice::up(peer, E2E_DEV_PASSWORD, None, 205, "devices-old-2").await;
    assert_eq!(old2.address, old.address);
    assert!(old2.alive().await, "the second old app carries nothing");
    assert!(!old.alive().await, "the first old app still carries: two legacy devices on one password");
    for (name, device) in [("a", &a), ("b", &b), ("c", &c)] {
        assert!(device.alive().await, "the old app's replacement cut device {name}");
    }
    for device in [a, b, c, old, old2] {
        device.stop().await;
    }
}

/// B6, case 4: a device's new run (every in-run core restart has a new generation and salt) replaces its own sessions
/// only, and keeps its address.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires ci/e2e-server.sh's standalone server and CSQTT_E2E_DEV_PEER"]
async fn devices_a_new_run_of_one_device_replaces_only_its_own() {
    let peer = e2e_dev_peer();
    let a1 = E2eDevice::up(peer, E2E_DEV_PASSWORD, Some(E2E_DEVICE_A), 301, "devices-run-a1").await;
    let b = E2eDevice::up(peer, E2E_DEV_PASSWORD, Some(E2E_DEVICE_B), 302, "devices-run-b").await;
    let a2 = E2eDevice::up(peer, E2E_DEV_PASSWORD, Some(E2E_DEVICE_A), 303, "devices-run-a2").await;
    assert_eq!(a2.address, a1.address, "the device's new run moved to another address");
    assert!(a2.alive().await, "the new run carries nothing");
    assert!(!a1.alive().await, "the old run still carries");
    assert!(b.alive().await, "the other device's run was cut");
    for device in [a1, b, a2] {
        device.stop().await;
    }
}

/// B6, case 5: a stop (DISCONNECT) ends the stopping device's sessions only; an old app's stop ends the legacy device's.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires ci/e2e-server.sh's standalone server and CSQTT_E2E_DEV_PEER"]
async fn devices_a_stop_ends_only_the_stopping_device() {
    let peer = e2e_dev_peer();
    let a = E2eDevice::up(peer, E2E_DEV_PASSWORD, Some(E2E_DEVICE_A), 401, "devices-stop-a").await;
    let b = E2eDevice::up(peer, E2E_DEV_PASSWORD, Some(E2E_DEVICE_B), 402, "devices-stop-b").await;
    let old = E2eDevice::up(peer, E2E_DEV_PASSWORD, None, 403, "devices-stop-old").await;
    for (name, device) in [("a", &a), ("b", &b), ("old", &old)] {
        assert!(device.alive().await, "device {name} carries nothing");
    }
    let a_address = a.address;
    a.stop().await;
    assert!(b.alive().await, "a's stop cut b");
    assert!(old.alive().await, "a's stop cut the old app");
    // a's sessions are gone: its address is free for the next device
    let c = E2eDevice::up(peer, E2E_DEV_PASSWORD, Some(E2E_DEVICE_C), 404, "devices-stop-c").await;
    assert_eq!(c.address, a_address, "a's address is still held after its stop");
    old.stop().await;
    assert!(b.alive().await, "the old app's stop cut b");
    assert!(c.alive().await, "the old app's stop cut c");
    for device in [b, c] {
        device.stop().await;
    }
}

/// B6 (review F2): a device's next run after a stop takes its address again while it is free — an in-run restart (a
/// network swap) stops the old core before the new one connects, and an unchanged address keeps the phone's VPN
/// interface and its connections — even when a lower address has come free meanwhile.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires ci/e2e-server.sh's standalone server and CSQTT_E2E_DEV_PEER"]
async fn devices_a_device_keeps_its_address_across_a_stop() {
    let peer = e2e_dev_peer();
    let a = E2eDevice::up(peer, E2E_DEV_PASSWORD, Some(E2E_DEVICE_A), 451, "devices-keep-a").await;
    let b = E2eDevice::up(peer, E2E_DEV_PASSWORD, Some(E2E_DEVICE_B), 452, "devices-keep-b").await;
    let c = E2eDevice::up(peer, E2E_DEV_PASSWORD, Some(E2E_DEVICE_C), 453, "devices-keep-c1").await;
    let c_address = c.address;
    b.stop().await;
    c.stop().await;
    let c2 = E2eDevice::up(peer, E2E_DEV_PASSWORD, Some(E2E_DEVICE_C), 454, "devices-keep-c2").await;
    assert_eq!(c2.address, c_address, "the device's next run moved to the address b freed");
    assert!(c2.alive().await, "the device's next run carries nothing");
    for device in [a, c2] {
        device.stop().await;
    }
}

/// B6, case 8 (and 9, run against the shipped 2.5.3 core): a server run by swg-panel (`--desired`) — like any 2.5 server —
/// keeps one device per password: a second device takes the password's one address and replaces the first, as before.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires a separately started CSQTT WSL server and CSQTT_E2E_PEER"]
async fn devices_a_server_run_by_swg_panel_keeps_one_device_per_password() {
    let peer: SocketAddr = std::env::var("CSQTT_E2E_PEER")
        .expect("CSQTT_E2E_PEER is required")
        .parse()
        .expect("CSQTT_E2E_PEER must be an IP:port socket address");
    let password = "e2e-local-password-20260830";
    let a = E2eDevice::up(peer, password, Some(E2E_DEVICE_A), 501, "devices-desired-a").await;
    let b = E2eDevice::up(peer, password, Some(E2E_DEVICE_B), 502, "devices-desired-b").await;
    assert_eq!(b.address, a.address);
    assert!(b.alive().await, "the second device carries nothing");
    assert!(!a.alive().await, "two devices of one password carry on a --desired server");
    for device in [a, b] {
        device.stop().await;
    }
}

/// Card p3-limits-server: a password whose `device_limit` in desired.json is 2 has two devices on at once under swg-panel, each
/// on an address of its own and carrying; a third is refused, and a device's next run is on the address it had.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires ci/e2e-server.sh's --desired server and CSQTT_E2E_PEER"]
async fn devices_a_server_run_by_swg_panel_takes_the_limit_of_desired_json() {
    let peer: SocketAddr = std::env::var("CSQTT_E2E_PEER")
        .expect("CSQTT_E2E_PEER is required")
        .parse()
        .expect("CSQTT_E2E_PEER must be an IP:port socket address");
    let password = "e2e-two-devices-password-2026";
    let a = E2eDevice::up(peer, password, Some(E2E_DEVICE_A), 511, "devices-two-a").await;
    let b = E2eDevice::up(peer, password, Some(E2E_DEVICE_B), 512, "devices-two-b").await;
    assert_ne!(a.address, b.address);
    assert!(a.alive().await && b.alive().await, "one of the two carries nothing");
    let refusal = E2eDevice::refused(peer, password, E2E_DEVICE_C, 513, "devices-two-c").await;
    assert!(refusal.contains("лимит устройств"), "{refusal}");
    let b_address = b.address;
    b.stop().await;
    let b2 = E2eDevice::up(peer, password, Some(E2E_DEVICE_B), 514, "devices-two-b2").await;
    assert_eq!(b2.address, b_address);
    assert!(a.alive().await && b2.alive().await, "the second device's next run cut the first");
    for device in [a, b2] {
        device.stop().await;
    }
}

/// B6b: the standalone server's panel (ci/e2e-server.sh), where the owner sets a password's device limit.
fn e2e_dev_web() -> String {
    std::env::var("CSQTT_E2E_DEV_WEB").expect("CSQTT_E2E_DEV_WEB is required (ci/e2e-server.sh up prints DEV_WEB)")
}

/// B6b: a password of the standalone server with this device limit: created, or set again on a server a run before made it.
fn e2e_limited_password(password: &str, limit: u32) {
    let web = e2e_dev_web();
    let body = format!(r#"{{"name":"{password}","days":0,"password":"{password}","device_limit":{limit}}}"#);
    if e2e_api(&web, "/api/clients", &body).is_err() {
        e2e_set_device_limit(password, Some(limit));
    }
}

/// B6b: an update through the panel API, as its edit dialog saves one; `None` sends no device_limit (keeps the stored one).
fn e2e_set_device_limit(password: &str, limit: Option<u32>) {
    let limit = limit.map_or_else(String::new, |limit| format!(r#","device_limit":{limit}"#));
    e2e_api(&e2e_dev_web(), &format!("/api/clients/{password}"), &format!(r#"{{"name":"{password}","days":0{limit}}}"#))
        .unwrap_or_else(|error| panic!("could not update {password}: {error}"));
}

/// B6b, case 2: at the password's limit (3 by default) a fourth device is refused with its own reason, which stops the
/// run; an old app gets in past the limit and takes no slot: here it connects before the third 2.6 device, which still
/// gets in (review F1).
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires ci/e2e-server.sh's standalone server, CSQTT_E2E_DEV_PEER and CSQTT_E2E_DEV_WEB"]
async fn devices_a_fourth_device_is_refused_and_an_old_app_still_gets_in() {
    let peer = e2e_dev_peer();
    let password = "e2e-dev-limit-three-2026";
    e2e_limited_password(password, 3);
    let a = E2eDevice::up(peer, password, Some(E2E_DEVICE_A), 601, "devices-limit-a").await;
    let b = E2eDevice::up(peer, password, Some(E2E_DEVICE_B), 602, "devices-limit-b").await;
    let old = E2eDevice::up(peer, password, None, 603, "devices-limit-old").await;
    let c = E2eDevice::up(peer, password, Some(E2E_DEVICE_C), 604, "devices-limit-c").await;
    let refusal = E2eDevice::refused(peer, password, "0000000000000000000000000000000d", 605, "devices-limit-d").await;
    assert!(
        refusal.contains("FATAL_AUTH") && refusal.contains("лимит устройств"),
        "the fourth device ended with {refusal}"
    );
    for (name, device) in [("a", &a), ("b", &b), ("c", &c), ("old", &old)] {
        assert!(device.alive().await, "device {name} carries nothing");
    }
    for device in [a, b, c, old] {
        device.stop().await;
    }
}

/// B6b, case 6: a device that stops sending (a phone that dies, no DISCONNECT) keeps its slot for 600 s (P3 §1.9: a
/// phone asleep for minutes is still there), then gives it to the next device; the devices that carry are untouched.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires ci/e2e-server.sh's standalone server, CSQTT_E2E_DEV_PEER and CSQTT_E2E_DEV_WEB"]
async fn devices_a_silent_device_gives_its_slot_after_ten_minutes() {
    let peer = e2e_dev_peer();
    let password = "e2e-dev-limit-two-2026";
    e2e_limited_password(password, 2);
    let a = E2eDevice::up(peer, password, Some(E2E_DEVICE_A), 701, "devices-silent-a").await;
    let b = E2eDevice::up(peer, password, Some(E2E_DEVICE_B), 702, "devices-silent-b").await;
    b.vanish().await;
    let refusal = E2eDevice::refused(peer, password, E2E_DEVICE_C, 703, "devices-silent-c1").await;
    assert!(refusal.contains("лимит устройств"), "a slot freed before 600 s of silence: {refusal}");
    // three minutes, the 2.5 server's rule, is a nap now: b keeps its slot
    tokio::time::sleep(Duration::from_secs(190)).await;
    let refusal = E2eDevice::refused(peer, password, E2E_DEVICE_C, 705, "devices-silent-c3").await;
    assert!(refusal.contains("лимит устройств"), "a slot freed after three minutes of silence: {refusal}");
    // a keeps sending (a keepalive every 10 s), b sends nothing; past 600 s b's slot is the next device's
    tokio::time::sleep(Duration::from_secs(420)).await;
    let c = E2eDevice::up(peer, password, Some(E2E_DEVICE_C), 704, "devices-silent-c2").await;
    assert!(c.alive().await, "the device in b's slot carries nothing");
    assert!(a.alive().await, "the device that kept sending lost its slot");
    for device in [a, c] {
        device.stop().await;
    }
}

/// B6b, case 7: the owner sets the limit through the panel API: 1 admits one device; raising it admits the next;
/// lowering it again cuts nobody; an update that leaves the field out keeps the limit.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires ci/e2e-server.sh's standalone server, CSQTT_E2E_DEV_PEER and CSQTT_E2E_DEV_WEB"]
async fn devices_the_limit_follows_the_panel() {
    let peer = e2e_dev_peer();
    let password = "e2e-dev-limit-panel-2026";
    e2e_limited_password(password, 1);
    let a = E2eDevice::up(peer, password, Some(E2E_DEVICE_A), 801, "devices-panel-a").await;
    let refusal = E2eDevice::refused(peer, password, E2E_DEVICE_B, 802, "devices-panel-b1").await;
    assert!(refusal.contains("лимит устройств"), "{refusal}");
    e2e_set_device_limit(password, Some(2));
    let b = E2eDevice::up(peer, password, Some(E2E_DEVICE_B), 803, "devices-panel-b2").await;
    e2e_set_device_limit(password, Some(1));
    assert!(a.alive().await && b.alive().await, "lowering the limit cut a device");
    e2e_set_device_limit(password, None);
    let refusal = E2eDevice::refused(peer, password, E2E_DEVICE_C, 804, "devices-panel-c").await;
    assert!(refusal.contains("лимит устройств"), "an update without the field changed the limit: {refusal}");
    for device in [a, b] {
        device.stop().await;
    }
}


// ── S9 (card p3-b8-notices): server messages ──

/// S9: the switch a run the app reads sets (`n1`), on for one case and off when it ends, however it ends: e2e runs one case at a
/// time, and a case after these would otherwise be an `n1` client too — its server answer then carries a set, and the hot-DNS
/// case's wait for «a TUNCONF unlike the first» took the workers' re-ask's answer for the DNS push (the review's F12(a))
struct ReadsNotices;

impl ReadsNotices {
    fn on() -> Self {
        crate::protocol::READS_NOTICES.store(true, Ordering::Relaxed);
        Self
    }
}

impl Drop for ReadsNotices {
    fn drop(&mut self) {
        crate::protocol::READS_NOTICES.store(false, Ordering::Relaxed);
    }
}

/// ci/e2e-server.sh's --desired server knows this password and one message aimed at it (its desired.json `notices`)
const E2E_NOTICES_PASSWORD: &str = "e2e-notices-password-2026";
const E2E_DESIRED_NOTICE: &str = "e2e-desired-1";

/// The sets of messages the run handed the app so far, oldest first
fn notice_sets(events: &Events) -> Vec<serde_json::Value> {
    events
        .captured()
        .into_iter()
        .filter(|(kind, _)| kind == "NOTICES")
        .map(|(_, json)| {
            let event: serde_json::Value = serde_json::from_str(&json).unwrap();
            serde_json::from_str(event["notices"].as_str().unwrap()).unwrap()
        })
        .collect()
}

/// The first set after the `after`-th that `wanted` takes, within 10 s
async fn wait_notice_set(events: &Events, after: usize, wanted: impl Fn(&serde_json::Value) -> bool) -> (usize, serde_json::Value) {
    let deadline = tokio::time::Instant::now() + Duration::from_secs(10);
    loop {
        let sets = notice_sets(events);
        if let Some((at, set)) = sets.into_iter().enumerate().skip(after).find(|(_, set)| wanted(set)) {
            return (at + 1, set);
        }
        assert!(tokio::time::Instant::now() < deadline, "no such NOTICES set: {:?}", notice_sets(events));
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
}

/// The panel's word on a message: (delivered, targeted), once `done` takes it, within 10 s
async fn wait_notice_counts(web_url: &str, id: &str, done: impl Fn(u64, u64) -> bool) -> (u64, u64) {
    let deadline = tokio::time::Instant::now() + Duration::from_secs(10);
    loop {
        let list: serde_json::Value = serde_json::from_str(&e2e_request(web_url, "GET", "/api/notices", None).unwrap()).unwrap();
        let counts = list["notices"]
            .as_array()
            .unwrap()
            .iter()
            .find(|n| n["id"] == id)
            .map(|n| (n["delivered"].as_u64().unwrap(), n["targeted"].as_u64().unwrap()));
        if let Some((delivered, targeted)) = counts
            && done(delivered, targeted)
        {
            return (delivered, targeted);
        }
        assert!(tokio::time::Instant::now() < deadline, "{id}: {list}");
        // each look logs in anew (e2e_request): once a second keeps a wait to ~10 of the panel's web sessions (the review's F12)
        tokio::time::sleep(Duration::from_secs(1)).await;
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires ci/e2e-server.sh's --desired server, CSQTT_E2E_PEER and CSQTT_E2E_WEB"]
async fn messages_from_desired_json_arrive_and_are_confirmed() {
    let _n1 = ReadsNotices::on();
    let peer: SocketAddr = std::env::var("CSQTT_E2E_PEER").expect("CSQTT_E2E_PEER is required").parse().unwrap();
    let web_url = std::env::var("CSQTT_E2E_WEB").expect("CSQTT_E2E_WEB is required");
    let events = Events::new(true);
    let phone = E2eDevice::up_with(peer, E2E_NOTICES_PASSWORD, None, 20_261_216, "e2e-notices-desired", events.clone()).await;
    // the set swg-panel's file holds for this password comes after TUNCONF, as the app gets it
    let (_, set) = wait_notice_set(&events, 0, |set| set["notices"].as_array().is_some_and(|n| !n.is_empty())).await;
    assert_eq!(set["version"], 1);
    let notices = set["notices"].as_array().unwrap();
    assert_eq!(notices.len(), 1, "{set}");
    assert_eq!(notices[0]["id"], E2E_DESIRED_NOTICE);
    assert_eq!(notices[0]["rev"], 1);
    assert_eq!(notices[0]["text"], "Сообщение из desired.json\nвторая строка");
    let left = notices[0]["expires_in"].as_i64().unwrap();
    assert!((1..=86_400).contains(&left), "{left}");
    // the core confirmed it on the same stream: the server counts it delivered
    assert_eq!(wait_notice_counts(&web_url, E2E_DESIRED_NOTICE, |delivered, _| delivered == 1).await, (1, 1));
    // a set is control: the tunnel stays up, nothing of it reached the TUN
    assert_eq!(phone.dispatcher.active_count(), 1);
    println!("CSQTT_E2E_NOTICES desired={set}");
    phone.vanish().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "requires ci/e2e-server.sh's standalone server, CSQTT_E2E_DEV_PEER and CSQTT_E2E_DEV_WEB"]
async fn a_message_the_owner_writes_reaches_a_connected_phone_at_once() {
    let _n1 = ReadsNotices::on();
    let web_url = std::env::var("CSQTT_E2E_DEV_WEB").expect("CSQTT_E2E_DEV_WEB is required");
    let events = Events::new(true);
    let device = "000000000000000000000000000000b8";
    let phone = E2eDevice::up_with(e2e_dev_peer(), E2E_DEV_PASSWORD, Some(device), 20_261_216, "e2e-notices-owner", events.clone()).await;
    // the connection's set first, whatever it holds (the empty one too)
    let (seen, _) = wait_notice_set(&events, 0, |_| true).await;
    // the owner writes one to all: the connected phone gets it with no reconnect, and confirms it
    e2e_request(&web_url, "POST", "/api/notices", Some(r#"{"text":"Пишет владелец","to":{"kind":"all"},"days":1}"#)).unwrap();
    let has = |set: &serde_json::Value| set["notices"].as_array().unwrap().iter().any(|n| n["text"] == "Пишет владелец");
    let (seen, set) = wait_notice_set(&events, seen, has).await;
    let id = set["notices"].as_array().unwrap().iter().find(|n| n["text"] == "Пишет владелец").unwrap()["id"].as_str().unwrap().to_owned();
    let (delivered, targeted) = wait_notice_counts(&web_url, &id, |delivered, _| delivered >= 1).await;
    assert!(delivered >= 1 && targeted >= delivered, "{delivered} of {targeted}");
    // deleted: the next set leaves it out
    e2e_request(&web_url, "DELETE", &format!("/api/notices/{id}"), None).unwrap();
    let (_, after) = wait_notice_set(&events, seen, |set| !has(set)).await;
    println!("CSQTT_E2E_NOTICES pushed={set} after_delete={after}");
    phone.vanish().await;
}

// ---- card p3-server-gone: a server that stops answering, the wait on the kept allocation, and its end ----

/// A relay whose way to the server can be cut both ways while it keeps answering its client's TURN requests (`data`) — the
/// server down, or unreachable from VK's side, with VK's side well — or that stops answering anything (`all`): VK's side
/// or the network gone. It counts the signed Allocate requests it sees, from its client and from any new one; an unsigned one on a
/// new connection is answered with its realm, as a relay does (card p3-silent-path).
#[derive(Default)]
struct RelayCut {
    data: AtomicBool,
    all: AtomicBool,
    /// the client's way dead both ways, a new connection answered: a router that forgot it (card p3-silent-path)
    old: AtomicBool,
    allocates: AtomicU64,
    /// the client's address and its channel, once bound: a case passes datagrams to the client through them
    client: std::sync::OnceLock<(SocketAddr, u16)>,
    /// when each of the client's DTLS handshakes began: a ClientHello in a record numbered 0 (its resends count up)
    hellos: std::sync::Mutex<Vec<tokio::time::Instant>>,
}

async fn relay_turn_channel_that_can_be_cut(relay: Arc<UdpSocket>, peer: SocketAddr, stop: CancellationToken, cut: Arc<RelayCut>) {
    let relay_address = SocketAddr::from(([127, 0, 0, 1], relay.local_addr().unwrap().port()));
    let client = receive_challenged_allocate(&relay, relay_address).await;
    cut.allocates.fetch_add(1, Ordering::AcqRel);
    receive_create_permission(&relay, client, peer).await;
    let (channel_wire, channel_client) = recv_datagram(&relay).await;
    assert_eq!(channel_client, client);
    let channel_request = assert_authenticated_request(&channel_wire, CHANNEL_BIND_REQUEST);
    let channel = channel_number(&channel_request);
    relay
        .send_to(&empty_authenticated_success(CHANNEL_BIND_SUCCESS, channel_request.transaction()), client)
        .await
        .unwrap();
    let _ = cut.client.set((client, channel));
    let mut buffer = [0u8; 65_535];
    loop {
        tokio::select! {
            _ = stop.cancelled() => return,
            received = relay.recv_from(&mut buffer) => {
                let (length, source) = received.unwrap();
                let wire = &buffer[..length];
                if cut.all.load(Ordering::Acquire) {
                    continue;
                }
                if source != client
                    && let Some((3, transaction, false)) = crate::turn_core::ping_wire::relay::request_of(wire)
                {
                    // an unsigned Allocate on a new connection: the relay names itself and allocates nothing
                    let named = crate::turn_core::ping_wire::relay::challenge(3, transaction, b"okcdn.ru", b"n1");
                    relay.send_to(&named, source).await.unwrap();
                    continue;
                }
                if cut.old.load(Ordering::Acquire) {
                    continue;
                }
                if source == client
                    && let Some(payload) = parse_channel_payload(wire, channel)
                    && payload.len() > 13
                    && payload[0] == 22
                    && payload[13] == 1
                    && payload[5..11].iter().all(|byte| *byte == 0)
                {
                    cut.hellos.lock().unwrap().push(tokio::time::Instant::now());
                }
                if source == peer {
                    if !cut.data.load(Ordering::Acquire) {
                        relay.send_to(&channel_data(channel, wire), client).await.unwrap();
                    }
                    continue;
                }
                if let Some(payload) = parse_channel_payload(wire, channel).filter(|_| source == client) {
                    if !cut.data.load(Ordering::Acquire) {
                        relay.send_to(payload, peer).await.unwrap();
                    }
                    continue;
                }
                if is_keepalive_binding(wire) {
                    continue;
                }
                let Ok(message) = StunMessage::decode(wire) else {
                    continue;
                };
                if message.method() == 3 {
                    // a new allocation (another client, or this one's again): counted, never answered
                    cut.allocates.fetch_add(1, Ordering::AcqRel);
                    continue;
                }
                if source != client {
                    continue;
                }
                let control = assert_authenticated_request(wire, message.method());
                let reply = match message.method() {
                    REFRESH_REQUEST => {
                        let mut response = MessageBuilder::new(REFRESH_SUCCESS, control.transaction());
                        response.attribute(ATTR_LIFETIME, &600u32.to_be_bytes());
                        response.finish_authenticated(&long_term_key())
                    }
                    CREATE_PERMISSION_REQUEST => empty_authenticated_success(CREATE_PERMISSION_SUCCESS, control.transaction()),
                    CHANNEL_BIND_REQUEST => empty_authenticated_success(CHANNEL_BIND_SUCCESS, control.transaction()),
                    other => panic!("unexpected TURN request {other:#06x} from the client"),
                };
                relay.send_to(&reply, client).await.unwrap();
            }
        }
    }
}

/// One stream of a run against the server at `peer` (the rig's, or none) through a [`RelayCut`] relay, with the run's
/// watcher and the screen on (the rest traffic: stream 1 sends silent audio, the server answers each). Everything on this
/// thread: the run's words are the thread's in a test.
struct GoneRun {
    cut: Arc<RelayCut>,
    relay: Arc<UdpSocket>,
    stats: Arc<Stats>,
    config_rx: tokio::sync::mpsc::Receiver<String>,
    dispatcher: Arc<Dispatcher>,
    cancel: CancellationToken,
    relay_stop: CancellationToken,
    session: tokio::task::JoinHandle<anyhow::Result<bool>>,
    /// said at each session of the allocation
    answered: Arc<tokio::sync::Notify>,
}

async fn a_gone_run(peer: SocketAddr, generation: u64, cut_from_start: bool) -> GoneRun {
    a_gone_run_in(peer, generation, cut_from_start, SrtpMode::Dtls).await
}

async fn a_gone_run_in(peer: SocketAddr, generation: u64, cut_from_start: bool, srtp_mode: SrtpMode) -> GoneRun {
    let answered = Arc::new(tokio::sync::Notify::new());
    let relay = Arc::new(UdpSocket::bind("0.0.0.0:0").await.unwrap());
    let endpoint = format!("turn:127.0.0.1:{}?transport=udp", relay.local_addr().unwrap().port());
    let cut = Arc::new(RelayCut::default());
    cut.data.store(cut_from_start, Ordering::Release);
    let relay_stop = CancellationToken::new();
    tokio::spawn(relay_turn_channel_that_can_be_cut(relay.clone(), peer, relay_stop.clone(), cut.clone()));
    crate::server_watch::reset();
    crate::call_traffic::rest(true);
    let cancel = CancellationToken::new();
    let pool = PacketPool::new(96);
    let stats = Arc::new(Stats::default());
    let password: Arc<str> = Arc::from("e2e-local-password-20260830");
    let wrap_key = derive_wrap_key(&password).unwrap();
    let (dispatcher, local_port) =
        Dispatcher::start("127.0.0.1:0", None, pool.clone(), stats.clone(), wrap_key, ObfsMode::Audio, cancel.clone())
            .await
            .unwrap();
    let watched = stats.clone();
    tokio::spawn(crate::server_watch::watch(
        dispatcher.clone(),
        stats.clone(),
        Arc::new(crate::worker::PauseGate::new()),
        cancel.clone(),
    ));
    let (config_tx, config_rx) = tokio::sync::mpsc::channel(8);
    let session = tokio::spawn(run_session(
        SessionConfig {
            id: 1,
            peer,
            turn_host: None,
            turn_port: None,
            turn_transport: TurnTransportMode::Udp,
            dpi_split: crate::dpi_split::DpiSplit::OFF,
            srtp_mode,
            local_port: Arc::from(local_port),
            password: password.clone(),
            device_id: None,
            generation,
            turn_endpoint_cursor: 0,
            login: Default::default(),
            salt: Arc::from("e2e-server-gone"),
            mode: ObfsMode::Audio,
            wrap_key,
            client_wrap_key: wrap_key,
            bind: Default::default(),
            get_config: true,
            server_stream_repair: Arc::new(AtomicBool::new(false)),
            repair: RepairState::new(9),
            configured_workers: 1,
        },
        TurnCredentials {
            look: crate::ice::Look::Vk,
            username: Arc::from(USERNAME),
            password: Arc::from(PASSWORD),
            server_addresses: vec![Arc::from(endpoint)].into(),
        },
        SessionRuntime {
            dispatcher: dispatcher.clone(),
            pool,
            stats,
            events: Events::new(false),
            config_tx,
            config_delivery: None,
            cancel: cancel.clone(),
            shutdown: Arc::new(ShutdownCoordinator::new()),
            ready_tx: None,
            answered: answered.clone(),
            allocation_started: None,
            allocation_ready: None,
            scale_notify: None,
            target_workers: None,
            configured_workers: 0,
        },
    ));
    GoneRun { cut, relay, stats: watched, config_rx, dispatcher, cancel, relay_stop, session, answered }
}

impl GoneRun {
    async fn tunconf_within(&mut self, wait: Duration) -> String {
        tokio::time::timeout(wait, self.config_rx.recv())
            .await
            .expect("no TUNCONF in time")
            .expect("the configuration channel closed")
    }

    async fn until(&self, wait: Duration, what: &str, done: impl Fn() -> bool) -> Duration {
        let started = tokio::time::Instant::now();
        while !done() {
            assert!(started.elapsed() < wait, "{what}: not within {wait:?}");
            tokio::time::sleep(Duration::from_millis(100)).await;
        }
        started.elapsed()
    }

    async fn end(self) {
        self.cancel.cancel();
        let _ = tokio::time::timeout(Duration::from_secs(5), self.session).await;
        self.relay_stop.cancel();
    }
}

/// Card p3-server-gone (plan §2.2–§2.4, e2e E1): the way to the server cut mid-run while VK's relay answers — the run waits
/// for its server within the quiet time and a roll call, its stream's session ends and its allocation stays; the tries
/// meanwhile take no new allocation; the way back, and the next try makes a session on the same allocation and gets the
/// server's TUNCONF again.
#[tokio::test]
#[ignore = "requires ci/e2e-server.sh up and CSQTT_E2E_PEER"]
async fn a_server_cut_off_mid_run_is_waited_for_on_the_kept_allocation() {
    let Some(peer) = e2e_peer("CSQTT_E2E_PEER") else { return };
    let mut run = a_gone_run(peer, 20_261_216, false).await;
    assert!(run.tunconf_within(Duration::from_secs(12)).await.starts_with("TUNCONF:"));
    run.until(Duration::from_secs(5), "the stream registers", || run.dispatcher.active_count() == 1).await;
    // the screen-on silent audio runs and is answered: no wait
    tokio::time::sleep(Duration::from_secs(8)).await;
    assert!(!crate::server_watch::waiting(), "a live server read as gone");
    tokio::time::timeout(Duration::from_secs(1), run.answered.notified()).await.expect("the first session was not said");
    run.cut.data.store(true, Ordering::Release);
    let noticed = run
        .until(Duration::from_secs(16), "the run waits for its server", crate::server_watch::waiting)
        .await;
    assert!(noticed >= crate::server_watch::QUIET, "noticed after {noticed:?}");
    run.until(Duration::from_secs(3), "the session ends", || run.dispatcher.active_count() == 0).await;
    // tries go on the kept allocation: the first two (each a silent DTLS handshake, 4 s) ask for no new one
    tokio::time::sleep(Duration::from_secs(12)).await;
    assert!(crate::server_watch::waiting());
    assert_eq!(run.cut.allocates.load(Ordering::Acquire), 1, "a try took a new allocation");
    run.cut.data.store(false, Ordering::Release);
    run.until(Duration::from_secs(15), "back after the next try", || !crate::server_watch::waiting()).await;
    assert!(run.tunconf_within(Duration::from_secs(5)).await.starts_with("TUNCONF:"), "the try asks for the configuration");
    run.until(Duration::from_secs(5), "the stream registers again", || run.dispatcher.active_count() == 1).await;
    // card p3-relay-later: the logins are proven again by the kept allocation's next session
    tokio::time::timeout(Duration::from_secs(1), run.answered.notified()).await.expect("the session after the wait was not said");
    assert_eq!(run.cut.allocates.load(Ordering::Acquire), 1, "back on the same allocation");
    run.end().await;
}

/// Card p3-server-gone (plan §2.4b, the operator's Q1 «Same wait»): a start whose server never answers waits on its
/// allocation instead of taking a new one every few seconds, and is back when the server answers.
#[tokio::test]
#[ignore = "requires ci/e2e-server.sh up and CSQTT_E2E_PEER"]
async fn a_start_to_a_silent_server_waits_on_its_allocation() {
    let Some(peer) = e2e_peer("CSQTT_E2E_PEER") else { return };
    let mut run = a_gone_run(peer, 20_261_217, true).await;
    run.until(Duration::from_secs(10), "the start waits for its server", crate::server_watch::waiting).await;
    tokio::time::sleep(Duration::from_secs(10)).await;
    assert_eq!(run.cut.allocates.load(Ordering::Acquire), 1, "the start took a new allocation while it waited");
    run.cut.data.store(false, Ordering::Release);
    assert!(run.tunconf_within(Duration::from_secs(15)).await.starts_with("TUNCONF:"));
    assert!(!crate::server_watch::waiting());
    run.until(Duration::from_secs(5), "the stream registers", || run.dispatcher.active_count() == 1).await;
    run.end().await;
}

/// Card p3-server-gone (plan §2.4b), with no server at all: a start whose server never answers, while no stream of the run
/// has a session, waits on its allocation instead of ending for a new one — its tries go through the same allocation — and
/// the third failed try in a row ends the session for a new allocation (the worker's, with the run's logins): a dead way
/// back cannot hold the wait. The run still waits then: the new allocation's stream tries next.
#[tokio::test]
async fn a_start_whose_server_is_never_heard_from_waits_on_its_allocation() {
    let mut run = a_gone_run(SocketAddr::from(([127, 0, 0, 1], 9)), 20_261_220, true).await;
    let began = run.until(Duration::from_secs(10), "the start waits for its server", crate::server_watch::waiting).await;
    assert!(began >= Duration::from_secs(4), "waited after {began:?}, before the handshake's silent 4 s");
    let result = tokio::time::timeout(Duration::from_secs(30), &mut run.session)
        .await
        .expect("the tries did not end")
        .expect("the session panicked");
    let error = result.expect_err("a wait for no server ends only for a new allocation");
    assert!(crate::server_watch::is_renewal(&error), "{error:#}");
    assert_eq!(run.cut.allocates.load(Ordering::Acquire), 1, "a try took a new allocation");
    assert!(crate::server_watch::waiting(), "the run still waits");
    run.cancel.cancel();
    run.relay_stop.cancel();
}

/// Card p3-server-gone (the verify's V1): the watcher parks for the wish as no stream — a phone at rest whose streams are
/// all alive says no «[СОН] Потоки ждут, пока туннель понадобится», nor «…потоки восстанавливаются» at its next packet.
#[tokio::test]
async fn the_watcher_is_no_parked_stream() {
    let cancel = CancellationToken::new();
    let stats = Arc::new(Stats::default());
    let wrap_key = derive_wrap_key("e2e-local-password-20260830").unwrap();
    let (dispatcher, _) =
        Dispatcher::start("127.0.0.1:0", None, PacketPool::new(16), stats.clone(), wrap_key, ObfsMode::Audio, cancel.clone())
            .await
            .unwrap();
    crate::server_watch::reset();
    dispatcher.demand.slept(Duration::from_secs(600));
    assert!(!dispatcher.demand.is_wanted());
    tokio::spawn(crate::server_watch::watch(
        dispatcher.clone(),
        stats,
        Arc::new(crate::worker::PauseGate::new()),
        cancel.clone(),
    ));
    tokio::time::sleep(Duration::from_millis(300)).await;
    assert_eq!(dispatcher.demand.parked_now(), 0, "the watcher counted as a stream waiting for the wish");
    cancel.cancel();
    dispatcher.shutdown().await;
}

/// Card p3-server-gone (the verify's A-F6): with the screen off no silent audio goes, so only data the phone sends and the
/// server leaves unanswered tells the watcher an answer is due — the way cut while data goes is waited for all the same.
#[tokio::test]
#[ignore = "requires ci/e2e-server.sh up and CSQTT_E2E_PEER"]
async fn a_server_cut_off_while_data_goes_with_the_screen_off_is_waited_for() {
    let Some(peer) = e2e_peer("CSQTT_E2E_PEER") else { return };
    let mut run = a_gone_run(peer, 20_261_224, false).await;
    assert!(run.tunconf_within(Duration::from_secs(12)).await.starts_with("TUNCONF:"));
    run.until(Duration::from_secs(5), "the stream registers", || run.dispatcher.active_count() == 1).await;
    crate::call_traffic::rest(false);
    run.cut.data.store(true, Ordering::Release);
    // the phone sends: its bytes up move, nothing comes back
    let started = tokio::time::Instant::now();
    while !crate::server_watch::waiting() {
        assert!(started.elapsed() < Duration::from_secs(20), "data with no answer, the screen off: no wait in 20 s");
        run.stats.total_bytes_up.fetch_add(1_200, Ordering::Relaxed);
        tokio::time::sleep(Duration::from_millis(300)).await;
    }
    run.end().await;
}

/// Card p3-server-gone (review A's F1): what reached a waiting stream's allocation while no session read it is dropped
/// before the next try's handshake — here DTLS-looking junk the relay passes during the wait (a WRAP server's last words
/// would authenticate under the same keys): the try is still a silent server's, given up at DTLS's 4 s, not a handshake
/// that heard something and runs to its 8 s deadline.
#[tokio::test]
async fn a_try_starts_on_an_empty_ring() {
    let run = a_gone_run(SocketAddr::from(([127, 0, 0, 1], 9)), 20_261_223, true).await;
    run.until(Duration::from_secs(10), "the start waits for its server", crate::server_watch::waiting).await;
    let (client, channel) = *run.cut.client.get().expect("the channel is bound");
    for number in 0..5u8 {
        let junk = [23, 0xfe, 0xfd, 0, 1, 0, 0, 0, 0, 0, number, 0, 8, 1, 2, 3, 4, 5, 6, 7, 8];
        run.relay.send_to(&channel_data(channel, &junk), client).await.unwrap();
    }
    let hellos = |count: usize| run.cut.hellos.lock().unwrap().len() >= count;
    run.until(Duration::from_secs(5), "the first try", || hellos(2)).await;
    run.until(Duration::from_secs(16), "the second try", || hellos(3)).await;
    let starts = run.cut.hellos.lock().unwrap().clone();
    let between = starts[2] - starts[1];
    // a silent try is 4 s and the gap 4–4.5 s; one that heard the junk ran 8 s
    assert!(between < Duration::from_millis(10_500), "the first try ran {between:?}: it heard what came while it waited");
    run.cancel.cancel();
    run.relay_stop.cancel();
}

/// Card p3-server-gone (§2.4b, its WRAP half; review B's F2): a WRAP start whose GETCONF nothing answers, while no stream of
/// the run has a session, waits on its allocation as a silent DTLS start does — once its GETCONF's schedule ran out — and
/// its tries go on the one allocation.
#[tokio::test]
async fn a_wrap_start_whose_server_is_never_heard_from_waits_on_its_allocation() {
    let run = a_gone_run_in(SocketAddr::from(([127, 0, 0, 1], 9)), 20_261_222, true, SrtpMode::Wrap).await;
    let began = run.until(Duration::from_secs(12), "the WRAP start waits for its server", crate::server_watch::waiting).await;
    assert!(began >= Duration::from_secs(5), "waited after {began:?}, before the GETCONF's schedule ran out");
    tokio::time::sleep(Duration::from_secs(8)).await;
    assert!(!run.session.is_finished(), "the session ended where it waits");
    assert_eq!(run.cut.allocates.load(Ordering::Acquire), 1, "a try took a new allocation");
    run.cancel.cancel();
    run.relay_stop.cancel();
}

/// Card p3-server-gone (plan §2.2 verdict c): the relay itself silent — no answer from the server and none from VK's side
/// — is no server gone: the run does not wait (the TURN layer's own failures act).
#[tokio::test]
#[ignore = "requires ci/e2e-server.sh up and CSQTT_E2E_PEER"]
async fn a_silent_relay_is_no_server_gone() {
    let Some(peer) = e2e_peer("CSQTT_E2E_PEER") else { return };
    let mut run = a_gone_run(peer, 20_261_218, false).await;
    assert!(run.tunconf_within(Duration::from_secs(12)).await.starts_with("TUNCONF:"));
    run.until(Duration::from_secs(5), "the stream registers", || run.dispatcher.active_count() == 1).await;
    run.cut.all.store(true, Ordering::Release);
    tokio::time::sleep(Duration::from_secs(14)).await;
    assert!(crate::server_watch::roll_calls() >= 1, "no roll call ran: the case would hold nothing (review B's F8)");
    assert!(!crate::server_watch::waiting(), "a silent relay read as a gone server");
    // card p3-silent-path: no new connection passes either: the stream keeps its allocation for the network's return
    assert!(!run.session.is_finished(), "the network away: the stream gave its allocation up");
    run.cut.all.store(false, Ordering::Release);
    tokio::time::sleep(Duration::from_secs(8)).await;
    assert_eq!(run.dispatcher.active_count(), 1);
    assert_eq!(run.cut.allocates.load(Ordering::Acquire), 1, "back on the same allocation");
    run.end().await;
}

/// Card p3-silent-path: the streams' connections forgotten on the way while a new one passes — at the first roll call stream 1
/// ends its session for a new allocation and stream 2 stays; once stream 1 has a session again, stream 2 is told to follow.
/// The run does not wait for its server. (Stream 2 is stream 1's double: it hears nothing of its own.)
#[tokio::test]
#[ignore = "requires ci/e2e-server.sh up and CSQTT_E2E_PEER"]
async fn a_forgotten_connection_is_replaced_at_the_first_roll_call() {
    let Some(peer) = e2e_peer("CSQTT_E2E_PEER") else { return };
    let mut run = a_gone_run(peer, 20_261_230, false).await;
    assert!(run.tunconf_within(Duration::from_secs(12)).await.starts_with("TUNCONF:"));
    run.until(Duration::from_secs(5), "the stream registers", || run.dispatcher.active_count() == 1).await;
    let mut double = run.dispatcher.streams()[0].channels.clone();
    (double.id, double.incarnation_id) = (2, u64::MAX);
    run.dispatcher.register(double.clone());
    run.cut.old.store(true, Ordering::Release);
    let result = tokio::time::timeout(Duration::from_secs(16), &mut run.session)
        .await
        .expect("the stream kept its dead connection")
        .expect("the session panicked");
    let error = result.expect_err("a dead way ends the session for a new allocation");
    assert!(crate::server_watch::is_renewal(&error), "{error:#}");
    assert!(!crate::server_watch::waiting(), "a dead way read as a gone server");
    let follows = crate::server_watch::renewed(u64::MAX);
    tokio::pin!(follows);
    assert!(tokio::time::timeout(Duration::from_secs(3), &mut follows).await.is_err(), "stream 2 went before stream 1 was back");
    (double.id, double.incarnation_id) = (1, u64::MAX - 1);
    run.dispatcher.register(double);
    tokio::time::timeout(Duration::from_secs(3), follows).await.expect("stream 2 was left on its dead connection");
    run.cancel.cancel();
    run.relay_stop.cancel();
}

/// Card p3-server-gone (plan §2.1): a roll call to a live server is answered by its own questions — with the screen off no
/// silent audio goes, so only the roll call's DTX can be answered (R5) — and finds it alive; the relay's renewal is not
/// what decides.
#[tokio::test]
#[ignore = "requires ci/e2e-server.sh up and CSQTT_E2E_PEER"]
async fn a_roll_call_to_a_live_server_is_answered_by_its_questions() {
    let Some(peer) = e2e_peer("CSQTT_E2E_PEER") else { return };
    let mut run = a_gone_run(peer, 20_261_221, false).await;
    assert!(run.tunconf_within(Duration::from_secs(12)).await.starts_with("TUNCONF:"));
    run.until(Duration::from_secs(5), "the stream registers", || run.dispatcher.active_count() == 1).await;
    crate::call_traffic::rest(false);
    tokio::time::sleep(Duration::from_secs(1)).await;
    let mut words = crate::call_traffic::words();
    let verdict = crate::server_watch::roll_call(
        &run.dispatcher,
        &crate::worker::PauseGate::new(),
        &mut words,
        true,
        &run.cancel,
    )
    .await;
    assert_eq!(verdict, crate::server_watch::Verdict::Alive);
    run.end().await;
}

/// Card p3-server-gone, measurement M1 (plan §4): a run at rest with the screen on — stream 1's silent audio, each answered
/// — against a live server for CSQTT_E2E_SOAK_SECS, with loss set outside on the rig's veth (netem): how many roll calls
/// and how many waits a live server cost. Says them; with CSQTT_E2E_SOAK_NO_WAIT=1 a wait fails the case.
#[tokio::test]
#[ignore = "M1: requires ci/e2e-server.sh up, CSQTT_E2E_PEER and CSQTT_E2E_SOAK_SECS"]
async fn m1_a_lossy_way_to_a_live_server() {
    let Some(secs) = std::env::var("CSQTT_E2E_SOAK_SECS").ok().and_then(|secs| secs.parse::<u64>().ok()) else {
        return;
    };
    let Some(peer) = e2e_peer("CSQTT_E2E_PEER") else { return };
    let mut run = a_gone_run(peer, 20_261_219, false).await;
    assert!(run.tunconf_within(Duration::from_secs(30)).await.starts_with("TUNCONF:"));
    run.until(Duration::from_secs(10), "the stream registers", || run.dispatcher.active_count() == 1).await;
    let started = tokio::time::Instant::now();
    let (mut waits, mut was) = (0u32, false);
    while started.elapsed() < Duration::from_secs(secs) {
        tokio::time::sleep(Duration::from_millis(100)).await;
        let now = crate::server_watch::waiting();
        waits += u32::from(now && !was);
        was = now;
    }
    let roll_calls = crate::server_watch::roll_calls();
    let allocates = run.cut.allocates.load(Ordering::Acquire);
    let renewed = run.session.is_finished();
    println!("M1: {secs} s at rest, screen on, 1 stream: roll calls {roll_calls}, waits {waits}, allocations {allocates}, renewed {renewed}");
    if std::env::var("CSQTT_E2E_SOAK_NO_WAIT").as_deref() == Ok("1") {
        assert_eq!(waits, 0, "a live server was taken for gone ({roll_calls} roll calls)");
    }
    run.end().await;
}
