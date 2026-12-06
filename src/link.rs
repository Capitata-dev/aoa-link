//! A link to the phone app over the accessory's bulk endpoints.

use std::io::{ErrorKind, Read, Write};
use std::time::{Duration, Instant};

use nusb::descriptors::TransferType;
use nusb::io::{EndpointRead, EndpointWrite};
use nusb::transfer::{Bulk, Direction, In, Out};
use nusb::{Device, MaybeFuture};

use crate::Error;
use crate::frame::{self, Decoder, Frame, Kind};
use crate::hello::{self, Hello};

/// Size of one USB transfer. Android reads at most 16 KiB per request, so the same size
/// is used on this side.
const TRANSFER_SIZE: usize = 16 * 1024;

/// How long one write may wait for the phone app to read.
const WRITE_TIMEOUT: Duration = Duration::from_secs(10);

/// Payload size used when splitting large data into frames.
const CHUNK: usize = 64 * 1024;

/// Something received from the phone app.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Event {
    Data { stream: u32, payload: Vec<u8> },
    End { stream: u32 },
    Bye { reason: String },
}

/// Sends frames to the phone app.
pub struct Sender {
    writer: EndpointWrite<Bulk>,
}

/// Receives frames from the phone app.
pub struct Receiver {
    reader: EndpointRead<Bulk>,
    decoder: Decoder,
    buf: Vec<u8>,
}

/// An open, introduced link. Use [`Link::split`] to send and receive on different threads.
pub struct Link {
    pub sender: Sender,
    pub receiver: Receiver,
}

impl Link {
    /// Opens the accessory interface of a phone in accessory mode and introduces this app.
    ///
    /// `app` must match the id the phone app expects; otherwise the phone app says BYE
    /// and this returns [`Error::Rejected`].
    pub fn open(device: &Device, app: &str, timeout: Duration) -> Result<Link, Error> {
        if !hello::valid_app_id(app) {
            return Err(Error::InvalidAppId);
        }
        let interface = device.claim_interface(0).wait()?;
        let (mut ep_in, mut ep_out) = (None, None);
        for alt in interface.descriptors() {
            for ep in alt.endpoints() {
                if ep.transfer_type() != TransferType::Bulk {
                    continue;
                }
                match ep.direction() {
                    Direction::In => ep_in = ep_in.or(Some(ep.address())),
                    Direction::Out => ep_out = ep_out.or(Some(ep.address())),
                }
            }
        }
        let (Some(ep_in), Some(ep_out)) = (ep_in, ep_out) else {
            return Err(Error::NoEndpoints);
        };
        let writer = interface
            .endpoint::<Bulk, Out>(ep_out)?
            .writer(TRANSFER_SIZE)
            .with_num_transfers(4)
            .with_write_timeout(WRITE_TIMEOUT);
        let reader = interface
            .endpoint::<Bulk, In>(ep_in)?
            .reader(TRANSFER_SIZE)
            .with_num_transfers(4);
        let mut link = Link {
            sender: Sender { writer },
            receiver: Receiver {
                reader,
                decoder: Decoder::new(),
                buf: vec![0; TRANSFER_SIZE],
            },
        };
        link.handshake(app, timeout)?;
        Ok(link)
    }

    fn handshake(&mut self, app: &str, timeout: Duration) -> Result<(), Error> {
        // The phone app may still be waiting for the user to allow USB access, so the
        // first write may wait as long as the whole handshake.
        self.sender.writer.set_write_timeout(timeout);
        let sent = self
            .sender
            .write_frames(&[(Kind::Hello, 0, &Hello::new(app).encode())]);
        self.sender.writer.set_write_timeout(WRITE_TIMEOUT);
        match sent {
            Err(Error::Io(e)) if e.kind() == ErrorKind::TimedOut => return Err(Error::Timeout),
            r => r?,
        }
        let Some(f) = self.receiver.next_frame(timeout)? else {
            return Err(Error::Timeout);
        };
        match f.kind {
            Kind::HelloAck => {
                let ack = Hello::decode(&f.payload)
                    .ok_or_else(|| Error::Protocol("bad HELLO_ACK".into()))?;
                if ack.app != app || ack.protocol != hello::PROTOCOL_VERSION {
                    let _ = self.sender.bye("app or version does not match");
                    return Err(Error::Rejected(format!(
                        "phone answered as {} v{}",
                        ack.app, ack.protocol
                    )));
                }
                Ok(())
            }
            Kind::Bye => Err(Error::Rejected(
                String::from_utf8_lossy(&f.payload).into_owned(),
            )),
            _ => Err(Error::Protocol(format!("{:?} before HELLO_ACK", f.kind))),
        }
    }

    pub fn split(self) -> (Sender, Receiver) {
        (self.sender, self.receiver)
    }
}

impl Sender {
    fn write_frames(&mut self, frames: &[(Kind, u32, &[u8])]) -> Result<(), Error> {
        let mut out = Vec::new();
        for (kind, stream, payload) in frames {
            frame::push(&mut out, *kind, *stream, payload)?;
        }
        frame::pad(&mut out);
        self.writer.write_all(&out)?;
        self.writer.flush_end()?;
        Ok(())
    }

    /// Sends data on a stream. Large data is split into several frames.
    pub fn send(&mut self, stream: u32, data: &[u8]) -> Result<(), Error> {
        if data.is_empty() {
            return Ok(());
        }
        for chunk in data.chunks(CHUNK) {
            self.write_frames(&[(Kind::Data, stream, chunk)])?;
        }
        Ok(())
    }

    /// Tells the phone app no more data will come on this stream.
    pub fn end(&mut self, stream: u32) -> Result<(), Error> {
        self.write_frames(&[(Kind::End, stream, &[])])
    }

    /// Tells the phone app the link is closing.
    pub fn bye(&mut self, reason: &str) -> Result<(), Error> {
        self.write_frames(&[(Kind::Bye, 0, reason.as_bytes())])
    }
}

impl Receiver {
    fn next_frame(&mut self, timeout: Duration) -> Result<Option<Frame>, Error> {
        let deadline = Instant::now() + timeout;
        loop {
            if let Some(f) = self.decoder.next_frame()? {
                return Ok(Some(f));
            }
            let left = deadline.saturating_duration_since(Instant::now());
            if left.is_zero() {
                return Ok(None);
            }
            self.reader.set_read_timeout(left);
            match self.reader.read(&mut self.buf) {
                Ok(0) => return Err(Error::Closed),
                Ok(n) => self.decoder.feed(&self.buf[..n]),
                Err(e) if e.kind() == ErrorKind::TimedOut => return Ok(None),
                Err(e) => return Err(e.into()),
            }
        }
    }

    /// Waits up to `timeout` for the next event. `Ok(None)` means nothing came in time.
    pub fn recv(&mut self, timeout: Duration) -> Result<Option<Event>, Error> {
        let Some(f) = self.next_frame(timeout)? else {
            return Ok(None);
        };
        Ok(Some(match f.kind {
            Kind::Data => Event::Data {
                stream: f.stream,
                payload: f.payload,
            },
            Kind::End => Event::End { stream: f.stream },
            Kind::Bye => Event::Bye {
                reason: String::from_utf8_lossy(&f.payload).into_owned(),
            },
            k => return Err(Error::Protocol(format!("unexpected {k:?}"))),
        }))
    }
}
