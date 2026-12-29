// Card p3-own-cert: a pair the panel could not use never takes the place of the one it has, and the owner is told why.
use super::*;

const NOW: i64 = 1_800_000_000; // 2027-01-15
const HOST: &str = "vpn.example.com";

struct Dir(std::path::PathBuf);

impl Dir {
    fn new() -> Self {
        let mut tail = [0u8; 8];
        aws_lc_rs::rand::fill(&mut tail).unwrap();
        let dir = std::env::temp_dir().join(format!("csqtt-own-cert-{:x}", u64::from_ne_bytes(tail)));
        std::fs::create_dir(&dir).unwrap();
        rustls::crypto::aws_lc_rs::default_provider().install_default().ok();
        Dir(dir)
    }

    fn put(&self, name: &str, text: impl AsRef<[u8]>) -> String {
        std::fs::write(self.0.join(name), text).unwrap();
        self.path(name)
    }

    fn path(&self, name: &str) -> String {
        self.0.join(name).to_str().unwrap().to_owned()
    }

    fn holds(&self, name: &str) -> String {
        std::fs::read_to_string(self.0.join(name)).unwrap_or_default()
    }
}

impl Drop for Dir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

/// A certificate of an authority of the test's own, for `names`, valid for `days` around NOW: (leaf, authority's, key).
fn issued(names: &[&str], days: (i64, i64)) -> (String, String, String) {
    let at = |days: i64| rcgen::date_time_ymd(1970, 1, 1) + std::time::Duration::from_secs((NOW + days * 86_400) as u64);
    let authority = rcgen::KeyPair::generate().unwrap();
    let mut params = rcgen::CertificateParams::new(Vec::new()).unwrap();
    params.distinguished_name.push(rcgen::DnType::CommonName, "a test authority");
    params.is_ca = rcgen::IsCa::Ca(rcgen::BasicConstraints::Unconstrained);
    let issuer = params.self_signed(&authority).unwrap();
    let key = rcgen::KeyPair::generate().unwrap();
    let mut leaf = rcgen::CertificateParams::new(names.iter().map(|name| name.to_string()).collect::<Vec<_>>()).unwrap();
    (leaf.not_before, leaf.not_after) = (at(days.0), at(days.1));
    let leaf = leaf.signed_by(&key, &issuer, &authority).unwrap();
    (leaf.pem(), issuer.pem(), key.serialize_pem())
}

fn good(names: &[&str]) -> (String, String) {
    let (leaf, authority, key) = issued(names, (-1, 60));
    (leaf + &authority, key)
}

async fn judged(cert: &str, key: &str, host: &str) -> Result<Good, Refusal> {
    let pair = Pair { cert: cert.as_bytes().to_vec(), key: key.as_bytes().to_vec() };
    check(&pair, host, NOW).await
}

fn words(judged: Result<Good, Refusal>) -> (&'static str, String) {
    let why = judged.unwrap_err();
    (why.field, why.words)
}

#[tokio::test]
async fn a_pair_that_fits_is_good_for_the_names_it_has() {
    let _dir = Dir::new();
    let (cert, key) = good(&[HOST, "203.0.113.5"]);
    for host in [HOST, "VPN.example.com", "203.0.113.5", ""] {
        let good = judged(&cert, &key, host).await.unwrap();
        assert_eq!(day(good.until), "16.03.2027", "{host}");
        assert!(good.warning.unwrap().starts_with("Телефоны не знают"), "{host}");
    }
    let (wild, key) = good_wild();
    assert!(judged(&wild, &key, HOST).await.is_ok());
    assert_eq!(judged(&wild, &key, "example.org").await.unwrap_err().field, "host");
}

fn good_wild() -> (String, String) {
    good(&["*.example.com"])
}

#[tokio::test]
async fn a_chain_without_its_middle_is_taken_and_named() {
    let _dir = Dir::new();
    let (leaf, _, key) = issued(&[HOST], (-1, 60));
    assert_eq!(judged(&leaf, &key, HOST).await.unwrap().warning, Some("В файле нет промежуточного сертификата: укажите fullchain.pem"));
    // one the owner made: nothing is missing in its file, phones do not know it
    let own = rcgen::generate_simple_self_signed(vec![HOST.to_owned()]).unwrap();
    let said = judged(&own.cert.pem(), &own.key_pair.serialize_pem(), HOST).await.unwrap().warning.unwrap();
    assert!(said.starts_with("Телефоны не знают"));
}

#[tokio::test]
async fn every_other_pair_is_refused_under_its_field() {
    let _dir = Dir::new();
    let (cert, key) = good(&[HOST]);
    let (_, other) = good(&[HOST]);
    assert_eq!(words(judged(&cert, &other, HOST).await), ("key", "Ключ не от этого сертификата".into()));
    assert_eq!(words(judged(&key, &key, HOST).await), ("cert", "В файле сертификата нет сертификата".into()));
    assert_eq!(words(judged("", &key, HOST).await), ("cert", "В файле сертификата нет сертификата".into()));
    assert_eq!(words(judged(&cert, &cert, HOST).await), ("key", "В файле ключа нет ключа".into()));
    let locked = "-----BEGIN ENCRYPTED PRIVATE KEY-----\nAAAA\n-----END ENCRYPTED PRIVATE KEY-----\n";
    assert_eq!(words(judged(&cert, locked, HOST).await), ("key", "Ключ закрыт паролем: панель не сможет его открыть".into()));
    let junk = "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n";
    assert_eq!(words(judged(junk, &key, HOST).await), ("cert", "Панель не может прочитать этот сертификат".into()));
    assert_eq!(
        words(judged(&cert, &key, "203.0.113.5").await),
        ("host", "Сертификат выдан на vpn.example.com, а панель открывается по 203.0.113.5".into())
    );
    let (many, its) = good(&["a.example", "b.example", "c.example", "d.example"]);
    assert_eq!(words(judged(&many, &its, HOST).await).1, format!("Сертификат выдан на a.example, b.example, c.example и другие, а панель открывается по {HOST}"));
    let (over, _, its) = issued(&[HOST], (-90, -1));
    assert_eq!(words(judged(&over, &its, HOST).await), ("cert", "Сертификат кончился 14.01.2027".into()));
    let (early, _, its) = issued(&[HOST], (1, 90));
    assert_eq!(words(judged(&early, &its, HOST).await), ("cert", "Сертификат начнёт действовать 16.01.2027".into()));
}

#[test]
fn only_a_plain_file_by_its_full_path_is_read() {
    let dir = Dir::new();
    let missing = dir.path("missing.pem");
    assert_eq!(read("cert", &missing).unwrap_err().words, "Файла сертификата нет на сервере");
    assert_eq!(read("cert", "fullchain.pem").unwrap_err().words, "Укажите полный путь, от /");
    assert_eq!(read("key", "").unwrap_err(), Refusal { field: "key", words: "Укажите полный путь, от /".into() });
    assert!(read("cert", dir.0.to_str().unwrap()).is_err());
    let pipe = std::ffi::CString::new(dir.path("pipe")).unwrap();
    assert_eq!(unsafe { libc::mkfifo(pipe.as_ptr(), 0o600) }, 0);
    assert!(read("cert", &dir.path("pipe")).is_err());
    let big = dir.put("big.pem", vec![b'a'; LIMIT as usize + 1]);
    assert!(read("cert", &big).is_err());
    let real = dir.put("real.pem", "text");
    std::os::unix::fs::symlink(&real, dir.0.join("link.pem")).unwrap();
    assert_eq!(read("cert", &dir.path("link.pem")).unwrap(), b"text");
}

async fn judged_now(dir: &Dir, now: i64) -> Result<Good, Refusal> {
    check(&Pair { cert: dir.holds("web_cert.pem").into(), key: dir.holds("web_key.pem").into() }, HOST, now + 60).await
}

#[tokio::test]
async fn a_renewal_is_taken_once_and_a_bad_one_leaves_the_pair_in_place() {
    use std::os::unix::fs::PermissionsExt;
    let dir = Dir::new();
    // (the command looks at the clock of the machine: a pair valid around now)
    let now = crate::model::now();
    let live = |names: &[&str]| {
        let made = rcgen::generate_simple_self_signed(names.iter().map(|name| name.to_string()).collect::<Vec<_>>()).unwrap();
        (made.cert.pem(), made.key_pair.serialize_pem())
    };
    let (first, first_key) = live(&[HOST]);
    let (cert, key) = (dir.put("fullchain.pem", &first), dir.put("privkey.pem", &first_key));
    dir.put(FROM, format!("{cert}\n{key}\n"));
    dir.put("env", format!("CSQTT_WEB_USER=admin\nCSQTT_PANEL_HOST=\"{HOST}\"\n"));
    let word = |said: String| said.trim().split('|').nth(1).unwrap().to_owned();
    assert_eq!(word(take_report(&dir.0).await.unwrap()), "taken");
    assert_eq!((dir.holds("web_cert.pem"), dir.holds("web_key.pem")), (first.clone(), first_key.clone()));
    assert_eq!(std::fs::metadata(dir.0.join("web_key.pem")).unwrap().permissions().mode() & 0o777, 0o600);
    assert_eq!(word(take_report(&dir.0).await.unwrap()), "same");
    assert_eq!(notice(&dir.0), None);

    // half of a renewal, then a certificate for another name, then none at all: the first pair serves on, the cause is kept
    let (second, second_key) = live(&[HOST]);
    dir.put("fullchain.pem", &second);
    assert!(take_report(&dir.0).await.unwrap().starts_with("CSQTT_CERT|refused|key|"));
    assert_eq!(notice(&dir.0).unwrap()["words"], "Ключ не от этого сертификата");
    assert!(notice(&dir.0).unwrap()["until"].as_i64().unwrap() > now);
    let (foreign, foreign_key) = live(&["other.example"]);
    (dir.put("fullchain.pem", &foreign), dir.put("privkey.pem", &foreign_key));
    assert!(take_report(&dir.0).await.unwrap().starts_with("CSQTT_CERT|refused|host|"));
    std::fs::remove_file(&cert).unwrap();
    assert!(take_report(&dir.0).await.unwrap().starts_with("CSQTT_CERT|refused|cert|"));
    assert_eq!((dir.holds("web_cert.pem"), dir.holds("web_key.pem")), (first, first_key));

    // the whole renewal: taken, and the cause is gone
    (dir.put("fullchain.pem", &second), dir.put("privkey.pem", &second_key));
    assert_eq!(word(take_report(&dir.0).await.unwrap()), "taken");
    assert_eq!((dir.holds("web_cert.pem"), dir.holds("web_key.pem"), notice(&dir.0)), (second, second_key, None));

    // a pair cut in the middle of its taking is made whole at the next pass
    dir.put("web_cert.pem", "half");
    assert_eq!(word(take_report(&dir.0).await.unwrap()), "taken");
    // the owner's files no longer used: the server's own certificate, for the panel's address
    std::fs::remove_file(dir.0.join(FROM)).unwrap();
    assert_eq!(word(take_report(&dir.0).await.unwrap()), "taken");
    let own = CertificateDer::from_pem_slice(dir.holds("web_cert.pem").as_bytes()).unwrap();
    assert!(self_signed_der(&own) && facts(&own).unwrap().names == [HOST]);
    assert!(judged_now(&dir, now).await.is_ok());
}

#[tokio::test]
async fn the_check_alone_writes_nothing_and_says_one_line() {
    let dir = Dir::new();
    let made = rcgen::generate_simple_self_signed(vec![HOST.to_owned()]).unwrap();
    let (cert, key) = (dir.put("c", made.cert.pem()), dir.put("k|y", made.key_pair.serialize_pem()));
    let said = check_report(&cert, &key, HOST).await;
    assert!(said.starts_with("CSQTT_CERT|good|") && said.ends_with(&format!("|{HOST}\n")) && said.matches('\n').count() == 1, "{said}");
    let said = check_report(&cert, &dir.path("no|key"), HOST).await;
    assert!(!said.contains("no") && said.matches('|').count() == 3, "{said}");
    assert_eq!(std::fs::read_dir(&dir.0).unwrap().count(), 2);
}

#[test]
fn both_ways_a_certificate_writes_its_dates_are_read() {
    assert_eq!(when(0x17, b"270115080000Z"), Some(NOW));
    assert_eq!(when(0x18, b"20270115080000Z"), Some(NOW));
    assert_eq!(when(0x17, b"991231235959Z"), Some(946_684_799));
    assert_eq!(when(0x04, b"270115080000Z"), None);
}
