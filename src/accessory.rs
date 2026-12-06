//! Asking a phone to switch to accessory mode, and finding it afterwards.

use std::time::Duration;

use nusb::transfer::{ControlIn, ControlOut, ControlType, Recipient};
use nusb::{DeviceInfo, Interface, MaybeFuture};

use crate::Error;

/// Google's vendor id, used by every phone in accessory mode.
pub const GOOGLE_VID: u16 = 0x18D1;

/// Product ids a phone uses in accessory mode (with or without adb and audio).
pub const ACCESSORY_PIDS: std::ops::RangeInclusive<u16> = 0x2D00..=0x2D05;

const GET_PROTOCOL: u8 = 51;
const SEND_STRING: u8 = 52;
const START: u8 = 53;

const TIMEOUT: Duration = Duration::from_secs(1);

/// The strings sent before switching. Android starts only the phone app whose
/// `accessory_filter.xml` names the same manufacturer and model, so each app that
/// uses aoa-link should pick its own pair.
///
/// Each string is sent as UTF-8 with a trailing NUL and must fit in 256 bytes
/// including that NUL, so a string may be at most 255 bytes and must not contain
/// a NUL. Manufacturer and model must not be empty. [`start`] checks this and
/// returns [`Error::InvalidIdentity`] instead of letting Android silently
/// truncate or mismatch the strings.
#[derive(Clone, Debug)]
pub struct Identity {
    pub manufacturer: String,
    pub model: String,
    pub description: String,
    pub version: String,
    /// Shown by Android when no app matches, e.g. a page to download the phone app.
    pub uri: String,
    pub serial: String,
}

impl Identity {
    fn strings(&self) -> [&str; 6] {
        [
            &self.manufacturer,
            &self.model,
            &self.description,
            &self.version,
            &self.uri,
            &self.serial,
        ]
    }

    fn validate(&self) -> Result<(), Error> {
        let named = [
            ("manufacturer", &self.manufacturer),
            ("model", &self.model),
            ("description", &self.description),
            ("version", &self.version),
            ("uri", &self.uri),
            ("serial", &self.serial),
        ];
        for (name, s) in named {
            if s.len() > 255 {
                return Err(Error::InvalidIdentity(name));
            }
            if s.contains('\0') {
                return Err(Error::InvalidIdentity(name));
            }
        }
        if self.manufacturer.is_empty() {
            return Err(Error::InvalidIdentity("manufacturer"));
        }
        if self.model.is_empty() {
            return Err(Error::InvalidIdentity("model"));
        }
        Ok(())
    }
}

/// True if this device is a phone already in accessory mode.
pub fn is_accessory(info: &DeviceInfo) -> bool {
    info.vendor_id() == GOOGLE_VID && ACCESSORY_PIDS.contains(&info.product_id())
}

/// Lists phones that are in accessory mode now.
pub fn list_accessories() -> Result<Vec<DeviceInfo>, Error> {
    Ok(nusb::list_devices().wait()?.filter(is_accessory).collect())
}

/// Asks the device for its accessory protocol version. 0 means it does not support AOA.
pub fn protocol_version(interface: &Interface) -> Result<u16, Error> {
    let data = interface
        .control_in(
            ControlIn {
                control_type: ControlType::Vendor,
                recipient: Recipient::Device,
                request: GET_PROTOCOL,
                value: 0,
                index: 0,
                length: 2,
            },
            TIMEOUT,
        )
        .wait()?;
    if data.len() < 2 {
        return Ok(0);
    }
    Ok(u16::from_le_bytes([data[0], data[1]]))
}

/// Sends the identity strings and the start request. The device then drops off the bus
/// and comes back with an accessory product id and the same serial number.
///
/// On Windows the interface must belong to a device that uses WinUSB; see winusb-swap.
pub fn start(interface: &Interface, identity: &Identity) -> Result<u16, Error> {
    identity.validate()?;
    let version = protocol_version(interface)?;
    if version == 0 {
        return Err(Error::NotSupported);
    }
    for (index, s) in identity.strings().into_iter().enumerate() {
        let mut data = Vec::with_capacity(s.len() + 1);
        data.extend_from_slice(s.as_bytes());
        data.push(0);
        interface
            .control_out(
                ControlOut {
                    control_type: ControlType::Vendor,
                    recipient: Recipient::Device,
                    request: SEND_STRING,
                    value: 0,
                    index: index as u16,
                    data: &data,
                },
                TIMEOUT,
            )
            .wait()?;
    }
    interface
        .control_out(
            ControlOut {
                control_type: ControlType::Vendor,
                recipient: Recipient::Device,
                request: START,
                value: 0,
                index: 0,
                data: &[],
            },
            TIMEOUT,
        )
        .wait()?;
    Ok(version)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn identity() -> Identity {
        Identity {
            manufacturer: "Example".into(),
            model: "MyApp".into(),
            description: "My app".into(),
            version: "1".into(),
            uri: "https://example.com/get-the-app".into(),
            serial: "0".into(),
        }
    }

    #[test]
    fn valid_identity_passes() {
        assert!(identity().validate().is_ok());
        let mut id = identity();
        id.uri = "x".repeat(255);
        assert!(id.validate().is_ok());
    }

    #[test]
    fn invalid_identity_is_rejected() {
        let mut id = identity();
        id.uri = "x".repeat(256);
        assert!(matches!(id.validate(), Err(Error::InvalidIdentity("uri"))));

        let mut id = identity();
        id.model = "My\0App".into();
        assert!(matches!(
            id.validate(),
            Err(Error::InvalidIdentity("model"))
        ));

        let mut id = identity();
        id.manufacturer = String::new();
        assert!(matches!(
            id.validate(),
            Err(Error::InvalidIdentity("manufacturer"))
        ));

        let mut id = identity();
        id.model = String::new();
        assert!(matches!(
            id.validate(),
            Err(Error::InvalidIdentity("model"))
        ));
    }
}
