<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/aoa-link-logotype-dark.svg">
    <img src="docs/assets/aoa-link-logotype.svg" alt="aoa-link" width="360">
  </picture>
</p>

# aoa-link

PC のアプリと Android のアプリを、USB ケーブルと **AOA（Android Open Accessory）** でやりとりさせる部品です。スマホの USB 設定を「ファイル転送」に変えてもらう必要はありません。

[English](README.md)

- **PC 側**: Rust のクレート。USB には [nusb](https://github.com/kevinmehall/nusb) を使います。
- **スマホ側**: `android.hardware.usb.UsbAccessory` を使う小さな Kotlin ライブラリ。
- **Windows**: 最初の要求は [winusb-swap](https://github.com/Capitata-dev/winusb-swap) を通して送ります（スマホに一時的に WinUSB を付けます）。
- 同じ PC とスマホで複数のアプリが aoa-link を使っても、つながりを取り違えません。

## しくみ

```
 PC のアプリ                                Android のアプリ
   │  1. ベンダー要求 51/52/53                 │
   │ ───────────────────────────────────────► │  スマホが 18D1:2D00
   │                                          │ （アクセサリー）でつなぎ直す
   │  2. accessory_filter.xml が合う          │
   │     アプリを Android が起動 ───────────► │  USB_ACCESSORY_ATTACHED
   │  3. HELLO（アプリ ID、版）──────────────► │
   │ ◄──────────────────────────── HELLO_ACK  │
   │  4. 番号付きストリームで DATA / END を両方向に
   │  5. BYE                                  │
```

1. PC が、AOA の 6 つの文字列（製造元、モデルなど）を付けて切り替えを頼みます。スマホは一度切れ、同じシリアル番号のままアクセサリー（`VID 18D1`、`PID 2D00`〜`2D05`）としてつなぎ直します。ロック中でも「充電のみ」でも切り替わります。
2. Android は、`accessory_filter.xml` に同じ製造元とモデルが書かれたスマホ側アプリを起動します。初回は、どのアプリで開くかをユーザーに聞きます。
3. 両側がアプリ ID とプロトコルのバージョンでハンドシェイクします。合わなければすぐに切断します。アプリ ID はアプリ同士の取り違えを防ぐためのもので、ID をまねる悪意のあるアプリへの認証ではありません。
4. あとは番号付きのストリームの上で、フレームを両方向に送ります。ペイロードの意味は aoa-link では決めず、アプリが決めます。

通信プロトコルの仕様は [docs/protocol.md](docs/protocol.md)（英語）にあります。

## 状態

2026 年 12 月に、Windows 11 と Pixel 7a で次を確かめました。

- ハンドシェイクと応答（`examples/ping.rs`）。
- 1 バイトから 10 MiB までの 19 通りの大きさ（パケット・転送・フレームの境目の前後）と 64 MiB を両方向に送り、SHA-256 がすべて一致（`examples/transfer.rs`）。
- 64 MiB の転送速度は、PC→スマホが 69 MiB/s、スマホ→PC が 152 MiB/s でした。

crates.io や Maven にはまだ出していません。macOS と Linux は nusb で動くはずですが、試していません。

## PC 側（Rust）

```toml
[dependencies]
aoa-link = { git = "https://github.com/Capitata-dev/aoa-link" }
nusb = "0.2"
```

処理の概略です（そのまま動くコードは `examples/` にあります）。

```rust
use std::time::Duration;
use aoa_link::{accessory, Event, Identity, Link};
use nusb::MaybeFuture;

// 製造元とモデルはアプリごとに決める。スマホ側の accessory_filter.xml と合わせる。
let identity = Identity {
    manufacturer: "Example".into(),
    model: "MyApp".into(),
    description: "My app".into(),
    version: "1".into(),
    uri: "https://example.com/get-the-app".into(), // 合うアプリがないときに表示される
    serial: "0".into(),
};

// 1. 切り替えを頼む（Windows では先に WinUSB を付ける。下を参照）。
let phone = nusb::list_devices().wait()?.find(|d| d.vendor_id() == 0x18D1).unwrap();
let interface = phone.open().wait()?.claim_interface(0).wait()?;
accessory::start(&interface, &identity)?;

// 2. アクセサリーとして戻ってくるのを待ち、開く。
let acc = /* 同じシリアル番号のものを accessory::list_accessories() で待つ */;
let device = acc.open().wait()?;

// 3. ハンドシェイク。待ち時間には、ユーザーが「OK」を押すまでの時間も含まれる。
let link = Link::open(&device, "com.example.myapp", Duration::from_secs(60))?;
let (mut tx, mut rx) = link.split();

tx.send(1, b"hello")?;
tx.end(1)?;
while let Some(event) = rx.recv(Duration::from_secs(5))? {
    match event {
        Event::Data { stream, payload } => { /* ... */ }
        Event::End { stream } => { /* このストリームのデータはもう来ない */ }
        Event::Bye { reason } => break,
    }
}
tx.bye("done")?;
```

- `Sender` と `Receiver` は別々のスレッドで使えます。
- `send` は大きなデータを 64 KiB ごとのフレームに分けます。
- `recv` は、時間内に何も来なければ `Ok(None)` を返します。つながりはそのまま使えます。
- BYE は `Event::Bye` として 1 回だけ渡されます。BYE、プロトコルのエラー、書き込みの失敗のあとは、つながりは閉じた状態になり、`recv` と `send` は `Error::Closed` を返します。BYE のあとに届いたデータは渡されません。
- `accessory::start` は、切り替えを頼む前に識別文字列を確かめます。各文字列は 255 バイト以内で NUL を含まず、製造元とモデルは空でないことが必要です。
- ケーブルが抜かれると、読み書きは切断として返ります。抜かれたために途中で切れたフレームも、スマホが応答しなければ、壊れたデータではなく切断として返ります。

### Windows

Windows は Android スマホに MTP のドライバーを割り当てます。ドライバーのない機器は、そもそも開けません。aoa-link 自身はドライバーを変えないので、[winusb-swap](https://github.com/Capitata-dev/winusb-swap) を使います。

1. スマホの MTP の機器（`USB\VID_18D1&PID_4EE1\<シリアル番号>`）に WinUSB を付け、切り替えを頼み、そのあと WinUSB を外します。
2. アクセサリーの機器は **ドライバーなしで** 現れるので、nusb の一覧にはまだ出ません。`winusb_swap::android_accessories()` で探します。
3. アクセサリーの機器に WinUSB を付け、つながっているあいだはそのままにします。ドライバーを戻すと USB がつなぎ直され、スマホがアクセサリーモードを抜けることがあります。

一連の流れは `examples/common/mod.rs` にあります。アプリを毎回管理者で動かさずに済むよう、インストール時に winusb-swap のサービスを 1 回だけ入れます。

## スマホ側（Kotlin）

ライブラリは [`android/lib`](android/lib) にあります（パッケージ `dev.capitata.aoalink`、最小 SDK 26）。

`AndroidManifest.xml`:

```xml
<activity android:name=".MainActivity" android:exported="true" android:launchMode="singleTask">
    <intent-filter>
        <action android:name="android.hardware.usb.action.USB_ACCESSORY_ATTACHED" />
    </intent-filter>
    <meta-data
        android:name="android.hardware.usb.action.USB_ACCESSORY_ATTACHED"
        android:resource="@xml/accessory_filter" />
</activity>
```

`res/xml/accessory_filter.xml`（PC 側の `Identity` と合わせる）:

```xml
<resources>
    <usb-accessory manufacturer="Example" model="MyApp" />
</resources>
```

コード:

```kotlin
// onCreate / onNewIntent で intent.action == UsbManager.ACTION_USB_ACCESSORY_ATTACHED のとき:
val accessory = intent.getParcelableExtra<UsbAccessory>(UsbManager.EXTRA_ACCESSORY)!!
val fd = usbManager.openAccessory(accessory)   // 許可はインテントと一緒に与えられる

val link = AccessoryLink(fd, "com.example.myapp")
val watcher = DetachWatcher(context, accessory) { link.close() }   // 抜かれたら閉じる

thread {
    link.use { link ->
        link.accept()                          // HELLO を待つ（既定 60 秒）。HELLO_ACK を返す
        while (true) {
            when (val e = link.receive()) {    // 待つ。抜かれると IOException
                is Event.Data -> link.send(e.stream, e.payload)
                is Event.End -> link.end(e.stream)
                is Event.Bye -> break
            }
        }
    }
    watcher.close()
}
```

- `accept(timeoutMillis)` は、HELLO をその時間まで待ちます。時間切れのときは、つながりを閉じて `SocketTimeoutException` を投げます。`receive(timeoutMillis)` は、時間内に何も来なければ `SocketTimeoutException` を投げますが、つながりは開いたままです。引数なしの `receive()` は期限なく待ちます。
- ハンドシェイクの状態は強制されます。`accept()` の前の `receive()`、`send()`、`end()` と、2 回目の `accept()` は `IllegalStateException` になるので、ハンドシェイクが済んでいない相手のデータが渡されることはありません。
- BYE やプロトコルのエラーのあとは、つながりは閉じた状態になります。BYE は `Event.Bye` として 1 回だけ渡され、その後の呼び出しは `IOException` になります。
- `close()` は、待っている `accept()` や `receive()` をすぐに終わらせます。別のスレッドから呼んでも安全です（`DetachWatcher` がそうしています）。

実機で分かったこと:

- アクセサリーは `USB_ACCESSORY_ATTACHED` のインテントから開いてください。インテントと一緒に使用の許可が与えられるので、許可のダイアログは要りません。
- 自分で許可を求める（`UsbManager.requestPermission`）ときは、`PendingIntent` を `FLAG_MUTABLE` にして宛先を明示（`setPackage`）しないと、結果が届きません。
- 読み込みには常に 16 KiB のバッファーを使います。アクセサリーのドライバーは 1 回に最大 16 KiB しか扱いません。
- 画面の裏でつなぎ続けるには、つながりをフォアグラウンドサービス（種類 `connectedDevice`）で持ちます。試験アプリ（`LinkService`）では、アプリを一覧から払い除けても、画面を消しても、転送は止まりませんでした。
- 抜かれたら、アクセサリーを閉じてください（`DetachWatcher` が受け持ちます）。抜いても読み込みが終わらないことがあり、アプリが開いたままにしていると、Android は次に PC から来た切り替えの要求を無視します。スマホは制御要求に答えるのに、切り替わりません（Pixel 7a、Android 17 で確認）。「充電のみ」でも「ファイル転送」でも同じで、AOA 自体はどちらのモードでも動きます。
- BYE のあとスマホがアクセサリーモードのままでいるのは、PC が USB に触れないあいだだけです。切り替えから 10 秒を過ぎたあとに PC が構成し直すと（Windows では WinUSB の付け外しでも起きます）、Android はアクセサリーモードを終えて充電に戻ります（AOSP の `UsbDeviceManager`）。すでにあったアクセサリーにつなぎ直すときは、ハンドシェイクの前に、まだあるかを確かめてください。
- `USB_ACCESSORY_ATTACHED` は画面（アクティビティ）にしか届かないので、つながった瞬間に必ずアプリの画面が前に出ます。透明な画面にしても、前のアプリからは離れたことになります（YouTube はピクチャーインピクチャーに切り替わりました）。

## ほかのアプリと競合しないために

aoa-link を使うアプリは、次を自分用に決めてください。

- **製造元とモデル**の文字列。ほかのアプリではなく、自分のスマホ側アプリが起動されるようにするためです。
- ハンドシェイクに使う **アプリ ID**（`A-Z a-z 0-9 . _ -` の 1〜64 文字。逆ドメイン名など）。

ほかのアプリが使っているスマホは奪わないでください。Windows では 1 つの機器を開けるのは 1 つのプロセスだけで、winusb-swap の機器ごとの鍵も 2 つ目の付け替えを断ります。ユーザーの選択も優先してください。スマホで「ファイル転送」が選ばれたら、抜かれるまで AOA を使わないでください。

## 試験用のプログラムとアプリ

| | |
|---|---|
| `examples/ping.rs` | AOA への切り替え、ハンドシェイク、`ping` を送って応答を表示 |
| `examples/transfer.rs` | いろいろな大きさのデータを両方向に送って確かめ、速さを測る。`--seconds <秒>` で、その時間だけ 64 MiB の往復を続ける |
| `android/testapp` | 上の 2 つのスマホ側（`Capitata` / `AoaLinkTest`、アプリ ID `aoa-link-test`） |

Windows では、winusb-swap をこのリポジトリの隣（`../winusb-swap`）に置き、管理者で実行します。`<app>` 用に winusb-swap のサービスを入れてあれば、`--service <app>` を付けると管理者でなくても動きます。

```powershell
cargo run --release --example transfer
```

試験アプリは Gradle ラッパーでビルドします（JDK 17 と Android SDK が必要です）。

```powershell
cd android
.\gradlew.bat :testapp:assembleDebug
```

APK はスマホにコピーしてタップすれば入ります。USB デバッグは要りません。

## ビルドとテスト

```powershell
cargo test
cargo clippy --all-targets
cd android; .\gradlew.bat :lib:testDebugUnitTest
```

Rust 側と Kotlin 側のテストは同じバイト列を確かめるので、両側の互換が保たれます。

## 資料

- [docs/protocol.md](docs/protocol.md): フレーム、ハンドシェイク、ストリーム（通信プロトコルの仕様。英語）。
- [docs/design.md](docs/design.md): 設計の考えと、実機で分かったこと。

## ライセンス

Apache-2.0。[LICENSE](LICENSE) を見てください。
