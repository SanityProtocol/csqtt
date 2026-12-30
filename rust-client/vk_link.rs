//! «Создать ссылку» on the VK tab (card p3-vk-link): the phone's VK account plans one call, as VK's Calls site does
//! (shared/vk_calls.rs), and its hash goes to the app. One press, one request VK reads: a connection that never opened is tried
//! again for some seconds ([until_sent]); a lost answer is said, never asked again, because the call may have been made.

use crate::vk_calls::{NoLink, call_start_endpoint, call_start_fields, call_started, form};
use crate::vk_web::{Body, Request, VK_CALLS, Web, until_sent};

/// The hash, or why there is none, and how many times a connection was tried.
pub async fn make(web: &Web, token: &str, now: u64) -> (Result<String, NoLink>, u32) {
    send(web, &call_start_endpoint(), token, now).await
}

async fn send(web: &Web, endpoint: &str, token: &str, now: u64) -> (Result<String, NoLink>, u32) {
    if token.trim().is_empty() {
        return (Err(NoLink::new("account", "нет токена аккаунта VK")), 0);
    }
    let request = Request::post(endpoint, VK_CALLS, Body::Form(form(&call_start_fields(token.trim(), now))));
    let (said, tries) = until_sent(|| web.send(&request)).await;
    let made = match said {
        Ok(answer) => call_started(answer.status, &serde_json::from_slice(&answer.body).unwrap_or_default()),
        Err(error) => Err(NoLink::new("no_answer", format!("{error:#}"))),
    };
    (made, tries)
}

#[cfg(test)]
mod tests {
    use std::sync::Arc;
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::time::Duration;

    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;
    use turn_rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};

    use super::*;

    const HOST: &str = "vk.test";
    const MADE: &str = "HTTP/1.1 200 OK\r\nContent-Length: 83\r\nConnection: close\r\n\r\n\
        {\"response\":{\"join_link\":\"https://vk.com/call/join/Vv2Ww3Xx4Yy5Zz6Aa7Bb8Cc9Dd0Ee\"}}";

    /// VK's API over TLS: the first `cuts` connections are reset once their ClientHello came, as a network on the way does;
    /// each later one is read and gets `answer` ("": it hangs up without one). Its client, its endpoint, the connections it
    /// took and the requests it read.
    async fn vk(cuts: usize, answer: &'static str) -> (Web, String, Arc<AtomicUsize>, Arc<AtomicUsize>) {
        let certified = rcgen::generate_simple_self_signed(vec![HOST.to_owned()]).unwrap();
        let cert = certified.cert.der().to_vec();
        let key = PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(certified.key_pair.serialize_der()));
        let config = turn_rustls::ServerConfig::builder_with_provider(Arc::new(turn_rustls::crypto::aws_lc_rs::default_provider()))
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_no_client_auth()
            .with_single_cert(vec![CertificateDer::from(cert.clone())], key)
            .unwrap();
        let acceptor = turn_tokio_rustls::TlsAcceptor::from(Arc::new(config));
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = listener.local_addr().unwrap();
        let (taken, read) = (Arc::new(AtomicUsize::new(0)), Arc::new(AtomicUsize::new(0)));
        let (connections, requests) = (taken.clone(), read.clone());
        tokio::spawn(async move {
            while let Ok((mut stream, _)) = listener.accept().await {
                if connections.fetch_add(1, Ordering::SeqCst) < cuts {
                    let mut hello = [0u8; 4096];
                    assert!(stream.read(&mut hello).await.unwrap() > 0);
                    // closed with bytes unread or lingering at 0, a socket sends a reset
                    socket2::SockRef::from(&stream).set_linger(Some(Duration::ZERO)).unwrap();
                    continue;
                }
                let Ok(mut tls) = acceptor.accept(stream).await else { continue };
                let mut request = Vec::new();
                let mut chunk = [0u8; 4096];
                while !String::from_utf8_lossy(&request).contains("recurrence_rule=never") {
                    match tls.read(&mut chunk).await {
                        Ok(0) | Err(_) => break,
                        Ok(n) => request.extend_from_slice(&chunk[..n]),
                    }
                }
                requests.fetch_add(usize::from(!request.is_empty()), Ordering::SeqCst);
                let _ = tls.write_all(answer.as_bytes()).await;
                let _ = tls.shutdown().await;
            }
        });
        let builder = primp::Client::builder()
            .impersonate(primp::Impersonate::ChromeV148)
            .impersonate_os(primp::ImpersonateOS::Android)
            .resolve(HOST, address)
            .no_proxy()
            .add_root_certificate(primp::Certificate::from_der(&cert).unwrap())
            .timeout(Duration::from_secs(5));
        let endpoint = format!("https://{HOST}:{}/method/calls.start", address.port());
        (Web::new(builder, "ru-RU").unwrap(), endpoint, taken, read)
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_connection_cut_before_the_request_is_tried_again() {
        let (web, endpoint, taken, read) = vk(2, MADE).await;
        let (made, tries) = send(&web, &endpoint, "t", 1).await;
        assert_eq!((made.as_deref(), tries), (Ok("Vv2Ww3Xx4Yy5Zz6Aa7Bb8Cc9Dd0Ee"), 3));
        assert_eq!((taken.load(Ordering::SeqCst), read.load(Ordering::SeqCst)), (3, 1));
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_press_is_one_request_vk_reads_whatever_comes_back() {
        for (cuts, answer) in [(0, ""), (0, "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"), (1, "")] {
            let (web, endpoint, taken, read) = vk(cuts, answer).await;
            let (made, tries) = send(&web, &endpoint, "t", 1).await;
            assert_eq!((made.unwrap_err().why, tries as usize), ("no_answer", cuts + 1), "{cuts} {answer:?}");
            tokio::time::sleep(Duration::from_millis(1_500)).await;
            assert_eq!((taken.load(Ordering::SeqCst), read.load(Ordering::SeqCst)), (cuts + 1, 1), "{cuts} {answer:?}");
        }
    }

    #[tokio::test]
    async fn no_token_asks_nothing() {
        let (web, endpoint, taken, _) = vk(0, "").await;
        assert_eq!(send(&web, &endpoint, " ", 1).await.0.unwrap_err().why, "account");
        assert_eq!(taken.load(Ordering::SeqCst), 0);
    }
}
