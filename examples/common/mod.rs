//! Shared by the examples: switch the phone to accessory mode and open it.
#![allow(dead_code)]

use std::time::{Duration, Instant};

use aoa_link::{Identity, accessory};
use nusb::{DeviceInfo, MaybeFuture};

pub const APP_ID: &str = "aoa-link-test";

pub fn identity() -> Identity {
    Identity {
        manufacturer: "Capitata".into(),
        model: "AoaLinkTest".into(),
        description: "aoa-link test".into(),
        version: "1".into(),
        uri: "https://github.com/Capitata-dev".into(),
        serial: "0".into(),
    }
}

pub fn find(pred: impl Fn(&DeviceInfo) -> bool, timeout: Duration) -> Option<DeviceInfo> {
    let t = Instant::now();
    loop {
        // A failed listing is usually temporary (a device is mid-switch); keep
        // trying until the timeout instead of giving up at once.
        if let Ok(mut devices) = nusb::list_devices().wait()
            && let Some(d) = devices.find(&pred)
        {
            return Some(d);
        }
        if t.elapsed() > timeout {
            return None;
        }
        std::thread::sleep(Duration::from_millis(250));
    }
}

pub fn kick(phone: &DeviceInfo) {
    let device = phone.open().wait().expect("open");
    let interface = device.claim_interface(0).wait().expect("claim");
    let version = accessory::start(&interface, &identity()).expect("start");
    println!("切り替えを要求しました（AOA v{version}）");
}

#[cfg(windows)]
pub mod platform {
    use super::*;

    pub enum Held {
        Local(#[allow(dead_code)] winusb_swap::Swap),
        Remote(#[allow(dead_code)] winusb_swap::client::RemoteSwap),
    }

    /// Gives the device WinUSB for as long as the returned value is kept, and returns it
    /// as nusb sees it.
    fn hold(id: &str, service_app: Option<&str>) -> (Held, DeviceInfo) {
        println!("WinUSB を付けます: {id}");
        let held = match service_app {
            Some(app) => {
                Held::Remote(winusb_swap::client::swap_via_service(app, id).expect("swap"))
            }
            None => {
                let s = winusb_swap::swap(id, "aoa-link-test").expect("swap");
                s.wait_device_path(Duration::from_secs(15))
                    .expect("device path");
                Held::Local(s)
            }
        };
        let info = find(
            |d| {
                d.instance_id().to_string_lossy().eq_ignore_ascii_case(id)
                    && d.driver().is_some_and(|x| x.eq_ignore_ascii_case("winusb"))
            },
            Duration::from_secs(10),
        )
        .expect("WinUSB になった機器が見えません");
        (held, info)
    }

    fn wait_accessory(serial: Option<&str>, timeout: Duration) -> Option<String> {
        let t = Instant::now();
        loop {
            // nusb does not list devices without a driver, so ask Windows directly.
            let found = winusb_swap::android_accessories().into_iter().find(|id| {
                serial.is_none_or(|s| {
                    id.rsplit('\\')
                        .next()
                        .is_some_and(|x| x.eq_ignore_ascii_case(s))
                })
            });
            if found.is_some() || t.elapsed() > timeout {
                return found;
            }
            std::thread::sleep(Duration::from_millis(250));
        }
    }

    pub fn open_accessory(service_app: Option<&str>) -> (Held, DeviceInfo) {
        let id = match wait_accessory(None, Duration::ZERO) {
            Some(id) => {
                println!("すでにアクセサリーモード: {id}");
                id
            }
            None => {
                let phone = find(|d| d.vendor_id() == accessory::GOOGLE_VID, Duration::ZERO)
                    .expect("Google の USB 機器が見つかりません");
                let serial = phone.serial_number().map(str::to_owned);
                let id = phone.instance_id().to_string_lossy().into_owned();
                {
                    let (_held, phone) = hold(&id, service_app);
                    kick(&phone);
                }
                wait_accessory(serial.as_deref(), Duration::from_secs(15))
                    .expect("アクセサリーモードの機器が現れません")
            }
        };
        hold(&id, service_app)
    }
}

#[cfg(not(windows))]
pub mod platform {
    use super::*;

    pub fn open_accessory(_service_app: Option<&str>) -> ((), DeviceInfo) {
        if let Some(acc) = find(accessory::is_accessory, Duration::ZERO) {
            return ((), acc);
        }
        let phone = find(|d| d.vendor_id() == accessory::GOOGLE_VID, Duration::ZERO)
            .expect("Google の USB 機器が見つかりません");
        let serial = phone.serial_number().map(str::to_owned);
        kick(&phone);
        // Match the phone that was just switched by serial number. A phone
        // without a serial can only be told apart when it is the only
        // accessory present; two serial-less accessories are ambiguous.
        let acc = find(
            |d| {
                accessory::is_accessory(d)
                    && match &serial {
                        Some(s) => d.serial_number() == Some(s.as_str()),
                        None => true,
                    }
            },
            Duration::from_secs(15),
        )
        .expect("アクセサリーモードの機器が現れません");
        ((), acc)
    }
}
