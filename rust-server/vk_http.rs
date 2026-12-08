//! «С сервера»: the server's one way out to VK — an HTTPS POST of a form, with the account's cookies when it mints a
//! web token, its `Set-Cookie` lines read back (VK rotates three on every mint, M4). HTTP/1.1, one request a connection,
//! TLS by rustls against the Mozilla roots (webpki-roots): the server needs nothing more, and no client library.

use anyhow::{Context, Result, bail};
use serde_json::Value;
use std::sync::{Arc, OnceLock};
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};

const UA: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
const MAX_RESPONSE: usize = 512 * 1024;
const CONNECT_TIMEOUT: Duration = Duration::from_secs(8);
/// A VK Teams guest's requests (card p3-teams-guests) open a connection each, six a guest: on alb-onyx one of them waited
/// out the whole 8 s for a connect its retry made in 0.4 s (M-T11 (b)'s timing build). A short wait, then the retry.
const GUEST_CONNECT_TIMEOUT: Duration = Duration::from_secs(3);
const TOTAL_TIMEOUT: Duration = Duration::from_secs(15);

/// One answer: its HTTP status, its `Set-Cookie` lines and its body as JSON.
pub struct Reply {
    pub status: u16,
    pub set_cookies: Vec<String>,
    pub body: Value,
}

pub type BoxFuture<'a, T> = std::pin::Pin<Box<dyn Future<Output = T> + Send + 'a>>;

/// The server's VK requests go through this, so that a test can stand in for VK.
pub trait Http: Send + Sync {
    fn post<'a>(&'a self, url: &'a str, body: String, cookie: Option<&'a str>) -> BoxFuture<'a, Result<Reply>>;

    /// One request of a VK Teams guest (card p3-teams-guests): its body as it is written and the headers it names
    /// (`vk_teams::Post::headers`), never a cookie.
    fn send<'a>(&'a self, post: &'a crate::vk_teams::Post) -> BoxFuture<'a, Result<Reply>>;
}

pub struct Https;

fn connector() -> &'static tokio_rustls::TlsConnector {
    static CONNECTOR: OnceLock<tokio_rustls::TlsConnector> = OnceLock::new();
    CONNECTOR.get_or_init(|| {
        let mut roots = rustls::RootCertStore::empty();
        roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
        let config = rustls::ClientConfig::builder_with_provider(Arc::new(rustls::crypto::aws_lc_rs::default_provider()))
            .with_safe_default_protocol_versions()
            .expect("the provider's default protocol versions")
            .with_root_certificates(roots)
            .with_no_client_auth();
        tokio_rustls::TlsConnector::from(Arc::new(config))
    })
}

impl Http for Https {
    fn post<'a>(&'a self, url: &'a str, body: String, cookie: Option<&'a str>) -> BoxFuture<'a, Result<Reply>> {
        Box::pin(async move {
            let mut headers = String::from(
                "Origin: https://vk.ru\r\nReferer: https://vk.ru/\r\nContent-Type: application/x-www-form-urlencoded\r\n",
            );
            if let Some(cookie) = cookie.filter(|cookie| !cookie.is_empty()) {
                if cookie.contains(['\r', '\n']) {
                    bail!("cookie с переводом строки");
                }
                headers.push_str(&format!("Cookie: {cookie}\r\n"));
            }
            tokio::time::timeout(TOTAL_TIMEOUT, exchange(url, body, headers, CONNECT_TIMEOUT))
                .await
                .context("VK не ответил за 15 с")?
        })
    }

    fn send<'a>(&'a self, post: &'a crate::vk_teams::Post) -> BoxFuture<'a, Result<Reply>> {
        Box::pin(async move {
            let mut headers = String::new();
            for (name, value) in post.headers() {
                if value.contains(['\r', '\n']) {
                    bail!("заголовок {name} с переводом строки");
                }
                headers.push_str(&format!("{name}: {value}\r\n"));
            }
            tokio::time::timeout(TOTAL_TIMEOUT, exchange(&post.url, post.body.clone(), headers, GUEST_CONNECT_TIMEOUT))
                .await
                .context("VK Teams не ответил за 15 с")?
        })
    }
}

/// One POST: `headers` are the request's own lines (each ending in CRLF) beside the host, agent, accept and length.
async fn exchange(url: &str, body: String, headers: String, connect_timeout: Duration) -> Result<Reply> {
    let rest = url.strip_prefix("https://").context("не https-адрес")?;
    let (host, path) = match rest.find('/') {
        Some(at) => (&rest[..at], &rest[at..]),
        None => (rest, "/"),
    };
    if host.is_empty() || host.contains(['@', ':']) {
        bail!("неверный адрес VK");
    }
    let tcp = tokio::time::timeout(connect_timeout, tokio::net::TcpStream::connect((host, 443)))
        .await
        .context("соединение с VK: таймаут")?
        .context("соединение с VK")?;
    let name = rustls::pki_types::ServerName::try_from(host.to_owned()).context("имя сервера VK")?;
    let mut tls = connector().connect(name, tcp).await.context("TLS с VK")?;
    let mut request = format!(
        "POST {path} HTTP/1.1\r\nHost: {host}\r\nUser-Agent: {UA}\r\nAccept: */*\r\nAccept-Language: ru,en;q=0.9\r\n\
         {headers}Content-Length: {}\r\nConnection: close\r\n",
        body.len()
    );
    request.push_str("\r\n");
    request.push_str(&body);
    tls.write_all(request.as_bytes()).await.context("запрос к VK")?;
    let mut raw = Vec::new();
    let mut chunk = [0u8; 16 * 1024];
    loop {
        let read = match tls.read(&mut chunk).await {
            Ok(0) => break,
            Ok(read) => read,
            // a server that closes without close_notify after a complete answer
            Err(error) if error.kind() == std::io::ErrorKind::UnexpectedEof && !raw.is_empty() => break,
            Err(error) => return Err(error).context("ответ VK"),
        };
        raw.extend_from_slice(&chunk[..read]);
        if raw.len() > MAX_RESPONSE {
            bail!("слишком большой ответ VK");
        }
    }
    parse_response(&raw)
}

/// An HTTP/1.1 answer: the status, the `Set-Cookie` lines, and the body (by its length, chunked, or to the end; gzip
/// opened) as JSON.
pub fn parse_response(raw: &[u8]) -> Result<Reply> {
    let split = raw.windows(4).position(|window| window == b"\r\n\r\n").context("ответ VK без заголовков")?;
    let head = std::str::from_utf8(&raw[..split]).context("заголовки ответа VK")?;
    let mut lines = head.split("\r\n");
    let status_line = lines.next().unwrap_or_default();
    let status: u16 = status_line.split_whitespace().nth(1).and_then(|code| code.parse().ok()).context("статус ответа VK")?;
    let mut set_cookies = Vec::new();
    let (mut chunked, mut gzip, mut length) = (false, false, None);
    for line in lines {
        let Some((name, value)) = line.split_once(':') else { continue };
        let value = value.trim();
        match name.trim().to_ascii_lowercase().as_str() {
            "set-cookie" => set_cookies.push(value.to_owned()),
            "transfer-encoding" => chunked = value.to_ascii_lowercase().contains("chunked"),
            "content-encoding" => gzip = value.eq_ignore_ascii_case("gzip"),
            "content-length" => length = value.parse::<usize>().ok(),
            _ => {}
        }
    }
    let rest = &raw[split + 4..];
    let mut body = if chunked {
        dechunk(rest)?
    } else if let Some(length) = length {
        rest.get(..length).context("ответ VK оборван")?.to_vec()
    } else {
        rest.to_vec()
    };
    if gzip {
        use std::io::Read;
        let mut opened = Vec::new();
        flate2::read::GzDecoder::new(&body[..])
            .take(MAX_RESPONSE as u64 + 1)
            .read_to_end(&mut opened)
            .context("gzip ответа VK")?;
        body = opened;
    }
    let body = if body.iter().all(u8::is_ascii_whitespace) {
        Value::Null
    } else {
        match serde_json::from_slice(&body) {
            Ok(value) => value,
            // a limit page that is no JSON is still the limit (card p3-teams-guests, the review's N1)
            Err(_) if status == 429 => Value::Null,
            Err(error) => return Err(error).context("ответ VK не JSON"),
        }
    };
    Ok(Reply { status, set_cookies, body })
}

fn dechunk(mut rest: &[u8]) -> Result<Vec<u8>> {
    let mut body = Vec::new();
    loop {
        let end = rest.windows(2).position(|window| window == b"\r\n").context("chunked: нет длины")?;
        let size_text = std::str::from_utf8(&rest[..end])?.split(';').next().unwrap_or("").trim().to_owned();
        let size = usize::from_str_radix(&size_text, 16).context("chunked: длина")?;
        rest = &rest[end + 2..];
        if size == 0 {
            return Ok(body);
        }
        body.extend_from_slice(rest.get(..size).context("chunked: оборван")?);
        rest = rest.get(size + 2..).context("chunked: оборван")?;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn an_answer_is_read_by_length_chunked_and_gzip() {
        let plain = b"HTTP/1.1 200 OK\r\nContent-Length: 11\r\nSet-Cookie: a=1; path=/\r\nset-cookie: b=2\r\n\r\n{\"x\": 1}\n  ";
        let reply = parse_response(plain).unwrap();
        assert_eq!(reply.status, 200);
        assert_eq!(reply.set_cookies, vec!["a=1; path=/", "b=2"]);
        assert_eq!(reply.body, serde_json::json!({"x": 1}));
        let chunked = b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n4\r\n{\"y\"\r\n4;ext\r\n: 2}\r\n0\r\n\r\n";
        assert_eq!(parse_response(chunked).unwrap().body, serde_json::json!({"y": 2}));
        use std::io::Write;
        let mut gz = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::default());
        gz.write_all(b"{\"z\":3}").unwrap();
        let gz = gz.finish().unwrap();
        let mut raw = format!("HTTP/1.1 429 Too Many\r\nContent-Encoding: gzip\r\nContent-Length: {}\r\n\r\n", gz.len()).into_bytes();
        raw.extend_from_slice(&gz);
        let reply = parse_response(&raw).unwrap();
        assert_eq!((reply.status, reply.body), (429, serde_json::json!({"z": 3})));
        assert!(parse_response(b"HTTP/1.1 200 OK\r\nContent-Length: 50\r\n\r\n{}").is_err(), "cut short");
        // a limit page that is no JSON is still the limit (card p3-teams-guests, the review's N1); another such answer is not
        let limit = parse_response(b"HTTP/1.1 429 Too Many Requests\r\nContent-Length: 14\r\n\r\n<html>x</html>").unwrap();
        assert_eq!((limit.status, limit.body), (429, Value::Null));
        assert!(parse_response(b"HTTP/1.1 200 OK\r\nContent-Length: 14\r\n\r\n<html>x</html>").is_err());
    }
}
