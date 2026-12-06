<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/aoa-link-logotype-dark.svg">
    <img src="docs/assets/aoa-link-logotype.svg" alt="aoa-link" width="360">
  </picture>
</p>

# aoa-link

Let a PC app and an Android app talk over a USB cable with **AOA (Android Open Accessory)**, without the user switching the phone to "File transfer".

[日本語](README.ja.md)

- **PC side**: a Rust crate built on [nusb](https://github.com/kevinmehall/nusb).
- **Phone side**: a small Kotlin library for `android.hardware.usb.UsbAccessory`.
- **Windows**: the first request goes through [winusb-swap](https://github.com/Capitata-dev/winusb-swap), which puts WinUSB on the phone for a moment.
- Several apps can use aoa-link on the same PC and phone without mixing up their connections.

## How it works

```
 PC app                                    Android app
   │  1. vendor requests 51/52/53             │
   │ ───────────────────────────────────────► │  phone re-connects as
   │                                          │  18D1:2D00 (accessory)
   │  2. Android starts the app whose         │
   │     accessory_filter.xml matches ──────► │  USB_ACCESSORY_ATTACHED
   │  3. HELLO (app id, version) ───────────► │
   │ ◄─────────────────────────── HELLO_ACK   │
   │  4. DATA / END frames on numbered streams, both ways
   │  5. BYE                                  │
```

1. The PC asks the phone to switch with the six AOA identity strings (manufacturer, model, …). The phone drops off the bus and comes back as an accessory (`VID 18D1`, `PID 2D00`–`2D05`) with the same serial number. This works while the phone is locked and in "Charging only" mode.
2. Android starts the phone app whose `accessory_filter.xml` names the same manufacturer and model. The first time, Android asks the user which app to open.
3. The two sides introduce themselves with an app id and a protocol version. If they do not match, the link closes at once. The app id prevents accidental mix-ups between apps; it is not authentication against a hostile app that copies the id.
4. Data flows in frames on numbered streams in both directions. aoa-link does not define what the data means; your app does.

The wire format is in [docs/protocol.md](docs/protocol.md).

## Status

Tested on Windows 11 with a Pixel 7a, December 2026:

- Handshake and echo (`examples/ping.rs`).
- Transfers in both directions with 19 sizes from 1 byte to 10 MiB (around packet, transfer and frame boundaries) and 64 MiB; all matched by SHA-256 (`examples/transfer.rs`).
- Speed with 64 MiB: PC → phone 69 MiB/s, phone → PC 152 MiB/s.

Not published to crates.io or Maven yet. macOS and Linux should work through nusb but have not been tried.

## PC side (Rust)

```toml
[dependencies]
aoa-link = { git = "https://github.com/Capitata-dev/aoa-link" }
nusb = "0.2"
```

A sketch of the flow (see `examples/` for complete, runnable code):

```rust
use std::time::Duration;
use aoa_link::{accessory, Event, Identity, Link};
use nusb::MaybeFuture;

// Pick your own manufacturer/model; the phone app's accessory_filter.xml must match.
let identity = Identity {
    manufacturer: "Example".into(),
    model: "MyApp".into(),
    description: "My app".into(),
    version: "1".into(),
    uri: "https://example.com/get-the-app".into(), // shown when no app matches
    serial: "0".into(),
};

// 1. Ask the phone to switch (on Windows, give it WinUSB first; see below).
let phone = nusb::list_devices().wait()?.find(|d| d.vendor_id() == 0x18D1).unwrap();
let interface = phone.open().wait()?.claim_interface(0).wait()?;
accessory::start(&interface, &identity)?;

// 2. Wait for it to come back as an accessory, then open it.
let acc = /* poll accessory::list_accessories() for the same serial number */;
let device = acc.open().wait()?;

// 3. Introduce this app. The timeout includes the time the user may take to tap "OK".
let link = Link::open(&device, "com.example.myapp", Duration::from_secs(60))?;
let (mut tx, mut rx) = link.split();

tx.send(1, b"hello")?;
tx.end(1)?;
while let Some(event) = rx.recv(Duration::from_secs(5))? {
    match event {
        Event::Data { stream, payload } => { /* ... */ }
        Event::End { stream } => { /* no more data on this stream */ }
        Event::Bye { reason } => break,
    }
}
tx.bye("done")?;
```

- `Sender` and `Receiver` can be used on different threads.
- `send` splits large data into 64 KiB frames.
- `recv` returns `Ok(None)` when nothing came in time; the link stays usable.
- BYE is delivered once as `Event::Bye`. After BYE, a protocol error or a failed write, the link is closed: `recv` and `send` return `Error::Closed`, and data that arrives after BYE is not delivered.
- `accessory::start` checks the identity strings first: each must be at most 255 bytes, contain no NUL, and the manufacturer and model must not be empty.
- If the cable is pulled, reads and writes report a disconnection. A frame cut off by the pull is reported as a disconnection too, not as garbled data, when the phone no longer answers.

### Windows

Windows gives Android phones the MTP driver, and a device without a driver cannot be opened at all. aoa-link itself does not change drivers; use [winusb-swap](https://github.com/Capitata-dev/winusb-swap):

1. Put WinUSB on the phone's MTP device (`USB\VID_18D1&PID_4EE1\<serial>`), send the switch request, then release it.
2. The accessory device appears **without a driver**, so nusb cannot list it yet. Find it with `winusb_swap::android_accessories()`.
3. Put WinUSB on the accessory device and keep it for as long as the link is open. Restoring the driver resets USB, and the phone may leave accessory mode.

`examples/common/mod.rs` shows the whole sequence. To let an app do this without administrator rights each time, install winusb-swap's service once at install time.

## Phone side (Kotlin)

The library is in [`android/lib`](android/lib) (package `dev.capitata.aoalink`, min SDK 26).

`AndroidManifest.xml`:

```xml
<!-- Receives USB_ACCESSORY_ATTACHED. No window, own task, not in recents. -->
<activity
    android:name=".AttachActivity"
    android:exported="true"
    android:theme="@style/Transparent"
    android:taskAffinity=""
    android:excludeFromRecents="true"
    android:noHistory="true"
    android:launchMode="singleInstance">
    <intent-filter>
        <action android:name="android.hardware.usb.action.USB_ACCESSORY_ATTACHED" />
    </intent-filter>
    <meta-data
        android:name="android.hardware.usb.action.USB_ACCESSORY_ATTACHED"
        android:resource="@xml/accessory_filter" />
</activity>
```

Use a dedicated activity for this intent, not your main `singleTask` activity. While the phone is locked, delivery to an existing task waits until the user unlocks it, so the handshake would stall. A separate transparent activity receives the intent at once; hand the accessory to your service (or start the link) and finish. The test app's `AttachActivity` shows the pattern.

`res/xml/accessory_filter.xml` (must match the PC's `Identity`):

```xml
<resources>
    <usb-accessory manufacturer="Example" model="MyApp" />
</resources>
```

Code:

```kotlin
// In AttachActivity's onCreate / onNewIntent (USB_ACCESSORY_ATTACHED):
val accessory = intent.getParcelableExtra<UsbAccessory>(UsbManager.EXTRA_ACCESSORY)!!
val fd = usbManager.openAccessory(accessory)   // permission comes with the intent

val link = AccessoryLink(fd, "com.example.myapp")
val watcher = DetachWatcher(context, accessory) { link.close() }   // close it when unplugged

thread {
    link.use { link ->
        link.accept()                          // waits for HELLO (60 s by default), answers HELLO_ACK
        while (true) {
            when (val e = link.receive()) {    // blocks; throws IOException on unplug
                is Event.Data -> link.send(e.stream, e.payload)
                is Event.End -> link.end(e.stream)
                is Event.Bye -> break
            }
        }
    }
    watcher.close()
}
```

- `accept(timeoutMillis)` waits at most that long for HELLO; on timeout it closes the link and throws `SocketTimeoutException`. `receive(timeoutMillis)` throws `SocketTimeoutException` when nothing arrives in time, and the link stays open. Plain `receive()` waits without a deadline.
- The handshake state is enforced. `receive()`, `send()` and `end()` before `accept()`, and a second `accept()`, throw `IllegalStateException`, so data from a peer that has not completed the handshake is never delivered.
- After BYE or a protocol error the link is closed: BYE is delivered once as `Event.Bye`, and further calls throw `IOException`.
- `close()` ends a blocked `accept()` or `receive()` at once, so it is safe to call from another thread (as `DetachWatcher` does).

Things learned on a real phone:

- Open the accessory from the `USB_ACCESSORY_ATTACHED` intent. Android grants access with it, so no permission dialog is needed.
- If you ask for permission yourself (`UsbManager.requestPermission`), the `PendingIntent` must be `FLAG_MUTABLE` and explicit (`setPackage`), or the result never arrives.
- Reads always use a 16 KiB buffer. The accessory driver reads at most 16 KiB per request.
- To keep the link while the app is not on screen, hold it in a foreground service of type `connectedDevice`. In the test app (`LinkService`) transfers kept going after the app was swiped away from recents and with the screen off.
- Close the accessory when it is unplugged; `DetachWatcher` does this. A read on it may not return when the cable is pulled, and while the app keeps it open Android ignores the next start request from a PC: the phone answers the control requests but never switches (seen on a Pixel 7a, Android 17). This happens in "charging only" mode and in "File transfer" alike; AOA itself works in either mode.
- After a BYE the phone stays in accessory mode only while the host leaves USB alone. If the host configures the device again more than 10 s after the switch (on Windows, attaching or removing WinUSB does this), Android ends accessory mode and goes back to charging (`UsbDeviceManager` in AOSP). A host that reconnects to an accessory that was already there should check that it is still there before the handshake.
- `USB_ACCESSORY_ATTACHED` is delivered only to activities, so an app screen always comes to the front when the phone connects. A transparent activity still makes the app in front lose focus (YouTube switched to picture-in-picture).

## Avoiding conflicts with other apps

If your app uses aoa-link, choose:

- your own **manufacturer and model** strings, so Android starts your phone app and not another one;
- your own **app id** for the handshake (1–64 characters from `A-Z a-z 0-9 . _ -`, for example a reverse domain name).

Do not take a phone that another app is using: on Windows a device can be opened by one process at a time, and winusb-swap's per-device lock refuses a second swap. Respect the user's choice too. If the user picks "File transfer" on the phone, stop using AOA until the phone is unplugged.

## Examples and test app

| | |
|---|---|
| `examples/ping.rs` | switch, handshake, send `ping`, print the answer |
| `examples/transfer.rs` | check data of many sizes both ways, measure speed; `--seconds <n>` keeps 64 MiB round trips going for that long |
| `android/testapp` | the phone side for both (`Capitata` / `AoaLinkTest`, app id `aoa-link-test`) |

On Windows the examples expect winusb-swap checked out next to this repository (`../winusb-swap`) and run as administrator. With `--service <app>` they use winusb-swap's service instead, but the service only accepts programs registered with `--allow` at install time, and installation refuses programs that standard users can replace. Copy the example executable somewhere only administrators can write (for example under `Program Files`), register that copy, and run it from there; running straight from `target\release\examples\` is refused.

```powershell
cargo run --release --example transfer
```

Build the test app with the Gradle wrapper (JDK 17 and the Android SDK are needed):

```powershell
cd android
.\gradlew.bat :testapp:assembleDebug
```

Install the APK by copying it to the phone and tapping it; USB debugging is not needed.

## Building and testing

```powershell
cargo test
cargo clippy --all-targets
cd android; .\gradlew.bat :lib:testDebugUnitTest
```

The unit tests on both sides check the same byte layouts, so the Rust and Kotlin sides stay compatible.

## Documents

- [docs/protocol.md](docs/protocol.md): frames, handshake, streams (the wire format).
- [docs/design.md](docs/design.md): design notes and findings on a real phone (Japanese).

## License

Apache-2.0. See [LICENSE](LICENSE).
