//! The core's ClientHello, as a local TLS server sees it (card p3-https-hello-like-chrome): the Chromium profiles send
//! their extensions in a fresh order on every connection, as Chrome does (real Chrome Android 134: 48 hellos, 48 orders,
//! docs HTTPS-FINGERPRINT-MEASUREMENT §1.2), with GREASE first and last, ECH among the shuffled ones and a PSK after the
//! last GREASE, while the JA4 stays real Chrome's, and a second hello after a HelloRetryRequest keeps the first one's
//! order; Firefox keeps its one order, as real Firefox does.
//!
//! Card p3-https-alps-grease-like-chrome: a Chromium hello carries Chrome's bytes in every extension — ALPS "h2", the
//! last GREASE one zero byte, an ECH GREASE of one of Chrome's four sizes — and its GREASE values are drawn as BoringSSL
//! draws Chrome's, from a secret seed rather than from the hello's own random, so the hello is as long as Chrome's.

use std::collections::HashSet;
use std::net::SocketAddr;
use std::pin::Pin;
use std::sync::{Arc, Mutex};
use std::task::{Context, Poll};
use std::time::Duration;

use primp::{Impersonate, ImpersonateOS};
use sha2::{Digest, Sha256};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, ReadBuf};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::mpsc;
use turn_rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};

const HOST: &str = "hello.test";
const EXT_SERVER_NAME: u16 = 0x0000;
const EXT_ALPN: u16 = 0x0010;
const EXT_SUPPORTED_VERSIONS: u16 = 0x002b;
const EXT_SIGNATURE_ALGORITHMS: u16 = 0x000d;
const EXT_PRE_SHARED_KEY: u16 = 0x0029;
const EXT_ECH: u16 = 0xfe0d;
const EXT_SUPPORTED_GROUPS: u16 = 0x000a;
const EXT_SESSION_TICKET: u16 = 0x0023;
const EXT_KEY_SHARE: u16 = 0x0033;
/// real Chrome Android 134's JA4, fresh and resumed (the measurement's 47 + 5 hellos), and the core's Firefox profile's
const CHROME_JA4: &str = "t13d1516h2_8daaf6152771_d8a2da3f94cd";
const CHROME_RESUMED_JA4: &str = "t13d1517h2_8daaf6152771_b6f405a00624";
const FIREFOX_JA4: &str = "t13d1717h2_5b57614c22b0_3cbfd9057e0d";
/// the 16 extensions real Chrome 134 sent between its two GREASE ones
const CHROME_MIDDLE: [u16; 16] = [
    0x0000, 0x0005, 0x000a, 0x000b, 0x000d, 0x0010, 0x0012, 0x0017, 0x001b, 0x0023, 0x002b, 0x002d, 0x0033, 0x44cd,
    0xfe0d, 0xff01,
];

/// Real Chrome A134's bodies of the extensions that carry nothing of the connection's own (the measurement's reference
/// hellos, docs HTTPS-FINGERPRINT-MEASUREMENT §2a and §8, and BoringSSL's encoders for the bodies it did not print).
const CHROME_FIXED_BODIES: [(u16, &[u8]); 11] = [
    (0x0005, &[1, 0, 0, 0, 0]), // status_request: OCSP, no responder ids, no extensions
    (0x000b, &[1, 0]),          // ec_point_formats: uncompressed
    (0x000d, &[0, 16, 4, 3, 8, 4, 4, 1, 5, 3, 8, 5, 5, 1, 8, 6, 6, 1]), // signature_algorithms
    (0x0010, b"\x00\x0c\x02h2\x08http/1.1"), // ALPN
    (0x0012, &[]),           // signed_certificate_timestamp
    (0x0017, &[]),           // extended_master_secret
    (0x001b, &[2, 0, 2]),    // compress_certificate: brotli
    (0x0023, &[]),           // session_ticket: none held
    (0x002d, &[1, 1]),       // psk_key_exchange_modes: psk_dhe_ke
    (0x44cd, b"\x00\x03\x02h2"), // ALPS: "h2" (primp sent C9 BB 32)
    (0xff01, &[0]),          // renegotiation_info: empty
];
/// a Chromium hello's length less its host name, ECH body and ticket: real Chrome A134's in 47 of 47 fresh hellos
const CHROME_NET_HELLO_LEN: usize = 1515;
/// Chrome's ECH GREASE payload sizes (BoringSSL: 32 × 4..=7 + the AEAD tag); A134 53 of 53, Chrome 155 52 of 52
const CHROME_ECH_PAYLOADS: [usize; 4] = [144, 176, 208, 240];

fn is_grease(value: u16) -> bool {
    value & 0x0f0f == 0x0a0a && value >> 8 == value & 0xff
}

#[derive(Debug)]
struct Hello {
    ciphers: Vec<u16>,
    extensions: Vec<u16>,
    signature_algorithms: Vec<u16>,
    versions: Vec<u16>,
    alpn: Vec<String>,
    /// the handshake message's length, its random, and each extension's body in the order sent
    handshake_len: usize,
    random: Vec<u8>,
    bodies: Vec<(u16, Vec<u8>)>,
}

impl Hello {
    fn body(&self, kind: u16) -> &[u8] {
        &self.bodies.iter().find(|(k, _)| *k == kind).unwrap_or_else(|| panic!("no extension {kind:04x}")).1
    }
}

fn u16_at(bytes: &[u8], at: usize) -> u16 {
    u16::from_be_bytes([bytes[at], bytes[at + 1]])
}

fn u16_list(bytes: &[u8]) -> Vec<u16> {
    bytes.chunks_exact(2).map(|pair| u16::from_be_bytes([pair[0], pair[1]])).collect()
}

/// One TLS record holding a ClientHello, parsed.
fn parse_hello(record: &[u8]) -> Hello {
    assert_eq!(record[0], 22, "not a handshake record");
    let body = &record[5..];
    assert_eq!(body[0], 1, "not a ClientHello");
    let handshake_len = usize::from(body[1]) << 16 | usize::from(u16_at(body, 2));
    let random = body[6..38].to_vec();
    let mut at = 4 + 2 + 32;
    at += 1 + usize::from(body[at]);
    let cipher_len = usize::from(u16_at(body, at));
    let ciphers = u16_list(&body[at + 2..at + 2 + cipher_len]);
    at += 2 + cipher_len;
    at += 1 + usize::from(body[at]);
    let end = at + 2 + usize::from(u16_at(body, at));
    at += 2;
    let mut hello = Hello {
        ciphers,
        extensions: Vec::new(),
        signature_algorithms: Vec::new(),
        versions: Vec::new(),
        alpn: Vec::new(),
        handshake_len,
        random,
        bodies: Vec::new(),
    };
    while at < end {
        let kind = u16_at(body, at);
        let len = usize::from(u16_at(body, at + 2));
        let data = &body[at + 4..at + 4 + len];
        match kind {
            EXT_SIGNATURE_ALGORITHMS => hello.signature_algorithms = u16_list(&data[2..]),
            EXT_SUPPORTED_VERSIONS => hello.versions = u16_list(&data[1..]),
            EXT_ALPN => {
                let mut name = 2;
                while name < data.len() {
                    let name_len = usize::from(data[name]);
                    hello.alpn.push(String::from_utf8_lossy(&data[name + 1..name + 1 + name_len]).into_owned());
                    name += 1 + name_len;
                }
            }
            _ => {}
        }
        hello.extensions.push(kind);
        hello.bodies.push((kind, data.to_vec()));
        at += 4 + len;
    }
    hello
}

fn hex_list(values: impl IntoIterator<Item = u16>) -> String {
    values.into_iter().map(|value| format!("{value:04x}")).collect::<Vec<_>>().join(",")
}

fn sha12(text: &str) -> String {
    hex::encode(Sha256::digest(text.as_bytes()))[..12].to_owned()
}

/// FoxIO's JA4 over TCP: GREASE left out everywhere, SNI and ALPN counted but not hashed.
fn ja4(hello: &Hello) -> String {
    let version = match hello.versions.iter().copied().filter(|v| !is_grease(*v)).max() {
        Some(0x0304) => "13",
        Some(0x0303) => "12",
        other => panic!("supported_versions {other:?}"),
    };
    let sni = if hello.extensions.contains(&EXT_SERVER_NAME) { 'd' } else { 'i' };
    let mut ciphers: Vec<u16> = hello.ciphers.iter().copied().filter(|c| !is_grease(*c)).collect();
    let extensions: Vec<u16> = hello.extensions.iter().copied().filter(|e| !is_grease(*e)).collect();
    let alpn = hello.alpn.first().map_or("00".to_owned(), |first| {
        format!("{}{}", first.chars().next().unwrap(), first.chars().last().unwrap())
    });
    let a = format!("t{version}{sni}{:02}{:02}{alpn}", ciphers.len().min(99), extensions.len().min(99));
    ciphers.sort_unstable();
    let mut hashed: Vec<u16> =
        extensions.iter().copied().filter(|e| *e != EXT_SERVER_NAME && *e != EXT_ALPN).collect();
    hashed.sort_unstable();
    let signatures = hello.signature_algorithms.iter().copied().filter(|s| !is_grease(*s));
    format!("{a}_{}_{}", sha12(&hex_list(ciphers)), sha12(&format!("{}_{}", hex_list(hashed), hex_list(signatures))))
}

/// A TCP stream that keeps a copy of every byte read from it: the client's side of the handshake, as sent.
struct Recorded {
    stream: TcpStream,
    read: Arc<Mutex<Vec<u8>>>,
}

impl AsyncRead for Recorded {
    fn poll_read(mut self: Pin<&mut Self>, cx: &mut Context<'_>, buf: &mut ReadBuf<'_>) -> Poll<std::io::Result<()>> {
        let before = buf.filled().len();
        let polled = Pin::new(&mut self.stream).poll_read(cx, buf);
        if let Poll::Ready(Ok(())) = polled {
            self.read.lock().unwrap().extend_from_slice(&buf.filled()[before..]);
        }
        polled
    }
}

impl AsyncWrite for Recorded {
    fn poll_write(mut self: Pin<&mut Self>, cx: &mut Context<'_>, data: &[u8]) -> Poll<std::io::Result<usize>> {
        Pin::new(&mut self.stream).poll_write(cx, data)
    }
    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<std::io::Result<()>> {
        Pin::new(&mut self.stream).poll_flush(cx)
    }
    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<std::io::Result<()>> {
        Pin::new(&mut self.stream).poll_shutdown(cx)
    }
}

/// The ClientHello records among a connection's first bytes (two after a HelloRetryRequest).
fn client_hellos(bytes: &[u8]) -> Vec<Vec<u8>> {
    let mut hellos = Vec::new();
    let mut at = 0;
    while at + 5 <= bytes.len() {
        let whole = 5 + usize::from(u16_at(bytes, at + 3));
        if at + whole > bytes.len() {
            break;
        }
        if bytes[at] == 22 && bytes[at + 5] == 1 {
            hellos.push(bytes[at..at + whole].to_vec());
        }
        at += whole;
    }
    hellos
}

/// A local HTTPS server for `hello.test` that hands each connection's ClientHello records to the test once its handshake
/// is done, then answers one HTTP/1.1 request with an empty 204 and closes, so a client's next request opens a new
/// connection (and resumes). `p384_only` leaves the server one group the core offers no key share for, so it asks for
/// another hello (a HelloRetryRequest).
async fn start_server(p384_only: bool) -> (SocketAddr, Vec<u8>, mpsc::UnboundedReceiver<Vec<Vec<u8>>>) {
    let certified = rcgen::generate_simple_self_signed(vec![HOST.to_owned()]).unwrap();
    let cert_der = certified.cert.der().to_vec();
    let key = PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(certified.key_pair.serialize_der()));
    let mut provider = turn_rustls::crypto::aws_lc_rs::default_provider();
    if p384_only {
        provider.kx_groups = vec![turn_rustls::crypto::aws_lc_rs::kx_group::SECP384R1];
    }
    let mut config = turn_rustls::ServerConfig::builder_with_provider(Arc::new(provider))
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_no_client_auth()
        .with_single_cert(vec![CertificateDer::from(cert_der.clone())], key)
        .unwrap();
    config.alpn_protocols = vec![b"http/1.1".to_vec()];
    let acceptor = turn_tokio_rustls::TlsAcceptor::from(Arc::new(config));
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    let (hellos, received) = mpsc::unbounded_channel();
    tokio::spawn(async move {
        loop {
            let Ok((stream, _)) = listener.accept().await else { return };
            let acceptor = acceptor.clone();
            let hellos = hellos.clone();
            tokio::spawn(async move {
                let read = Arc::new(Mutex::new(Vec::new()));
                let accepted = acceptor.accept(Recorded { stream, read: read.clone() }).await;
                let _ = hellos.send(client_hellos(&read.lock().unwrap()));
                let Ok(mut tls) = accepted else { return };
                let mut request = Vec::new();
                let mut chunk = [0u8; 4096];
                while !request.windows(4).any(|w| w == b"\r\n\r\n") {
                    match tls.read(&mut chunk).await {
                        Ok(0) | Err(_) => return,
                        Ok(n) => request.extend_from_slice(&chunk[..n]),
                    }
                }
                let _ = tls.write_all(b"HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n").await;
                let _ = tls.shutdown().await;
            });
        }
    });
    (address, cert_der, received)
}

fn client(impersonate: Impersonate, address: SocketAddr, cert_der: &[u8]) -> primp::Client {
    primp::Client::builder()
        .impersonate(impersonate)
        .impersonate_os(ImpersonateOS::Android)
        .resolve(HOST, address)
        // the test talks to its own server only, whatever proxy the environment names
        .no_proxy()
        .add_root_certificate(primp::Certificate::from_der(cert_der).unwrap())
        .timeout(Duration::from_secs(10))
        .build()
        .unwrap()
}

/// One request on `client`; the ClientHellos of the connection it opened.
async fn hellos_of_request(
    client: &primp::Client,
    address: SocketAddr,
    received: &mut mpsc::UnboundedReceiver<Vec<Vec<u8>>>,
) -> Vec<Hello> {
    let response = client.get(format!("https://{HOST}:{}/", address.port())).send().await.unwrap();
    assert_eq!(response.status().as_u16(), 204);
    let records = tokio::time::timeout(Duration::from_secs(5), received.recv()).await.unwrap().unwrap();
    records.iter().map(|record| parse_hello(record)).collect()
}

/// One request on `client`; the one ClientHello of the connection it opened.
async fn hello_of_request(
    client: &primp::Client,
    address: SocketAddr,
    received: &mut mpsc::UnboundedReceiver<Vec<Vec<u8>>>,
) -> Hello {
    let mut hellos = hellos_of_request(client, address, received).await;
    assert_eq!(hellos.len(), 1, "a connection sent {} hellos", hellos.len());
    hellos.remove(0)
}

/// The extensions between the two GREASE ones, after checking GREASE is first and last (but for a PSK, which is last).
fn middle_of(hello: &Hello) -> Vec<u16> {
    let extensions = &hello.extensions;
    let resumed = extensions.last() == Some(&EXT_PRE_SHARED_KEY);
    let end = extensions.len() - usize::from(resumed);
    assert!(is_grease(extensions[0]), "GREASE is not first: {extensions:04x?}");
    assert!(is_grease(extensions[end - 1]), "GREASE is not last: {extensions:04x?}");
    assert!(!extensions[..end].contains(&EXT_PRE_SHARED_KEY), "a PSK before the end: {extensions:04x?}");
    extensions[1..end - 1].to_vec()
}

/// A hello's GREASE values: cipher suite, group, first extension, last extension, version.
fn grease_of(hello: &Hello) -> [u16; 5] {
    let end = hello.extensions.len() - usize::from(hello.extensions.last() == Some(&EXT_PRE_SHARED_KEY));
    [
        hello.ciphers[0],
        u16_at(hello.body(EXT_SUPPORTED_GROUPS), 2),
        hello.extensions[0],
        hello.extensions[end - 1],
        u16_at(hello.body(EXT_SUPPORTED_VERSIONS), 1),
    ]
}

/// Holds every extension body of a fresh Chromium hello to real Chrome A134's (`host` its server name), and its length
/// to Chrome's; returns its ECH GREASE payload's length.
fn assert_chrome_bodies(hello: &Hello, host: &str) -> usize {
    middle_of(hello);
    let (first, last) = (hello.extensions[0], hello.extensions[hello.extensions.len() - 1]);
    assert_eq!(hello.body(first), b"", "the first GREASE extension carries a body");
    assert_eq!(hello.body(last), [0], "the last GREASE extension is not one zero byte");
    for (kind, body) in CHROME_FIXED_BODIES {
        assert_eq!(hello.body(kind), body, "extension {kind:04x}");
    }
    let mut sni = vec![0, host.len() as u8 + 3, 0, 0, host.len() as u8];
    sni.extend_from_slice(host.as_bytes());
    assert_eq!(hello.body(EXT_SERVER_NAME), sni);
    // GREASE, X25519MLKEM768, x25519, P-256, P-384
    let groups = hello.body(EXT_SUPPORTED_GROUPS);
    let grease_group = u16_at(groups, 2);
    assert!(is_grease(grease_group), "groups {groups:02x?}");
    assert_eq!(groups[..2], [0, 10]);
    assert_eq!(groups[4..], [0x11, 0xec, 0x00, 0x1d, 0x00, 0x17, 0x00, 0x18]);
    // GREASE, TLS 1.3, TLS 1.2
    let versions = hello.body(EXT_SUPPORTED_VERSIONS);
    assert!(versions.len() == 7 && versions[0] == 6 && is_grease(u16_at(versions, 1)), "versions {versions:02x?}");
    assert_eq!(versions[3..], [3, 4, 3, 3]);
    // the groups' GREASE with one zero byte, X25519MLKEM768 (1216 bytes), x25519 (32 bytes)
    let shares = hello.body(EXT_KEY_SHARE);
    assert_eq!(usize::from(u16_at(shares, 0)), shares.len() - 2);
    assert_eq!(shares[2..7], [(grease_group >> 8) as u8, grease_group as u8, 0, 1, 0]);
    assert_eq!((u16_at(shares, 7), u16_at(shares, 9)), (0x11ec, 1216));
    assert_eq!((u16_at(shares, 1227), u16_at(shares, 1229)), (0x001d, 32));
    assert_eq!(shares.len(), 1231 + 32);
    // ECH GREASE: outer, HKDF-SHA256, AES-128-GCM, a config id, a 32-byte enc, a payload of one of Chrome's sizes
    let ech = hello.body(EXT_ECH);
    assert_eq!((ech[..5].to_vec(), u16_at(ech, 6)), (vec![0, 0, 1, 0, 1], 32), "ECH {:02x?}", &ech[..8]);
    let payload = usize::from(u16_at(ech, 40));
    assert_eq!(ech.len(), 42 + payload);
    assert!(CHROME_ECH_PAYLOADS.contains(&payload), "an ECH GREASE payload of {payload} bytes");
    assert_eq!(hello.bodies.len(), 18, "every extension checked");
    let net = hello.handshake_len - host.len() - ech.len() - hello.body(EXT_SESSION_TICKET).len();
    assert_eq!(net, CHROME_NET_HELLO_LEN, "the hello's length less its host name, ECH and ticket");
    payload
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn chromium_hellos_carry_chromes_bytes_and_grease() {
    let (address, cert_der, mut received) = start_server(false).await;
    let mut payloads = HashSet::new();
    let (mut hellos, mut by_random, mut cipher_is_group) = (0, 0, 0);
    let (mut values, mut versions) = (HashSet::new(), HashSet::new());
    for impersonate in [Impersonate::ChromeV146, Impersonate::EdgeV146, Impersonate::OperaV130] {
        for _ in 0..60 {
            let hello = hello_of_request(&client(impersonate, address, &cert_der), address, &mut received).await;
            payloads.insert(assert_chrome_bodies(&hello, HOST));
            let grease = grease_of(&hello);
            assert!(grease.iter().all(|value| is_grease(*value)), "{impersonate:?}: {grease:04x?}");
            assert_ne!(grease[2], grease[3], "the two GREASE extensions share a value");
            // primp's rule: the cipher suite's GREASE from the hello's random, its first byte's high nibble (0 read as 1)
            let nibble = (hello.random[0] >> 4).max(1);
            by_random += usize::from(grease[0] == u16::from_be_bytes([nibble << 4 | 0x0a; 2]));
            cipher_is_group += usize::from(grease[0] == grease[1]);
            versions.insert(grease[4]);
            // the cipher suite's and the group's, each drawn straight from its seed byte (the last extension's can
            // become 0x0a0a by its `^ 0x1010`, the version's was 0x0a0a in every hello before)
            values.extend([grease[0], grease[1]]);
            hellos += 1;
        }
    }
    assert_eq!(payloads.len(), 4, "ECH GREASE payloads {payloads:?}: not every size of Chrome's");
    // BoringSSL draws each GREASE value from its own byte of a secret seed: one in 16 of the cipher suite's matches the
    // random's rule (~11 of 180), the cipher suite's and the group's meet one time in 16, and 0x0a0a is one of the 16
    // (missed in 360 draws with (15/16)^360 ≈ 1e-10)
    assert!(by_random < hellos / 4, "{by_random} of {hellos} cipher suite GREASE values follow the hello's random");
    assert!(cipher_is_group > 0, "the cipher suite's and the group's GREASE never met in {hellos} hellos");
    assert!(versions.len() >= 8, "the version GREASE took only {versions:04x?}");
    assert!(values.contains(&0x0a0a), "0x0a0a never drawn for a cipher suite or a group in {hellos} hellos");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn chromium_profiles_send_a_fresh_extension_order_on_every_connection() {
    let (address, cert_der, mut received) = start_server(false).await;
    let mut ech_places = HashSet::new();
    for impersonate in [Impersonate::ChromeV146, Impersonate::EdgeV146, Impersonate::OperaV130] {
        let mut orders = HashSet::new();
        for _ in 0..60 {
            // a fresh client, as each run of the core builds its own: no session to resume
            let hello = hello_of_request(&client(impersonate, address, &cert_der), address, &mut received).await;
            assert_eq!(ja4(&hello), CHROME_JA4, "{impersonate:?}");
            let middle = middle_of(&hello);
            let mut set = middle.clone();
            set.sort_unstable();
            assert_eq!(set, CHROME_MIDDLE, "{impersonate:?}");
            ech_places.insert(middle.iter().position(|e| *e == EXT_ECH).unwrap());
            orders.insert(middle);
        }
        assert_eq!(orders.len(), 60, "{impersonate:?}: an order came twice in 60 connections");
    }
    // ECH is shuffled with the rest (Chrome's: anywhere in 1..=16 over 53 hellos), not pinned next to the first GREASE
    assert!(ech_places.len() >= 12, "ECH stood only at {ech_places:?}");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_resumed_chrome_hello_puts_its_psk_after_the_last_grease() {
    let (address, cert_der, mut received) = start_server(false).await;
    let client = client(Impersonate::ChromeV146, address, &cert_der);
    let first = hello_of_request(&client, address, &mut received).await;
    assert!(!first.extensions.contains(&EXT_PRE_SHARED_KEY), "the first connection resumed");
    let mut orders = HashSet::new();
    for _ in 0..5 {
        let hello = hello_of_request(&client, address, &mut received).await;
        assert_eq!(hello.extensions.last(), Some(&EXT_PRE_SHARED_KEY), "not resumed: {:04x?}", hello.extensions);
        assert_eq!(ja4(&hello), CHROME_RESUMED_JA4);
        orders.insert(middle_of(&hello));
    }
    assert_eq!(orders.len(), 5, "one client's connections repeated an order");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn firefox_keeps_its_one_order() {
    let (address, cert_der, mut received) = start_server(false).await;
    let mut orders = HashSet::new();
    let mut ech_payloads = HashSet::new();
    for _ in 0..10 {
        let hello = hello_of_request(&client(Impersonate::FirefoxV146, address, &cert_der), address, &mut received).await;
        assert_eq!(ja4(&hello), FIREFOX_JA4);
        ech_payloads.insert(usize::from(u16_at(hello.body(EXT_ECH), 40)));
        orders.insert(hello.extensions);
    }
    assert_eq!(orders.len(), 1, "Firefox's order moved: {orders:04x?}");
    // Chrome's ECH sizes are the Chromium hello's: Firefox keeps rustls' draw, any size of 144..=240
    assert!(ech_payloads.iter().any(|payload| !CHROME_ECH_PAYLOADS.contains(payload)), "Firefox's ECH {ech_payloads:?}");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_retried_chrome_hello_keeps_the_first_ones_order() {
    let (address, cert_der, mut received) = start_server(true).await;
    let mut orders = HashSet::new();
    for _ in 0..5 {
        let hellos = hellos_of_request(&client(Impersonate::ChromeV146, address, &cert_der), address, &mut received).await;
        assert_eq!(hellos.len(), 2, "no HelloRetryRequest");
        assert_eq!(middle_of(&hellos[1]), middle_of(&hellos[0]), "the retried hello moved its extensions");
        // and keeps its GREASE values and its ECH GREASE, as Chrome's does (BoringSSL keeps hs->grease_seed)
        assert_eq!(grease_of(&hellos[1]), grease_of(&hellos[0]), "the retried hello drew new GREASE values");
        assert_eq!(hellos[1].body(EXT_ECH), hellos[0].body(EXT_ECH), "the retried hello's ECH GREASE changed");
        assert_eq!(hellos[1].body(hellos[1].extensions[hellos[1].extensions.len() - 1]), [0]);
        orders.insert(middle_of(&hellos[0]));
    }
    assert_eq!(orders.len(), 5);
}

/// A server that negotiates ALPS for h2, as Google's BoringSSL servers do, gets Chrome's answer — a client
/// EncryptedExtensions with Chrome's empty h2 settings — and the request goes through (the server names what it
/// negotiated in its answer). Ignored: no Rust TLS server negotiates ALPS; run it against one that does and answers so
/// (card p3-https-alps-grease-like-chrome ran BoringSSL's own Go TLS test peer) with
/// `CSQTT_ALPS_PEER=127.0.0.1:<port> CSQTT_ALPS_PEER_CERT=<its certificate, PEM> cargo test -- --ignored alps_server`.
/// Without them it is skipped: `ci/test.sh e2e` runs every ignored test.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
#[ignore = "requires a server that negotiates ALPS, CSQTT_ALPS_PEER and CSQTT_ALPS_PEER_CERT"]
async fn an_alps_server_gets_chromes_answer() {
    let (Ok(peer), Ok(cert)) = (std::env::var("CSQTT_ALPS_PEER"), std::env::var("CSQTT_ALPS_PEER_CERT")) else {
        eprintln!("skipped: CSQTT_ALPS_PEER and CSQTT_ALPS_PEER_CERT (a server that negotiates ALPS) are not set");
        return;
    };
    let address: SocketAddr = peer.parse().unwrap();
    let pem = std::fs::read(cert).unwrap();
    for impersonate in [Impersonate::ChromeV146, Impersonate::EdgeV146, Impersonate::OperaV130] {
        let client = primp::Client::builder()
            .impersonate(impersonate)
            .impersonate_os(ImpersonateOS::Android)
            .resolve("alps.test", address)
            .no_proxy()
            .add_root_certificate(primp::Certificate::from_pem(&pem).unwrap())
            .timeout(Duration::from_secs(10))
            .build()
            .unwrap();
        let response = client
            .get(format!("https://alps.test:{}/", address.port()))
            .send()
            .await
            .unwrap_or_else(|error| panic!("{impersonate:?}: no answer from the ALPS server: {error:#}"));
        assert_eq!(response.status().as_u16(), 200);
        assert_eq!(response.text().await.unwrap(), r#"alps-peer ok: alpn h2, alps true, client settings """#, "{impersonate:?}");
    }
}
