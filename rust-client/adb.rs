//! Card p3-share-pairing («Раздать VPN», plan CSQTT-VPN-SHARING §9, card 2): the phone's own Wireless debugging, spoken to
//! from the phone itself. One job a process: pair (the six digits of the system's window → the phone trusts a key made
//! here) or start (connect with that key and have the shell start our helper: one command, built here, no other).
//!
//! stdin: one [`JOB_PREFIX`] line, a [`Job`]'s JSON — the code and the key come this way alone, never in an argument, and
//! never reach a log. stdout: one `ADB` event ([`Fail::word`] says what each failure is), then the process ends. No job
//! read (none within 15 s, or a line that is none): no event, a line on stderr and exit status 1.
//!
//! The protocol is AOSP's packages/modules/adb (android17-release): pairing_auth, pairing_connection, tls, types.h.

use crate::events::Events;
use anyhow::{Context, Result, bail};
use aws_lc_rs::{
    aead::{AES_128_GCM, Aad, LessSafeKey, Nonce, UnboundKey},
    hkdf,
    signature::RsaKeyPair,
};
use base64::{Engine, engine::general_purpose::STANDARD};
use serde::Deserialize;
use std::{
    io::{Error, ErrorKind},
    net::{Ipv4Addr, SocketAddr},
    sync::Arc,
    time::Duration,
};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt},
    net::TcpStream,
};
use tokio_util::sync::CancellationToken;
use turn_rustls::{
    ClientConfig, DigitallySignedStruct, SignatureScheme,
    client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier},
    pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer, ServerName, UnixTime},
};
use turn_tokio_rustls::{TlsConnector, client::TlsStream};

pub const JOB_PREFIX: &str = "ADB_JOB:";
/// A job's whole time. Both sides are this phone, so the answers are quick; what takes time on a slow one is an RSA key:
/// ours for a pairing, the phone's own at the first connection after its debugging started
const DEADLINE: Duration = Duration::from_secs(15);
/// The name the phone lists our key under (Wireless debugging → paired devices)
const KEY_NAME: &str = "csqtt";
/// The helper's class in our own APK: written by card 3 under this name, with a keep rule, or the release build renames it
const HELPER_CLASS: &str = "com.csqtt.client.ShareHelper";

#[derive(Deserialize)]
#[serde(tag = "job", rename_all = "snake_case")]
pub(crate) enum Job {
    /// `address`: the pairing window's port, a new one each time it opens
    Pair { address: String, code: String },
    /// `address`: the debugging port; `key`: what the pairing returned; `apk`: our own APK, the helper's code
    Start { address: String, key: String, apk: String },
}

/// Why a job came to nothing, each its own word for the app.
#[derive(Debug, PartialEq, Eq)]
pub(crate) enum Fail {
    /// the six digits are not the window's
    WrongCode,
    /// it hung up half-way: the window was closed, the debugging switched off
    Closed,
    /// the phone does not know the key: never paired, forgotten since, or paired this very moment — the phone writes a new
    /// key down a little after the pairing is done, so the app tries a start right after one again
    NotPaired,
    /// nothing listens at the port
    Refused,
    /// something else listens there; the other one of the two debugging ports too
    WrongPort,
    NoAnswer,
    Failed(String),
}

impl Fail {
    fn word(&self) -> &'static str {
        match self {
            Self::WrongCode => "wrong_code",
            Self::Closed => "closed",
            Self::NotPaired => "not_paired",
            Self::Refused => "refused",
            Self::WrongPort => "wrong_port",
            Self::NoAnswer => "no_answer",
            Self::Failed(_) => "failed",
        }
    }
}

fn failed(what: &str, error: impl std::fmt::Display) -> Fail {
    Fail::Failed(format!("{what}: {error}"))
}

fn hung_up(error: &Error) -> bool {
    matches!(
        error.kind(),
        ErrorKind::UnexpectedEof | ErrorKind::ConnectionReset | ErrorKind::ConnectionAborted | ErrorKind::BrokenPipe
    )
}

/// An exchange under way that broke off.
fn broken(error: Error) -> Fail {
    if hung_up(&error) { Fail::Closed } else { failed("обмен", error) }
}

/// `-adb`: read the job, do it, say how it ended. The exit status of a job is 0 whatever the outcome.
pub async fn run(events: Events, cancel: CancellationToken) -> Result<i32> {
    let mut stdin = crate::spawn_stdin_reader();
    let line = tokio::time::timeout(Duration::from_secs(15), stdin.recv())
        .await
        .context("adb: тайм-аут передачи задания")?
        .context("adb: stdin закрыт")?
        .context("adb: чтение stdin")?;
    let job = parse_job(&line)?;
    tokio::select! {
        _ = cancel.cancelled() => {}
        event = work(job, DEADLINE) => events.adb(event),
    }
    Ok(crate::EXIT_NORMAL)
}

/// The parser's own words are left out: they quote the line, and the line holds the code or the key.
pub(crate) fn parse_job(line: &str) -> Result<Job> {
    let json = line.trim().strip_prefix(JOB_PREFIX).context("adb: неверная строка")?;
    serde_json::from_str(json).ok().context("adb: неверное задание")
}

/// The job to its `ADB` event.
pub(crate) async fn work(job: Job, deadline: Duration) -> serde_json::Value {
    let (name, done) = match job {
        Job::Pair { address, code } => ("pair", within(deadline, pair(&address, &code)).await.map(Some)),
        Job::Start { address, key, apk } => ("start", within(deadline, start(&address, &key, &apk)).await.map(|()| None)),
    };
    match done {
        Ok(Some(key)) => serde_json::json!({"job": name, "result": "done", "key": key}),
        Ok(None) => serde_json::json!({"job": name, "result": "done"}),
        Err(Fail::Failed(why)) => serde_json::json!({"job": name, "result": "failed", "why": why}),
        Err(fail) => serde_json::json!({"job": name, "result": fail.word()}),
    }
}

async fn within<T>(deadline: Duration, job: impl Future<Output = Result<T, Fail>>) -> Result<T, Fail> {
    tokio::time::timeout(deadline, job).await.unwrap_or(Err(Fail::NoAnswer))
}

/// This phone's own debugging and no other's: an address that is not 127.0.0.1 is refused.
async fn connect(address: &str) -> Result<TcpStream, Fail> {
    let address: SocketAddr = address.parse().map_err(|_| Fail::Failed("неверный адрес".into()))?;
    if address.ip() != Ipv4Addr::LOCALHOST {
        return Err(Fail::Failed("адрес не 127.0.0.1".into()));
    }
    TcpStream::connect(address).await.map_err(|error| match error.kind() {
        ErrorKind::ConnectionRefused => Fail::Refused,
        _ => failed("соединение", error),
    })
}

// ---- the key ----

/// Our RSA key (the one kind `adb_keys` holds) and what each side of the protocol wants of it.
pub(crate) struct Identity {
    pkcs8: Vec<u8>,
}

impl Identity {
    fn generate() -> Result<Self> {
        let key = rcgen::KeyPair::generate_rsa_for(&rcgen::PKCS_RSA_SHA256, rcgen::RsaKeySize::_2048)?;
        Ok(Self { pkcs8: key.serialize_der() })
    }

    /// The line the phone keeps in `adb_keys`: its own struct of the public key in base64, then the name.
    fn public_line(&self) -> Result<String> {
        let key = RsaKeyPair::from_pkcs8(&self.pkcs8).ok().context("ключ не разобран")?;
        let public = aws_lc_rs::signature::KeyPair::public_key(&key);
        let exponent = public.exponent().big_endian_without_leading_zero().iter().fold(0u32, |e, &b| e << 8 | u32::from(b));
        let encoded = android_public_key(public.modulus().big_endian_without_leading_zero(), exponent)?;
        Ok(format!("{} {KEY_NAME}", STANDARD.encode(encoded)))
    }

    /// TLS 1.3 as adb has it: our key in a certificate of its own (the phone compares the key and reads nothing else of
    /// it), and any certificate of theirs taken: the code proves the pairing, and `adb` asks no proof of a connection.
    fn tls(&self) -> Result<TlsConnector> {
        let der = PrivatePkcs8KeyDer::from(self.pkcs8.clone());
        let key = rcgen::KeyPair::from_pkcs8_der_and_sign_algo(&der, &rcgen::PKCS_RSA_SHA256)?;
        let cert = rcgen::CertificateParams::default().self_signed(&key)?;
        let provider = Arc::new(turn_rustls::crypto::aws_lc_rs::default_provider());
        let mut config = ClientConfig::builder_with_provider(provider)
            .with_protocol_versions(&[&turn_rustls::version::TLS13])?
            .dangerous()
            .with_custom_certificate_verifier(Arc::new(AnyServer))
            .with_client_auth_cert(vec![cert.der().clone()], PrivateKeyDer::Pkcs8(der))?;
        config.resumption = turn_rustls::client::Resumption::disabled();
        Ok(TlsConnector::from(Arc::new(config)))
    }
}

/// AOSP's `RSAPublicKey` (libcrypto_utils/android_pubkey.cpp), little-endian throughout: the modulus' length in words,
/// −n⁻¹ mod 2³², n, 2⁴⁰⁹⁶ mod n, e.
pub(crate) fn android_public_key(modulus: &[u8], exponent: u32) -> Result<Vec<u8>> {
    const WORDS: usize = 64;
    if modulus.len() != WORDS * 4 || modulus[0] < 0x80 {
        bail!("ключ не RSA-2048");
    }
    let n: Vec<u32> = modulus.rchunks(4).map(|w| u32::from_be_bytes([w[0], w[1], w[2], w[3]])).collect();
    // Newton's step doubles the correct low bits of the inverse: 3 → 6 → 12 → 24 → 48
    let inverse = (0..4).fold(n[0], |x, _| x.wrapping_mul(2u32.wrapping_sub(n[0].wrapping_mul(x))));
    let subtract = |r: &mut [u32]| {
        let mut borrow = false;
        for (word, &by) in r.iter_mut().zip(&n) {
            let (less, first) = word.overflowing_sub(by);
            let (less, second) = less.overflowing_sub(u32::from(borrow));
            (*word, borrow) = (less, first || second);
        }
    };
    // 2²⁰⁴⁸ − n, which is 2²⁰⁴⁸ mod n as n's top bit is set, then doubled mod n 2048 times
    let mut rr = vec![0u32; WORDS];
    subtract(&mut rr);
    for _ in 0..WORDS * 32 {
        let mut carry = 0;
        for word in &mut rr {
            (*word, carry) = (*word << 1 | carry, *word >> 31);
        }
        if carry == 1 || rr.iter().rev().ge(n.iter().rev()) {
            subtract(&mut rr);
        }
    }
    let words = [WORDS as u32, inverse.wrapping_neg()].into_iter().chain(n.iter().copied()).chain(rr).chain([exponent]);
    Ok(words.flat_map(u32::to_le_bytes).collect())
}

#[derive(Debug)]
struct AnyServer;

impl ServerCertVerifier for AnyServer {
    fn verify_server_cert(
        &self,
        _: &CertificateDer<'_>,
        _: &[CertificateDer<'_>],
        _: &ServerName<'_>,
        _: &[u8],
        _: UnixTime,
    ) -> Result<ServerCertVerified, turn_rustls::Error> {
        Ok(ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        _: &[u8],
        _: &CertificateDer<'_>,
        _: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, turn_rustls::Error> {
        Ok(HandshakeSignatureValid::assertion())
    }

    fn verify_tls13_signature(
        &self,
        _: &[u8],
        _: &CertificateDer<'_>,
        _: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, turn_rustls::Error> {
        Ok(HandshakeSignatureValid::assertion())
    }

    /// Theirs is an RSA key, which signs TLS 1.3 by RSA-PSS alone
    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        vec![SignatureScheme::RSA_PSS_SHA256, SignatureScheme::RSA_PSS_SHA384, SignatureScheme::RSA_PSS_SHA512]
    }
}

// ---- pairing (pairing_connection.cpp, pairing_auth.cpp) ----

const SPAKE2_MSG: u8 = 0;
const PEER_INFO: u8 = 1;
const SPAKE2_MSG_LEN: usize = aws_lc_sys::SPAKE2_MAX_MSG_SIZE as usize;
const SPAKE2_KEY_LEN: usize = aws_lc_sys::SPAKE2_MAX_KEY_SIZE as usize;
/// A type byte and a C string in 8191 bytes; ours is type 0, an RSA public key
pub(crate) const PEER_INFO_LEN: usize = 8192;
/// The names and the exporter's label go with their C strings' closing zero
const CLIENT_NAME: &[u8] = b"adb pair client\0";
const SERVER_NAME: &[u8] = b"adb pair server\0";
const EXPORT_LABEL: &[u8] = b"adb-label\0";
const KEY_INFO: &[u8] = b"adb pairing_auth aes-128-gcm key";

/// The window's code for a key the phone then trusts: the key's PKCS#8 in base64.
async fn pair(address: &str, code: &str) -> Result<String, Fail> {
    let identity = Identity::generate().map_err(|e| failed("ключ", e))?;
    let mut info = identity.public_line().map_err(|e| failed("ключ", e))?.into_bytes();
    info.insert(0, 0);
    info.resize(PEER_INFO_LEN, 0);
    let tls = identity.tls().map_err(|e| failed("TLS", e))?;

    let tcp = connect(address).await?;
    // the debugging port takes the hello for a broken message and hangs up; the window always answers it
    let mut stream = tls.connect(Ipv4Addr::LOCALHOST.into(), tcp).await.map_err(|_| Fail::WrongPort)?;
    let password = pairing_password(code, stream.get_ref().1).map_err(|e| failed("TLS", e))?;
    let (spake, ours) = Spake2::new(Side::Client, &password).map_err(|e| failed("SPAKE2", e))?;
    write_packet(&mut stream, SPAKE2_MSG, &ours).await.map_err(broken)?;
    let theirs = read_packet(&mut stream, SPAKE2_MSG, SPAKE2_MSG_LEN).await?;
    let key = spake.key(&theirs).map_err(|e| failed("SPAKE2", e))?;
    write_packet(&mut stream, PEER_INFO, &seal(&key, info).map_err(|e| failed("шифр", e))?).await.map_err(broken)?;
    let sealed = read_packet(&mut stream, PEER_INFO, PEER_INFO_LEN + AES_128_GCM.tag_len()).await?;
    // the first thing that shows whether both had the same six digits
    open(&key, sealed).ok_or(Fail::WrongCode)?;
    let _ = stream.shutdown().await;
    Ok(STANDARD.encode(&identity.pkcs8))
}

/// The six digits, then 64 bytes both ends of this one TLS connection have.
pub(crate) fn pairing_password<Data>(code: &str, tls: &turn_rustls::ConnectionCommon<Data>) -> Result<Vec<u8>> {
    let exported = tls.export_keying_material([0u8; 64], EXPORT_LABEL, None)?;
    Ok([code.as_bytes(), &exported].concat())
}

/// Version 1, the type, the payload's length big-endian, the payload.
pub(crate) async fn write_packet(stream: &mut (impl AsyncWrite + Unpin), kind: u8, payload: &[u8]) -> std::io::Result<()> {
    let mut packet = vec![1, kind];
    packet.extend_from_slice(&(payload.len() as u32).to_be_bytes());
    packet.extend_from_slice(payload);
    stream.write_all(&packet).await?;
    stream.flush().await
}

/// Each packet's type and length are known beforehand; another service's bytes are neither.
pub(crate) async fn read_packet(stream: &mut (impl AsyncRead + Unpin), kind: u8, len: usize) -> Result<Vec<u8>, Fail> {
    let mut head = [0u8; 6];
    stream.read_exact(&mut head).await.map_err(broken)?;
    if head[..2] != [1, kind] || head[2..] != (len as u32).to_be_bytes() {
        return Err(Fail::WrongPort);
    }
    let mut payload = vec![0; len];
    stream.read_exact(&mut payload).await.map_err(broken)?;
    Ok(payload)
}

#[derive(Clone, Copy)]
pub(crate) enum Side {
    Client,
    #[cfg(test)]
    Server,
}

/// BoringSSL's own SPAKE2 (not RFC 9382's), which aws-lc carries: one exchange, then the key both sides have if both
/// had the password.
pub(crate) struct Spake2(std::ptr::NonNull<aws_lc_sys::SPAKE2_CTX>);

impl Spake2 {
    /// The exchange and our message in it.
    pub(crate) fn new(side: Side, password: &[u8]) -> Result<(Self, Vec<u8>)> {
        let (role, me, them) = match side {
            Side::Client => (aws_lc_sys::spake2_role_t_spake2_role_alice, CLIENT_NAME, SERVER_NAME),
            #[cfg(test)]
            Side::Server => (aws_lc_sys::spake2_role_t_spake2_role_bob, SERVER_NAME, CLIENT_NAME),
        };
        // SAFETY: both names are read within their lengths and copied; null is checked below
        let context = unsafe { aws_lc_sys::SPAKE2_CTX_new(role, me.as_ptr(), me.len(), them.as_ptr(), them.len()) };
        let this = Self(std::ptr::NonNull::new(context).context("нет памяти")?);
        let (mut message, mut len) = (vec![0u8; SPAKE2_MSG_LEN], 0usize);
        // SAFETY: the context lives; the call writes at most `message.len()` bytes and reads the password's own
        let made = unsafe {
            aws_lc_sys::SPAKE2_generate_msg(
                this.0.as_ptr(), message.as_mut_ptr(), &mut len, message.len(), password.as_ptr(), password.len(),
            )
        };
        if made != 1 || len != message.len() {
            bail!("сообщение не составлено");
        }
        Ok((this, message))
    }

    /// The message key, from their message. Two different passwords give two different keys and no error.
    pub(crate) fn key(self, theirs: &[u8]) -> Result<LessSafeKey> {
        let (mut material, mut len) = ([0u8; SPAKE2_KEY_LEN], 0usize);
        // SAFETY: the context lives and made its message; the call writes at most `material.len()` bytes
        let done = unsafe {
            aws_lc_sys::SPAKE2_process_msg(
                self.0.as_ptr(), material.as_mut_ptr(), &mut len, material.len(), theirs.as_ptr(), theirs.len(),
            )
        };
        if done != 1 || len != material.len() {
            bail!("чужое сообщение не разобрано");
        }
        let prk = hkdf::Salt::new(hkdf::HKDF_SHA256, &[]).extract(&material);
        let key = prk.expand(&[KEY_INFO], &AES_128_GCM).ok().context("ключ не выведен")?;
        Ok(LessSafeKey::new(UnboundKey::from(key)))
    }
}

// SAFETY: the context is this value's alone, plain memory that no thread owns
unsafe impl Send for Spake2 {}

impl Drop for Spake2 {
    fn drop(&mut self) {
        // SAFETY: ours alone, freed once
        unsafe { aws_lc_sys::SPAKE2_CTX_free(self.0.as_ptr()) }
    }
}

/// The nonce counts each side's messages from 0, and a pairing has one a side.
fn first_nonce() -> Nonce {
    Nonce::assume_unique_for_key([0; 12])
}

pub(crate) fn seal(key: &LessSafeKey, mut plain: Vec<u8>) -> Result<Vec<u8>> {
    key.seal_in_place_append_tag(first_nonce(), Aad::empty(), &mut plain).ok().context("не зашифровано")?;
    Ok(plain)
}

pub(crate) fn open(key: &LessSafeKey, mut sealed: Vec<u8>) -> Option<Vec<u8>> {
    let len = key.open_in_place(first_nonce(), Aad::empty(), &mut sealed).ok()?.len();
    sealed.truncate(len);
    Some(sealed)
}

// ---- the debugging connection (types.h, adb.cpp, shell_protocol.h) ----

pub(crate) const A_CNXN: u32 = 0x4e58_4e43;
pub(crate) const A_STLS: u32 = 0x534c_5453;
pub(crate) const A_OPEN: u32 = 0x4e45_504f;
pub(crate) const A_OKAY: u32 = 0x5941_4b4f;
pub(crate) const A_WRTE: u32 = 0x4554_5257;
pub(crate) const A_CLSE: u32 = 0x4553_4c43;
pub(crate) const A_VERSION: u32 = 0x0100_0001;
pub(crate) const A_STLS_VERSION: u32 = 0x0100_0000;
pub(crate) const MAX_PAYLOAD: u32 = 1024 * 1024;
/// The command's packet that carries its exit status
pub(crate) const SHELL_EXIT: u8 = 3;
/// Our number of the one stream we open
const STREAM: u32 = 1;
/// More than this of a command that prints nothing is no answer to it
const MAX_OUTPUT: usize = 64 * 1024;

/// `arg1` is left out: it names our own stream, and we open one.
pub(crate) struct Message {
    pub command: u32,
    pub arg0: u32,
    pub data: Vec<u8>,
}

pub(crate) async fn write_message(
    stream: &mut (impl AsyncWrite + Unpin),
    command: u32,
    arg0: u32,
    arg1: u32,
    data: &[u8],
) -> std::io::Result<()> {
    let sum = data.iter().fold(0u32, |sum, &b| sum.wrapping_add(b.into()));
    let mut message: Vec<u8> =
        [command, arg0, arg1, data.len() as u32, sum, !command].into_iter().flat_map(u32::to_le_bytes).collect();
    message.extend_from_slice(data);
    stream.write_all(&message).await?;
    stream.flush().await
}

/// `InvalidData`: these bytes are no message of adb's.
pub(crate) async fn read_message(stream: &mut (impl AsyncRead + Unpin)) -> std::io::Result<Message> {
    let mut head = [0u8; 24];
    stream.read_exact(&mut head).await?;
    let word = |i: usize| u32::from_le_bytes([head[i * 4], head[i * 4 + 1], head[i * 4 + 2], head[i * 4 + 3]]);
    if word(5) != !word(0) || word(3) > MAX_PAYLOAD {
        return Err(Error::new(ErrorKind::InvalidData, "не сообщение adb"));
    }
    let mut data = vec![0; word(3) as usize];
    stream.read_exact(&mut data).await?;
    Ok(Message { command: word(0), arg0: word(1), data })
}

/// The key the phone trusts and our APK's path: the shell has started the helper.
async fn start(address: &str, key: &str, apk: &str) -> Result<(), Fail> {
    let command = helper_command(apk).map_err(|e| Fail::Failed(e.to_string()))?;
    let pkcs8 = STANDARD.decode(key).map_err(|_| Fail::Failed("ключ не разобран".into()))?;
    let tls = Identity { pkcs8 }.tls().map_err(|_| Fail::Failed("ключ не разобран".into()))?;
    let mut stream = greet(connect(address).await?, tls).await?;
    let said = shell(&mut stream, &command).await?;
    let _ = stream.shutdown().await;
    match shell_exit(&said) {
        (Some(0), _) => Ok(()),
        (Some(code), text) => Err(Fail::Failed(format!("команда закончилась с кодом {code}: {text}"))),
        (None, text) => Err(Fail::Failed(format!("оболочка не выполнила команду: {text}"))),
    }
}

/// The greeting in the clear, the phone's call for TLS, TLS with our key, and the phone's own greeting inside it.
async fn greet(mut tcp: TcpStream, tls: TlsConnector) -> Result<TlsStream<TcpStream>, Fail> {
    // the pairing window takes the greeting for a broken hello: an alert or a hang-up, never a message
    let asked = async {
        write_message(&mut tcp, A_CNXN, A_VERSION, MAX_PAYLOAD, b"host::features=shell_v2").await?;
        read_message(&mut tcp).await
    };
    if !matches!(asked.await, Ok(Message { command: A_STLS, .. })) {
        return Err(Fail::WrongPort);
    }
    write_message(&mut tcp, A_STLS, A_STLS_VERSION, 0, &[]).await.map_err(broken)?;
    let mut stream = tls.connect(Ipv4Addr::LOCALHOST.into(), tcp).await.map_err(broken)?;
    // in TLS 1.3 our side is done before the phone has read our certificate: a key it does not know shows only here, as
    // an alert, or as a hang-up when the alert is lost with the connection
    match read_message(&mut stream).await {
        Ok(Message { command: A_CNXN, .. }) => Ok(stream),
        Ok(_) => Err(Fail::Failed("телефон не поздоровался".into())),
        Err(_) => Err(Fail::NotPaired),
    }
}

/// One command to its end: everything the shell said of it.
async fn shell(stream: &mut TlsStream<TcpStream>, command: &str) -> Result<Vec<u8>, Fail> {
    // v2, raw: no terminal, whose hang-up could catch the helper before setsid, and the exit status comes back
    let service = format!("shell,v2,raw:{command}\0");
    write_message(stream, A_OPEN, STREAM, 0, service.as_bytes()).await.map_err(broken)?;
    let mut said = Vec::new();
    loop {
        let message = read_message(stream).await.map_err(broken)?;
        match message.command {
            A_WRTE => {
                said.extend_from_slice(&message.data);
                if said.len() > MAX_OUTPUT {
                    return Err(Fail::Failed("слишком длинный ответ оболочки".into()));
                }
                write_message(stream, A_OKAY, STREAM, message.arg0, &[]).await.map_err(broken)?;
            }
            A_CLSE => return Ok(said),
            _ => {}
        }
    }
}

/// The shell's packets (an id, a little-endian length, the bytes): the exit status, and the start of what was printed.
pub(crate) fn shell_exit(mut said: &[u8]) -> (Option<u8>, String) {
    let (mut code, mut printed) = (None, Vec::new());
    while let [id, a, b, c, d, rest @ ..] = said {
        let len = (u32::from_le_bytes([*a, *b, *c, *d]) as usize).min(rest.len());
        let (data, next) = rest.split_at(len);
        if *id == SHELL_EXIT { code = data.first().copied() } else { printed.extend_from_slice(data) }
        said = next;
    }
    (code, String::from_utf8_lossy(&printed).trim().chars().take(200).collect())
}

/// The one command there is: our helper from our own APK, in a session of its own, so it outlives this connection.
pub(crate) fn helper_command(apk: &str) -> Result<String> {
    let plain = |b: u8| b.is_ascii_alphanumeric() || b"/._-~=+".contains(&b);
    if !apk.starts_with('/') || !apk.ends_with(".apk") || apk.contains("..") || !apk.bytes().all(plain) {
        bail!("неверный путь к APK");
    }
    Ok(format!(
        "CLASSPATH='{apk}' /system/bin/setsid /system/bin/app_process /system/bin --nice-name=csqtt_share {HELPER_CLASS} \
         </dev/null >/dev/null 2>&1 &"
    ))
}
