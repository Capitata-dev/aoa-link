//! Talk to an Android app over USB using AOA (Android Open Accessory).
//!
//! 1. Find the phone and ask it to switch: [`accessory::start`].
//!    On Windows the phone's MTP device must first be given WinUSB (see winusb-swap).
//! 2. Wait for it to come back with an accessory product id: [`accessory::list_accessories`].
//! 3. Open it and introduce this app: [`Link::open`].
//! 4. Send and receive data on numbered streams.

pub mod accessory;
pub mod frame;
pub mod hello;
pub mod link;

pub use accessory::Identity;
pub use link::{Event, Link, Receiver, Sender};

#[derive(Debug)]
pub enum Error {
    /// The device does not speak AOA.
    NotSupported,
    /// The app id is not 1–64 characters from `A-Z a-z 0-9 . _ -`.
    InvalidAppId,
    /// An identity string is too long, contains a NUL, or a required one is
    /// empty. The payload names the offending field.
    InvalidIdentity(&'static str),
    /// The device is not in accessory mode (vendor 0x18D1, product 0x2D00–0x2D05).
    NotAccessory,
    /// The accessory interface has no bulk endpoints.
    NoEndpoints,
    Timeout,
    /// The phone app refused the link, with its reason.
    Rejected(String),
    /// The phone app sent something that does not follow the protocol.
    Protocol(String),
    /// The link was closed.
    Closed,
    Frame(frame::FrameError),
    Usb(nusb::Error),
    Transfer(nusb::transfer::TransferError),
    Io(std::io::Error),
}

impl std::fmt::Display for Error {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Error::NotSupported => write!(f, "the device does not support Android Open Accessory"),
            Error::InvalidAppId => write!(f, "invalid app id"),
            Error::InvalidIdentity(field) => write!(f, "invalid identity string: {field}"),
            Error::NotAccessory => write!(f, "the device is not in accessory mode"),
            Error::NoEndpoints => write!(f, "the accessory interface has no bulk endpoints"),
            Error::Timeout => write!(f, "timed out"),
            Error::Rejected(r) => write!(f, "the phone app refused the link: {r}"),
            Error::Protocol(r) => write!(f, "protocol error: {r}"),
            Error::Closed => write!(f, "the link was closed"),
            Error::Frame(e) => e.fmt(f),
            Error::Usb(e) => e.fmt(f),
            Error::Transfer(e) => e.fmt(f),
            Error::Io(e) => e.fmt(f),
        }
    }
}

impl std::error::Error for Error {}

impl From<frame::FrameError> for Error {
    fn from(e: frame::FrameError) -> Self {
        Error::Frame(e)
    }
}

impl From<nusb::Error> for Error {
    fn from(e: nusb::Error) -> Self {
        Error::Usb(e)
    }
}

impl From<nusb::transfer::TransferError> for Error {
    fn from(e: nusb::transfer::TransferError) -> Self {
        Error::Transfer(e)
    }
}

impl From<std::io::Error> for Error {
    fn from(e: std::io::Error) -> Self {
        Error::Io(e)
    }
}
