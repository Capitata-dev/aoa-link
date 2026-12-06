//! Switches a connected Android phone to accessory mode, introduces itself to the phone app
//! and sends "ping" on stream 1, then prints whatever comes back for a few seconds.
//!
//! Windows:   ping [--service <app>]
//!   Without --service it must run as administrator and swaps drivers itself.
//!   With --service it asks the winusb-swap service installed for <app>.
//! Elsewhere: ping

use std::time::{Duration, Instant};

use aoa_link::{accessory, Event, Identity, Link};
use nusb::{DeviceInfo, MaybeFuture};

const APP_ID: &str = "aoa-link-test";

fn identity() -> Identity {
    Identity {
        manufacturer: "Capitata".into(),
        model: "AoaLinkTest".into(),
        description: "aoa-link test".into(),
        version: "1".into(),
        uri: "https://github.com/Capitata-dev".into(),
        serial: "0".into(),
    }
}

fn find(pred: impl Fn(&DeviceInfo) -> bool, timeout: Duration) -> Option<DeviceInfo> {
    let t = Instant::now();
    loop {
        if let Some(d) = nusb::list_devices().wait().ok()?.find(&pred) {
            return Some(d);
        }
        if t.elapsed() > timeout {
            return None;
        }
        std::thread::sleep(Duration::from_millis(250));
    }
}

fn kick(phone: &DeviceInfo) {
    let device = phone.open().wait().expect("open");
    let interface = device.claim_interface(0).wait().expect("claim");
    let version = accessory::start(&interface, &identity()).expect("start");
    println!("切り替えを要求しました（AOA v{version}）");
}

#[cfg(windows)]
mod platform {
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
            Some(app) => Held::Remote(winusb_swap::client::swap_via_service(app, id).expect("swap")),
            None => {
                let s = winusb_swap::swap(id, "aoa-link-test").expect("swap");
                s.wait_device_path(Duration::from_secs(15)).expect("device path");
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
                    id.rsplit('\\').next().is_some_and(|x| x.eq_ignore_ascii_case(s))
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
mod platform {
    use super::*;

    pub fn open_accessory(_service_app: Option<&str>) -> ((), DeviceInfo) {
        if let Some(acc) = find(accessory::is_accessory, Duration::ZERO) {
            return ((), acc);
        }
        let phone = find(|d| d.vendor_id() == accessory::GOOGLE_VID, Duration::ZERO)
            .expect("Google の USB 機器が見つかりません");
        let serial = phone.serial_number().map(str::to_owned);
        kick(&phone);
        let acc = find(
            |d| accessory::is_accessory(d) && d.serial_number().map(str::to_owned) == serial,
            Duration::from_secs(15),
        )
        .expect("アクセサリーモードの機器が現れません");
        ((), acc)
    }
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let service_app = args.iter().position(|a| a == "--service").and_then(|i| args.get(i + 1)).cloned();

    let (_held, acc) = platform::open_accessory(service_app.as_deref());
    println!("アクセサリー: {:04x}:{:04x}", acc.vendor_id(), acc.product_id());

    let device = acc.open().wait().expect("open accessory");
    let t = Instant::now();
    let link = Link::open(&device, APP_ID, Duration::from_secs(60)).expect("handshake");
    println!("あいさつ完了（{} ms）", t.elapsed().as_millis());
    let (mut tx, mut rx) = link.split();
    tx.send(1, b"ping").expect("send");
    tx.end(1).expect("end");
    let t = Instant::now();
    while t.elapsed() < Duration::from_secs(5) {
        match rx.recv(Duration::from_millis(500)) {
            Ok(Some(Event::Data { stream, payload })) => {
                println!("受信 stream {stream}: {:?}", String::from_utf8_lossy(&payload))
            }
            Ok(Some(e)) => println!("受信 {e:?}"),
            Ok(None) => {}
            Err(e) => {
                println!("受信エラー: {e}");
                break;
            }
        }
    }
    let _ = tx.bye("done");
    println!("終わり");
}
