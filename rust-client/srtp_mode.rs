use anyhow::{Result, bail};

/// How a session gets its SRTP keys. «Авто» is gone (D10, card p3-dtls-password-binding; the operator, 2026-12-05):
/// its fallback to WRAP when a handshake failed is a flow no WebRTC client makes, and let a box that drops handshakes
/// test for csqtt. `auto` and an empty value still parse, as DTLS, for older apps and command lines.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum SrtpMode {
    Wrap,
    Dtls,
}

impl SrtpMode {
    pub fn parse(value: &str) -> Result<Self> {
        match value.trim().to_ascii_lowercase().as_str() {
            "wrap" | "wrap-srtp" | "wrap_srtp" | "legacy" => Ok(Self::Wrap),
            "dtls" | "dtls-srtp" | "dtls_srtp" | "auto" | "" => Ok(Self::Dtls),
            value => bail!("unsupported SRTP mode {value:?}"),
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::Wrap => "WRAP-SRTP",
            Self::Dtls => "DTLS-SRTP",
        }
    }

    pub fn uses_dtls(self) -> bool {
        !matches!(self, Self::Wrap)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_every_accepted_spelling() {
        assert_eq!(SrtpMode::parse("wrap-srtp").unwrap(), SrtpMode::Wrap);
        assert_eq!(SrtpMode::parse("WRAP_SRTP").unwrap(), SrtpMode::Wrap);
        assert_eq!(SrtpMode::parse("dtls-srtp").unwrap(), SrtpMode::Dtls);
        assert!(SrtpMode::parse("nonsense").is_err());
    }

    #[test]
    fn auto_is_dtls_now() {
        assert_eq!(SrtpMode::parse("auto").unwrap(), SrtpMode::Dtls);
        assert_eq!(SrtpMode::parse("").unwrap(), SrtpMode::Dtls);
    }

    #[test]
    fn only_wrap_mode_skips_dtls() {
        assert!(!SrtpMode::Wrap.uses_dtls());
        assert!(SrtpMode::Dtls.uses_dtls());
    }
}
