//! The core's ClientHello, as a local TLS server sees it (card p3-https-hello-like-chrome): the Chromium profiles send
//! their extensions in a fresh order on every connection, as Chrome does (real Chrome Android 134: 48 hellos, 48 orders,
//! docs HTTPS-FINGERPRINT-MEASUREMENT §1.2), with GREASE first and last, ECH among the shuffled ones and a PSK after the
//! last GREASE, while the JA4 stays real Chrome's, and a second hello after a HelloRetryRequest keeps the first one's
//! order; Firefox keeps its one order, as real Firefox does.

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
/// real Chrome Android 134's JA4, fresh and resumed (the measurement's 47 + 5 hellos), and the core's Firefox profile's
const CHROME_JA4: &str = "t13d1516h2_8daaf6152771_d8a2da3f94cd";
const CHROME_RESUMED_JA4: &str = "t13d1517h2_8daaf6152771_b6f405a00624";
const FIREFOX_JA4: &str = "t13d1717h2_5b57614c22b0_3cbfd9057e0d";
/// the 16 extensions real Chrome 134 sent between its two GREASE ones
const CHROME_MIDDLE: [u16; 16] = [
    0x0000, 0x0005, 0x000a, 0x000b, 0x000d, 0x0010, 0x0012, 0x0017, 0x001b, 0x0023, 0x002b, 0x002d, 0x0033, 0x44cd,
    0xfe0d, 0xff01,
];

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
    let mut at = 4 + 2 + 32;
    at += 1 + usize::from(body[at]);
    let cipher_len = usize::from(u16_at(body, at));
    let ciphers = u16_list(&body[at + 2..at + 2 + cipher_len]);
    at += 2 + cipher_len;
    at += 1 + usize::from(body[at]);
    let end = at + 2 + usize::from(u16_at(body, at));
    at += 2;
    let mut hello =
        Hello { ciphers, extensions: Vec::new(), signature_algorithms: Vec::new(), versions: Vec::new(), alpn: Vec::new() };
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
    for _ in 0..10 {
        let hello = hello_of_request(&client(Impersonate::FirefoxV146, address, &cert_der), address, &mut received).await;
        assert_eq!(ja4(&hello), FIREFOX_JA4);
        orders.insert(hello.extensions);
    }
    assert_eq!(orders.len(), 1, "Firefox's order moved: {orders:04x?}");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_retried_chrome_hello_keeps_the_first_ones_order() {
    let (address, cert_der, mut received) = start_server(true).await;
    let mut orders = HashSet::new();
    for _ in 0..5 {
        let hellos = hellos_of_request(&client(Impersonate::ChromeV146, address, &cert_der), address, &mut received).await;
        assert_eq!(hellos.len(), 2, "no HelloRetryRequest");
        assert_eq!(middle_of(&hellos[1]), middle_of(&hellos[0]), "the retried hello moved its extensions");
        orders.insert(middle_of(&hellos[0]));
    }
    assert_eq!(orders.len(), 5);
}
