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

#[cfg(windows)]
mod driver {
    use std::time::Duration;

    pub enum Held {
        Local(#[allow(dead_code)] winusb_swap::Swap),
        Remote(#[allow(dead_code)] winusb_swap::client::RemoteSwap),
    }

    /// Gives the device WinUSB for as long as the returned value is kept.
    pub fn hold(info: &nusb::DeviceInfo, service_app: Option<&str>) -> Held {
        let id = info.instance_id().to_string_lossy().into_owned();
        println!("WinUSB を付けます: {id}");
        match service_app {
            Some(app) => Held::Remote(winusb_swap::client::swap_via_service(app, &id).expect("swap")),
            None => {
                let s = winusb_swap::swap(&id, "aoa-link-test").expect("swap");
                s.wait_device_path(Duration::from_secs(15)).expect("device path");
                Held::Local(s)
            }
        }
    }

    pub fn is_winusb(info: &nusb::DeviceInfo) -> bool {
        info.driver().is_some_and(|d| d.eq_ignore_ascii_case("winusb"))
    }
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let service_app = args.iter().position(|a| a == "--service").and_then(|i| args.get(i + 1)).cloned();
    let _ = &service_app;

    // 1. Switch to accessory mode unless the phone already is.
    let serial = if let Some(acc) = find(accessory::is_accessory, Duration::ZERO) {
        println!("すでにアクセサリーモード: {:04x}", acc.product_id());
        acc.serial_number().map(str::to_owned)
    } else {
        let phone = find(|d| d.vendor_id() == accessory::GOOGLE_VID, Duration::ZERO)
            .expect("Google の USB 機器が見つかりません");
        let serial = phone.serial_number().map(str::to_owned);
        #[cfg(windows)]
        let _held = driver::hold(&phone, service_app.as_deref());
        #[cfg(windows)]
        let phone = find(
            |d| d.instance_id() == phone.instance_id() && driver::is_winusb(d),
            Duration::from_secs(10),
        )
        .expect("WinUSB になった機器が見えません");
        let device = phone.open().wait().expect("open");
        let interface = device.claim_interface(0).wait().expect("claim");
        let version = accessory::start(&interface, &identity()).expect("start");
        println!("切り替えを要求しました（AOA v{version}）");
        serial
    };

    // 2. Wait for the accessory with the same serial number.
    let acc = find(
        |d| accessory::is_accessory(d) && d.serial_number().map(str::to_owned) == serial,
        Duration::from_secs(15),
    )
    .expect("アクセサリーモードの機器が現れません");
    println!("アクセサリー: {:04x}:{:04x}", acc.vendor_id(), acc.product_id());

    #[cfg(windows)]
    let _held = driver::hold(&acc, service_app.as_deref());
    #[cfg(windows)]
    let acc = find(
        |d| d.instance_id() == acc.instance_id() && driver::is_winusb(d),
        Duration::from_secs(10),
    )
    .expect("WinUSB になったアクセサリーが見えません");

    // 3. Open, introduce, ping.
    let device = acc.open().wait().expect("open accessory");
    let t = Instant::now();
    let link = Link::open(&device, APP_ID, Duration::from_secs(10)).expect("handshake");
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
