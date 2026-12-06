//! The first exchange on a new link: the PC sends HELLO, the phone answers HELLO_ACK.
//!
//! Payload of both: `magic "AOAL" (4) | protocol version (2, big-endian) | app id length (1) | app id`.
//! The phone answers only if the app id is its own and it speaks the protocol version;
//! otherwise it sends BYE and closes. This keeps two apps that use aoa-link from
//! talking to each other by mistake. It is not authentication: the app id is public,
//! so it stops accidental mix-ups, not a hostile app that copies the id.

pub const MAGIC: &[u8; 4] = b"AOAL";

/// Version of the framing and handshake described in this crate.
pub const PROTOCOL_VERSION: u16 = 1;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Hello {
    protocol: u16,
    app: String,
}

/// App ids are 1 to 64 characters from `A-Z a-z 0-9 . _ -`, e.g. `com.example.music`.
pub fn valid_app_id(app: &str) -> bool {
    (1..=64).contains(&app.len())
        && app
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
}

impl Hello {
    /// A HELLO for this crate's protocol version, or `None` if `app` is not a
    /// valid app id (see [`valid_app_id`]).
    pub fn new(app: &str) -> Option<Hello> {
        if !valid_app_id(app) {
            return None;
        }
        Some(Hello {
            protocol: PROTOCOL_VERSION,
            app: app.to_owned(),
        })
    }

    pub fn protocol(&self) -> u16 {
        self.protocol
    }

    pub fn app(&self) -> &str {
        &self.app
    }

    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(7 + self.app.len());
        out.extend_from_slice(MAGIC);
        out.extend_from_slice(&self.protocol.to_be_bytes());
        // app is at most 64 bytes: new() and decode() both enforce valid_app_id.
        out.push(self.app.len() as u8);
        out.extend_from_slice(self.app.as_bytes());
        out
    }

    pub fn decode(payload: &[u8]) -> Option<Hello> {
        if payload.len() < 7 || &payload[..4] != MAGIC {
            return None;
        }
        let protocol = u16::from_be_bytes([payload[4], payload[5]]);
        let len = payload[6] as usize;
        let app = std::str::from_utf8(payload.get(7..)?).ok()?;
        if app.len() != len || !valid_app_id(app) {
            return None;
        }
        Some(Hello {
            protocol,
            app: app.to_owned(),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip() {
        let h = Hello::new("com.capitata.mto").unwrap();
        assert_eq!(Hello::decode(&h.encode()), Some(h));
    }

    #[test]
    fn rejects_garbage() {
        assert_eq!(Hello::decode(b""), None);
        assert_eq!(Hello::decode(b"XXXX\0\x01\x01a"), None);
        assert_eq!(Hello::decode(b"AOAL\0\x01\x02a"), None);
        assert_eq!(Hello::decode(b"AOAL\0\x01\x01/"), None);
    }

    #[test]
    fn app_ids() {
        assert!(valid_app_id("com.capitata.mto"));
        assert!(!valid_app_id(""));
        assert!(!valid_app_id("a b"));
        assert!(!valid_app_id(&"a".repeat(65)));
        assert_eq!(Hello::new(&"a".repeat(300)), None);
        assert_eq!(Hello::new(""), None);
    }
}
