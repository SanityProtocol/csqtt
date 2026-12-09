//! The core's requests to VK as a local server sees them (card p3-request-shape-like-web): each is written as the web
//! client's own — the headers and their order of real Chrome Android 134 and Firefox 158 (docs
//! HTTPS-FINGERPRINT-MEASUREMENT §2b, §2c), a preflight before a request CORS has a browser check first, kept as Chrome
//! keeps it, HTTP/1.1 in a browser's case with `Host` first, cookies one a field over HTTP/2, the HTTP/2 weight of a
//! fetch, and Chrome's PING with the first request after ten quiet seconds (real Chrome 155 against a local server,
//! 2026-12-08: 9 s, none; 11 s, one; numbered from 1 per connection; HEADERS, PING, DATA).

use std::collections::HashMap;
use std::net::SocketAddr;
use std::pin::Pin;
use std::sync::{Arc, Mutex};
use std::task::{Context, Poll};
use std::time::Duration;

use primp::{Impersonate, ImpersonateOS, Method};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, ReadBuf};
use tokio::net::TcpListener;
use turn_rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};

use crate::vk_web::{Body, Kind, Request, TEAMS, VK, Web};

const TEAMS_API: &str = "u.myteam.vmailru.net";
const OK_API: &str = "calls.okcdn.ru";
const ID_HOST: &str = "id.vk.ru";
const LANGUAGES: &str = "en-US,en;q=0.9";

/// Real Chrome Android 134's header order (the measurement's rows to u.myteam.vmailru.net and calls.okcdn.ru).
const CHROME_POST: [&str; 15] = [
    "content-length",
    "sec-ch-ua-platform",
    "user-agent",
    "sec-ch-ua",
    "content-type",
    "sec-ch-ua-mobile",
    "accept",
    "origin",
    "sec-fetch-site",
    "sec-fetch-mode",
    "sec-fetch-dest",
    "referer",
    "accept-encoding",
    "accept-language",
    "priority",
];
const CHROME_PREFLIGHT: [&str; 12] = [
    "accept",
    "access-control-request-method",
    "access-control-request-headers",
    "origin",
    "user-agent",
    "sec-fetch-mode",
    "sec-fetch-site",
    "sec-fetch-dest",
    "referer",
    "accept-encoding",
    "accept-language",
    "priority",
];
const CHROME_DOCUMENT: [&str; 13] = [
    "sec-ch-ua",
    "sec-ch-ua-mobile",
    "sec-ch-ua-platform",
    "upgrade-insecure-requests",
    "user-agent",
    "accept",
    "sec-fetch-site",
    "sec-fetch-mode",
    "sec-fetch-dest",
    "referer",
    "accept-encoding",
    "accept-language",
    "priority",
];
/// Real Chrome Android 134's POST to calls.okcdn.ru over HTTP/1.1, name for name and in its case.
const CHROME_HTTP1: [&str; 16] = [
    "Host",
    "Connection",
    "Content-Length",
    "sec-ch-ua-platform",
    "User-Agent",
    "sec-ch-ua",
    "Content-Type",
    "sec-ch-ua-mobile",
    "Accept",
    "Origin",
    "Sec-Fetch-Site",
    "Sec-Fetch-Mode",
    "Sec-Fetch-Dest",
    "Referer",
    "Accept-Encoding",
    "Accept-Language",
];
/// Real Firefox 158's script POST to api.vk.ru (the measurement's desktop reference), less its cookies.
const FIREFOX_POST: [&str; 13] = [
    "user-agent",
    "accept",
    "accept-language",
    "accept-encoding",
    "referer",
    "content-type",
    "content-length",
    "origin",
    "sec-fetch-dest",
    "sec-fetch-mode",
    "sec-fetch-site",
    "priority",
    "te",
];

/// A stream that keeps a copy of every byte read from it: the client's plaintext, as the server read it.
struct Recorded<S> {
    stream: S,
    read: Arc<Mutex<Vec<u8>>>,
}

impl<S: AsyncRead + Unpin> AsyncRead for Recorded<S> {
    fn poll_read(mut self: Pin<&mut Self>, cx: &mut Context<'_>, buf: &mut ReadBuf<'_>) -> Poll<std::io::Result<()>> {
        let before = buf.filled().len();
        let polled = Pin::new(&mut self.stream).poll_read(cx, buf);
        if let Poll::Ready(Ok(())) = polled {
            self.read.lock().unwrap().extend_from_slice(&buf.filled()[before..]);
        }
        polled
    }
}

impl<S: AsyncWrite + Unpin> AsyncWrite for Recorded<S> {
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

/// One request the server took: its method, path and headers in the order they came (a repeated name, as cookie
/// crumbs, follows its first).
#[derive(Clone, Debug)]
struct Seen {
    method: String,
    path: String,
    headers: Vec<(String, String)>,
}

impl Seen {
    fn names(&self) -> Vec<&str> {
        let mut names: Vec<&str> = Vec::new();
        for (name, _) in &self.headers {
            if names.last() != Some(&name.as_str()) {
                names.push(name);
            }
        }
        names
    }

    fn header(&self, name: &str) -> Option<&str> {
        self.headers.iter().find(|(known, _)| known.eq_ignore_ascii_case(name)).map(|(_, value)| value.as_str())
    }
}

/// What the local server answers a preflight with.
#[derive(Clone, Copy)]
enum Preflights {
    Allow { max_age: Option<u32> },
    /// a status other than 2xx, everything else allowed
    Refuse(u16),
}

struct Server {
    address: SocketAddr,
    cert_der: Vec<u8>,
    seen: Arc<Mutex<Vec<Seen>>>,
    /// each connection's plaintext from the client, in the order the connections came
    connections: Arc<Mutex<Vec<Arc<Mutex<Vec<u8>>>>>>,
}

/// A local HTTPS server for the hosts the core talks to: over h2 (`http2`) or HTTP/1.1 alone, as calls.okcdn.ru picks.
/// It answers every request `{}` and a preflight by `preflights`.
async fn start_server(http2: bool, preflights: Preflights) -> Server {
    let names = vec![TEAMS_API.to_owned(), OK_API.to_owned(), ID_HOST.to_owned(), "api.vk.ru".to_owned()];
    let certified = rcgen::generate_simple_self_signed(names).unwrap();
    let cert_der = certified.cert.der().to_vec();
    let key = PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(certified.key_pair.serialize_der()));
    let provider = turn_rustls::crypto::aws_lc_rs::default_provider();
    let mut config = turn_rustls::ServerConfig::builder_with_provider(Arc::new(provider))
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_no_client_auth()
        .with_single_cert(vec![CertificateDer::from(cert_der.clone())], key)
        .unwrap();
    config.alpn_protocols = if http2 { vec![b"h2".to_vec()] } else { vec![b"http/1.1".to_vec()] };
    let acceptor = turn_tokio_rustls::TlsAcceptor::from(Arc::new(config));
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    let seen = Arc::new(Mutex::new(Vec::new()));
    let connections = Arc::new(Mutex::new(Vec::new()));
    let (seen_by_server, connections_by_server) = (seen.clone(), connections.clone());
    tokio::spawn(async move {
        loop {
            let Ok((stream, _)) = listener.accept().await else { return };
            let Ok(tls) = acceptor.accept(stream).await else { continue };
            let read = Arc::new(Mutex::new(Vec::new()));
            connections_by_server.lock().unwrap().push(read.clone());
            let recorded = Recorded { stream: tls, read };
            let seen = seen_by_server.clone();
            if http2 {
                tokio::spawn(serve_h2(recorded, seen, preflights));
            } else {
                tokio::spawn(serve_http1(recorded, seen, preflights));
            }
        }
    });
    Server { address, cert_der, seen, connections }
}

fn preflight_answer(preflights: Preflights, origin: &str) -> (u16, Vec<(&'static str, String)>) {
    match preflights {
        // everything allowed but the status: only the status refuses
        Preflights::Refuse(status) => (status, preflight_answer(Preflights::Allow { max_age: Some(600) }, origin).1),
        Preflights::Allow { max_age } => {
            let mut headers = vec![
                ("access-control-allow-origin", origin.to_owned()),
                ("access-control-allow-headers", "content-type, x-teams-aimsid".to_owned()),
                ("access-control-allow-methods", "POST, GET, OPTIONS".to_owned()),
            ];
            if let Some(age) = max_age {
                headers.push(("access-control-max-age", age.to_string()));
            }
            (204, headers)
        }
    }
}

async fn serve_h2<S: AsyncRead + AsyncWrite + Unpin>(io: S, seen: Arc<Mutex<Vec<Seen>>>, preflights: Preflights) {
    let Ok(mut connection) = h2::server::handshake(io).await else { return };
    while let Some(Ok((request, mut respond))) = connection.accept().await {
        let seen = seen.clone();
        tokio::spawn(async move {
            let headers: Vec<(String, String)> = request
                .headers()
                .iter()
                .map(|(name, value)| (name.as_str().to_owned(), value.to_str().unwrap_or_default().to_owned()))
                .collect();
            let method = request.method().as_str().to_owned();
            let path = request.uri().path().to_owned();
            let origin = request.headers().get("origin").and_then(|v| v.to_str().ok()).unwrap_or_default().to_owned();
            let mut body = request.into_body();
            while let Some(Ok(chunk)) = body.data().await {
                let _ = body.flow_control().release_capacity(chunk.len());
            }
            let path_of_big = path == "/big";
            seen.lock().unwrap().push(Seen { method: method.clone(), path, headers });
            let (status, extra) =
                if method == "OPTIONS" { preflight_answer(preflights, &origin) } else { (200, Vec::new()) };
            let mut response = http::Response::builder().status(status);
            for (name, value) in extra {
                response = response.header(name, value);
            }
            let Ok(mut stream) = respond.send_response(response.body(()).unwrap(), false) else { return };
            // `/big`: an answer past vk_web's cap, with no length named, as a compressed answer reads once opened; it
            // goes on and does not end, so only a cap applied as the answer is read refuses it (a whole read waits)
            let body = if path_of_big { bytes::Bytes::from(vec![b' '; crate::vk_web::MAX_ANSWER + 1]) } else { bytes::Bytes::from_static(b"{}") };
            stream.reserve_capacity(body.len());
            let _ = stream.send_data(body, !path_of_big);
            if path_of_big {
                tokio::time::sleep(Duration::from_secs(30)).await;
                drop(stream);
            }
        });
    }
}

async fn serve_http1<S: AsyncRead + AsyncWrite + Unpin>(mut io: S, seen: Arc<Mutex<Vec<Seen>>>, preflights: Preflights) {
    let mut buffer = Vec::new();
    let mut chunk = [0u8; 4096];
    loop {
        let head_end = loop {
            if let Some(at) = buffer.windows(4).position(|w| w == b"\r\n\r\n") {
                break at;
            }
            match io.read(&mut chunk).await {
                Ok(0) | Err(_) => return,
                Ok(n) => buffer.extend_from_slice(&chunk[..n]),
            }
        };
        let head = String::from_utf8_lossy(&buffer[..head_end]).into_owned();
        let mut lines = head.split("\r\n");
        let start: Vec<String> = lines.next().unwrap_or_default().split(' ').map(str::to_owned).collect();
        let headers: Vec<(String, String)> = lines
            .filter_map(|line| line.split_once(": ").map(|(name, value)| (name.to_owned(), value.to_owned())))
            .collect();
        let length: usize = headers
            .iter()
            .find(|(name, _)| name.eq_ignore_ascii_case("content-length"))
            .and_then(|(_, value)| value.parse().ok())
            .unwrap_or(0);
        while buffer.len() < head_end + 4 + length {
            match io.read(&mut chunk).await {
                Ok(0) | Err(_) => return,
                Ok(n) => buffer.extend_from_slice(&chunk[..n]),
            }
        }
        buffer.drain(..head_end + 4 + length);
        let origin =
            headers.iter().find(|(name, _)| name.eq_ignore_ascii_case("origin")).map(|(_, v)| v.clone()).unwrap_or_default();
        let method = start.first().cloned().unwrap_or_default();
        seen.lock().unwrap().push(Seen { method: method.clone(), path: start.get(1).cloned().unwrap_or_default(), headers });
        let (status, extra) = if method == "OPTIONS" { preflight_answer(preflights, &origin) } else { (200, Vec::new()) };
        let mut answer = format!("HTTP/1.1 {status} X\r\nContent-Length: 2\r\nContent-Type: application/json\r\n");
        for (name, value) in extra {
            answer.push_str(&format!("{name}: {value}\r\n"));
        }
        answer.push_str("\r\n{}");
        if io.write_all(answer.as_bytes()).await.is_err() {
            return;
        }
    }
}

/// The run's browser, as the core builds it (`vk_account::HttpTransport`), pointed at the local server.
fn web(impersonate: Impersonate, server: &Server, jar: Option<Arc<primp::cookie::Jar>>) -> Web {
    let mut builder = primp::Client::builder()
        .impersonate(impersonate)
        .impersonate_os(ImpersonateOS::Android)
        // the test talks to its own server only, whatever proxy the environment names
        .no_proxy()
        .add_root_certificate(primp::Certificate::from_der(&server.cert_der).unwrap())
        .timeout(Duration::from_secs(10));
    for host in [TEAMS_API, OK_API, ID_HOST, "api.vk.ru"] {
        builder = builder.resolve(host, server.address);
    }
    if let Some(jar) = jar {
        builder = builder.cookie_provider(jar);
    }
    Web::new(builder, LANGUAGES).unwrap()
}

fn url(server: &Server, host: &str, path: &str) -> String {
    format!("https://{host}:{}{path}", server.address.port())
}

fn teams_post(server: &Server, path: &str, body: Body) -> Request {
    Request::post(url(server, TEAMS_API, path), TEAMS, body)
}

fn seen(server: &Server) -> Vec<Seen> {
    server.seen.lock().unwrap().clone()
}

/// The HTTP/2 frames a connection's client wrote, after its preface: (type, flags, stream, payload).
fn frames(bytes: &[u8]) -> Vec<(u8, u8, u32, Vec<u8>)> {
    const PREFACE: &[u8] = b"PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n";
    assert!(bytes.starts_with(PREFACE), "an h2 connection");
    let mut at = PREFACE.len();
    let mut frames = Vec::new();
    while at + 9 <= bytes.len() {
        let length = usize::from(bytes[at]) << 16 | usize::from(bytes[at + 1]) << 8 | usize::from(bytes[at + 2]);
        if at + 9 + length > bytes.len() {
            break;
        }
        let stream = u32::from_be_bytes(bytes[at + 5..at + 9].try_into().unwrap()) & 0x7fff_ffff;
        frames.push((bytes[at + 3], bytes[at + 4], stream, bytes[at + 9..at + 9 + length].to_vec()));
        at += 9 + length;
    }
    frames
}

const HEADERS: u8 = 0x1;
const DATA: u8 = 0x0;
const PING: u8 = 0x6;

#[tokio::test]
async fn a_chrome_guest_sends_chromes_fetches_and_preflights() {
    let server = start_server(true, Preflights::Allow { max_age: Some(600) }).await;
    let browser = web(Impersonate::ChromeV148, &server, None);
    let guest = teams_post(&server, "/api/v150/rapi/auth/guest", Body::Json("{\"reqId\":\"1\"}".into()));
    browser.send(&guest).await.unwrap();
    let session = teams_post(&server, "/api/v150/wim/aim/startSession", Body::Form("a=1&b=2".into()));
    browser.send(&session).await.unwrap();
    let mut token = teams_post(&server, "/api/v150/rapi/okcalls/getAuthToken", Body::Json("{}".into()));
    token.headers.push(("x-teams-aimsid", "aim-1".into()));
    browser.send(&token).await.unwrap();
    // a second guest of the same run, within the kept answer: no preflight, as Chrome keeps it
    browser.send(&guest).await.unwrap();

    let seen = seen(&server);
    let order: Vec<(&str, &str)> = seen.iter().map(|s| (s.method.as_str(), s.path.as_str())).collect();
    assert_eq!(
        order,
        [
            ("OPTIONS", "/api/v150/rapi/auth/guest"),
            ("POST", "/api/v150/rapi/auth/guest"),
            ("POST", "/api/v150/wim/aim/startSession"),
            ("OPTIONS", "/api/v150/rapi/okcalls/getAuthToken"),
            ("POST", "/api/v150/rapi/okcalls/getAuthToken"),
            ("POST", "/api/v150/rapi/auth/guest"),
        ],
        "a preflight before each JSON POST (A134: auth/guest, getAuthToken), none before the form, none kept"
    );
    assert_eq!(seen[0].names(), CHROME_PREFLIGHT);
    assert_eq!(seen[0].header("access-control-request-headers"), Some("content-type"));
    assert_eq!(seen[3].header("access-control-request-headers"), Some("content-type,x-teams-aimsid"));
    assert_eq!(seen[1].names(), CHROME_POST);
    assert_eq!(seen[2].names(), CHROME_POST);
    let mut with_aimsid = CHROME_POST.to_vec();
    with_aimsid.insert(6, "x-teams-aimsid");
    assert_eq!(seen[4].names(), with_aimsid, "a page's own header after sec-ch-ua-mobile, as A134's getAuthToken");
    let post = &seen[1];
    assert_eq!(post.header("content-type"), Some("application/json"));
    assert_eq!(seen[2].header("content-type"), Some("application/x-www-form-urlencoded"));
    for (name, value) in [
        ("accept", "*/*"),
        ("origin", "https://myteam.mail.ru"),
        ("referer", "https://myteam.mail.ru/"),
        ("sec-fetch-site", "cross-site"),
        ("sec-fetch-mode", "cors"),
        ("sec-fetch-dest", "empty"),
        ("accept-encoding", "gzip, deflate, br, zstd"),
        ("accept-language", LANGUAGES),
        ("priority", "u=1, i"),
        ("sec-ch-ua-mobile", "?1"),
        ("sec-ch-ua-platform", "\"Android\""),
    ] {
        assert_eq!(post.header(name), Some(value), "{name}");
    }
    assert!(post.header("user-agent").unwrap().contains("Android") && post.header("sec-ch-ua").unwrap().contains("148"));
    for request in &seen {
        for absent in ["upgrade-insecure-requests", "sec-fetch-user", "dnt", "sec-gpc", "te", "cookie"] {
            assert!(request.header(absent).is_none(), "{absent} on {} {}", request.method, request.path);
        }
    }

    // one connection, every HEADERS at a fetch's weight (A134: 220, exclusive, on stream 0)
    let connections = server.connections.lock().unwrap().clone();
    assert_eq!(connections.len(), 1, "one connection to the host");
    let bytes = connections[0].lock().unwrap().clone();
    let headers: Vec<Vec<u8>> =
        frames(&bytes).into_iter().filter(|frame| frame.0 == HEADERS).map(|frame| frame.3).collect();
    assert_eq!(headers.len(), 6);
    for payload in headers {
        assert_eq!((payload[0] & 0x80, &payload[1..4], payload[4]), (0x80, &[0u8, 0, 0][..], 219), "w=220");
    }
}

#[tokio::test]
async fn chrome_sends_its_document_request_for_the_captcha_page() {
    let server = start_server(true, Preflights::Allow { max_age: None }).await;
    let browser = web(Impersonate::ChromeV148, &server, None);
    let page = Request {
        method: Method::GET,
        url: url(&server, ID_HOST, "/not_robot_captcha?session_token=x"),
        page: VK,
        kind: Kind::Document,
        body: Body::None,
        headers: Vec::new(),
        cookie: None,
    };
    browser.send(&page).await.unwrap();
    let seen = seen(&server);
    assert_eq!(seen.len(), 1, "a navigation has no preflight");
    assert_eq!(seen[0].names(), CHROME_DOCUMENT);
    for (name, value) in [
        ("sec-fetch-mode", "navigate"),
        ("sec-fetch-dest", "document"),
        ("sec-fetch-site", "same-site"),
        ("referer", "https://vk.ru/"),
        ("upgrade-insecure-requests", "1"),
        ("priority", "u=0, i"),
    ] {
        assert_eq!(seen[0].header(name), Some(value), "{name}");
    }
    assert!(seen[0].header("accept").unwrap().starts_with("text/html,application/xhtml+xml"));
    assert!(seen[0].header("origin").is_none(), "a navigation names no origin");
}

#[tokio::test]
async fn a_refused_preflight_stops_the_request_and_is_its_answer() {
    // a browser sends no POST after a refused preflight; the caller still reads VK's status — a 429 is the limit, not
    // «no answer» (the review's F1)
    for status in [403u16, 429] {
        let server = start_server(true, Preflights::Refuse(status)).await;
        let browser = web(Impersonate::ChromeV148, &server, None);
        let guest = teams_post(&server, "/api/v150/rapi/auth/guest", Body::Json("{}".into()));
        let answer = browser.send(&guest).await.unwrap();
        assert_eq!((answer.status, answer.body.len()), (status, 0));
        let methods: Vec<String> = seen(&server).into_iter().map(|s| s.method).collect();
        assert_eq!(methods, ["OPTIONS"]);
    }
}

#[tokio::test]
async fn an_answer_longer_than_the_cap_is_refused_as_it_is_read() {
    let server = start_server(true, Preflights::Allow { max_age: None }).await;
    let browser = web(Impersonate::ChromeV148, &server, None);
    let big = teams_post(&server, "/big", Body::Form("a=1".into()));
    let started = std::time::Instant::now();
    let error = browser.send(&big).await.unwrap_err().to_string();
    assert!(error.contains("слишком большой"), "{error}");
    // the answer never ends: a whole read would wait for the client's 10 s timeout (the verify's V2)
    assert!(started.elapsed() < Duration::from_secs(5), "refused as it is read: {:?}", started.elapsed());
}

#[tokio::test]
async fn cookies_go_one_a_field_where_chrome_puts_them() {
    let server = start_server(true, Preflights::Allow { max_age: None }).await;
    let jar = Arc::new(primp::cookie::Jar::default());
    let id_url = primp::Url::parse(&url(&server, ID_HOST, "/")).unwrap();
    jar.add_cookie_str("a=1; Domain=vk.ru; Path=/", &id_url);
    jar.add_cookie_str("b=2; Domain=vk.ru; Path=/", &id_url);
    let browser = web(Impersonate::ChromeV148, &server, Some(jar));
    let check = Request::post(url(&server, "api.vk.ru", "/method/captchaNotRobot.check"), crate::vk_web::VK_ID, Body::Form("x=1".into()));
    browser.send(&check).await.unwrap();
    // the server's account: the cookies it holds, given with the request
    let mut minted = Request::post(url(&server, "api.vk.ru", "/method/x"), VK, Body::Form("y=2".into()));
    minted.cookie = Some("c=3; d=4; e=5".into());
    browser.send(&minted).await.unwrap();
    let seen = seen(&server);
    let with_cookie = |request: &Seen| {
        let mut names: Vec<&str> = CHROME_POST.to_vec();
        names.insert(14, "cookie");
        assert_eq!(request.names(), names, "cookie after accept-language, before priority (A134's rows)");
    };
    with_cookie(&seen[0]);
    with_cookie(&seen[1]);
    let crumbs = |request: &Seen| -> Vec<String> {
        request.headers.iter().filter(|(name, _)| name == "cookie").map(|(_, value)| value.clone()).collect()
    };
    let mut jar_crumbs = crumbs(&seen[0]);
    jar_crumbs.sort();
    assert_eq!(jar_crumbs, ["a=1", "b=2"]);
    assert_eq!(crumbs(&seen[1]), ["c=3", "d=4", "e=5"]);
    assert_eq!(seen[0].header("sec-fetch-site"), Some("same-site"));
    assert_eq!(seen[0].header("origin"), Some("https://id.vk.ru"));
}

#[tokio::test]
async fn firefox_sends_firefoxs_fetch() {
    let server = start_server(true, Preflights::Allow { max_age: None }).await;
    let browser = web(Impersonate::FirefoxV148, &server, None);
    let mut token = teams_post(&server, "/api/v150/rapi/okcalls/getAuthToken", Body::Json("{}".into()));
    token.headers.push(("x-teams-aimsid", "aim-1".into()));
    browser.send(&token).await.unwrap();
    let seen = seen(&server);
    assert_eq!(seen.len(), 2);
    assert_eq!(seen[0].method, "OPTIONS");
    let mut names = FIREFOX_POST.to_vec();
    names.insert(6, "x-teams-aimsid");
    assert_eq!(seen[1].names(), names);
    assert_eq!((seen[1].header("priority"), seen[1].header("te")), (Some("u=4"), Some("trailers")));
    assert!(seen[1].header("sec-ch-ua").is_none());
    let connections = server.connections.lock().unwrap().clone();
    let bytes = connections[0].lock().unwrap().clone();
    for (kind, _, _, payload) in frames(&bytes) {
        if kind == HEADERS {
            assert_eq!((payload[0] & 0x80, payload[4]), (0, 21), "Firefox 158's fetch: w=22, not exclusive");
        }
    }
}

#[tokio::test]
async fn http1_is_written_as_chrome_writes_it() {
    let server = start_server(false, Preflights::Allow { max_age: None }).await;
    let browser = web(Impersonate::ChromeV148, &server, None);
    let mut fb = Request::post(url(&server, OK_API, "/fb.do"), TEAMS, Body::Form("method=auth.anonymLogin".into()));
    fb.cookie = Some("u=1; v=2".into());
    browser.send(&fb).await.unwrap();
    browser.send(&fb).await.unwrap();
    let seen = seen(&server);
    assert_eq!(seen.len(), 2);
    let mut names: Vec<&str> = CHROME_HTTP1.to_vec();
    names.push("Cookie");
    for request in &seen {
        let written: Vec<&str> = request.headers.iter().map(|(name, _)| name.as_str()).collect();
        assert_eq!(written, names, "Host first, Title-Case but the client hints, no priority (A134 to calls.okcdn.ru)");
        assert_eq!(request.header("Connection"), Some("keep-alive"));
        assert_eq!(request.header("Cookie"), Some("u=1; v=2"), "one Cookie line over HTTP/1.1");
    }
    assert_eq!(server.connections.lock().unwrap().len(), 1, "kept alive");

    // the guest's hang-up, as the page leaves (real Chrome A134's last fb.do): no-cors, with storage access, no preflight
    let mut leave = Request::post(url(&server, OK_API, "/fb.do"), TEAMS, Body::Form("method=vchat.hangupConversation".into()));
    leave.kind = Kind::Leave;
    browser.send(&leave).await.unwrap();
    let left = self::seen(&server).pop().unwrap();
    let mut leaving: Vec<&str> = CHROME_HTTP1.to_vec();
    leaving.insert(13, "Sec-Fetch-Storage-Access");
    let written: Vec<&str> = left.headers.iter().map(|(name, _)| name.as_str()).collect();
    assert_eq!((left.method.as_str(), written), ("POST", leaving));
    assert_eq!((left.header("Sec-Fetch-Mode"), left.header("Sec-Fetch-Storage-Access")), (Some("no-cors"), Some("active")));

    // a JSON POST to a host on HTTP/1.1: Chrome's preflight there, as A134's to privacy-cs.mail.ru, has no Priority
    let json = Request::post(url(&server, OK_API, "/json"), TEAMS, Body::Json("{}".into()));
    browser.send(&json).await.unwrap();
    let preflight = self::seen(&server).into_iter().find(|seen| seen.method == "OPTIONS").unwrap();
    let written: Vec<&str> = preflight.headers.iter().map(|(name, _)| name.as_str()).collect();
    assert_eq!(
        written,
        [
            "Host",
            "Connection",
            "Accept",
            "Access-Control-Request-Method",
            "Access-Control-Request-Headers",
            "Origin",
            "User-Agent",
            "Sec-Fetch-Mode",
            "Sec-Fetch-Site",
            "Sec-Fetch-Dest",
            "Referer",
            "Accept-Encoding",
            "Accept-Language",
        ]
    );

    let firefox_server = start_server(false, Preflights::Allow { max_age: None }).await;
    let firefox = web(Impersonate::FirefoxV148, &firefox_server, None);
    firefox
        .send(&Request::post(url(&firefox_server, OK_API, "/fb.do"), TEAMS, Body::Form("a=1".into())))
        .await
        .unwrap();
    let seen = self::seen(&firefox_server);
    let written: Vec<&str> = seen[0].headers.iter().map(|(name, _)| name.as_str()).collect();
    assert_eq!(written[0], "Host");
    assert!(written.contains(&"Priority") && !written.contains(&"Te"), "Firefox: Priority over HTTP/1.1, te only over h2");
    assert!(written.iter().all(|name| name.chars().next().unwrap().is_ascii_uppercase()), "{written:?}");
}

#[tokio::test]
async fn chrome_pings_with_the_first_request_after_ten_quiet_seconds() {
    let server = start_server(true, Preflights::Allow { max_age: Some(600) }).await;
    let chrome = web(Impersonate::ChromeV148, &server, None);
    let firefox_server = start_server(true, Preflights::Allow { max_age: Some(600) }).await;
    let firefox = web(Impersonate::FirefoxV148, &firefox_server, None);
    let form = |server: &Server| teams_post(server, "/api/v150/wim/aim/startSession", Body::Form("a=1".into()));
    chrome.send(&form(&server)).await.unwrap();
    firefox.send(&form(&firefox_server)).await.unwrap();
    tokio::time::sleep(Duration::from_secs(3)).await;
    chrome.send(&form(&server)).await.unwrap();
    tokio::time::sleep(Duration::from_millis(10_500)).await;
    // the first request after ten quiet seconds, then one right after it
    chrome.send(&form(&server)).await.unwrap();
    chrome.send(&form(&server)).await.unwrap();
    firefox.send(&form(&firefox_server)).await.unwrap();
    // once the first is answered, the next quiet spell gets the next one
    tokio::time::sleep(Duration::from_millis(10_500)).await;
    chrome.send(&form(&server)).await.unwrap();
    tokio::time::sleep(Duration::from_millis(200)).await;

    let connections = server.connections.lock().unwrap().clone();
    assert_eq!(connections.len(), 1);
    let frames = frames(&connections[0].lock().unwrap());
    let pings: Vec<usize> = (0..frames.len()).filter(|&at| frames[at].0 == PING && frames[at].1 & 0x1 == 0).collect();
    assert_eq!(pings.len(), 2, "none after 3 s, one after each 10.5 s, none right after one");
    for (number, stream) in [(1u64, 5u32), (2, 9)] {
        let at = pings[usize::try_from(number).unwrap() - 1];
        assert_eq!(frames[at].3, number.to_be_bytes(), "Chrome numbers a connection's PINGs from 1");
        let (before, after) = (&frames[at - 1], &frames[at + 1]);
        assert_eq!((before.0, before.2), (HEADERS, stream), "right after the request's HEADERS");
        assert_eq!((after.0, after.2), (DATA, stream), "before its DATA");
    }

    let firefox_frames = self::frames(&firefox_server.connections.lock().unwrap()[0].lock().unwrap());
    assert!(firefox_frames.iter().all(|frame| frame.0 != PING), "a Firefox connection sends no such PING");
}

#[test]
fn the_shape_follows_the_profile() {
    let make = |impersonate| {
        let builder = primp::Client::builder().impersonate(impersonate).impersonate_os(ImpersonateOS::Android);
        Web::new(builder, LANGUAGES).unwrap().shape()
    };
    use crate::vk_web::Shape;
    let shapes: HashMap<&str, Shape> = HashMap::from([
        ("chrome", make(Impersonate::ChromeV148)),
        ("edge", make(Impersonate::EdgeV148)),
        ("opera", make(Impersonate::OperaV131)),
        ("firefox", make(Impersonate::FirefoxV148)),
        ("safari", make(Impersonate::SafariV26_3)),
    ]);
    assert_eq!(shapes["chrome"], Shape::Chromium);
    assert_eq!(shapes["edge"], Shape::Chromium);
    assert_eq!(shapes["opera"], Shape::Chromium);
    assert_eq!(shapes["firefox"], Shape::Firefox);
    assert_eq!(shapes["safari"], Shape::Safari);
    // a phone's browser has VK's mobile site open, a desktop's vk.ru (the review's F2)
    let page = |impersonate, os| {
        Web::new(primp::Client::builder().impersonate(impersonate).impersonate_os(os), LANGUAGES).unwrap().vk_page()
    };
    assert_eq!(page(Impersonate::ChromeV148, ImpersonateOS::Android), crate::vk_web::VK_MOBILE);
    assert_eq!(page(Impersonate::FirefoxV148, ImpersonateOS::Android), crate::vk_web::VK_MOBILE);
    assert_eq!(page(Impersonate::ChromeV148, ImpersonateOS::Windows), VK);
    assert_eq!(page(Impersonate::ChromeV148, ImpersonateOS::Linux), VK);
}
