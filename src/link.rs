//! A link to the phone app over the accessory's bulk endpoints.

use std::io::{ErrorKind, Read, Write};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

use nusb::descriptors::TransferType;
use nusb::io::{EndpointRead, EndpointWrite};
use nusb::transfer::{Bulk, ControlIn, ControlType, Direction, In, Out, Recipient, TransferError};
use nusb::{Device, Interface, MaybeFuture};

use crate::Error;
use crate::accessory;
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
///
/// After [`Sender::bye`], or after the receiving half sees BYE or a protocol
/// error, the link is closed and every send fails with [`Error::Closed`].
pub struct Sender {
    writer: EndpointWrite<Bulk>,
    closed: Arc<AtomicBool>,
}

/// Receives frames from the phone app.
///
/// [`Event::Bye`] is delivered once; after that, and after any protocol error,
/// the link is closed and [`Receiver::recv`] fails with [`Error::Closed`]
/// instead of delivering further data.
pub struct Receiver {
    reader: EndpointRead<Bulk>,
    decoder: Decoder,
    buf: Vec<u8>,
    closed: Arc<AtomicBool>,
    interface: Interface,
}

/// An open, introduced link. Use [`Link::split`] to send and receive on different threads.
pub struct Link {
    pub sender: Sender,
    pub receiver: Receiver,
}

fn deadline_after(timeout: Duration) -> Instant {
    Instant::now()
        .checked_add(timeout)
        .unwrap_or_else(|| Instant::now() + Duration::from_secs(31_536_000))
}

impl Link {
    /// Opens the accessory interface of a phone in accessory mode and introduces this app.
    ///
    /// `app` must match the id the phone app expects; otherwise the phone app says BYE
    /// and this returns [`Error::Rejected`]. `timeout` covers the whole handshake,
    /// including the time the user may take to allow USB access.
    pub fn open(device: &Device, app: &str, timeout: Duration) -> Result<Link, Error> {
        let hello = Hello::new(app).ok_or(Error::InvalidAppId)?;
        let descriptor = device.device_descriptor();
        if descriptor.vendor_id() != accessory::GOOGLE_VID
            || !accessory::ACCESSORY_PIDS.contains(&descriptor.product_id())
        {
            return Err(Error::NotAccessory);
        }
        let interface = device.claim_interface(0).wait()?;
        let (mut ep_in, mut ep_out) = (None, None);
        for alt in interface.descriptors() {
            if alt.alternate_setting() != 0 {
                continue;
            }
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
            .clone()
            .endpoint::<Bulk, In>(ep_in)?
            .reader(TRANSFER_SIZE)
            .with_num_transfers(4);
        let closed = Arc::new(AtomicBool::new(false));
        let mut link = Link {
            sender: Sender {
                writer,
                closed: closed.clone(),
            },
            receiver: Receiver {
                reader,
                decoder: Decoder::new(),
                buf: vec![0; TRANSFER_SIZE],
                closed,
                interface,
            },
        };
        link.handshake(&hello, timeout)?;
        Ok(link)
    }

    fn handshake(&mut self, hello: &Hello, timeout: Duration) -> Result<(), Error> {
        let deadline = deadline_after(timeout);
        // The phone app may still be waiting for the user to allow USB access, so the
        // first write may wait as long as the whole handshake — but the handshake as a
        // whole still ends at the deadline.
        self.sender
            .writer
            .set_write_timeout(deadline.saturating_duration_since(Instant::now()));
        let sent = self
            .sender
            .write_frames(&[(Kind::Hello, 0, &hello.encode())]);
        self.sender.writer.set_write_timeout(WRITE_TIMEOUT);
        match sent {
            Err(Error::Io(e)) if e.kind() == ErrorKind::TimedOut => return Err(Error::Timeout),
            r => r?,
        }
        let Some(f) = self.receiver.next_frame_by(deadline)? else {
            return Err(Error::Timeout);
        };
        match f.kind {
            Kind::HelloAck => {
                let ack = Hello::decode(&f.payload)
                    .ok_or_else(|| Error::Protocol("bad HELLO_ACK".into()))?;
                if ack.app() != hello.app() || ack.protocol() != hello::PROTOCOL_VERSION {
                    let _ = self.sender.bye("app or version does not match");
                    return Err(Error::Rejected(format!(
                        "phone answered as {} v{}",
                        ack.app(),
                        ack.protocol()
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
        if self.closed.load(Ordering::SeqCst) {
            return Err(Error::Closed);
        }
        let mut out = Vec::new();
        for (kind, stream, payload) in frames {
            frame::push(&mut out, *kind, *stream, payload)?;
        }
        frame::pad(&mut out);
        let result = self
            .writer
            .write_all(&out)
            .and_then(|()| self.writer.flush_end());
        if result.is_err() {
            self.closed.store(true, Ordering::SeqCst);
        }
        result?;
        Ok(())
    }

    /// Sends data on a stream. Large data is split into several frames.
    /// Empty data is sent as one empty DATA frame.
    pub fn send(&mut self, stream: u32, data: &[u8]) -> Result<(), Error> {
        if data.is_empty() {
            return self.write_frames(&[(Kind::Data, stream, &[])]);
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

    /// Tells the phone app the link is closing. The link is closed afterwards,
    /// whether or not the BYE could be written.
    pub fn bye(&mut self, reason: &str) -> Result<(), Error> {
        let result = self.write_frames(&[(Kind::Bye, 0, reason.as_bytes())]);
        self.closed.store(true, Ordering::SeqCst);
        result
    }
}

impl Receiver {
    /// Closes the link after data that does not decode. When the cable is
    /// pulled, Windows aborts the pending reads and nusb reports them as
    /// cancelled, not as errors, so a cut-off piece of a frame can reach the
    /// decoder. If the phone no longer answers, report the disconnection
    /// instead of the garbled frame.
    fn fail_decode(&mut self, e: frame::FrameError) -> Error {
        self.closed.store(true, Ordering::SeqCst);
        let status = self
            .interface
            .control_in(
                ControlIn {
                    control_type: ControlType::Standard,
                    recipient: Recipient::Device,
                    request: 0x00, // GET_STATUS
                    value: 0,
                    index: 0,
                    length: 2,
                },
                Duration::from_millis(500),
            )
            .wait();
        match status {
            Ok(_) => e.into(),
            Err(_) => Error::Transfer(TransferError::Disconnected),
        }
    }

    fn next_frame_by(&mut self, deadline: Instant) -> Result<Option<Frame>, Error> {
        loop {
            if self.closed.load(Ordering::SeqCst) {
                return Err(Error::Closed);
            }
            match self.decoder.next_frame() {
                Ok(Some(f)) => return Ok(Some(f)),
                Ok(None) => {}
                Err(e) => return Err(self.fail_decode(e)),
            }
            let left = deadline.saturating_duration_since(Instant::now());
            if left.is_zero() {
                return Ok(None);
            }
            self.reader.set_read_timeout(left);
            match self.reader.read(&mut self.buf) {
                Ok(0) => {
                    self.closed.store(true, Ordering::SeqCst);
                    return Err(Error::Closed);
                }
                Ok(n) => {
                    if let Err(e) = self.decoder.feed(&self.buf[..n]) {
                        return Err(self.fail_decode(e));
                    }
                }
                Err(e) if e.kind() == ErrorKind::TimedOut => return Ok(None),
                Err(e) => {
                    self.closed.store(true, Ordering::SeqCst);
                    return Err(e.into());
                }
            }
        }
    }

    /// Waits up to `timeout` for the next event. `Ok(None)` means nothing came in time.
    pub fn recv(&mut self, timeout: Duration) -> Result<Option<Event>, Error> {
        let Some(f) = self.next_frame_by(deadline_after(timeout))? else {
            return Ok(None);
        };
        Ok(Some(match f.kind {
            Kind::Data => Event::Data {
                stream: f.stream,
                payload: f.payload,
            },
            Kind::End => Event::End { stream: f.stream },
            Kind::Bye => {
                self.closed.store(true, Ordering::SeqCst);
                Event::Bye {
                    reason: String::from_utf8_lossy(&f.payload).into_owned(),
                }
            }
            k => {
                self.closed.store(true, Ordering::SeqCst);
                return Err(Error::Protocol(format!("unexpected {k:?}")));
            }
        }))
    }
}
