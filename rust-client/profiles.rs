use primp::{Impersonate, ImpersonateOS};
use rand::RngExt;
use serde::Deserialize;

#[derive(Clone, Debug)]
pub struct Profile {
    pub impersonate: Impersonate,
    pub os: ImpersonateOS,
    pub user_agent: String,
    pub sec_ch_ua: String,
    pub sec_ch_ua_mobile: String,
    pub sec_ch_ua_platform: String,
}

impl Default for Profile {
    fn default() -> Self {
        Self {
            impersonate: Impersonate::Chrome,
            os: ImpersonateOS::Windows,
            user_agent: String::new(),
            sec_ch_ua: String::new(),
            sec_ch_ua_mobile: String::new(),
            sec_ch_ua_platform: String::new(),
        }
    }
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(default)]
pub struct SavedProfile {
    pub device_json: String,
    pub browser_fp: String,
}

pub async fn load_saved_profile() -> Option<SavedProfile> {
    let data = tokio::task::spawn_blocking(|| std::fs::read("vk_profile.json"))
        .await
        .ok()?
        .ok()?;
    serde_json::from_slice(&data).ok()
}

/// A «Отпечаток» family; any other value is Chrome, the core's default.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Family {
    Chrome,
    Firefox,
    Safari,
    Edge,
    Opera,
}

impl Family {
    fn of(fingerprint: &str) -> Self {
        match fingerprint {
            "firefox" => Family::Firefox,
            "safari" => Family::Safari,
            "edge" => Family::Edge,
            "opera" => Family::Opera,
            _ => Family::Chrome,
        }
    }

    fn label(self) -> &'static str {
        match self {
            Family::Chrome => "chrome",
            Family::Firefox => "firefox",
            Family::Safari => "safari",
            Family::Edge => "edge",
            Family::Opera => "opera",
        }
    }

    /// The family's versions, newest first, with how common each is (each list's weights sum to 100).
    fn versions(self) -> &'static [(Impersonate, u32)] {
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
}

/// The OS the core runs on, as a browser there names it: Android on the phone, Linux or Windows under csq-socks. It is
/// never drawn (card p3-https-hello-like-chrome): a phone's run names no desktop OS, and no Chrome, Firefox, Edge or
/// Opera names iOS, where those browsers send Safari's hello. The core is built for no Apple system; one reads as macOS.
pub fn device_os() -> ImpersonateOS {
    if cfg!(target_os = "android") {
        ImpersonateOS::Android
    } else if cfg!(target_os = "windows") {
        ImpersonateOS::Windows
    } else if cfg!(any(target_os = "macos", target_os = "ios")) {
        ImpersonateOS::MacOS
    } else {
        ImpersonateOS::Linux
    }
}

/// The OS a profile names: the device's, but Safari, which exists only on Apple systems, names macOS everywhere (the
/// phone's «Отпечаток» list no longer offers it).
fn profile_os(family: Family, device: ImpersonateOS) -> ImpersonateOS {
    if family == Family::Safari { ImpersonateOS::MacOS } else { device }
}

/// Where this install falls in a family's weighted list, `0 <= roll < total`. With the app's install key
/// (CSQTT_DEVICE_KEY: 32 hex digits that never leave the phone, so VK cannot compute this) it is a fraction of the list
/// taken from HMAC-SHA256(key, "csqtt-browser-v1|" + family): the same on every run, so VK sees one browser version per
/// install, not a new one per run, and an update that moves the list keeps the install at the same fraction of it, so
/// its browser moves forward with the list. Without a key (a run outside the app) a fresh draw.
fn version_roll(install_key: &str, family: Family, total: u32) -> u32 {
    let Some(key) = hex::decode(install_key.trim()).ok().filter(|key| key.len() == 16) else {
        return rand::rng().random_range(0..total);
    };
    let key = aws_lc_rs::hmac::Key::new(aws_lc_rs::hmac::HMAC_SHA256, &key);
    let tag = aws_lc_rs::hmac::sign(&key, format!("csqtt-browser-v1|{}", family.label()).as_bytes());
    let mut head = [0u8; 8];
    head.copy_from_slice(&tag.as_ref()[..8]);
    ((u128::from(u64::from_be_bytes(head)) * u128::from(total)) >> 64) as u32
}

fn pick_version(versions: &[(Impersonate, u32)], mut roll: u32) -> Impersonate {
    for &(version, weight) in versions {
        if roll < weight {
            return version;
        }
        roll -= weight;
    }
    versions.last().map_or(Impersonate::ChromeV148, |&(version, _)| version)
}

fn profile_on(fingerprint: &str, install_key: &str, device: ImpersonateOS) -> Profile {
    let family = Family::of(fingerprint);
    let versions = family.versions();
    let total = versions.iter().map(|&(_, weight)| weight).sum();
    Profile {
        impersonate: pick_version(versions, version_roll(install_key, family, total)),
        os: profile_os(family, device),
        user_agent: String::new(),
        sec_ch_ua: String::new(),
        sec_ch_ua_mobile: String::new(),
        sec_ch_ua_platform: String::new(),
    }
}

/// The browser the core's HTTPS to VK names for a «Отпечаток» value: the family's version for this install (see
/// `version_roll`; `install_key` is CSQTT_DEVICE_KEY, empty outside the app) on the device's own OS.
pub fn profile(fingerprint: &str, install_key: &str) -> Profile {
    profile_on(fingerprint, install_key, device_os())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashSet;

    #[test]
    fn saved_profile_accepts_go_partial_json() {
        let saved: SavedProfile =
            serde_json::from_str(r#"{"device_json":"{}","browser_fp":"0123456789abcdef"}"#)
                .unwrap();
        assert_eq!(saved.device_json, "{}");
        assert_eq!(saved.browser_fp, "0123456789abcdef");
    }

    const FAMILIES: [&str; 5] = ["chrome", "firefox", "safari", "edge", "opera"];
    const KEY: &str = "000102030405060708090a0b0c0d0e0f";

    fn versions_seen(fingerprint: &str, install_key: &str, draws: usize) -> HashSet<String> {
        (0..draws).map(|_| format!("{:?}", profile(fingerprint, install_key).impersonate)).collect()
    }

    #[test]
    fn on_a_phone_every_family_but_safari_names_android() {
        for fingerprint in FAMILIES {
            for _ in 0..200 {
                let drawn = profile_on(fingerprint, "", ImpersonateOS::Android);
                let want = if fingerprint == "safari" { ImpersonateOS::MacOS } else { ImpersonateOS::Android };
                assert_eq!(drawn.os, want, "{fingerprint} on a phone named {:?}", drawn.os);
            }
        }
    }

    #[test]
    fn no_family_names_ios_on_any_device() {
        for device in [ImpersonateOS::Android, ImpersonateOS::Windows, ImpersonateOS::MacOS, ImpersonateOS::Linux] {
            for fingerprint in FAMILIES {
                for _ in 0..50 {
                    let drawn = profile_on(fingerprint, "", device);
                    assert_ne!(drawn.os, ImpersonateOS::IOS, "{fingerprint} on {device:?}");
                    if fingerprint != "safari" {
                        assert_eq!(drawn.os, device, "{fingerprint} on {device:?}");
                    }
                }
            }
        }
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn the_device_os_is_the_build_targets() {
        assert_eq!(device_os(), ImpersonateOS::Linux);
        assert_eq!(profile("chrome", "").os, ImpersonateOS::Linux);
    }

    #[test]
    fn one_install_keeps_one_version_per_family() {
        for fingerprint in FAMILIES {
            assert_eq!(versions_seen(fingerprint, KEY, 50).len(), 1, "{fingerprint} moved within one install");
            // the key's own spelling (case, a line end) does not move it
            assert_eq!(
                format!("{:?}", profile(fingerprint, KEY).impersonate),
                format!("{:?}", profile(fingerprint, &format!("{}\n", KEY.to_uppercase())).impersonate)
            );
        }
    }

    #[test]
    fn installs_spread_over_a_familys_versions_by_their_weights() {
        for fingerprint in FAMILIES {
            let versions = Family::of(fingerprint).versions();
            let mut counts = vec![0u32; versions.len()];
            for install in 0..4_000u32 {
                let key = format!("{:032x}", u128::from(install).wrapping_mul(0x9e37_79b9_7f4a_7c15_f39c_c060_5ced_c835));
                let drawn = profile(fingerprint, &key).impersonate;
                let at = versions.iter().position(|&(version, _)| version == drawn).unwrap();
                counts[at] += 1;
            }
            for (at, &(version, weight)) in versions.iter().enumerate() {
                let share = f64::from(counts[at]) / 4_000.0 * 100.0;
                assert!(
                    (share - f64::from(weight)).abs() < 3.5,
                    "{fingerprint} {version:?}: {share:.1} % of installs for a weight of {weight}"
                );
            }
        }
    }

    #[test]
    fn without_a_key_every_run_draws_again() {
        for bad in ["", "zz", "0001020304050607", "000102030405060708090a0b0c0d0e0f00"] {
            assert!(versions_seen("chrome", bad, 1_000).len() >= 4, "key {bad:?} kept one version");
        }
        assert_eq!(versions_seen("opera", "", 2_000).len(), 6);
    }

    #[test]
    fn an_install_keeps_its_place_when_the_list_moves() {
        for install in 0..200u32 {
            let key = format!("{:032x}", u128::from(install).wrapping_mul(0x2545_f491_4f6c_dd1d_9e37_79b9_7f4a_7c15));
            let at_100 = f64::from(version_roll(&key, Family::Chrome, 100)) / 100.0;
            let at_120 = f64::from(version_roll(&key, Family::Chrome, 120)) / 120.0;
            assert!((at_100 - at_120).abs() <= 0.01, "install {install}: {at_100} of 100, {at_120} of 120");
        }
    }

    #[test]
    fn each_family_names_its_own_versions() {
        for fingerprint in FAMILIES {
            let family = Family::of(fingerprint);
            let total: u32 = family.versions().iter().map(|&(_, weight)| weight).sum();
            assert_eq!(total, 100, "{fingerprint}");
            for name in versions_seen(fingerprint, "", 500) {
                let prefix = match family {
                    Family::Chrome => "Chrome",
                    Family::Firefox => "Firefox",
                    Family::Safari => "Safari",
                    Family::Edge => "Edge",
                    Family::Opera => "Opera",
                };
                assert!(name.starts_with(prefix), "{fingerprint} named {name}");
            }
        }
    }

    #[test]
    fn default_fingerprint_is_chrome() {
        let name = format!("{:?}", profile("anything", "").impersonate);
        assert!(
            name.contains("Chrome"),
            "Default fingerprint should be Chrome, got {name}"
        );
    }
}
