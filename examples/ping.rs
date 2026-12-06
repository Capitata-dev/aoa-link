//! Switches a connected Android phone to accessory mode, introduces itself to the phone app
//! and sends "ping" on stream 1, then prints whatever comes back for a few seconds.
//!
//! Windows:   ping [--service <app>]
//!   Without --service it must run as administrator and swaps drivers itself.
//!   With --service it asks the winusb-swap service installed for <app>.
//! Elsewhere: ping

mod common;

use std::time::{Duration, Instant};

use aoa_link::{Event, Link};
use common::{APP_ID, platform};
use nusb::MaybeFuture;

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let service_app = args
        .iter()
        .position(|a| a == "--service")
        .and_then(|i| args.get(i + 1))
        .cloned();

    let (_held, acc) = platform::open_accessory(service_app.as_deref());
    println!(
        "アクセサリー: {:04x}:{:04x}",
        acc.vendor_id(),
        acc.product_id()
    );

    let device = acc.open().wait().expect("open accessory");
    let t = Instant::now();
    let link = Link::open(&device, APP_ID, Duration::from_secs(60)).expect("handshake");
    println!("ハンドシェイク完了（{} ms）", t.elapsed().as_millis());
    let (mut tx, mut rx) = link.split();
    tx.send(1, b"ping").expect("send");
    tx.end(1).expect("end");
    let t = Instant::now();
    while t.elapsed() < Duration::from_secs(5) {
        match rx.recv(Duration::from_millis(500)) {
            Ok(Some(Event::Data { stream, payload })) => {
                println!(
                    "受信 stream {stream}: {:?}",
                    String::from_utf8_lossy(&payload)
                )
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
