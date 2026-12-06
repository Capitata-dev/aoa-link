//! Sends data of several sizes to the phone app and back, and checks it arrives intact.
//!
//! Windows:   transfer [--service <app>] [--file <path>]
//!
//! Streams used with the test app (android/testapp):
//! - 2: upload. The PC sends bytes and END; the app answers on stream 2 with
//!   "<length> <sha256 hex>" and END.
//! - 3: download. The PC sends the length in decimal and END; the app sends that many
//!   bytes of [`pattern`] and END.

mod common;

use std::time::{Duration, Instant};

use aoa_link::{Event, Link, Receiver, Sender};
use common::{APP_ID, platform};
use nusb::MaybeFuture;
use sha2::{Digest, Sha256};

/// Byte `i` of the test data. The test app computes the same.
fn pattern(i: u64) -> u8 {
    ((i as u32).wrapping_mul(2_654_435_761) >> 24) as u8
}

fn pattern_bytes(start: u64, len: usize) -> Vec<u8> {
    (0..len as u64).map(|k| pattern(start + k)).collect()
}

fn hex(d: &[u8]) -> String {
    d.iter().map(|b| format!("{b:02x}")).collect()
}

const WAIT: Duration = Duration::from_secs(30);

/// Collects data on `stream` until END. Calls `each` for every piece.
fn receive_stream(rx: &mut Receiver, stream: u32, mut each: impl FnMut(&[u8])) {
    loop {
        match rx
            .recv(WAIT)
            .expect("recv")
            .expect("timed out waiting for the phone")
        {
            Event::Data { stream: s, payload } if s == stream => each(&payload),
            Event::End { stream: s } if s == stream => return,
            Event::Bye { reason } => panic!("the phone closed the link: {reason}"),
            e => panic!("unexpected {e:?}"),
        }
    }
}

fn mib_per_s(bytes: u64, t: Duration) -> f64 {
    bytes as f64 / (1024.0 * 1024.0) / t.as_secs_f64()
}

/// Sends `data` on stream 2 and checks the phone's length and hash.
fn upload(tx: &mut Sender, rx: &mut Receiver, data: &[u8]) -> Duration {
    let t = Instant::now();
    tx.send(2, data).expect("send");
    tx.end(2).expect("end");
    let mut answer = Vec::new();
    receive_stream(rx, 2, |p| answer.extend_from_slice(p));
    let elapsed = t.elapsed();
    let expected = format!("{} {}", data.len(), hex(&Sha256::digest(data)));
    let answer = String::from_utf8_lossy(&answer);
    assert_eq!(answer, expected, "upload of {} bytes", data.len());
    elapsed
}

/// Asks for `len` bytes on stream 3 and checks them.
fn download(tx: &mut Sender, rx: &mut Receiver, len: u64) -> Duration {
    let t = Instant::now();
    tx.send(3, len.to_string().as_bytes()).expect("send");
    tx.end(3).expect("end");
    let mut got = 0u64;
    let mut bad = None;
    receive_stream(rx, 3, |p| {
        if bad.is_none() && p != pattern_bytes(got, p.len()).as_slice() {
            bad = Some(got);
        }
        got += p.len() as u64;
    });
    let elapsed = t.elapsed();
    assert_eq!(bad, None, "download of {len} bytes differs");
    assert_eq!(got, len, "download length");
    elapsed
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let arg = |name: &str| {
        args.iter()
            .position(|a| a == name)
            .and_then(|i| args.get(i + 1))
            .cloned()
    };
    let service_app = arg("--service");

    let (_held, acc) = platform::open_accessory(service_app.as_deref());
    let device = acc.open().wait().expect("open accessory");
    let link = Link::open(&device, APP_ID, Duration::from_secs(60)).expect("handshake");
    println!("ハンドシェイク完了");
    let (mut tx, mut rx) = link.split();

    // Sizes around packet (64/512), transfer (16 KiB) and frame (64 KiB) boundaries.
    let sizes: &[usize] = &[
        1,
        8,
        9,
        55,
        63,
        64,
        65,
        511,
        512,
        513,
        16_375,
        16_383,
        16_384,
        16_385,
        65_535,
        65_536,
        65_537,
        1 << 20,
        10 << 20,
    ];
    for &n in sizes {
        let data = pattern_bytes(7, n);
        upload(&mut tx, &mut rx, &data);
        download(&mut tx, &mut rx, n as u64);
    }
    println!("大きさの違う {} 通りを、両方向で確かめました", sizes.len());

    let big = 64u64 << 20;
    let up = upload(&mut tx, &mut rx, &pattern_bytes(0, big as usize));
    let down = download(&mut tx, &mut rx, big);
    println!(
        "64 MiB: PC→スマホ {:.1} MiB/s、スマホ→PC {:.1} MiB/s",
        mib_per_s(big, up),
        mib_per_s(big, down)
    );

    // Keep the link busy for a while, e.g. to switch apps or turn the screen off meanwhile.
    if let Some(secs) = arg("--seconds").and_then(|s| s.parse::<u64>().ok()) {
        let start = std::time::Instant::now();
        let mut round = 0;
        while start.elapsed() < Duration::from_secs(secs) {
            round += 1;
            let up = upload(&mut tx, &mut rx, &pattern_bytes(round, big as usize));
            let down = download(&mut tx, &mut rx, big);
            println!(
                "{:>4.0} 秒 {round} 回目: PC→スマホ {:.1} MiB/s、スマホ→PC {:.1} MiB/s",
                start.elapsed().as_secs_f64(),
                mib_per_s(big, up),
                mib_per_s(big, down)
            );
        }
    }

    if let Some(path) = arg("--file") {
        let data = std::fs::read(&path).expect("read file");
        let t = upload(&mut tx, &mut rx, &data);
        println!(
            "{path}（{} バイト）を送り、中身が一致しました（{:.1} MiB/s）",
            data.len(),
            mib_per_s(data.len() as u64, t)
        );
    }

    let _ = tx.bye("done");
    println!("すべて一致しました");
}
