<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/aoa-link-logotype-dark.svg">
    <img src="docs/assets/aoa-link-logotype.svg" alt="aoa-link" width="360">
  </picture>
</p>

<p align="center">
  A USB link between a PC app and an Android app.<br>
  No “File transfer” mode, no USB debugging, nothing to set up on the phone:<br>
  plug in the cable and the two apps talk.
</p>

<p align="center">
  <a href="README.ja.md">日本語</a> ·
  <a href="#pc-side-rust">PC side</a> ·
  <a href="#phone-side-kotlin">Phone side</a> ·
  <a href="#build-and-test">Build</a> ·
  <a href="https://capitata.dev">capitata.dev</a>
</p>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/how-it-works-dark.svg">
    <img src="docs/assets/how-it-works.svg" alt="The PC app sends the AOA switch request; the phone comes back as an accessory and Android opens the matching app; the two apps exchange HELLO and HELLO_ACK, then DATA and END frames on numbered streams in both directions, and BYE." width="820">
  </picture><br>
  <sub>From the switch request to BYE.</sub>
</p>

aoa-link uses **AOA (Android Open Accessory)**, which Android phones have
built in, to connect a PC app and a phone app over USB. The PC side is a
Rust crate built on [nusb](https://github.com/kevinmehall/nusb); the phone
side is a small Kotlin library for `UsbAccessory`. On Windows, the first
request goes through [winusb-swap](https://github.com/Capitata-dev/winusb-swap),
which puts WinUSB on the phone for a moment. Several apps can use aoa-link
on the same PC and phone without mixing up their connections.

## Status

| Check | Result |
| --- | --- |
| Tested on | Windows 11 with a Pixel 7a, December 2026. |
| Handshake and echo | `examples/ping.rs` |
| Transfers | Both directions, 19 sizes from 1 byte to 10 MiB (around packet, transfer and frame boundaries) and 64 MiB, all matched by SHA-256 (`examples/transfer.rs`). |
| Speed (64 MiB) | PC → phone 69 MiB/s, phone → PC 152 MiB/s. |
| Not done yet | Publishing to crates.io or Maven. Trying macOS and Linux (they should work through nusb). |

## How it works

1. **Switch.** The PC asks the phone to switch with six AOA identity
   strings (manufacturer, model, …). The phone drops off the bus and comes
   back as an accessory (`VID 18D1`, `PID 2D00`–`2D05`) with the same serial
   number. This works while the phone is locked and in “Charging only” mode.
2. **The app starts.** Android starts the phone app whose
   `accessory_filter.xml` names the same manufacturer and model. The first
   time, Android asks the user which app to open.
3. **Handshake.** The two sides introduce themselves with an app id and a
   protocol version. If they do not match, the link closes at once. The app
   id prevents accidental mix-ups between apps; it is not authentication
   against a hostile app that copies the id.
4. **Data.** Frames flow on numbered streams in both directions. aoa-link
   does not define what the data means; your app does.
5. **BYE.** Either side ends the link.

The wire format is in [the protocol](docs/protocol.md).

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

| Part | Behavior |
| --- | --- |
| `Sender`, `Receiver` | Can be used on different threads. |
| `send` | Splits large data into 64 KiB frames. |
| `recv` | Returns `Ok(None)` when nothing came in time; the link stays usable. |
| BYE | Delivered once as `Event::Bye`. After BYE, a protocol error or a failed write, the link is closed: `recv` and `send` return `Error::Closed`, and data that arrives after BYE is not delivered. |
| `accessory::start` | Checks the identity strings first: each must be at most 255 bytes and contain no NUL, and the manufacturer and model must not be empty. |
| Unplugging | Reads and writes report a disconnection. A frame cut off by the pull is reported as a disconnection too, not as garbled data, when the phone no longer answers. |

### Windows

Windows gives Android phones the MTP driver, and a device without a driver
cannot be opened at all. aoa-link itself does not change drivers; use
[winusb-swap](https://github.com/Capitata-dev/winusb-swap):

1. Put WinUSB on the phone's MTP device
   (`USB\VID_18D1&PID_4EE1\<serial>`), send the switch request, then
   release it.
2. The accessory device appears **without a driver**, so nusb cannot list
   it yet. Find it with `winusb_swap::android_accessories()`.
3. Put WinUSB on the accessory device and keep it for as long as the link
   is open. Restoring the driver resets USB, and the phone may leave
   accessory mode.

`examples/common/mod.rs` shows the whole sequence. To let an app do this
without administrator rights each time, install winusb-swap's service once
at install time.

## Phone side (Kotlin)

The library is in [`android/lib`](android/lib) (package
`dev.capitata.aoalink`, min SDK 21).

**`AndroidManifest.xml`**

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

Use a dedicated activity for this intent, not your main `singleTask`
activity. While the phone is locked, delivery to an existing task waits
until the user unlocks it, so the handshake would stall. A separate
transparent activity receives the intent at once; hand the accessory to your
service (or start the link) and finish. The test app's `AttachActivity`
shows the pattern.

**`res/xml/accessory_filter.xml`** (must match the PC's `Identity`)

```xml
<resources>
    <usb-accessory manufacturer="Example" model="MyApp" />
</resources>
```

**Code**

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

| Part | Behavior |
| --- | --- |
| `accept(timeoutMillis)` | Waits at most that long for HELLO; on timeout it closes the link and throws `SocketTimeoutException`. |
| `receive(timeoutMillis)` | Throws `SocketTimeoutException` when nothing arrives in time; the link stays open. Plain `receive()` waits without a deadline. |
| Handshake state | `receive()`, `send()` and `end()` before `accept()`, and a second `accept()`, throw `IllegalStateException`, so data from a peer that has not completed the handshake is never delivered. |
| BYE | Delivered once as `Event.Bye`. After BYE or a protocol error the link is closed, and further calls throw `IOException`. |
| `close()` | Ends a blocked `accept()` or `receive()` at once, so it is safe to call from another thread (as `DetachWatcher` does). |

### Learned on a real phone

- **Open the accessory from the intent.** Android grants access with
  `USB_ACCESSORY_ATTACHED`, so no permission dialog is needed. If you ask
  for permission yourself (`UsbManager.requestPermission`), the
  `PendingIntent` must be `FLAG_MUTABLE` and explicit (`setPackage`), or the
  result never arrives.
- **Read 16 KiB at a time.** The accessory driver reads at most 16 KiB per
  request, so reads always use a 16 KiB buffer.
- **Keep the link in a foreground service** of type `connectedDevice`. In
  the test app (`LinkService`), transfers kept going after the app was
  swiped away from recents and with the screen off.
- **Close the accessory when it is unplugged.** `DetachWatcher` does this.
  A read may not return when the cable is pulled, and while the app keeps
  the accessory open, Android ignores the next start request from a PC: the
  phone answers the control requests but never switches (seen on a
  Pixel 7a, Android 17). This happens in “Charging only” and “File
  transfer” alike; AOA itself works in either mode.
- **Leave USB alone after BYE.** The phone stays in accessory mode only
  while the host does not configure the device again. If it does so more
  than 10 s after the switch (on Windows, attaching or removing WinUSB does
  this), Android ends accessory mode and goes back to charging
  (`UsbDeviceManager` in AOSP). A host that reconnects to an accessory that
  was already there should check that it is still there before the
  handshake.
- **An app screen comes to the front.** `USB_ACCESSORY_ATTACHED` is
  delivered only to activities. Even a transparent activity makes the app
  in front lose focus (YouTube switched to picture-in-picture).

## Sharing a phone with other apps

If your app uses aoa-link, choose:

- your own **manufacturer and model** strings, so Android starts your phone
  app and not another one;
- your own **app id** for the handshake (1–64 characters from
  `A-Z a-z 0-9 . _ -`, for example a reverse domain name).

Do not take a phone that another app is using: on Windows a device can be
opened by one process at a time, and winusb-swap's per-device lock refuses a
second swap. Respect the user's choice too: if the user picks “File
transfer” on the phone, stop using AOA until the phone is unplugged.

## Examples and test app

| Example | What it does |
| --- | --- |
| `examples/ping.rs` | Switches, does the handshake, sends `ping` and prints the answer. |
| `examples/transfer.rs` | Checks data of many sizes both ways and measures speed; `--seconds <n>` keeps 64 MiB round trips going for that long. |
| `android/testapp` | The phone side for both (`Capitata` / `AoaLinkTest`, app id `aoa-link-test`). |

On Windows the examples expect winusb-swap checked out next to this
repository (`../winusb-swap`) and run as administrator. With
`--service <app>` they use winusb-swap's service instead. The service only
accepts programs registered with `--allow` at install time, and installation
refuses programs that standard users can replace: copy the example
executable somewhere only administrators can write (for example under
`Program Files`), register that copy, and run it from there. Running
straight from `target\release\examples\` is refused.

```powershell
cargo run --release --example transfer
```

Build the test app with the Gradle wrapper (JDK 17 and the Android SDK are
needed), then install the APK by copying it to the phone and tapping it.
USB debugging is not needed.

```powershell
cd android
.\gradlew.bat :testapp:assembleDebug
```

## Build and test

```powershell
cargo test
cargo clippy --all-targets
cd android
.\gradlew.bat :lib:testDebugUnitTest
```

The unit tests on both sides check the same byte layouts, so the Rust and
Kotlin sides stay compatible. The same checks run on every pull request.

| Path | Contents |
| --- | --- |
| `src` | The Rust crate: the AOA switch (`accessory`), frames, the handshake (`hello`) and the link. |
| `examples` | `ping` and `transfer`, and the Windows sequence they share (`common`). |
| `android/lib` | The Kotlin library: `AccessoryLink`, `DetachWatcher`, frames and the handshake. |
| `android/testapp` | The phone app for the examples. |
| `docs` | [The protocol](docs/protocol.md) and [the design notes](docs/design.md) (Japanese). |

## License

aoa-link is available under the [Apache License 2.0](LICENSE).
It is made by [Capitata](https://capitata.dev).

<p align="center">
  <a href="https://capitata.dev">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="docs/assets/capitata-dark.png">
      <img src="docs/assets/capitata-light.png" alt="Capitata" width="160">
    </picture>
  </a>
</p>
