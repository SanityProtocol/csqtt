//! «Создать ссылку» on the VK tab (card p3-vk-link): the phone's VK account plans one call, as VK's Calls site does
//! (shared/vk_calls.rs), and its hash goes to the app. One press, one request: a lost answer is said, never asked again,
//! because the call may have been made.

use crate::vk_calls::{NoLink, call_start_endpoint, call_start_fields, call_started, form};
use crate::vk_web::{Body, Request, VK_CALLS, Web};

pub async fn make(web: &Web, token: &str, now: u64) -> Result<String, NoLink> {
    send(web, &call_start_endpoint(), token, now).await
}

async fn send(web: &Web, endpoint: &str, token: &str, now: u64) -> Result<String, NoLink> {
    if token.trim().is_empty() {
        return Err(NoLink::new("account", "нет токена аккаунта VK"));
    }
    let request = Request::post(endpoint, VK_CALLS, Body::Form(form(&call_start_fields(token.trim(), now))));
    match web.send(&request).await {
        Ok(answer) => call_started(answer.status, &serde_json::from_slice(&answer.body).unwrap_or_default()),
        Err(error) => Err(NoLink::new("no_answer", format!("{error:#}"))),
    }
}

#[cfg(test)]
mod tests {
    use std::sync::Arc;
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::time::Duration;

    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;

    use super::*;

    /// A server that reads each request and gives `answer` ("" : hangs up without one), and how many it read.
    async fn server(answer: &'static str) -> (String, Arc<AtomicUsize>) {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = listener.local_addr().unwrap();
        let read = Arc::new(AtomicUsize::new(0));
        let count = read.clone();
        tokio::spawn(async move {
            while let Ok((mut stream, _)) = listener.accept().await {
                let mut buffer = [0u8; 8192];
                if stream.read(&mut buffer).await.unwrap_or(0) > 0 {
                    count.fetch_add(1, Ordering::SeqCst);
                }
                let _ = stream.write_all(answer.as_bytes()).await;
            }
        });
        (format!("http://{address}/method/calls.start"), read)
    }

    fn web() -> Web {
        let builder = primp::Client::builder()
            .impersonate(primp::Impersonate::ChromeV148)
            .impersonate_os(primp::ImpersonateOS::Android)
            .timeout(Duration::from_secs(5));
        Web::new(builder, "ru-RU").unwrap()
    }

    #[tokio::test]
    async fn a_press_is_one_request_whatever_comes_back() {
        for answer in ["", "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"] {
            let (endpoint, read) = server(answer).await;
            assert_eq!(send(&web(), &endpoint, "t", 1).await.unwrap_err().why, "no_answer");
            tokio::time::sleep(Duration::from_millis(800)).await;
            assert_eq!(read.load(Ordering::SeqCst), 1, "{answer:?}");
        }
    }

    #[tokio::test]
    async fn no_token_asks_nothing() {
        let (endpoint, read) = server("").await;
        assert_eq!(send(&web(), &endpoint, " ", 1).await.unwrap_err().why, "account");
        assert_eq!(read.load(Ordering::SeqCst), 0);
    }
}
