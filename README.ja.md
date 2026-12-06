<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/aoa-link-logotype-dark.svg">
    <img src="docs/assets/aoa-link-logotype.svg" alt="aoa-link" width="360">
  </picture>
</p>

# aoa-link

PC のアプリと Android のアプリを、USB ケーブルと **AOA（Android Open Accessory）** で通信させるコンポーネントです。スマホの USB 設定を「ファイル転送」に変更する必要はありません。

[English](README.md)

- **PC 側**: Rust のクレートです。USB には [nusb](https://github.com/kevinmehall/nusb) を使用します。
- **スマホ側**: `android.hardware.usb.UsbAccessory` を使用する Kotlin ライブラリです。
- **Windows**: 最初の要求は [winusb-swap](https://github.com/Capitata-dev/winusb-swap) を介して送信します（スマホに一時的に WinUSB を割り当てます）。
- 同じ PC とスマホで複数のアプリが aoa-link を使用しても、接続を取り違えることはありません。

## 仕組み

```
 PC のアプリ                                Android のアプリ
   │  1. ベンダー要求 51/52/53                 │
   │ ───────────────────────────────────────► │  スマホが 18D1:2D00
   │                                          │ （アクセサリー）で再接続する
   │  2. accessory_filter.xml が合う          │
   │     アプリを Android が起動 ───────────► │  USB_ACCESSORY_ATTACHED
   │  3. HELLO（アプリ ID、版）──────────────► │
   │ ◄──────────────────────────── HELLO_ACK  │
   │  4. 番号付きストリームで DATA / END を両方向に
   │  5. BYE                                  │
```

1. PC が、AOA の 6 つの文字列（製造元、モデルなど）を付けて切り替えを要求します。スマホは一度切断され、同じシリアル番号のままアクセサリー（`VID 18D1`、`PID 2D00`〜`2D05`）として再接続します。ロック中でも「充電のみ」でも切り替わります。
2. Android は、`accessory_filter.xml` に同じ製造元とモデルが記述されたスマホ側アプリを起動します。初回は、どのアプリで開くかをユーザーに確認します。
3. 両側がアプリ ID とプロトコルのバージョンでハンドシェイクします。一致しなければ直ちに切断します。アプリ ID はアプリ同士の取り違えを防ぐためのもので、ID を模倣する悪意のあるアプリへの認証ではありません。
4. 以後は番号付きのストリームの上で、フレームを両方向に送信します。ペイロードの意味は aoa-link では決定せず、アプリが決定します。

通信プロトコルの仕様は [docs/protocol.md](docs/protocol.md)（英語）にあります。

## 状態

2026 年 12 月に、Windows 11 と Pixel 7a で次を確認しました。

- ハンドシェイクと応答（`examples/ping.rs`）。
- 1 バイトから 10 MiB までの 19 通りの大きさ（パケット・転送・フレームの境界の前後）と 64 MiB を両方向に送信し、SHA-256 がすべて一致しました（`examples/transfer.rs`）。
- 64 MiB の転送速度は、PC→スマホが 69 MiB/s、スマホ→PC が 152 MiB/s でした。

crates.io や Maven にはまだ公開していません。macOS と Linux は nusb で動作するはずですが、検証していません。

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

// 製造元とモデルはアプリごとに決定する。スマホ側の accessory_filter.xml と一致させる。
let identity = Identity {
    manufacturer: "Example".into(),
    model: "MyApp".into(),
    description: "My app".into(),
    version: "1".into(),
    uri: "https://example.com/get-the-app".into(), // 合うアプリがないときに表示される
    serial: "0".into(),
};

// 1. 切り替えを要求する（Windows では先に WinUSB を割り当てる。下を参照）。
let phone = nusb::list_devices().wait()?.find(|d| d.vendor_id() == 0x18D1).unwrap();
let interface = phone.open().wait()?.claim_interface(0).wait()?;
accessory::start(&interface, &identity)?;

// 2. アクセサリーとして再接続するのを待機し、開く。
let acc = /* 同じシリアル番号のものを accessory::list_accessories() で待つ */;
let device = acc.open().wait()?;

// 3. ハンドシェイク。待機時間には、ユーザーが「OK」を押すまでの時間も含まれる。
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

- `Sender` と `Receiver` は別々のスレッドで使用できます。
- `send` は大きなデータを 64 KiB ごとのフレームに分けます。
- `recv` は、時間内に何も受信しなければ `Ok(None)` を返却します。接続はそのまま使用できます。
- BYE は `Event::Bye` として 1 回だけ通知されます。BYE、プロトコルのエラー、書き込みの失敗の後は、接続は閉じた状態となり、`recv` と `send` は `Error::Closed` を返却します。BYE の後に到着したデータは配信されません。
- `accessory::start` は、切り替えを要求する前に識別文字列を検証します。各文字列は 255 バイト以内で NUL を含まず、製造元とモデルは空でないことが必要です。
- ケーブルが取り外されると、読み書きは切断として返却されます。取り外しにより途中で切断されたフレームも、スマホが応答しなければ、破損したデータではなく切断として返却されます。

### Windows

Windows は Android スマホに MTP のドライバーを割り当てます。ドライバーのないデバイスは、そもそも開くことができません。aoa-link 自身はドライバーを変更しないので、[winusb-swap](https://github.com/Capitata-dev/winusb-swap) を使用します。

1. スマホの MTP デバイス（`USB\VID_18D1&PID_4EE1\<シリアル番号>`）に WinUSB を割り当て、切り替えを要求し、その後 WinUSB の割り当てを解除します。
2. アクセサリーのデバイスは **ドライバーなしで** 出現するので、nusb の一覧にはまだ表示されません。`winusb_swap::android_accessories()` で検索します。
3. アクセサリーのデバイスに WinUSB を割り当て、接続している間はそのまま維持します。ドライバーを復元すると USB が再接続され、スマホがアクセサリーモードを終了する場合があります。

一連の手順は `examples/common/mod.rs` にあります。アプリを毎回管理者権限で実行しなくて済むよう、インストール時に winusb-swap のサービスを 1 回だけインストールします。

## スマホ側（Kotlin）

ライブラリは [`android/lib`](android/lib) にあります（パッケージ `dev.capitata.aoalink`、最小 SDK 26）。

`AndroidManifest.xml`:

```xml
<!-- USB_ACCESSORY_ATTACHED を受信する。画面なし、独自のタスク、最近使用したアプリの一覧には表示しない。 -->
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

このインテントには、メインの `singleTask` 画面ではなく、専用の画面を使用してください。スマホがロック中の間、既存のタスクへの配信はロックが解除されるまで待機するため、ハンドシェイクが停止してしまいます。独立した透明な画面であれば直ちに受信できます。アクセサリーをサービスに引き渡す（または接続を開始する）などして、画面を終了してください。試験アプリの `AttachActivity` がその形式です。

`res/xml/accessory_filter.xml`（PC 側の `Identity` と一致させる）:

```xml
<resources>
    <usb-accessory manufacturer="Example" model="MyApp" />
</resources>
```

コード:

```kotlin
// AttachActivity の onCreate / onNewIntent（USB_ACCESSORY_ATTACHED）で:
val accessory = intent.getParcelableExtra<UsbAccessory>(UsbManager.EXTRA_ACCESSORY)!!
val fd = usbManager.openAccessory(accessory)   // 許可はインテントと一緒に付与される

val link = AccessoryLink(fd, "com.example.myapp")
val watcher = DetachWatcher(context, accessory) { link.close() }   // 取り外されたら閉じる

thread {
    link.use { link ->
        link.accept()                          // HELLO を待機する（既定 60 秒）。HELLO_ACK を返す
        while (true) {
            when (val e = link.receive()) {    // 待機する。取り外されると IOException
                is Event.Data -> link.send(e.stream, e.payload)
                is Event.End -> link.end(e.stream)
                is Event.Bye -> break
            }
        }
    }
    watcher.close()
}
```

- `accept(timeoutMillis)` は、HELLO をその時間まで待機します。時間切れの時は、接続を閉じて `SocketTimeoutException` を発生させます。`receive(timeoutMillis)` は、時間内に何も受信しなければ `SocketTimeoutException` を発生させますが、接続は開いたままです。引数なしの `receive()` は期限なく待機します。
- ハンドシェイクの状態は強制されます。`accept()` の前の `receive()`、`send()`、`end()` と、2 回目の `accept()` は `IllegalStateException` となるので、ハンドシェイクが完了していない相手のデータが配信されることはありません。
- BYE やプロトコルのエラーの後は、接続は閉じた状態となります。BYE は `Event.Bye` として 1 回のみ通知され、その後の呼び出しは `IOException` となります。
- `close()` は、待機中の `accept()` や `receive()` を直ちに終了させます。別のスレッドから呼び出しても安全です（`DetachWatcher` がそうしています）。

実機で確認したこと:

- アクセサリーは `USB_ACCESSORY_ATTACHED` のインテントから開いてください。インテントと一緒に使用の許可が付与されるので、許可のダイアログは必要ありません。
- 自分で許可を要求する（`UsbManager.requestPermission`）時は、`PendingIntent` を `FLAG_MUTABLE` にして宛先を明示（`setPackage`）しないと、結果が届きません。
- 読み込みには常に 16 KiB のバッファーを使用します。アクセサリーのドライバーは 1 回に最大 16 KiB しか処理しません。
- 画面の裏で接続を維持するには、接続をフォアグラウンドサービス（種類 `connectedDevice`）で保持します。試験アプリ（`LinkService`）では、アプリを最近使用したアプリの一覧からスワイプして終了しても、画面を消灯しても、転送は停止しませんでした。
- 取り外されたら、アクセサリーを閉じてください（`DetachWatcher` が担当します）。取り外しても読み込みが終了しない場合があり、アプリが開いたままにしていると、Android は次に PC から来た切り替えの要求を無視します。スマホは制御要求に応答するのに、切り替わりません（Pixel 7a、Android 17 で確認）。「充電のみ」でも「ファイル転送」でも同じで、AOA 自体はどちらのモードでも動作します。
- BYE の後スマホがアクセサリーモードのままでいるのは、PC が USB を操作しない間だけです。切り替えから 10 秒を過ぎた後に PC が再構成すると（Windows では WinUSB の割り当てと解除でも発生します）、Android はアクセサリーモードを終了して充電に戻ります（AOSP の `UsbDeviceManager`）。既に存在したアクセサリーに再接続する時は、ハンドシェイクの前に、まだ存在するかを確認してください。
- `USB_ACCESSORY_ATTACHED` は画面（アクティビティ）にしか届かないので、接続した瞬間に必ずアプリの画面が前面に表示されます。透明な画面にしても、前のアプリからは離れたことになります（YouTube はピクチャーインピクチャーに切り替わりました）。

## 他のアプリと競合しないために

aoa-link を使用するアプリは、次を独自に決定してください。

- **製造元とモデル**の文字列。他のアプリではなく、自分のスマホ側アプリが起動されるようにするためです。
- ハンドシェイクに使用する **アプリ ID**（`A-Z a-z 0-9 . _ -` の 1〜64 文字。逆ドメイン名など）。

他のアプリが使用しているスマホを横取りしないでください。Windows では 1 つのデバイスを開くことができるのは 1 つのプロセスのみで、winusb-swap のデバイスごとのロックも 2 つ目の割り当て変更を拒否します。ユーザーの選択も優先してください。スマホで「ファイル転送」が選択されたら、取り外されるまで AOA を使用しないでください。

## 試験用のプログラムとアプリ

| | |
|---|---|
| `examples/ping.rs` | AOA への切り替え、ハンドシェイク、`ping` を送信して応答を表示 |
| `examples/transfer.rs` | 様々な大きさのデータを両方向に送信して確認し、速度を測定する。`--seconds <秒>` で、その時間だけ 64 MiB の往復を継続する |
| `android/testapp` | 上の 2 つのスマホ側（`Capitata` / `AoaLinkTest`、アプリ ID `aoa-link-test`） |

Windows では、winusb-swap をこのリポジトリの隣（`../winusb-swap`）に配置し、管理者権限で実行します。`--service <app>` を付けると winusb-swap のサービスを使用しますが、サービスが受け付けるのは、インストール時に `--allow` で登録したプログラムのみです。登録できるのは、標準ユーザーが置き換えられない場所にあるプログラムのみであるため、試験用プログラムの実行ファイルを `Program Files` など管理者のみ書き込み可能な場所にコピーし、そのコピーを登録して実行してください。`target\release\examples\` から直接実行すると拒否されます。

```powershell
cargo run --release --example transfer
```

試験アプリは Gradle ラッパーでビルドします（JDK 17 と Android SDK が必要です）。

```powershell
cd android
.\gradlew.bat :testapp:assembleDebug
```

APK はスマホにコピーしてタップすればインストールできます。USB デバッグは必要ありません。

## ビルドとテスト

```powershell
cargo test
cargo clippy --all-targets
cd android; .\gradlew.bat :lib:testDebugUnitTest
```

Rust 側と Kotlin 側のテストは同じバイト列を検証するので、両側の互換性が保たれます。

## 資料

- [docs/protocol.md](docs/protocol.md): フレーム、ハンドシェイク、ストリーム（通信プロトコルの仕様。英語）。
- [docs/design.md](docs/design.md): 設計の考えと、実機で確認したこと。

## ライセンス

Apache-2.0。[LICENSE](LICENSE) を参照してください。
