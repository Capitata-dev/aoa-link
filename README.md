<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/aoa-link-logotype-dark.svg">
    <img src="docs/assets/aoa-link-logotype.svg" alt="aoa-link" width="360">
  </picture>
</p>

<p align="center">
  A USB link between a PC app and an Android app.<br>
  The phone needs no File transfer mode, no USB debugging and no setup:<br>
  plug in the cable and the two apps talk.
</p>

<p align="center">
  <a href="README_JP.md">日本語</a> ·
  <a href="#pc-side-rust">PC side</a> ·
  <a href="#phone-side-kotlin">Phone side</a> ·
  <a href="#build-and-test">Build</a> ·
  <a href="https://capitata.dev">capitata.dev</a>
</p>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/how-it-works-dark.svg">
    <img src="docs/assets/how-it-works.svg" alt="The PC app sends the Android Open Accessory switch request; the phone comes back as an accessory and Android opens the matching app; the two apps exchange HELLO and HELLO_ACK, then DATA and END frames on numbered streams in both directions, and BYE." width="820">
  </picture><br>
  <sub>From the switch request to BYE.</sub>
</p>

aoa-link lets your PC app and your Android app exchange data over a USB
cable, using Android Open Accessory, the accessory protocol built into
Android. It has two parts:

- **PC side:** a Rust crate built on [nusb](https://github.com/kevinmehall/nusb).
- **Phone side:** a Kotlin library for `UsbAccessory`, for Android 5.0
  (API level 21) and later.

The phone can stay locked and in **Charging only** mode. On Windows, the
first request to the phone goes through
[winusb-swap](https://github.com/Capitata-dev/winusb-swap), which puts the
WinUSB driver on the phone for a moment. Several apps can use aoa-link with
the same PC and phone without mixing up their connections.

## How it works

1. **Switch.** Your PC app sends the phone six identity strings
   (manufacturer, model, description, version, URI and serial) and asks it
   to switch to accessory mode. The phone drops off the bus and comes back
   as an accessory device (`VID 18D1`, `PID 2D00`–`2D05`) with the same
   serial number. This works while the phone is locked and in Charging only
   mode.
2. **The app starts.** Android starts the phone app whose
   `accessory_filter.xml` names the same manufacturer and model. The first
   time, Android asks the user which app to open.
3. **Handshake.** The two apps exchange an app ID and a protocol version.
   If either does not match, the link closes at once. The app ID prevents
   mix-ups between apps; it does not authenticate the other side against a
   hostile app that copies the ID.
4. **Data.** Frames flow on numbered streams in both directions. aoa-link
   does not define what the data means; your apps do.
5. **BYE.** Either app ends the link.

The frame layout and the handshake are specified in
[the protocol](docs/protocol.md).

## PC side (Rust)

```toml
[dependencies]
aoa-link = { git = "https://github.com/Capitata-dev/aoa-link" }
nusb = "0.2"
```

The flow in outline. `examples/` has complete code that runs.

```rust
use std::time::Duration;
use aoa_link::{accessory, Event, Identity, Link};
use nusb::MaybeFuture;

// Choose your own manufacturer and model. The phone app's accessory_filter.xml must match them.
let identity = Identity {
    manufacturer: "Example".into(),
    model: "MyApp".into(),
    description: "My app".into(),
    version: "1".into(),
    uri: "https://example.com/get-the-app".into(), // Android shows this when no app matches
    serial: "0".into(),
};

// 1. Ask the phone to switch. On Windows, give the phone WinUSB first (see Windows below).
let phone = nusb::list_devices().wait()?.find(|d| d.vendor_id() == 0x18D1).unwrap();
let interface = phone.open().wait()?.claim_interface(0).wait()?;
accessory::start(&interface, &identity)?;

// 2. Wait until the phone comes back as an accessory, then open it.
let acc = /* poll accessory::list_accessories() for the same serial number */;
let device = acc.open().wait()?;

// 3. Do the handshake. The timeout includes the time the user may take to choose the app.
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

| API | Behavior |
| --- | --- |
| `Sender`, `Receiver` | Can be used on different threads. |
| `send` | Splits large data into 64 KiB frames. |
| `recv` | Returns `Ok(None)` when nothing arrives in time. The link stays usable. |
| BYE | Delivered once as `Event::Bye`. After BYE, a protocol error or a failed write, the link is closed: `recv` and `send` return `Error::Closed`, and data that arrives after BYE is not delivered. |
| `accessory::start` | Checks the identity strings before it sends anything. Each string must be at most 255 bytes and contain no NUL, and the manufacturer and model must not be empty. |
| Unplugging | Reads and writes return a disconnection error. When the phone no longer answers, a frame cut off by the unplugging is also reported as a disconnection, not as corrupted data. |

### Windows

Windows binds the MTP driver to Android phones, so your app cannot send them
the switch request. After the switch, the accessory device has no driver at
all, so your app cannot open it either. aoa-link does not change drivers
itself; use [winusb-swap](https://github.com/Capitata-dev/winusb-swap) for
these three steps:

1. Put WinUSB on the phone's MTP device
   (`USB\VID_18D1&PID_4EE1\<serial>`), send the switch request, then
   restore the MTP driver.
2. The accessory device appears without a driver, so nusb cannot list it
   yet. Find it with `winusb_swap::android_accessories()`.
3. Put WinUSB on the accessory device and keep it there while the link is
   open. Restoring the driver resets the USB connection, and the phone may
   leave accessory mode.

`examples/common/mod.rs` implements the whole sequence. So that your app
does not need administrator rights every time, have your installer install
the winusb-swap service once.

## Phone side (Kotlin)

The library is in [`android/lib`](android/lib), package
`dev.capitata.aoalink`, minimum SDK 21.

**`AndroidManifest.xml`**

```xml
<!-- Receives USB_ACCESSORY_ATTACHED. No window, its own task, not in recents. -->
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

Receive this intent in a dedicated transparent activity, not in your main
`singleTask` activity. While the phone is locked, Android holds back
delivery to an existing task until the user unlocks the phone, and the
handshake stalls. A separate activity receives the intent at once: hand the
accessory to your service, or start the link, and finish the activity.
`AttachActivity` in the test app follows this pattern.

**`res/xml/accessory_filter.xml`**, which must match the PC's `Identity`:

```xml
<resources>
    <usb-accessory manufacturer="Example" model="MyApp" />
</resources>
```

**Code**

```kotlin
// In AttachActivity's onCreate / onNewIntent (USB_ACCESSORY_ATTACHED):
val accessory = intent.getParcelableExtra<UsbAccessory>(UsbManager.EXTRA_ACCESSORY)!!
val fd = usbManager.openAccessory(accessory)   // the intent grants the permission

val link = AccessoryLink(fd, "com.example.myapp")
val watcher = DetachWatcher(context, accessory) { link.close() }   // closes the link when unplugged

thread {
    link.use { link ->
        link.accept()                          // waits for HELLO (60 s by default) and answers HELLO_ACK
        while (true) {
            when (val e = link.receive()) {    // blocks; throws IOException when unplugged
                is Event.Data -> link.send(e.stream, e.payload)
                is Event.End -> link.end(e.stream)
                is Event.Bye -> break
            }
        }
    }
    watcher.close()
}
```

| API | Behavior |
| --- | --- |
| `accept(timeoutMillis)` | Waits at most that long for HELLO. On timeout, it closes the link and throws `SocketTimeoutException`. |
| `receive(timeoutMillis)` | Throws `SocketTimeoutException` when nothing arrives in time. The link stays open. `receive()` with no argument waits without a deadline. |
| Handshake state | `receive()`, `send()` and `end()` before `accept()`, and a second `accept()`, throw `IllegalStateException`, so data from a peer that has not completed the handshake is never delivered. |
| BYE | Delivered once as `Event.Bye`. After BYE or a protocol error, the link is closed, and further calls throw `IOException`. |
| `close()` | Ends a blocked `accept()` or `receive()` at once, so you can call it from another thread, as `DetachWatcher` does. |

### Android behavior to design for

- **Open the accessory from the intent.** Android grants access to the
  accessory with `USB_ACCESSORY_ATTACHED`, so no permission dialog is
  needed. If your app requests the permission itself with
  `UsbManager.requestPermission`, make the `PendingIntent` `FLAG_MUTABLE`
  and explicit with `setPackage`; otherwise the result never arrives.
- **Read 16 KiB at a time.** The accessory driver handles at most 16 KiB
  per read, so the library always reads with a 16 KiB buffer.
- **Keep the link in a foreground service** of type `connectedDevice`.
  Then transfers continue with the screen off and after the user swipes the
  app away from recents. `LinkService` in the test app does this.
- **Close the accessory when it is unplugged.** A read may not return when
  the cable is pulled. While your app keeps the accessory open, Android
  ignores the next switch request from a PC: the phone answers the control
  requests but does not switch. This applies in Charging only and in File
  transfer mode alike. `DetachWatcher` closes the link for you.
- **Leave USB alone after BYE.** The phone stays in accessory mode only
  while the PC does not configure the device again. If the PC does so more
  than 10 seconds after the switch, Android ends accessory mode and goes
  back to charging; on Windows, putting WinUSB on or taking it off counts
  as configuring. Before a handshake with an accessory that was already
  connected, check that it is still there.
- **An activity always comes to the front.** Android delivers
  `USB_ACCESSORY_ATTACHED` only to activities, so connecting the phone
  always brings one of your app's activities to the front. Even a
  transparent activity takes the focus from the app the user was in; a
  video app, for example, may switch to picture-in-picture.

## Sharing a phone with other apps

If your app uses aoa-link, choose these for your app alone:

- **The manufacturer and model strings**, so that Android starts your phone
  app and not another app's.
- **The app ID** for the handshake: 1 to 64 characters from
  `A-Z a-z 0-9 . _ -`, such as a reverse domain name.

Do not take over a phone that another app is using. On Windows, only one
process can open a device at a time, and winusb-swap's lock for each device
refuses a second swap. Respect the user's choice too: if the user chooses
File transfer on the phone, do not use Android Open Accessory until the
phone is unplugged.

## Examples and test app

| Example | What it does |
| --- | --- |
| `examples/ping.rs` | Switches the phone, does the handshake, sends `ping` and prints the answer. |
| `examples/transfer.rs` | Sends data of many sizes in both directions, checks it with SHA-256 and measures the speed. With `--seconds <n>`, it keeps sending 64 MiB round trips for that many seconds. |
| `android/testapp` | The phone app for both examples: manufacturer `Capitata`, model `AoaLinkTest`, app ID `aoa-link-test`. |

On Windows, the examples need winusb-swap checked out next to this
repository, as `../winusb-swap`, and administrator rights. With
`--service <app>`, they use an installed winusb-swap service instead. The
service accepts only programs registered with `--allow` when it was
installed, and the installation refuses programs that standard users can
replace. To use the service, copy the example executable to a folder that
only administrators can write to, such as one under `Program Files`,
register the copy, and run it from there. The service refuses examples run
directly from `target\release\examples\`.

```powershell
cargo run --release --example transfer
```

Build the test app with the Gradle wrapper. You need JDK 17 and the Android
SDK. To install the APK, copy it to the phone and tap it; USB debugging is
not needed.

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

The Rust tests and the Kotlin tests check the same byte layouts, so the two
sides stay compatible. GitHub Actions runs the same checks on every pull
request.

| Path | Contents |
| --- | --- |
| `src` | The Rust crate: the accessory switch (`accessory`), frames, the handshake (`hello`) and the link. |
| `examples` | `ping` and `transfer`, and the Windows sequence they share (`common`). |
| `android/lib` | The Kotlin library: `AccessoryLink`, `DetachWatcher`, frames and the handshake. |
| `android/testapp` | The phone app for the examples. |
| `docs` | [The protocol](docs/protocol.md) and [the design notes](docs/design.md), in Japanese. |

## Security

Please report security problems privately, not in public issues:
[Report a vulnerability](https://github.com/Capitata-dev/aoa-link/security/advisories/new).

## License

aoa-link is available under the [Apache License 2.0](LICENSE).
It is made by [Capitata](https://capitata.dev).

Copyright 2026 Capitata

<p align="center">
  <a href="https://capitata.dev">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="docs/assets/capitata-dark.png">
      <img src="docs/assets/capitata-light.png" alt="Capitata" width="160">
    </picture>
  </a>
</p>
