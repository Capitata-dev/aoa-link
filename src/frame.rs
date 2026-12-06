//! Frames carried over the accessory's bulk endpoints.
//!
//! Every frame is `kind (1) | stream (4, big-endian) | length (4, big-endian) | payload`.
//! The same layout is used in both directions and by the Android library.

/// Bytes in a frame header.
pub const HEADER_LEN: usize = 9;

/// Largest payload a frame may carry.
pub const MAX_PAYLOAD: usize = 1 << 20;

/// A write whose length is a multiple of this is padded with a NOOP frame.
///
/// USB bulk transfers end on a short packet. If a write is an exact multiple of the
/// packet size (64, 512 or 1024 bytes) and the sender does not add a zero-length packet,
/// the reader on the other side may wait for more. Padding avoids that on both sides,
/// whether or not the USB stack sends zero-length packets.
pub const PAD_UNIT: usize = 64;

/// Largest amount of unconsumed bytes a [`Decoder`] holds before giving up.
///
/// A frame is at most `HEADER_LEN + MAX_PAYLOAD` bytes, so anything beyond twice
/// that without a consumable frame means the peer is not speaking this protocol.
const MAX_BUFFERED: usize = 2 * (HEADER_LEN + MAX_PAYLOAD);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(u8)]
pub enum Kind {
    /// Padding. Ignored by the reader.
    Noop = 0,
    /// The PC introduces itself. Payload: see [`crate::hello`].
    Hello = 1,
    /// The phone accepts. Payload: see [`crate::hello`].
    HelloAck = 2,
    /// Data on a stream.
    Data = 3,
    /// The sender will send no more on this stream.
    End = 4,
    /// The sender is closing the link. Payload: a reason in UTF-8, may be empty.
    Bye = 5,
}

impl Kind {
    fn from_u8(v: u8) -> Option<Kind> {
        Some(match v {
            0 => Kind::Noop,
            1 => Kind::Hello,
            2 => Kind::HelloAck,
            3 => Kind::Data,
            4 => Kind::End,
            5 => Kind::Bye,
            _ => return None,
        })
    }

    /// Kinds that must travel on stream 0.
    fn needs_stream_zero(self) -> bool {
        matches!(self, Kind::Noop | Kind::Hello | Kind::HelloAck | Kind::Bye)
    }

    /// Kinds that must have an empty payload.
    fn needs_empty_payload(self) -> bool {
        matches!(self, Kind::Noop | Kind::End)
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Frame {
    pub kind: Kind,
    pub stream: u32,
    pub payload: Vec<u8>,
}

#[derive(Debug, PartialEq, Eq)]
pub enum FrameError {
    UnknownKind(u8),
    TooLong(usize),
    /// A NOOP, HELLO, HELLO_ACK or BYE frame arrived on a stream other than 0.
    BadStream {
        kind: Kind,
        stream: u32,
    },
    /// A NOOP or END frame carried a payload.
    PayloadNotAllowed(Kind),
    /// The decoder saw a protocol error earlier and is closed.
    Closed,
}

impl std::fmt::Display for FrameError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            FrameError::UnknownKind(k) => write!(f, "unknown frame kind {k}"),
            FrameError::TooLong(n) => write!(f, "frame payload of {n} bytes is too long"),
            FrameError::BadStream { kind, stream } => {
                write!(f, "{kind:?} frame on stream {stream}, expected stream 0")
            }
            FrameError::PayloadNotAllowed(kind) => {
                write!(f, "{kind:?} frame must not carry a payload")
            }
            FrameError::Closed => write!(f, "the decoder is closed after a protocol error"),
        }
    }
}

impl std::error::Error for FrameError {}

/// Appends one frame to `out`.
pub fn push(out: &mut Vec<u8>, kind: Kind, stream: u32, payload: &[u8]) -> Result<(), FrameError> {
    if payload.len() > MAX_PAYLOAD {
        return Err(FrameError::TooLong(payload.len()));
    }
    if kind.needs_stream_zero() && stream != 0 {
        return Err(FrameError::BadStream { kind, stream });
    }
    if kind.needs_empty_payload() && !payload.is_empty() {
        return Err(FrameError::PayloadNotAllowed(kind));
    }
    out.push(kind as u8);
    out.extend_from_slice(&stream.to_be_bytes());
    out.extend_from_slice(&(payload.len() as u32).to_be_bytes());
    out.extend_from_slice(payload);
    Ok(())
}

/// Pads a finished write so its length is not a multiple of [`PAD_UNIT`].
/// An empty write is left alone.
pub fn pad(out: &mut Vec<u8>) {
    if !out.is_empty() && out.len().is_multiple_of(PAD_UNIT) {
        // HEADER_LEN is not a multiple of PAD_UNIT, so one NOOP is always enough.
        push(out, Kind::Noop, 0, &[]).expect("empty payload");
    }
}

/// Collects bytes as they arrive and hands out whole frames.
///
/// After a protocol error the decoder is closed: the byte stream can no longer be
/// trusted to line up with frame boundaries, so [`Decoder::next_frame`] keeps
/// returning [`FrameError::Closed`] instead of repeating the same error or
/// guessing where the next frame starts.
#[derive(Default)]
pub struct Decoder {
    buf: Vec<u8>,
    start: usize,
    failed: bool,
}

impl Decoder {
    pub fn new() -> Decoder {
        Decoder::default()
    }

    /// Adds received bytes. Fails once the decoder is closed, or when the peer
    /// sends more than [`MAX_BUFFERED`] bytes without completing a frame.
    pub fn feed(&mut self, data: &[u8]) -> Result<(), FrameError> {
        if self.failed {
            return Err(FrameError::Closed);
        }
        self.buf.extend_from_slice(data);
        if self.buf.len() - self.start > MAX_BUFFERED {
            self.failed = true;
            return Err(FrameError::TooLong(self.buf.len() - self.start));
        }
        Ok(())
    }

    /// Returns the next whole frame, skipping NOOP frames, or `None` if more bytes are needed.
    pub fn next_frame(&mut self) -> Result<Option<Frame>, FrameError> {
        if self.failed {
            return Err(FrameError::Closed);
        }
        match self.next_frame_inner() {
            Ok(frame) => Ok(frame),
            Err(e) => {
                self.failed = true;
                Err(e)
            }
        }
    }

    fn next_frame_inner(&mut self) -> Result<Option<Frame>, FrameError> {
        loop {
            let avail = &self.buf[self.start..];
            if avail.len() < HEADER_LEN {
                return Ok(None);
            }
            let kind = Kind::from_u8(avail[0]).ok_or(FrameError::UnknownKind(avail[0]))?;
            let stream = u32::from_be_bytes(avail[1..5].try_into().unwrap());
            let len = u32::from_be_bytes(avail[5..9].try_into().unwrap()) as usize;
            if len > MAX_PAYLOAD {
                return Err(FrameError::TooLong(len));
            }
            if kind.needs_stream_zero() && stream != 0 {
                return Err(FrameError::BadStream { kind, stream });
            }
            if kind.needs_empty_payload() && len != 0 {
                return Err(FrameError::PayloadNotAllowed(kind));
            }
            if avail.len() < HEADER_LEN + len {
                return Ok(None);
            }
            let payload = avail[HEADER_LEN..HEADER_LEN + len].to_vec();
            self.start += HEADER_LEN + len;
            if self.start == self.buf.len() {
                self.buf.clear();
                self.start = 0;
            } else if self.start >= 64 * 1024 {
                self.buf.drain(..self.start);
                self.start = 0;
            }
            if kind == Kind::Noop {
                continue;
            }
            return Ok(Some(Frame {
                kind,
                stream,
                payload,
            }));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip_in_pieces() {
        let mut out = Vec::new();
        push(&mut out, Kind::Data, 7, b"hello").unwrap();
        push(&mut out, Kind::Noop, 0, &[]).unwrap();
        push(&mut out, Kind::End, 7, &[]).unwrap();
        let mut d = Decoder::new();
        let mut frames = Vec::new();
        for b in &out {
            d.feed(std::slice::from_ref(b)).unwrap();
            while let Some(f) = d.next_frame().unwrap() {
                frames.push(f);
            }
        }
        assert_eq!(
            frames,
            vec![
                Frame {
                    kind: Kind::Data,
                    stream: 7,
                    payload: b"hello".to_vec()
                },
                Frame {
                    kind: Kind::End,
                    stream: 7,
                    payload: vec![]
                },
            ]
        );
    }

    #[test]
    fn header_is_big_endian() {
        let mut out = Vec::new();
        push(&mut out, Kind::Data, 0x0102_0304, &[0xAA]).unwrap();
        assert_eq!(out, [3, 1, 2, 3, 4, 0, 0, 0, 1, 0xAA]);
    }

    #[test]
    fn pads_multiples_only() {
        for payload in 0..300 {
            let mut out = Vec::new();
            push(&mut out, Kind::Data, 1, &vec![0; payload]).unwrap();
            let before = out.len();
            pad(&mut out);
            assert_ne!(out.len() % PAD_UNIT, 0);
            assert_eq!(out.len() != before, before % PAD_UNIT == 0);
        }
        let mut empty = Vec::new();
        pad(&mut empty);
        assert!(empty.is_empty());
    }

    #[test]
    fn rejects_bad_input() {
        let mut d = Decoder::new();
        d.feed(&[9, 0, 0, 0, 0, 0, 0, 0, 0]).unwrap();
        assert_eq!(d.next_frame(), Err(FrameError::UnknownKind(9)));
        // After an error the decoder stays closed instead of repeating it.
        assert_eq!(d.next_frame(), Err(FrameError::Closed));
        assert_eq!(d.feed(&[0]), Err(FrameError::Closed));

        let mut d = Decoder::new();
        d.feed(&[3, 0, 0, 0, 0, 0xFF, 0xFF, 0xFF, 0xFF]).unwrap();
        assert!(matches!(d.next_frame(), Err(FrameError::TooLong(_))));
        assert!(push(&mut Vec::new(), Kind::Data, 0, &vec![0; MAX_PAYLOAD + 1]).is_err());
    }

    #[test]
    fn rejects_stream_and_payload_violations() {
        // NOOP on stream 7.
        let mut d = Decoder::new();
        d.feed(&[0, 0, 0, 0, 7, 0, 0, 0, 0]).unwrap();
        assert_eq!(
            d.next_frame(),
            Err(FrameError::BadStream {
                kind: Kind::Noop,
                stream: 7
            })
        );
        // END with a payload.
        let mut d = Decoder::new();
        d.feed(&[4, 0, 0, 0, 1, 0, 0, 0, 1, 0xAA]).unwrap();
        assert_eq!(
            d.next_frame(),
            Err(FrameError::PayloadNotAllowed(Kind::End))
        );
        // BYE on stream 3.
        let mut d = Decoder::new();
        d.feed(&[5, 0, 0, 0, 3, 0, 0, 0, 0]).unwrap();
        assert_eq!(
            d.next_frame(),
            Err(FrameError::BadStream {
                kind: Kind::Bye,
                stream: 3
            })
        );
        // The sender side refuses to build such frames too.
        assert!(push(&mut Vec::new(), Kind::Bye, 3, &[]).is_err());
        assert!(push(&mut Vec::new(), Kind::End, 1, b"x").is_err());
    }

    #[test]
    fn feed_is_bounded() {
        let mut d = Decoder::new();
        // A header announcing a full-size frame that never completes.
        d.feed(&[3, 0, 0, 0, 1, 0, 0x10, 0, 0]).unwrap();
        let chunk = vec![0u8; 64 * 1024];
        let mut result = Ok(());
        for _ in 0..64 {
            result = d.feed(&chunk);
            if result.is_err() {
                break;
            }
        }
        assert!(matches!(result, Err(FrameError::TooLong(_))));
    }
}
