//! «С сервера»: the server's one way out to VK — a page's POST, with the account's cookies when it mints a web token,
//! its `Set-Cookie` lines read back (VK rotates three on every mint, M4). Since card p3-request-shape-like-web it goes
//! through the core's vendored primp as the core's own requests do (`vk_web.rs`, the operator's choice, 2026-12-08:
//! docs HTTPS-FINGERPRINT-MEASUREMENT §10): Chrome's hello, h2 where VK offers it, one connection per host kept between
//! requests, the web client's headers and its preflights, on Android (a Linux phone, as the server's own TCP says) and
//! at a Chrome version drawn once for this server and kept (the operator's D2). Dion's requests (card p3-dion) go the same
//! way from a desktop Chrome, and its websocket through rustls.

use crate::vk_web::{self, Family, Page, Web};
use anyhow::{Context, Result, bail};
use primp::{Client, ImpersonateOS};
use serde_json::Value;
use std::path::{Path, PathBuf};
use std::time::Duration;

const CONNECT_TIMEOUT: Duration = Duration::from_secs(8);
/// A VK Teams guest's requests (card p3-teams-guests): on alb-onyx one of them waited out the whole 8 s for a connect
/// its retry made in 0.4 s (M-T11 (b)'s timing build). A short wait, then the retry.
const GUEST_CONNECT_TIMEOUT: Duration = Duration::from_secs(3);
const TOTAL_TIMEOUT: Duration = Duration::from_secs(15);
/// The key this server's Chrome version is drawn from (`Family::version_for_key`), 16 bytes, made at its first need.
const BROWSER_KEY_FILE: &str = "vk-browser.key";
/// A server has no phone's languages: the Russian phone's.
const LANGUAGES: &str = "ru-RU";

/// One answer: its HTTP status, its `Set-Cookie` lines and its body as JSON.
pub struct Reply {
    pub status: u16,
    pub set_cookies: Vec<String>,
    pub body: Value,
}

pub type BoxFuture<'a, T> = std::pin::Pin<Box<dyn Future<Output = T> + Send + 'a>>;

/// The server's VK requests go through this, so that a test can stand in for VK.
pub trait Http: Send + Sync {
    /// A form POST of the account's way, from `page` (None: VK's site), with the account's cookies when given.
    fn post<'a>(&'a self, url: &'a str, body: String, cookie: Option<&'a str>, page: Option<Page>) -> BoxFuture<'a, Result<Reply>>;

    /// One request of a VK Teams guest (card p3-teams-guests), as its web page sends it (`vk_teams::Post::request`).
    fn send<'a>(&'a self, post: &'a crate::vk_teams::Post) -> BoxFuture<'a, Result<Reply>>;

    /// One request of dion.vc's page (card p3-dion: a guest's step, the server account's refresh or room).
    fn dion<'a>(&'a self, call: &'a crate::dion::Call) -> BoxFuture<'a, Result<Reply>>;

    /// A Dion guest's websocket (`url`, a ticket [crate::dion::ticket_of] passed): its first frame read, `subscribe` sent,
    /// then the frames read until the decisive one — `you_joined`, an error, `you_kicked` ([crate::dion::joined]) — which
    /// is returned, the socket closed at once (D-M3: the login outlives it). `Value::Null`: the socket closed or sent
    /// [crate::dion::FRAMES_BEFORE_JOIN] frames first. An error is a transport failure.
    fn dion_join<'a>(&'a self, url: &'a str, subscribe: String) -> BoxFuture<'a, Result<Value>>;

    /// A relay host's IPv4 address (a Dion login names its relay by name; the server hands it out by address).
    fn resolve<'a>(&'a self, host: &'a str) -> BoxFuture<'a, Result<std::net::Ipv4Addr>>;
}

/// The server's browser: one client for the account's requests and one for the guests' (their connect waits differ),
/// both made at the first request, so a server that never mints holds neither.
pub struct Https {
    dir: PathBuf,
    clients: tokio::sync::OnceCell<Clients>,
}

struct Clients {
    account: Web,
    guests: Web,
    /// Dion's requests (card p3-dion): Chrome on macOS, the desktop browser the measured shapes named in their `d-*`
    /// headers (`dion::Browser`), so the client's identity and those headers agree
    dion: Web,
    dion_browser: crate::dion::Browser,
}

impl Https {
    pub fn new(dir: &Path) -> Self {
        Https { dir: dir.to_path_buf(), clients: tokio::sync::OnceCell::new() }
    }

    async fn clients(&self) -> Result<&Clients> {
        self.clients
            .get_or_try_init(|| async {
                let version = Family::Chrome.version_for_key(&browser_key(&self.dir));
                let client = |connect: Duration, os: ImpersonateOS| {
                    Web::new(
                        Client::builder()
                            .impersonate(version)
                            .impersonate_os(os)
                            .timeout(TOTAL_TIMEOUT)
                            .connect_timeout(connect)
                            .redirect(primp::redirect::Policy::limited(5)),
                        &vk_web::accept_language(LANGUAGES),
                    )
                };
                let dion = client(GUEST_CONNECT_TIMEOUT, ImpersonateOS::MacOS)?;
                let dion_browser = crate::dion::Browser::of(dion.user_agent());
                let clients = Clients {
                    account: client(CONNECT_TIMEOUT, ImpersonateOS::Android)?,
                    guests: client(GUEST_CONNECT_TIMEOUT, ImpersonateOS::Android)?,
                    dion,
                    dion_browser,
                };
                eprintln!("[VK SERVER] Браузер запросов к VK: {}", clients.account.user_agent());
                Ok::<_, anyhow::Error>(clients)
            })
            .await
    }
}

impl Http for Https {
    fn post<'a>(&'a self, url: &'a str, body: String, cookie: Option<&'a str>, page: Option<Page>) -> BoxFuture<'a, Result<Reply>> {
        Box::pin(async move {
            let web = &self.clients().await?.account;
            // VK's mobile site: the server's browser is Chrome on Android (the review's F2)
            let mut request = vk_web::Request::post(url, page.unwrap_or_else(|| web.vk_page()), vk_web::Body::Form(body));
            request.cookie = cookie.filter(|cookie| !cookie.is_empty()).map(str::to_owned);
            if request.cookie.as_deref().is_some_and(|cookie| cookie.contains(['\r', '\n'])) {
                bail!("cookie с переводом строки");
            }
            reply_of(web.send(&request).await.context("VK не ответил")?)
        })
    }

    fn send<'a>(&'a self, post: &'a crate::vk_teams::Post) -> BoxFuture<'a, Result<Reply>> {
        Box::pin(async move {
            let web = &self.clients().await?.guests;
            reply_of(web.send(&post.request()).await.context("VK Teams не ответил")?)
        })
    }

    fn dion<'a>(&'a self, call: &'a crate::dion::Call) -> BoxFuture<'a, Result<Reply>> {
        Box::pin(async move {
            let clients = self.clients().await?;
            let request = call.request(&clients.dion_browser, &crate::vk_server::uuid_v4());
            if request.cookie.as_deref().is_some_and(|cookie| cookie.contains(['\r', '\n'])) {
                bail!("cookie с переводом строки");
            }
            reply_of(clients.dion.send(&request).await.context("Dion не ответил")?)
        })
    }

    fn dion_join<'a>(&'a self, url: &'a str, subscribe: String) -> BoxFuture<'a, Result<Value>> {
        Box::pin(async move {
            let user_agent = self.clients().await?.dion.user_agent().to_owned();
            let (host, path) = crate::dion::ws_host(url).context("адрес websocket не Dion")?;
            let tcp = tokio::time::timeout(GUEST_CONNECT_TIMEOUT, tokio::net::TcpStream::connect((host, 443)))
                .await
                .context("websocket Dion: соединение не установлено")??;
            let name = rustls::pki_types::ServerName::try_from(host.to_owned()).context("имя сервера Dion")?;
            let mut stream = tls_connector()?.connect(name, tcp).await.context("TLS websocket Dion")?;
            let mut random = |bytes: &mut [u8]| rand::RngCore::fill_bytes(&mut rand::thread_rng(), bytes);
            let mut pending = crate::dion::ws_open(&mut stream, host, path, &user_agent, &mut random).await?;
            let decisive = async {
                // the server's greeting first (`server:notify:main:connected`), then the subscription
                if crate::dion::ws_read(&mut stream, &mut pending, &mut random).await?.is_none() {
                    return Ok(Value::Null);
                }
                crate::dion::ws_send(&mut stream, &subscribe, &mut random).await?;
                for _ in 0..crate::dion::FRAMES_BEFORE_JOIN {
                    let Some(text) = crate::dion::ws_read(&mut stream, &mut pending, &mut random).await? else {
                        return Ok(Value::Null);
                    };
                    let frame: Value = serde_json::from_str(&text).unwrap_or(Value::Null);
                    if crate::dion::joined(&frame).is_some() {
                        return Ok(frame);
                    }
                }
                Ok::<_, anyhow::Error>(Value::Null)
            }
            .await;
            crate::dion::ws_close(&mut stream, &mut random).await;
            decisive
        })
    }

    fn resolve<'a>(&'a self, host: &'a str) -> BoxFuture<'a, Result<std::net::Ipv4Addr>> {
        Box::pin(async move {
            if let Ok(ip) = host.parse::<std::net::Ipv4Addr>() {
                return Ok(ip);
            }
            tokio::net::lookup_host((host, 0))
                .await
                .with_context(|| format!("адрес {host} не найден"))?
                .find_map(|address| match address.ip() {
                    std::net::IpAddr::V4(ip) => Some(ip),
                    std::net::IpAddr::V6(_) => None,
                })
                .with_context(|| format!("у {host} нет адреса IPv4"))
        })
    }
}

/// The TLS of Dion's websocket: rustls with the web's roots (webpki-roots, already in the lock through primp). Not a
/// Chrome hello — primp has no websocket (plan §15.3's stated limit).
fn tls_connector() -> Result<tokio_rustls::TlsConnector> {
    static CONFIG: std::sync::OnceLock<std::sync::Arc<rustls::ClientConfig>> = std::sync::OnceLock::new();
    if let Some(config) = CONFIG.get() {
        return Ok(tokio_rustls::TlsConnector::from(config.clone()));
    }
    let mut roots = rustls::RootCertStore::empty();
    roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
    let config = rustls::ClientConfig::builder_with_provider(std::sync::Arc::new(rustls::crypto::aws_lc_rs::default_provider()))
        .with_safe_default_protocol_versions()
        .context("TLS")?
        .with_root_certificates(roots)
        .with_no_client_auth();
    Ok(tokio_rustls::TlsConnector::from(CONFIG.get_or_init(|| std::sync::Arc::new(config)).clone()))
}

/// This server's browser key, read from its file or made once and kept (0600, beside the account's key). A server that
/// cannot keep it, or cannot read the one it has (the file stays: the review's F8), draws a key for this run and says so.
fn browser_key(dir: &Path) -> Vec<u8> {
    let path = dir.join(BROWSER_KEY_FILE);
    let mut key = [0u8; 16];
    rand::RngCore::fill_bytes(&mut rand::thread_rng(), &mut key);
    match std::fs::read(&path) {
        Ok(kept) if kept.len() == 16 => return kept,
        Ok(_) => eprintln!("[VK SERVER] {} повреждён: ключ браузера сделан заново", path.display()),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(error) => {
            eprintln!("[VK SERVER] {} не прочитан ({error}): версия Chrome на этот запуск", path.display());
            return key.to_vec();
        }
    }
    if let Err(error) = crate::vk_server::write_private(&path, &key) {
        eprintln!("[VK SERVER] Ключ браузера не записан ({error:#}): версия Chrome на этот запуск");
    }
    key.to_vec()
}

/// An answer's body as JSON: an empty one is `null`, and a limit page that is no JSON is still the limit (card
/// p3-teams-guests, the review's N1); any other answer that is no JSON is an error.
fn reply_of(answer: vk_web::Answer) -> Result<Reply> {
    let body = if answer.body.iter().all(u8::is_ascii_whitespace) {
        Value::Null
    } else {
        match serde_json::from_slice(&answer.body) {
            Ok(value) => value,
            Err(_) if answer.status == 429 => Value::Null,
            Err(error) => return Err(error).context("ответ VK не JSON"),
        }
    };
    Ok(Reply { status: answer.status, set_cookies: answer.set_cookies, body })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn answer(status: u16, body: &'static str) -> vk_web::Answer {
        vk_web::Answer {
            status,
            set_cookies: vec!["a=1; path=/".to_owned()],
            body: bytes::Bytes::from_static(body.as_bytes()),
        }
    }

    #[test]
    fn an_answer_is_read_as_json() {
        let reply = reply_of(answer(200, "{\"x\": 1}\n  ")).unwrap();
        assert_eq!(
            (reply.status, reply.body, reply.set_cookies),
            (200, serde_json::json!({"x": 1}), vec!["a=1; path=/".to_owned()])
        );
        assert_eq!(reply_of(answer(200, " \r\n")).unwrap().body, Value::Null);
        // a limit page that is no JSON is still the limit (card p3-teams-guests, the review's N1); another such answer is not
        let limit = reply_of(answer(429, "<html>x</html>")).unwrap();
        assert_eq!((limit.status, limit.body), (429, Value::Null));
        assert!(reply_of(answer(200, "<html>x</html>")).is_err());
    }

    #[test]
    fn the_browser_key_is_made_once_and_kept() {
        let dir = std::env::temp_dir().join(format!("csqtt-browser-key-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let first = browser_key(&dir);
        assert_eq!(first.len(), 16);
        assert_eq!(browser_key(&dir), first, "kept");
        use std::os::unix::fs::PermissionsExt;
        let mode = std::fs::metadata(dir.join(BROWSER_KEY_FILE)).unwrap().permissions().mode();
        assert_eq!(mode & 0o777, 0o600);
        std::fs::write(dir.join(BROWSER_KEY_FILE), b"short").unwrap();
        let again = browser_key(&dir);
        assert!(again.len() == 16 && again != first, "a damaged key is made again");
        assert_eq!(std::fs::read(dir.join(BROWSER_KEY_FILE)).unwrap(), again, "and kept");
        // a key that cannot be read stays as it is: the run gets one of its own (the review's F8)
        if unsafe { libc::geteuid() } != 0 {
            std::fs::set_permissions(dir.join(BROWSER_KEY_FILE), std::fs::Permissions::from_mode(0o000)).unwrap();
            let run = browser_key(&dir);
            assert!(run.len() == 16 && run != again);
            std::fs::set_permissions(dir.join(BROWSER_KEY_FILE), std::fs::Permissions::from_mode(0o600)).unwrap();
            assert_eq!(std::fs::read(dir.join(BROWSER_KEY_FILE)).unwrap(), again, "not overwritten");
        }
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
