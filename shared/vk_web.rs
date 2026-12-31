//! The web client's requests to VK (card p3-request-shape-like-web; docs HTTPS-FINGERPRINT-MEASUREMENT §3 #6 and
//! §10.3 #1). Shared by the core («Свой звонок»: a VK Teams guest, the account, the captcha) and the server («С сервера»'s
//! mints), under `vk_calls.rs`'s rule: one copy of the request shapes, never two that drift apart.
//!
//! A request is written as the browser of the «Отпечаток» writes a page's request: its headers, in that browser's order
//! (real Chrome Android 134 and Firefox 158, measured 2026-12-08), `Sec-Fetch-Site` from the page and the address, an
//! `OPTIONS` preflight before a request CORS makes a browser check first, its answer kept as Chrome keeps it, and
//! `Accept-Language` from the device's languages. HTTP/2 and HTTP/1.1 take the same list: over HTTP/1.1 the vendored
//! primp-hyper writes `Host` first in a browser's case and leaves out what a browser sends only over HTTP/2; over
//! HTTP/2 primp-hyper drops `Connection` and the vendored primp-h2 sends cookies one a field, with Chrome's preface PING.
//! The browser's own identity — User-Agent and client hints — is primp's profile's, read from the client it builds.
//!
//! Not measured, and said where it is written: Firefox's preflight and where Firefox puts `Connection` over HTTP/1.1
//! (the Firefox reference made no preflight and no HTTP/1.1 POST), and Safari's shape (no reference; Safari is off the
//! phone's list): it takes Chromium's order without client hints and `priority`.
#![allow(dead_code)]

use anyhow::{Context, Result, bail};
use primp::header::{self, HeaderMap, HeaderName, HeaderValue};
use primp::{Client, ClientBuilder, Impersonate, Method, Url};
use std::collections::HashMap;
use std::sync::Mutex;
use std::time::{Duration, Instant};

/// The page a request comes from: its origin and its address, sent as `Referer`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Page {
    pub origin: &'static str,
    pub referer: &'static str,
}

/// VK Teams' web client, the VK Teams guest's page.
pub const TEAMS: Page = Page { origin: "https://myteam.mail.ru", referer: "https://myteam.mail.ru/" };
/// VK's site, the account's page on a desktop browser (`Web::vk_page`).
pub const VK: Page = Page { origin: "https://vk.ru", referer: "https://vk.ru/" };
/// VK's site on a phone: VK sends a mobile browser from vk.ru to m.vk.ru, and every VK request of real Chrome Android 134
/// came from it (24 of 24 in the measurement's capture, none from vk.ru).
pub const VK_MOBILE: Page = Page { origin: "https://m.vk.ru", referer: "https://m.vk.ru/" };
/// VK's Calls site, which makes the account's planned call (card p3-vk-link; measured 2026-12-28 and 12-29).
pub const VK_CALLS: Page = Page { origin: "https://calls.vk.ru", referer: "https://calls.vk.ru/" };
/// DION's web client (card p3-dion): a guest's and the server account's requests to api.dion.vc.
pub const DION: Page = Page { origin: "https://dion.vc", referer: "https://dion.vc/" };
/// VK ID, the captcha's page.
pub const VK_ID: Page = Page { origin: "https://id.vk.ru", referer: "https://id.vk.ru/" };

/// A request's body.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Body {
    None,
    Form(String),
    Json(String),
}

impl Body {
    fn content_type(&self) -> Option<&'static str> {
        match self {
            Body::None => None,
            Body::Form(_) => Some("application/x-www-form-urlencoded"),
            Body::Json(_) => Some("application/json"),
        }
    }

    fn bytes(&self) -> Option<&str> {
        match self {
            Body::None => None,
            Body::Form(text) | Body::Json(text) => Some(text),
        }
    }
}

/// What the page asks for: a script's `fetch()`, the page itself (a navigation, the captcha's page), or the request a
/// page sends as it leaves — a no-cors POST with the browser's cookies, which never has a preflight (real Chrome A134's
/// VK Teams hang-up to calls.okcdn.ru: `Sec-Fetch-Mode: no-cors`, `Sec-Fetch-Storage-Access: active`).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    Fetch,
    Document,
    Leave,
}

/// One request of a page.
#[derive(Clone, Debug)]
pub struct Request {
    pub method: Method,
    pub url: String,
    pub page: Page,
    pub kind: Kind,
    pub body: Body,
    /// The headers the page's script sets beside the body's type (`X-Teams-Aimsid`).
    pub headers: Vec<(&'static str, String)>,
    /// The cookies the browser holds for the address, when the caller holds them (the server's account); otherwise the
    /// client's cookie jar's, if it has one.
    pub cookie: Option<String>,
}

impl Request {
    /// A script's POST from `page`.
    pub fn post(url: impl Into<String>, page: Page, body: Body) -> Self {
        Request {
            method: Method::POST,
            url: url.into(),
            page,
            kind: Kind::Fetch,
            body,
            headers: Vec::new(),
            cookie: None,
        }
    }
}

/// An answer: its status, its `Set-Cookie` lines (VK rotates the account's cookies on a mint, M4) and its body.
#[derive(Debug)]
pub struct Answer {
    pub status: u16,
    pub set_cookies: Vec<String>,
    pub body: bytes::Bytes,
}

/// The longest answer read (as `vk_http.rs` and the guest path read them before).
pub const MAX_ANSWER: usize = 512 * 1024;

/// The browser family whose request shape a client writes, from primp's profile: Chromium sends client hints, Firefox
/// names itself in its User-Agent, anything else is Safari.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Shape {
    Chromium,
    Firefox,
    Safari,
}

/// The browser's own header values, as primp's profile gives them.
#[derive(Clone, Debug)]
struct Identity {
    user_agent: HeaderValue,
    sec_ch_ua: Option<HeaderValue>,
    sec_ch_ua_mobile: Option<HeaderValue>,
    sec_ch_ua_platform: Option<HeaderValue>,
}

/// What a preflight's answer allows, until when (Chrome's preflight cache).
#[derive(Clone, Debug)]
struct Allowed {
    until: Instant,
    methods: Vec<String>,
    headers: Vec<String>,
}

/// Chrome keeps a preflight's answer for its `Access-Control-Max-Age`, 5 s when it names none, 2 h at most
/// (services/network/public/cpp/cors/preflight_result.cc).
const PREFLIGHT_DEFAULT_AGE: Duration = Duration::from_secs(5);
const PREFLIGHT_MAX_AGE: Duration = Duration::from_secs(2 * 60 * 60);

/// Whether [Web::send] failed before any of the request left: no connection to the host, or one cut in its TLS handshake. Any
/// other failure may be of a request VK has read. Not for a request that is answered by a redirect: the failure would be of the
/// second host alone.
pub fn nothing_sent(error: &anyhow::Error) -> bool {
    error.downcast_ref::<primp::Error>().is_some_and(primp::Error::is_connect)
}

/// The first pause of [until_sent], each next one twice as long, and the time past which it begins no further try: with a
/// request's own 15 s the last ends within the 30 s the app gives its core.
const UNSENT_PAUSE: Duration = Duration::from_millis(500);
const UNSENT_FOR: Duration = Duration::from_secs(10);

/// A request VK is to read once at most (`calls.start`): asked again only while [nothing_sent], as a network that cuts
/// connections for some seconds needs. What the last try gave, and how many there were.
pub async fn until_sent<T, F: Future<Output = Result<T>>>(mut ask: impl FnMut() -> F) -> (Result<T>, u32) {
    let began = tokio::time::Instant::now();
    let (mut pause, mut tries) = (UNSENT_PAUSE, 1);
    loop {
        match ask().await {
            Err(error) if nothing_sent(&error) && began.elapsed() + pause <= UNSENT_FOR => tokio::time::sleep(pause).await,
            said => return (said, tries),
        }
        pause *= 2;
        tries += 1;
    }
}

/// A browser's client for a page's requests to VK.
pub struct Web {
    client: Client,
    shape: Shape,
    identity: Identity,
    accept_language: HeaderValue,
    preflights: Mutex<HashMap<(String, String), Allowed>>,
}

impl Web {
    /// `builder` is the caller's primp client — its browser and OS, timeouts, DNS, redirects, a cookie jar — and
    /// `accept_language` the device's (`accept_language`). The client's own default headers are read for the browser's
    /// identity and then dropped: each request carries its full list.
    pub fn new(builder: ClientBuilder, accept_language: &str) -> Result<Self> {
        let mut client = builder.web_fetches().build().context("инициализация браузерного HTTP-клиента")?;
        let defaults = client.headers();
        let user_agent = defaults.get(header::USER_AGENT).cloned().context("профиль браузера без User-Agent")?;
        let identity = Identity {
            user_agent,
            sec_ch_ua: defaults.get("sec-ch-ua").cloned(),
            sec_ch_ua_mobile: defaults.get("sec-ch-ua-mobile").cloned(),
            sec_ch_ua_platform: defaults.get("sec-ch-ua-platform").cloned(),
        };
        let shape = if identity.sec_ch_ua.is_some() {
            Shape::Chromium
        } else if identity.user_agent.to_str().unwrap_or_default().contains("Firefox/") {
            Shape::Firefox
        } else {
            Shape::Safari
        };
        client.headers_mut().clear();
        Ok(Web {
            client,
            shape,
            identity,
            accept_language: HeaderValue::from_str(accept_language).context("Accept-Language")?,
            preflights: Mutex::new(HashMap::new()),
        })
    }

    pub fn shape(&self) -> Shape {
        self.shape
    }

    /// The User-Agent the client sends.
    pub fn user_agent(&self) -> &str {
        self.identity.user_agent.to_str().unwrap_or_default()
    }

    /// VK's site as this browser has it open: the mobile site for a phone's browser (client hints `?1`, or a phone's
    /// User-Agent), vk.ru on a desktop (card p3-request-shape-like-web, the review's F2).
    pub fn vk_page(&self) -> Page {
        let mobile = self.identity.sec_ch_ua_mobile.as_ref().is_some_and(|value| value == "?1")
            || ["Android", "Mobile", "iPhone"].iter().any(|word| self.user_agent().contains(word));
        if mobile { VK_MOBILE } else { VK }
    }

    /// Sends `request` as the page would: after its preflight, when CORS asks for one and no kept answer covers it. A
    /// preflight VK answers with a status other than 2xx stops the request, and that status is the answer, with no body
    /// (a 429 still reads as VK's limit; the review's F1). An error is a transport failure — no connection, a timeout, a
    /// preflight answer that does not allow the request, an answer longer than `MAX_ANSWER`.
    pub async fn send(&self, request: &Request) -> Result<Answer> {
        let url = Url::parse(&request.url).context("неверный адрес VK")?;
        let site = site(request.page.origin, &url);
        if request.kind == Kind::Fetch
            && let Some(asked) = cors_asked_headers(request)
        {
            let key = (request.page.origin.to_owned(), url.as_str().to_owned());
            if !self.preflight_kept(&key, &request.method, &asked)
                && let Some(refused) = self.preflight(request, &url, site, &asked, key).await?
            {
                return Ok(refused);
            }
        }
        let cookie = match &request.cookie {
            Some(cookie) => Some(HeaderValue::from_str(cookie).context("cookie VK")?),
            None => self.client.get_cookies(&url),
        };
        let headers = self.headers(request, site, cookie)?;
        let mut builder = self.client.request(request.method.clone(), url).headers(headers);
        if let Some(body) = request.body.bytes() {
            builder = builder.body(body.to_owned());
        }
        let response = builder.send().await.context("HTTP-запрос")?;
        if response.content_length().is_some_and(|length| length > MAX_ANSWER as u64) {
            bail!("слишком большой ответ VK");
        }
        let status = response.status().as_u16();
        let set_cookies = response
            .headers()
            .get_all(header::SET_COOKIE)
            .iter()
            .filter_map(|value| value.to_str().ok().map(str::to_owned))
            .collect();
        let body = read_capped(response).await?;
        Ok(Answer { status, set_cookies, body })
    }

    fn preflight_kept(&self, key: &(String, String), method: &Method, asked: &[String]) -> bool {
        let mut kept = self.preflights.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
        let now = Instant::now();
        kept.retain(|_, allowed| allowed.until > now);
        kept.get(key).is_some_and(|allowed| covers(allowed, method, asked))
    }

    async fn preflight(
        &self,
        request: &Request,
        url: &Url,
        site: &'static str,
        asked: &[String],
        key: (String, String),
    ) -> Result<Option<Answer>> {
        let headers = self.preflight_headers(request, site, asked)?;
        let response = self
            .client
            .request(Method::OPTIONS, url.clone())
            .headers(headers)
            .send()
            .await
            .context("предварительный запрос CORS")?;
        let status = response.status().as_u16();
        let answer = response.headers().clone();
        // the body is read so that the connection can carry the request
        let _ = read_capped(response).await;
        if !(200..300).contains(&status) {
            return Ok(Some(Answer { status, set_cookies: Vec::new(), body: bytes::Bytes::new() }));
        }
        let allowed = allowed_by(&answer, request.page.origin)
            .context("VK не разрешил запрос: предварительный запрос CORS")?;
        if !covers(&allowed, &request.method, asked) {
            bail!("VK не разрешил запрос: предварительный запрос CORS не покрывает его");
        }
        if allowed.until > Instant::now() {
            self.preflights.lock().unwrap_or_else(|poisoned| poisoned.into_inner()).insert(key, allowed);
        }
        Ok(None)
    }

    fn preflight_headers(&self, request: &Request, site: &'static str, asked: &[String]) -> Result<HeaderMap> {
        let mut list = List::default();
        let method = HeaderValue::from_str(request.method.as_str())?;
        let asked = HeaderValue::from_str(&asked.join(","))?;
        let origin = HeaderValue::from_static(request.page.origin);
        let referer = HeaderValue::from_static(request.page.referer);
        match self.shape {
            Shape::Chromium | Shape::Safari => {
                list.push("connection", HeaderValue::from_static("keep-alive"));
                list.push("accept", HeaderValue::from_static("*/*"));
                list.push("access-control-request-method", method);
                list.push("access-control-request-headers", asked);
                list.push("origin", origin);
                list.push("user-agent", self.identity.user_agent.clone());
                list.push("sec-fetch-mode", HeaderValue::from_static("cors"));
                list.push("sec-fetch-site", HeaderValue::from_static(site));
                list.push("sec-fetch-dest", HeaderValue::from_static("empty"));
                list.push("referer", referer);
                list.push("accept-encoding", self.accept_encoding());
                list.push("accept-language", self.accept_language.clone());
                self.push_priority(&mut list, "u=1, i");
            }
            // not measured (the Firefox reference made no preflight): its fetch's order, the two CORS names before referer
            Shape::Firefox => {
                list.push("user-agent", self.identity.user_agent.clone());
                list.push("accept", HeaderValue::from_static("*/*"));
                list.push("accept-language", self.accept_language.clone());
                list.push("accept-encoding", self.accept_encoding());
                list.push("access-control-request-method", method);
                list.push("access-control-request-headers", asked);
                list.push("referer", referer);
                list.push("origin", origin);
                list.push("connection", HeaderValue::from_static("keep-alive"));
                list.push("sec-fetch-dest", HeaderValue::from_static("empty"));
                list.push("sec-fetch-mode", HeaderValue::from_static("cors"));
                list.push("sec-fetch-site", HeaderValue::from_static(site));
                list.push("priority", HeaderValue::from_static("u=4"));
                list.push("te", HeaderValue::from_static("trailers"));
            }
        }
        Ok(list.0)
    }

    /// The request's headers in the browser's order (real Chrome Android 134's fetch and navigation rows to VK and
    /// VK Teams; Firefox 158's to vk.ru and id.vk.ru).
    fn headers(&self, request: &Request, site: &'static str, cookie: Option<HeaderValue>) -> Result<HeaderMap> {
        let mut list = List::default();
        let length = request.body.bytes().map(|body| HeaderValue::from(body.len()));
        let content_type = request.body.content_type().map(HeaderValue::from_static);
        let mut own = Vec::with_capacity(request.headers.len());
        for (name, value) in &request.headers {
            if value.contains(['\r', '\n']) {
                bail!("заголовок {name} с переводом строки");
            }
            let header = HeaderName::from_bytes(name.as_bytes()).with_context(|| format!("заголовок {name}"))?;
            own.push((header, HeaderValue::from_str(value).with_context(|| format!("заголовок {name}"))?));
        }
        let document = request.kind == Kind::Document;
        // a navigation names no origin; a script's GET to its own origin names none either
        let origin = (!document && (request.method != Method::GET || site != "same-origin"))
            .then(|| HeaderValue::from_static(request.page.origin));
        let referer = HeaderValue::from_static(request.page.referer);
        let identity = &self.identity;
        match self.shape {
            Shape::Chromium | Shape::Safari if document => {
                list.push("connection", HeaderValue::from_static("keep-alive"));
                list.push_some("sec-ch-ua", identity.sec_ch_ua.clone());
                list.push_some("sec-ch-ua-mobile", identity.sec_ch_ua_mobile.clone());
                list.push_some("sec-ch-ua-platform", identity.sec_ch_ua_platform.clone());
                list.push("upgrade-insecure-requests", HeaderValue::from_static("1"));
                list.push("user-agent", identity.user_agent.clone());
                list.push("accept", HeaderValue::from_static(CHROME_DOCUMENT_ACCEPT));
                list.push("sec-fetch-site", HeaderValue::from_static(site));
                list.push("sec-fetch-mode", HeaderValue::from_static("navigate"));
                list.push("sec-fetch-dest", HeaderValue::from_static("document"));
                list.push("referer", referer);
                list.push("accept-encoding", self.accept_encoding());
                list.push("accept-language", self.accept_language.clone());
                list.push_some("cookie", cookie);
                self.push_priority(&mut list, "u=0, i");
            }
            Shape::Chromium | Shape::Safari => {
                let leaving = request.kind == Kind::Leave;
                list.push("connection", HeaderValue::from_static("keep-alive"));
                list.push_some("content-length", length);
                list.push_some("sec-ch-ua-platform", identity.sec_ch_ua_platform.clone());
                list.push("user-agent", identity.user_agent.clone());
                list.push_some("sec-ch-ua", identity.sec_ch_ua.clone());
                list.push_some("content-type", content_type);
                list.push_some("sec-ch-ua-mobile", identity.sec_ch_ua_mobile.clone());
                for (name, value) in own {
                    list.0.append(name, value);
                }
                list.push("accept", HeaderValue::from_static("*/*"));
                list.push_some("origin", origin);
                list.push("sec-fetch-site", HeaderValue::from_static(site));
                list.push("sec-fetch-mode", HeaderValue::from_static(if leaving { "no-cors" } else { "cors" }));
                list.push("sec-fetch-dest", HeaderValue::from_static("empty"));
                if leaving && site == "cross-site" && self.shape == Shape::Chromium {
                    list.push("sec-fetch-storage-access", HeaderValue::from_static("active"));
                }
                list.push("referer", referer);
                list.push("accept-encoding", self.accept_encoding());
                list.push("accept-language", self.accept_language.clone());
                list.push_some("cookie", cookie);
                self.push_priority(&mut list, "u=1, i");
            }
            Shape::Firefox if document => {
                list.push("user-agent", identity.user_agent.clone());
                list.push("accept", HeaderValue::from_static(FIREFOX_DOCUMENT_ACCEPT));
                list.push("accept-language", self.accept_language.clone());
                list.push("accept-encoding", self.accept_encoding());
                list.push("referer", referer);
                list.push("connection", HeaderValue::from_static("keep-alive"));
                list.push_some("cookie", cookie);
                list.push("upgrade-insecure-requests", HeaderValue::from_static("1"));
                list.push("sec-fetch-dest", HeaderValue::from_static("document"));
                list.push("sec-fetch-mode", HeaderValue::from_static("navigate"));
                list.push("sec-fetch-site", HeaderValue::from_static(site));
                list.push("priority", HeaderValue::from_static("u=0, i"));
                list.push("te", HeaderValue::from_static("trailers"));
            }
            Shape::Firefox => {
                let leaving = request.kind == Kind::Leave;
                list.push("user-agent", identity.user_agent.clone());
                list.push("accept", HeaderValue::from_static("*/*"));
                list.push("accept-language", self.accept_language.clone());
                list.push("accept-encoding", self.accept_encoding());
                list.push("referer", referer);
                list.push_some("content-type", content_type);
                for (name, value) in own {
                    list.0.append(name, value);
                }
                list.push_some("content-length", length);
                // Firefox 158's no-cors POSTs to another site (id.vk.com): `sec-fetch-storage-access: none` before origin
                if leaving && site == "cross-site" {
                    list.push("sec-fetch-storage-access", HeaderValue::from_static("none"));
                }
                list.push_some("origin", origin);
                // HTTP/1.1 only, not measured for a POST (Firefox 158's HEAD put it after referer, before sec-fetch-*)
                list.push("connection", HeaderValue::from_static("keep-alive"));
                list.push_some("cookie", cookie);
                list.push("sec-fetch-dest", HeaderValue::from_static("empty"));
                list.push("sec-fetch-mode", HeaderValue::from_static(if leaving { "no-cors" } else { "cors" }));
                list.push("sec-fetch-site", HeaderValue::from_static(site));
                list.push("priority", HeaderValue::from_static("u=4"));
                list.push("te", HeaderValue::from_static("trailers"));
            }
        }
        Ok(list.0)
    }

    fn accept_encoding(&self) -> HeaderValue {
        HeaderValue::from_static(match self.shape {
            Shape::Safari => "gzip, deflate, br",
            _ => "gzip, deflate, br, zstd",
        })
    }

    /// Chromium's `priority` (RFC 9218); the Safari shape, not measured, sends none.
    fn push_priority(&self, list: &mut List, value: &'static str) {
        if self.shape == Shape::Chromium {
            list.push("priority", HeaderValue::from_static(value));
        }
    }
}

/// An answer's body, read up to `MAX_ANSWER` (decompressed: a compressed answer names no length to check first).
async fn read_capped(mut response: primp::Response) -> Result<bytes::Bytes> {
    let mut body = Vec::new();
    while let Some(chunk) = response.chunk().await.context("ответ VK")? {
        if body.len() + chunk.len() > MAX_ANSWER {
            bail!("слишком большой ответ VK");
        }
        body.extend_from_slice(&chunk);
    }
    Ok(body.into())
}

const CHROME_DOCUMENT_ACCEPT: &str = "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,\
image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7";
const FIREFOX_DOCUMENT_ACCEPT: &str = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8";

/// A header list in the order it was pushed (a `HeaderMap` keeps the order its names were first inserted in).
#[derive(Default)]
struct List(HeaderMap);

impl List {
    fn push(&mut self, name: &'static str, value: HeaderValue) {
        self.0.append(HeaderName::from_static(name), value);
    }

    fn push_some(&mut self, name: &'static str, value: Option<HeaderValue>) {
        if let Some(value) = value {
            self.push(name, value);
        }
    }
}

/// `Sec-Fetch-Site` of a request from `origin` to `url`: the same origin, the same site (the same registrable domain,
/// read as the last two labels — every VK, Mail.ru and OK host the core and the server talk to has a two-label one), or
/// another site.
pub fn site(origin: &str, url: &Url) -> &'static str {
    let Ok(origin) = Url::parse(origin) else { return "cross-site" };
    if origin.scheme() != url.scheme() {
        return "cross-site";
    }
    let (Some(from), Some(to)) = (origin.host_str(), url.host_str()) else { return "cross-site" };
    if from.eq_ignore_ascii_case(to) && origin.port_or_known_default() == url.port_or_known_default() {
        return "same-origin";
    }
    let registrable = |host: &str| -> String {
        let host = host.to_ascii_lowercase();
        if host.parse::<std::net::IpAddr>().is_ok() {
            return host;
        }
        let labels: Vec<&str> = host.trim_end_matches('.').rsplitn(3, '.').collect();
        match labels.as_slice() {
            [tld, name, ..] => format!("{name}.{tld}"),
            _ => host,
        }
    };
    if registrable(from) == registrable(to) { "same-site" } else { "cross-site" }
}

/// The header names a browser asks a preflight about (`Access-Control-Request-Headers`, sorted, lower case), or `None`
/// when CORS lets the request go without one: a GET, HEAD or POST whose every header the page sets is safelisted — a
/// form's content type is, JSON's is not, and no custom header is (the Fetch standard, «CORS-safelisted request-header»).
fn cors_asked_headers(request: &Request) -> Option<Vec<String>> {
    let mut asked: Vec<String> = request.headers.iter().map(|(name, _)| name.to_ascii_lowercase()).collect();
    if matches!(request.body, Body::Json(_)) {
        asked.push("content-type".to_owned());
    }
    let simple_method = matches!(request.method, Method::GET | Method::HEAD | Method::POST);
    if simple_method && asked.is_empty() {
        return None;
    }
    asked.sort();
    asked.dedup();
    Some(asked)
}

/// What a 2xx preflight answer allows, or `None` where a browser stops: an `Access-Control-Allow-Origin` that is
/// neither the page's origin nor `*`. (A status other than 2xx stops the request too; `Web::preflight` returns it.)
fn allowed_by(answer: &HeaderMap, origin: &str) -> Option<Allowed> {
    let allow_origin = answer.get("access-control-allow-origin")?.to_str().ok()?.trim();
    if allow_origin != "*" && allow_origin != origin {
        return None;
    }
    let list = |name: &str, upper: bool| -> Vec<String> {
        answer
            .get_all(name)
            .iter()
            .filter_map(|value| value.to_str().ok())
            .flat_map(|value| value.split(','))
            .map(str::trim)
            .filter(|item| !item.is_empty())
            .map(|item| if upper { item.to_ascii_uppercase() } else { item.to_ascii_lowercase() })
            .collect()
    };
    let age = match answer.get("access-control-max-age").and_then(|value| value.to_str().ok()) {
        Some(value) => value.trim().parse::<u64>().map(Duration::from_secs).unwrap_or(PREFLIGHT_DEFAULT_AGE),
        None => PREFLIGHT_DEFAULT_AGE,
    };
    Some(Allowed {
        until: Instant::now() + age.min(PREFLIGHT_MAX_AGE),
        methods: list("access-control-allow-methods", true),
        headers: list("access-control-allow-headers", false),
    })
}

/// Whether a preflight's answer lets `method` with the `asked` headers through: a GET, HEAD or POST always, another
/// method when named (or `*`); every asked header when named (or `*`).
fn covers(allowed: &Allowed, method: &Method, asked: &[String]) -> bool {
    let method_ok = matches!(*method, Method::GET | Method::HEAD | Method::POST)
        || allowed.methods.iter().any(|named| named == "*" || named == method.as_str());
    let headers_ok = asked.iter().all(|name| allowed.headers.iter().any(|named| named == "*" || named == name));
    method_ok && headers_ok
}

/// The `Accept-Language` Chrome builds from the device's languages (`tags`: BCP 47, most preferred first, comma
/// separated, as Android's `LocaleList.toLanguageTags()` gives them). A list with no English ends with `en-US`, as
/// Chrome's own list for a non-English phone does; each language with a region is followed by the language alone after
/// the run of tags that share it (net/http/http_util.cc `ExpandLanguageList`: `en-US,en-CA` → `en-US,en-CA,en`), a
/// later copy dropped; the first has no weight, each next 0.1 less, down to 0.1 (`GenerateAcceptLanguageHeader`). An
/// English phone sends `en-US,en;q=0.9`, a Russian one `ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7`; Firefox 158 builds the
/// same. No languages: the Russian phone's.
pub fn accept_language(tags: &str) -> String {
    let mut languages: Vec<String> = Vec::new();
    for tag in tags.split([',', ';']) {
        // the language and region alone: Android's regional preferences (`-u-…`) and private uses are not sent
        let tag = tag.trim().replace('_', "-");
        let tag = tag.split("-u-").next().unwrap_or_default().split("-x-").next().unwrap_or_default();
        let valid = !tag.is_empty()
            && tag.len() <= 35
            && tag.bytes().all(|byte| byte.is_ascii_alphanumeric() || byte == b'-')
            && tag.split('-').next().is_some_and(|language| (2..=3).contains(&language.len()));
        if valid && !languages.iter().any(|known| known.eq_ignore_ascii_case(tag)) {
            languages.push(tag.to_owned());
        }
    }
    if languages.is_empty() {
        languages.push("ru-RU".to_owned());
    }
    let base = |tag: &str| tag.split('-').next().unwrap_or_default().to_ascii_lowercase();
    if !languages.iter().any(|tag| base(tag) == "en") {
        languages.push("en-US".to_owned());
    }
    let mut expanded: Vec<String> = Vec::new();
    let mut add = |tag: &str| {
        if !expanded.iter().any(|known| known.eq_ignore_ascii_case(tag)) {
            expanded.push(tag.to_owned());
        }
    };
    for (index, tag) in languages.iter().enumerate() {
        add(tag);
        let language = base(tag);
        let run_goes_on = languages.get(index + 1).is_some_and(|next| base(next) == language);
        if !tag.eq_ignore_ascii_case(&language) && !run_goes_on {
            add(&language);
        }
    }
    let mut header = String::new();
    for (index, language) in expanded.iter().enumerate() {
        if index > 0 {
            let tenths = 10usize.saturating_sub(index).max(1);
            header.push_str(&format!(",{language};q=0.{tenths}"));
        } else {
            header.push_str(language);
        }
    }
    header
}

/// A «Отпечаток» family; any other value is Chrome, the core's default.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Family {
    Chrome,
    Firefox,
    Safari,
    Edge,
    Opera,
}

impl Family {
    pub fn of(fingerprint: &str) -> Self {
        match fingerprint {
            "firefox" => Family::Firefox,
            "safari" => Family::Safari,
            "edge" => Family::Edge,
            "opera" => Family::Opera,
            _ => Family::Chrome,
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            Family::Chrome => "chrome",
            Family::Firefox => "firefox",
            Family::Safari => "safari",
            Family::Edge => "edge",
            Family::Opera => "opera",
        }
    }

    /// The family's versions, newest first, with how common each is (each list's weights sum to 100).
    pub fn versions(self) -> &'static [(Impersonate, u32)] {
        match self {
            Family::Chrome => &[
                (Impersonate::ChromeV148, 35),
                (Impersonate::ChromeV147, 25),
                (Impersonate::ChromeV146, 18),
                (Impersonate::ChromeV145, 12),
                (Impersonate::ChromeV144, 10),
            ],
            Family::Firefox => &[
                (Impersonate::FirefoxV148, 40),
                (Impersonate::FirefoxV147, 28),
                (Impersonate::FirefoxV146, 20),
                (Impersonate::FirefoxV140, 12),
            ],
            Family::Safari => &[
                (Impersonate::SafariV26_3, 40),
                (Impersonate::SafariV26, 35),
                (Impersonate::SafariV18_5, 25),
            ],
            Family::Edge => &[
                (Impersonate::EdgeV148, 35),
                (Impersonate::EdgeV147, 25),
                (Impersonate::EdgeV146, 18),
                (Impersonate::EdgeV145, 12),
                (Impersonate::EdgeV144, 10),
            ],
            Family::Opera => &[
                (Impersonate::OperaV131, 30),
                (Impersonate::OperaV130, 24),
                (Impersonate::OperaV129, 18),
                (Impersonate::OperaV128, 13),
                (Impersonate::OperaV127, 9),
                (Impersonate::OperaV126, 6),
            ],
        }
    }

    /// The version a key falls on (the phone's install key; the server's own, D2 of this card): HMAC-SHA256(key,
    /// "csqtt-browser-v1|" + family) as a fraction of the weighted list — the same on every run, and an update that moves
    /// the list keeps the key at the same fraction of it, so its browser moves forward with the list.
    pub fn version_for_key(self, key: &[u8]) -> Impersonate {
        let versions = self.versions();
        let total = versions.iter().map(|&(_, weight)| weight).sum();
        pick_version(versions, keyed_roll(key, self, total))
    }
}

/// Where `key` falls in a list of `total` weight, `0 <= roll < total`: HMAC-SHA256(key, "csqtt-browser-v1|" + family)
/// as a fraction of it.
pub fn keyed_roll(key: &[u8], family: Family, total: u32) -> u32 {
    let key = aws_lc_rs::hmac::Key::new(aws_lc_rs::hmac::HMAC_SHA256, key);
    let tag = aws_lc_rs::hmac::sign(&key, format!("csqtt-browser-v1|{}", family.label()).as_bytes());
    let mut head = [0u8; 8];
    head.copy_from_slice(&tag.as_ref()[..8]);
    ((u128::from(u64::from_be_bytes(head)) * u128::from(total)) >> 64) as u32
}

/// The version at `roll` (`0 <= roll < total`) of a weighted list.
pub fn pick_version(versions: &[(Impersonate, u32)], mut roll: u32) -> Impersonate {
    for &(version, weight) in versions {
        if roll < weight {
            return version;
        }
        roll -= weight;
    }
    versions.last().map_or(Impersonate::ChromeV148, |&(version, _)| version)
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;

    #[test]
    fn sec_fetch_site_is_read_from_the_page_and_the_address() {
        let url = |text: &str| Url::parse(text).unwrap();
        assert_eq!(site(TEAMS.origin, &url("https://u.myteam.vmailru.net/api/v150/rapi/auth/guest")), "cross-site");
        assert_eq!(site(TEAMS.origin, &url("https://calls.okcdn.ru/fb.do")), "cross-site");
        assert_eq!(site(VK.origin, &url("https://api.vk.ru/method/x")), "same-site");
        assert_eq!(site(VK.origin, &url("https://login.vk.ru/?act=web_token")), "same-site");
        assert_eq!(site(VK.origin, &url("https://calls.okcdn.ru/fb.do")), "cross-site");
        assert_eq!(site(VK_ID.origin, &url("https://api.vk.ru/method/captchaNotRobot.check")), "same-site");
        assert_eq!(site(VK.origin, &url("https://id.vk.ru/not_robot_captcha?x=1")), "same-site");
        assert_eq!(site(VK.origin, &url("https://vk.ru/x")), "same-origin");
        assert_eq!(site(VK.origin, &url("https://vk.ru:8443/x")), "same-site");
        assert_eq!(site(VK.origin, &url("https://vk.com/x")), "cross-site");
        assert_eq!(site(VK.origin, &url("http://vk.ru/x")), "cross-site");
    }

    /// A failure with no connection, as the client gives it: nothing listens on the port.
    pub(crate) async fn no_connection() -> anyhow::Error {
        // held and not listened on: nobody else can take the port meanwhile
        let held = tokio::net::TcpSocket::new_v4().unwrap();
        held.bind("127.0.0.1:0".parse().unwrap()).unwrap();
        let port = held.local_addr().unwrap().port();
        let web = Web::new(primp::Client::builder().impersonate(Impersonate::ChromeV148).no_proxy(), "ru-RU").unwrap();
        web.send(&Request::post(&format!("http://127.0.0.1:{port}/x"), VK, Body::Form("a=1".into()))).await.unwrap_err()
    }

    #[tokio::test]
    async fn a_request_is_tried_again_only_while_nothing_was_sent_and_not_past_ten_seconds() {
        // the failures first: a paused clock runs ahead while a real connection is made
        let mut failures = Vec::new();
        for _ in 0..12 {
            // as the server's client says it, in words of its own
            failures.push(no_connection().await.context("VK не ответил"));
        }
        let failures = Mutex::new(failures);
        tokio::time::pause();
        // (what each try takes, the tries begun)
        for (takes, want) in [(0, 5), (3, 3), (8, 2), (15, 1)] {
            let began = tokio::time::Instant::now();
            let starts = Mutex::new(Vec::new());
            let (said, tries) = until_sent(|| async {
                starts.lock().unwrap().push(began.elapsed());
                tokio::time::sleep(Duration::from_secs(takes)).await;
                Err::<(), _>(failures.lock().unwrap().pop().unwrap())
            })
            .await;
            assert!(nothing_sent(&said.unwrap_err()));
            let starts = starts.into_inner().unwrap();
            assert_eq!((tries as usize, starts.len()), (want, want), "a try of {takes} s: {starts:?}");
            assert!(starts.iter().all(|at| *at <= UNSENT_FOR + Duration::from_millis(50)), "{starts:?}");
        }
        let mut asked = 0;
        let (said, tries) = until_sent(|| {
            asked += 1;
            async { Err::<(), _>(anyhow::anyhow!("ответ потерян")) }
        })
        .await;
        assert_eq!((said.is_err(), tries, asked), (true, 1, 1), "an answer lost is not asked again");
    }

    #[test]
    fn cors_asks_a_preflight_for_json_and_own_headers_only() {
        let form = Request::post("https://calls.okcdn.ru/fb.do", TEAMS, Body::Form("a=1".into()));
        assert_eq!(cors_asked_headers(&form), None, "a form POST is simple");
        let json = Request::post("https://u.myteam.vmailru.net/x", TEAMS, Body::Json("{}".into()));
        assert_eq!(cors_asked_headers(&json), Some(vec!["content-type".to_owned()]));
        let mut token = json.clone();
        token.headers.push(("X-Teams-Aimsid", "id".into()));
        // real Chrome A134's getAuthToken preflight: `access-control-request-headers: content-type,x-teams-aimsid`
        assert_eq!(cors_asked_headers(&token).unwrap().join(","), "content-type,x-teams-aimsid");
        let mut delete = form.clone();
        delete.method = Method::DELETE;
        assert_eq!(cors_asked_headers(&delete), Some(vec![]));
    }

    #[test]
    fn a_preflight_answer_is_kept_as_chrome_keeps_it() {
        let mut answer = HeaderMap::new();
        assert!(allowed_by(&answer, TEAMS.origin).is_none(), "no Access-Control-Allow-Origin");
        answer.insert("access-control-allow-origin", HeaderValue::from_static("https://other.example"));
        assert!(allowed_by(&answer, TEAMS.origin).is_none(), "another origin");
        answer.insert("access-control-allow-origin", HeaderValue::from_static("https://myteam.mail.ru"));
        answer.insert("access-control-allow-headers", HeaderValue::from_static("Content-Type, X-Teams-Aimsid"));
        let asked = ["content-type".to_owned(), "x-teams-aimsid".to_owned()];
        let allowed = allowed_by(&answer, TEAMS.origin).unwrap();
        assert!(covers(&allowed, &Method::POST, &asked));
        assert!(!covers(&allowed, &Method::PUT, &asked), "PUT is not named");
        assert!(!covers(&allowed, &Method::POST, &["x-other".to_owned()]));
        let default_age = allowed.until.saturating_duration_since(Instant::now());
        assert!(default_age <= PREFLIGHT_DEFAULT_AGE && default_age > Duration::from_secs(4), "5 s when none is named");
        answer.insert("access-control-max-age", HeaderValue::from_static("86400"));
        let capped = allowed_by(&answer, TEAMS.origin).unwrap().until.saturating_duration_since(Instant::now());
        assert!(capped <= PREFLIGHT_MAX_AGE && capped > PREFLIGHT_MAX_AGE - Duration::from_secs(5), "2 h at most");
        answer.insert("access-control-allow-headers", HeaderValue::from_static("*"));
        answer.insert("access-control-allow-methods", HeaderValue::from_static("put, DELETE"));
        let any = allowed_by(&answer, TEAMS.origin).unwrap();
        assert!(covers(&any, &Method::PUT, &["x-anything".to_owned()]));
    }

    #[test]
    fn origin_goes_where_chrome_sends_it() {
        let web = Web::new(primp::Client::builder().impersonate(Impersonate::ChromeV148), "en-US").unwrap();
        let origin = |method: Method, kind: Kind, site: &'static str| {
            let mut request = Request::post("https://vk.ru/x", VK, Body::None);
            (request.method, request.kind) = (method, kind);
            web.headers(&request, site, None).unwrap().get("origin").map(|v| v.to_str().unwrap().to_owned())
        };
        assert_eq!(origin(Method::POST, Kind::Fetch, "same-origin").as_deref(), Some("https://vk.ru"), "a POST always");
        assert_eq!(origin(Method::GET, Kind::Fetch, "same-site").as_deref(), Some("https://vk.ru"), "a CORS GET to another origin");
        assert_eq!(origin(Method::GET, Kind::Fetch, "same-origin"), None, "a GET to its own origin");
        assert_eq!(origin(Method::GET, Kind::Document, "same-site"), None, "a navigation");
    }

    #[test]
    fn accept_language_is_chromes_for_the_devices_languages() {
        assert_eq!(accept_language("en-US"), "en-US,en;q=0.9", "real Chrome A134 on an en-US emulator");
        assert_eq!(accept_language("ru-RU"), "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7");
        assert_eq!(accept_language(""), "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7");
        assert_eq!(accept_language("ru-RU,en-US"), "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7");
        assert_eq!(accept_language("ru_RU, uk-UA"), "ru-RU,ru;q=0.9,uk-UA;q=0.8,uk;q=0.7,en-US;q=0.6,en;q=0.5");
        // Chromium's own cases of ExpandLanguageList
        assert_eq!(accept_language("en-US,en-GB"), "en-US,en-GB;q=0.9,en;q=0.8");
        assert_eq!(
            accept_language("en-US,fr-CA,it,fr,es-AR,it-IT"),
            "en-US,en;q=0.9,fr-CA;q=0.8,fr;q=0.7,it;q=0.6,es-AR;q=0.5,es;q=0.4,it-IT;q=0.3"
        );
        assert_eq!(accept_language("ru,ru-RU"), "ru,ru-RU;q=0.9,en-US;q=0.8,en;q=0.7");
        assert_eq!(accept_language("de-DE-u-fw-mon,bad tag,x"), "de-DE,de;q=0.9,en-US;q=0.8,en;q=0.7");
        let four = accept_language("fr-FR,de-DE,es-ES,it-IT");
        assert!(four.ends_with(",it;q=0.3,en-US;q=0.2,en;q=0.1"), "{four}");
        let more = accept_language("fr-FR,de-DE,es-ES,it-IT,pt-PT");
        assert!(more.ends_with(",pt;q=0.1,en-US;q=0.1,en;q=0.1"), "never below 0.1: {more}");
    }
}
