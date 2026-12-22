//! adb.rs against a phone made here: the window with the six digits and the debugging port, written from the same reading of
//! AOSP as the client. So [`googles_adb_takes_the_fake_for_a_phone`] (ignored, needs CSQTT_ADB) holds this phone to
//! Google's own client: a misreading the two sides share would fail there.

use crate::adb::*;
use base64::{Engine, engine::general_purpose::STANDARD};
use std::{
    net::SocketAddr,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::{TcpListener, TcpStream},
};
use turn_rustls::{
    CertificateError, DigitallySignedStruct, DistinguishedName, Error, ServerConfig, SignatureScheme,
    client::danger::HandshakeSignatureValid,
    crypto::aws_lc_rs::default_provider,
    pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer, UnixTime},
    server::danger::{ClientCertVerified, ClientCertVerifier},
};
use turn_tokio_rustls::{TlsAcceptor, server::TlsStream};

const CODE: &str = "314159";
const APK: &str = "/data/app/~~Xk3_-A==/net.sanityprotocol.csqtt-9Zq==/base.apk";

/// The phone's `adb_keys`, a line a key.
type Keys = Arc<Mutex<Vec<String>>>;
type Commands = Arc<Mutex<Vec<String>>>;

#[derive(Clone, Copy, PartialEq)]
enum Window {
    Works,
    /// closed by the person once the pairing has begun
    Closes,
    /// the connection is taken and nothing is ever said
    Silent,
    /// TLS, then no pairing's bytes
    Junk,
}

/// What the phone's shell says of a command: what it printed, its exit status; none: the connection is gone instead.
#[derive(Clone, Copy)]
enum Shell {
    Ends(&'static str, u8),
    Refuses,
    Drops,
    Silent,
}

/// Any client certificate (the window), or one whose key is in `adb_keys` (the debugging port). The signature is checked
/// for real: it is how the phone knows that we hold the key.
#[derive(Debug)]
struct Knows(Option<Keys>);

impl ClientCertVerifier for Knows {
    fn root_hint_subjects(&self) -> &[DistinguishedName] {
        &[]
    }

    fn verify_client_cert(&self, cert: &CertificateDer<'_>, _: &[CertificateDer<'_>], _: UnixTime) -> Result<ClientCertVerified, Error> {
        let Some(keys) = &self.0 else { return Ok(ClientCertVerified::assertion()) };
        let known = keys.lock().unwrap().iter().any(|line| {
            let blob = STANDARD.decode(line.split(' ').next().unwrap()).unwrap();
            let modulus: Vec<u8> = blob[8..264].iter().rev().copied().collect();
            cert.windows(256).any(|window| window == modulus)
        });
        if known { Ok(ClientCertVerified::assertion()) } else { Err(CertificateError::ApplicationVerificationFailure.into()) }
    }

    fn verify_tls12_signature(&self, _: &[u8], _: &CertificateDer<'_>, _: &DigitallySignedStruct) -> Result<HandshakeSignatureValid, Error> {
        Err(Error::General("TLS 1.3 only".into()))
    }

    fn verify_tls13_signature(&self, message: &[u8], cert: &CertificateDer<'_>, dss: &DigitallySignedStruct) -> Result<HandshakeSignatureValid, Error> {
        turn_rustls::crypto::verify_tls13_signature(message, cert, dss, &default_provider().signature_verification_algorithms)
    }

    /// The phone's list has PKCS#1 too, which TLS 1.3 must not take
    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        vec![
            SignatureScheme::ECDSA_NISTP256_SHA256,
            SignatureScheme::RSA_PSS_SHA256,
            SignatureScheme::RSA_PKCS1_SHA256,
            SignatureScheme::RSA_PSS_SHA384,
            SignatureScheme::RSA_PSS_SHA512,
        ]
    }
}

fn phone_tls(keys: Option<Keys>) -> TlsAcceptor {
    let key = rcgen::KeyPair::generate_rsa_for(&rcgen::PKCS_RSA_SHA256, rcgen::RsaKeySize::_2048).unwrap();
    let cert = rcgen::CertificateParams::default().self_signed(&key).unwrap();
    let config = ServerConfig::builder_with_provider(Arc::new(default_provider()))
        .with_protocol_versions(&[&turn_rustls::version::TLS13])
        .unwrap()
        .with_client_cert_verifier(Arc::new(Knows(keys)))
        .with_single_cert(vec![cert.der().clone()], PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(key.serialize_der())))
        .unwrap();
    TlsAcceptor::from(Arc::new(config))
}

/// «Pair device with pairing code» open on the phone: its port, and the keys it takes in.
async fn window(kind: Window) -> (SocketAddr, Keys) {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    let keys = Keys::default();
    let (tls, taken) = (phone_tls(None), keys.clone());
    tokio::spawn(async move {
        while let Ok((tcp, _)) = listener.accept().await {
            let (tls, taken) = (tls.clone(), taken.clone());
            tokio::spawn(async move {
                if kind == Window::Silent {
                    std::future::pending::<()>().await;
                }
                let Ok(stream) = tls.accept(tcp).await else { return };
                let _ = pairing(stream, kind, taken).await;
            });
        }
    });
    (address, keys)
}

/// pairing_connection.cpp from the phone's side: each message is written before the other's is read.
async fn pairing(mut stream: TlsStream<TcpStream>, kind: Window, keys: Keys) -> Result<(), Fail> {
    if kind == Window::Junk {
        let _ = stream.write_all(b"HTTP/1.1 400 Bad Request\r\n\r\n").await;
        // hung up at once, the answer could be lost with the connection
        let _ = stream.read_to_end(&mut Vec::new()).await;
        return Ok(());
    }
    let password = pairing_password(CODE, stream.get_ref().1).unwrap();
    let (spake, ours) = Spake2::new(Side::Server, &password).unwrap();
    write_packet(&mut stream, 0, &ours).await.unwrap();
    let theirs = read_packet(&mut stream, 0, 32).await?;
    if kind == Window::Closes {
        return Ok(());
    }
    let key = spake.key(&theirs).unwrap();
    let mut guid = b"\x01adb-FAKE-abcdef".to_vec();
    guid.resize(PEER_INFO_LEN, 0);
    write_packet(&mut stream, 1, &seal(&key, guid).unwrap()).await.unwrap();
    let sealed = read_packet(&mut stream, 1, PEER_INFO_LEN + 16).await?;
    let Some(info) = open(&key, sealed) else { return Ok(()) };
    assert_eq!((info.len(), info[0]), (PEER_INFO_LEN, 0));
    let line = info[1..].split(|&b| b == 0).next().unwrap();
    keys.lock().unwrap().push(String::from_utf8(line.to_vec()).unwrap());
    let _ = stream.shutdown().await;
    Ok(())
}

/// Wireless debugging's own port on a phone that knows `keys`: its address, and the services asked of it.
async fn debugging(keys: Keys, shell: Shell) -> (SocketAddr, Commands) {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    let commands = Commands::default();
    let (tls, asked) = (phone_tls(Some(keys)), commands.clone());
    tokio::spawn(async move {
        while let Ok((tcp, _)) = listener.accept().await {
            let (tls, asked) = (tls.clone(), asked.clone());
            tokio::spawn(async move {
                let _ = session(tcp, tls, shell, asked).await;
            });
        }
    });
    (address, commands)
}

async fn session(mut tcp: TcpStream, tls: TlsAcceptor, shell: Shell, asked: Commands) -> std::io::Result<()> {
    // a broken message drops the connection, unread bytes and all, as the phone's does
    assert_eq!(read_message(&mut tcp).await?.command, A_CNXN);
    write_message(&mut tcp, A_STLS, A_STLS_VERSION, 0, &[]).await?;
    assert_eq!(read_message(&mut tcp).await?.command, A_STLS);
    let mut stream = tls.accept(tcp).await?;
    let banner = b"device::ro.product.name=fake;ro.product.model=fake;ro.product.device=fake;features=shell_v2,cmd";
    write_message(&mut stream, A_CNXN, A_VERSION, MAX_PAYLOAD, banner).await?;
    loop {
        let message = read_message(&mut stream).await?;
        match message.command {
            A_OPEN => {
                assert_eq!(message.data.last(), Some(&0));
                let service = String::from_utf8_lossy(&message.data[..message.data.len() - 1]).into_owned();
                asked.lock().unwrap().push(service);
                match shell {
                    Shell::Silent => continue,
                    Shell::Drops => return Ok(()),
                    Shell::Refuses => write_message(&mut stream, A_CLSE, 0, message.arg0, &[]).await?,
                    Shell::Ends(said, code) => {
                        write_message(&mut stream, A_OKAY, 7, message.arg0, &[]).await?;
                        let mut packets = vec![1];
                        packets.extend_from_slice(&(said.len() as u32).to_le_bytes());
                        packets.extend_from_slice(said.as_bytes());
                        packets.extend_from_slice(&[SHELL_EXIT, 1, 0, 0, 0, code]);
                        // in two pieces, cut inside a packet: the second only once the first is acknowledged
                        let (first, second) = packets.split_at(3);
                        for piece in [first, second] {
                            write_message(&mut stream, A_WRTE, 7, message.arg0, piece).await?;
                            while read_message(&mut stream).await?.command != A_OKAY {
                                write_message(&mut stream, A_OKAY, 7, message.arg0, &[]).await?;
                            }
                        }
                        write_message(&mut stream, A_CLSE, 7, message.arg0, &[]).await?;
                    }
                }
            }
            A_WRTE => write_message(&mut stream, A_OKAY, 7, message.arg0, &[]).await?,
            _ => {}
        }
    }
}

const LONG: Duration = Duration::from_secs(20);

async fn pair_with(address: SocketAddr, code: &str) -> serde_json::Value {
    work(Job::Pair { address: address.to_string(), code: code.into() }, LONG).await
}

async fn start_with(address: SocketAddr, key: &str) -> serde_json::Value {
    work(Job::Start { address: address.to_string(), key: key.into(), apk: APK.into() }, LONG).await
}

fn ended(job: &str, result: &str) -> serde_json::Value {
    serde_json::json!({"job": job, "result": result})
}

/// A pairing that went well: the key it returned and what the phone now keeps.
async fn paired() -> (String, Keys) {
    let (address, keys) = window(Window::Works).await;
    let event = pair_with(address, CODE).await;
    assert_eq!((&event["job"], &event["result"]), (&"pair".into(), &"done".into()), "{event}");
    // the phone writes the key down after its answer, as a real one does
    let written = async {
        while keys.lock().unwrap().is_empty() {
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    };
    tokio::time::timeout(LONG, written).await.expect("the phone took no key in");
    (event["key"].as_str().unwrap().to_owned(), keys)
}

#[tokio::test]
async fn the_code_pairs_and_the_key_starts_the_helper() {
    let (key, keys) = paired().await;
    let line = keys.lock().unwrap().clone();
    assert_eq!(line.len(), 1);
    assert!(line[0].ends_with("= csqtt") && line[0].len() == 706, "{}", line[0]);

    let (address, commands) = debugging(keys, Shell::Ends("", 0)).await;
    assert_eq!(start_with(address, &key).await, ended("start", "done"));
    assert_eq!(*commands.lock().unwrap(), [format!("shell,v2,raw:{}", helper_command(APK).unwrap())]);
}

#[tokio::test]
async fn a_wrong_code_is_said_and_trusts_nothing() {
    let (address, keys) = window(Window::Works).await;
    for code in ["314158", "31415", "3141599", "31415x", "", "３１４１５９"] {
        assert_eq!(pair_with(address, code).await, ended("pair", "wrong_code"), "{code}");
    }
    assert!(keys.lock().unwrap().is_empty());
}

#[tokio::test]
async fn a_window_closed_half_way_is_not_a_wrong_code() {
    let (address, _) = window(Window::Closes).await;
    assert_eq!(pair_with(address, CODE).await, ended("pair", "closed"));
}

#[tokio::test]
async fn a_forgotten_key_is_not_paired() {
    let (key, keys) = paired().await;
    keys.lock().unwrap().clear();
    let (address, commands) = debugging(keys, Shell::Ends("", 0)).await;
    assert_eq!(start_with(address, &key).await, ended("start", "not_paired"));
    assert!(commands.lock().unwrap().is_empty());
}

#[tokio::test]
async fn each_port_taken_for_the_other_is_the_wrong_port() {
    let (key, keys) = paired().await;
    let (debugging, _) = debugging(keys, Shell::Ends("", 0)).await;
    let (window, _) = window(Window::Works).await;
    assert_eq!(pair_with(debugging, CODE).await, ended("pair", "wrong_port"));
    assert_eq!(start_with(window, &key).await, ended("start", "wrong_port"));
}

#[tokio::test]
async fn another_service_is_the_wrong_port() {
    let (key, _) = paired().await;
    let (junk_in_tls, _) = window(Window::Junk).await;
    assert_eq!(pair_with(junk_in_tls, CODE).await, ended("pair", "wrong_port"));

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let web = listener.local_addr().unwrap();
    tokio::spawn(async move {
        while let Ok((mut tcp, _)) = listener.accept().await {
            let _ = tcp.read(&mut [0; 16]).await;
            let _ = tcp.write_all(b"HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n").await;
        }
    });
    assert_eq!(pair_with(web, CODE).await, ended("pair", "wrong_port"));
    assert_eq!(start_with(web, &key).await, ended("start", "wrong_port"));
}

#[tokio::test]
async fn a_port_nobody_listens_at_is_refused() {
    let (key, _) = paired().await;
    // held but not listened at, so no other test gets the port meanwhile
    let held = tokio::net::TcpSocket::new_v4().unwrap();
    held.bind("127.0.0.1:0".parse().unwrap()).unwrap();
    let gone = held.local_addr().unwrap();
    assert_eq!(pair_with(gone, CODE).await, ended("pair", "refused"));
    assert_eq!(start_with(gone, &key).await, ended("start", "refused"));
}

#[tokio::test]
async fn a_silent_service_ends_at_the_deadline() {
    let (key, keys) = paired().await;
    let (silent, _) = window(Window::Silent).await;
    let (hangs, _) = debugging(keys, Shell::Silent).await;
    let short = Duration::from_millis(1500);
    let pair = Job::Pair { address: silent.to_string(), code: CODE.into() };
    assert_eq!(work(pair, short).await, ended("pair", "no_answer"));
    for address in [silent, hangs] {
        let start = Job::Start { address: address.to_string(), key: key.clone(), apk: APK.into() };
        assert_eq!(work(start, short).await, ended("start", "no_answer"));
    }
}

#[tokio::test]
async fn a_command_that_went_wrong_is_failed_with_its_words() {
    let (key, keys) = paired().await;
    let (address, _) = debugging(keys.clone(), Shell::Ends("sh: setsid: not found\n", 127)).await;
    let event = start_with(address, &key).await;
    assert_eq!(event["result"], "failed");
    let why = event["why"].as_str().unwrap();
    assert!(why.contains("127") && why.ends_with("sh: setsid: not found"), "{why}");

    let (address, _) = debugging(keys.clone(), Shell::Refuses).await;
    assert_eq!(start_with(address, &key).await["result"], "failed");
    let (address, _) = debugging(keys, Shell::Drops).await;
    assert_eq!(start_with(address, &key).await, ended("start", "closed"));
}

#[tokio::test]
async fn only_this_phone_is_spoken_to() {
    let (key, _) = paired().await;
    for address in ["127.0.0.2:5555", "192.0.2.1:5555", "0.0.0.0:5555", "[::1]:5555", "[::ffff:127.0.0.1]:5555", "localhost:5555", "127.0.0.1", ""] {
        let pair = work(Job::Pair { address: address.into(), code: CODE.into() }, LONG).await;
        let start = work(Job::Start { address: address.into(), key: key.clone(), apk: APK.into() }, LONG).await;
        for event in [pair, start] {
            assert_eq!(event["result"], "failed", "{address}: {event}");
            assert!(event["why"].as_str().unwrap().contains("адрес"), "{address}: {event}");
        }
    }
}

#[test]
fn the_flag_and_the_event_are_the_apps_words() {
    assert_eq!(crate::normalize_cli_argument("-adb".to_owned()), "--adb");
    let events = crate::events::Events::new(true);
    events.adb(ended("start", "done"));
    assert_eq!(events.captured(), [("ADB".to_owned(), ended("start", "done").to_string())]);
}

#[test]
fn a_bad_job_never_quotes_its_line() {
    assert!(parse_job(r#"ADB_JOB:{"job":"pair","address":"127.0.0.1:1","code":"314159"}"#).is_ok());
    assert!(parse_job(r#"ADB_JOB:{"job":"start","address":"127.0.0.1:1","key":"a","apk":"b"}"#).is_ok());
    for line in [
        r#"ADB_JOB:{"job":"pair","address":"127.0.0.1:1","code":314159}"#,
        r#"ADB_JOB:{"job":"314159"}"#,
        r#"ADB_JOB:{"job":"pair","code":"314159"}"#,
        r#"{"job":"pair","address":"127.0.0.1:1","code":"314159"}"#,
    ] {
        let Err(error) = parse_job(line) else { panic!("taken: {line}") };
        assert!(!format!("{error:#} {error:?}").contains("314159"), "{error:?}");
    }
}

#[tokio::test]
async fn a_path_the_shell_could_read_otherwise_is_refused() {
    for apk in [
        "/data/app/a b/base.apk", "/data/app/a'b/base.apk", "/data/app/$(id)/base.apk", "/data/app/a;id;.apk", "/data/app/\nid\n.apk",
        "/data/app/\u{60}id\u{60}.apk", "/data/app/../x.apk", "/data/app/я.apk", "data/app/base.apk", "/data/app/base.dex", "",
    ] {
        assert!(helper_command(apk).is_err(), "{apk}");
        // before anything is asked of the phone
        let job = Job::Start { address: "127.0.0.1:1".into(), key: String::new(), apk: apk.into() };
        assert!(work(job, LONG).await["why"].as_str().unwrap().contains("APK"), "{apk}");
    }
    assert!(helper_command("/mnt/expand/57f8f4bc-abf4-655f-bf67-946fc0f9f25b/app/~~a+b==/x-1==/base.apk").is_ok());
}

/// The command as a real shell reads it: the helper is started with our APK for its code and nothing of the terminal's,
/// and the shell does not wait for it.
#[test]
fn the_shell_starts_the_helper_and_does_not_wait() {
    let dir = std::env::temp_dir().join(format!("csqtt-adb-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let (setsid, seen) = (dir.join("setsid"), dir.join("seen"));
    let script = format!("echo \"$CLASSPATH|$*\" > {0}.new\nmv {0}.new {0}\nsleep 3\n", seen.display());
    std::fs::write(&setsid, script).unwrap();
    let command = helper_command(APK).unwrap().replace("/system/bin/setsid", &format!("sh {}", setsid.display()));
    let begun = std::time::Instant::now();
    let output = std::process::Command::new("sh").arg("-c").arg(command).output().unwrap();
    assert!(output.status.success() && output.stdout.is_empty() && output.stderr.is_empty(), "{output:?}");
    assert!(begun.elapsed() < Duration::from_secs(2), "waited for the helper");
    while !seen.exists() && begun.elapsed() < Duration::from_secs(10) {
        std::thread::sleep(Duration::from_millis(20));
    }
    assert_eq!(
        std::fs::read_to_string(&seen).unwrap().trim(),
        format!("{APK}|/system/bin/app_process /system/bin --nice-name=csqtt_share com.csqtt.client.ShareHelper")
    );
    let _ = std::fs::remove_dir_all(&dir);
}

/// A public key as Google's `adb keygen` (37.0.0) wrote it.
const ADB_KEYGEN: &str = "\
QAAAAJHaR62P2RhfHGEYJTSX6QV+LRNxPJ4oTbJowSEprVNqkuMojrQ7aIHEdpmLRmMprqQ3Le/09tNSa3gcymfK9pXF2WyApumCWg1MM8B7or\
    g1VOBnjLJSaMp+qLERTa8Hps2H59snAAF9vkMwRXlpRGzDcE/vMAYgAJvmI18+8pvF+41wemjgivQk/MNgtDoYPZz5twNc0dWhJOI4pJ2tvpFy\
    /UAxCfYFfttv5QnizjHZDh0jIKA3b7Drla8zgibPmSx8MhYO3zG1pCB1dPAk17np5FQonbE1VAg+osRyB7iQCBoBvo09+/0qEYczbkZmZdcJsr\
    jIqmKQgV+ob1N/PwZuL+jYaIph3EZqFUs0H6x8/Zix3hOY8jQOb8KrlP/kHfj32Yyk3jCZG84jjXE+2hhEs1fk7gfhl3kVCdWJPxDZdpDD/37I\
    +XK/a8NvJ3Mg/TMaBEfR3BHKEeR13QjQLUdUmjZVik/xW7g8yPyIRuHYNe7utt6Qd5b5iw8EYDqkK1xgfdEGnBXD+FFLYfpAA3nzFePP6/jmXX\
    x1TxC46+betZ6NfHRZSMBeQaf9PmUQ6Ueaco5R9OulF7hxDfnZNjozVSXCLOStfV4DPCNW2j99JVJbyuEczTlQE+52J+CyrE4AOIE6hum4oyUx\
    MUvrZRqGnW8p+HFX0I1IKLBmKJ2GVV/3EgEAAQA=";

#[test]
fn a_public_key_is_written_as_google_writes_it() {
    let theirs = STANDARD.decode(ADB_KEYGEN).unwrap();
    let modulus: Vec<u8> = theirs[8..264].iter().rev().copied().collect();
    assert_eq!(android_public_key(&modulus, 65537).unwrap(), theirs);
    assert!(android_public_key(&modulus[1..], 65537).is_err());
}

/// The fake phone against Google's own client: `CSQTT_ADB=<path to adb> cargo test googles_adb -- --ignored`, in a network
/// namespace and with a HOME of its own (adb starts a server and keeps its key there).
#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs CSQTT_ADB, Google's adb"]
async fn googles_adb_takes_the_fake_for_a_phone() {
    let Ok(program) = std::env::var("CSQTT_ADB") else {
        eprintln!("CSQTT_ADB is not set: skipped");
        return;
    };
    // waits on its thread: the phone answers from the others
    let adb = |arguments: &[&str]| {
        let output = std::process::Command::new(&program).args(arguments).output().unwrap();
        let said = format!("{}{}", String::from_utf8_lossy(&output.stdout), String::from_utf8_lossy(&output.stderr));
        eprintln!("adb {arguments:?}: {:?} {}", output.status.code(), said.trim());
        (output.status.code(), said)
    };
    let (window, keys) = window(Window::Works).await;
    let (phone, commands) = debugging(keys.clone(), Shell::Ends("from the fake phone\n", 7)).await;
    let (window, phone) = (window.to_string(), phone.to_string());

    assert!(!adb(&["connect", &phone]).1.contains("connected to"), "a key that is not paired was let in");
    adb(&["disconnect"]);
    // adb 37 says «protocol fault» of a wrong code; its own log has «Failed to decrypt»
    let (code, said) = adb(&["pair", &window, "271828"]);
    assert!(code != Some(0) && !said.contains("Successfully"), "{said}");
    assert!(keys.lock().unwrap().is_empty());
    let (_, said) = adb(&["pair", &window, CODE]);
    assert!(said.contains("Successfully paired") && said.contains("adb-FAKE-abcdef"), "{said}");
    assert_eq!(keys.lock().unwrap().len(), 1);

    assert!(adb(&["connect", &phone]).1.contains("connected to"));
    let (code, said) = adb(&["-s", &phone, "shell", "id"]);
    assert_eq!((code, said.as_str()), (Some(7), "from the fake phone\n"));
    assert!(commands.lock().unwrap().iter().any(|asked| asked.starts_with("shell,v2") && asked.ends_with(":id")));
    adb(&["kill-server"]);
}
