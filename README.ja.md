<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/aoa-link-logotype-dark.svg">
    <img src="docs/assets/aoa-link-logotype.svg" alt="aoa-link" width="360">
  </picture>
</p>

# aoa-link

PC のアプリと Android のアプリを、USB ケーブルと **AOA（Android Open Accessory）** で通信させるためのライブラリです。スマホの USB 設定を「ファイル転送」に変更してもらう必要はありません。

[English](README.md)

- **PC 側**: [nusb](https://github.com/kevinmehall/nusb) を使う Rust クレートです。
- **スマホ側**: `android.hardware.usb.UsbAccessory` を使う小さな Kotlin ライブラリです。
- **Windows**: 最初の要求は [winusb-swap](https://github.com/Capitata-dev/winusb-swap) を通して送信します（スマホに一時的に WinUSB を割り当てます）。
- 同じ PC とスマホで複数のアプリが aoa-link を使用しても、接続を取り違えません。

## 仕組み

```
 PC のアプリ                                Android のアプリ
   │  1. ベンダー要求 51/52/53                │
   │ ───────────────────────────────────────► │  スマホが 18D1:2D00
   │                                          │ （アクセサリー）として再接続する
   │  2. accessory_filter.xml に一致する      │
   │     アプリを Android が起動 ───────────► │  USB_ACCESSORY_ATTACHED
   │  3. HELLO（アプリ ID、バージョン）─────► │
   │ ◄──────────────────────────── HELLO_ACK  │
   │  4. 番号付きストリームで DATA / END を双方向に送る
   │  5. BYE                                  │
```

1. PC は、AOA の6つの文字列（製造元、モデルなど）を添えて切り替えを要求します。スマホは一度切断され、同じシリアル番号のままアクセサリー（`VID 18D1`、`PID 2D00`〜`2D05`）として再接続します。ロック中でも「充電のみ」モードでも切り替わります。
2. Android は、`accessory_filter.xml` に同じ製造元とモデルが記載されたスマホ側アプリを起動します。初回は、どのアプリで開くかをユーザーに確認します。
3. 両側はアプリ ID とプロトコルのバージョンでハンドシェイクします。一致しなければ、接続を直ちに終了します。
4. その後は、番号付きストリーム上でフレームを双方向に送ります。ペイロードの意味は aoa-link では定義せず、アプリが定義します。

通信プロトコルの仕様は [docs/protocol.md](docs/protocol.md)（英語）に記載しています。

## 状態

2026年12月に、Windows 11 と Pixel 7a で以下を確認しました。

- ハンドシェイクと応答（`examples/ping.rs`）。
- 19通りのサイズ（1バイトから 10 MiB まで。パケット・転送・フレームの境界前後を含む）と 64 MiB を両方向に転送し、SHA-256 がすべて一致（`examples/transfer.rs`）。
- 64 MiB 転送時の速度: PC→スマホ 69 MiB/s、スマホ→PC 152 MiB/s。

crates.io や Maven にはまだ公開していません。macOS と Linux は nusb 経由で動作するはずですが、未検証です。

## PC 側（Rust）

```toml
[dependencies]
aoa-link = { git = "https://github.com/Capitata-dev/aoa-link" }
nusb = "0.2"
```

以下は処理の概要です。実際に動作するコードは `examples/` を参照してください。

```rust
use std::time::Duration;
use aoa_link::{accessory, Event, Identity, Link};
use nusb::MaybeFuture;

// 製造元とモデルはアプリごとに決め、スマホ側の accessory_filter.xml と一致させる。
let identity = Identity {
    manufacturer: "Example".into(),
    model: "MyApp".into(),
    description: "My app".into(),
    version: "1".into(),
    uri: "https://example.com/get-the-app".into(), // 一致するアプリがない場合に表示される
    serial: "0".into(),
};

// 1. 切り替えを要求する（Windows では先に WinUSB を割り当てる。後述）。
let phone = nusb::list_devices().wait()?.find(|d| d.vendor_id() == 0x18D1).unwrap();
let interface = phone.open().wait()?.claim_interface(0).wait()?;
accessory::start(&interface, &identity)?;

// 2. アクセサリーとして再接続されるのを待って、開く。
let acc = /* 同じシリアル番号のデバイスを accessory::list_accessories() で待つ */;
let device = acc.open().wait()?;

// 3. ハンドシェイク。タイムアウトには、ユーザーが「OK」を押すまでの時間も含まれる。
let link = Link::open(&device, "com.example.myapp", Duration::from_secs(60))?;
let (mut tx, mut rx) = link.split();

tx.send(1, b"hello")?;
tx.end(1)?;
while let Some(event) = rx.recv(Duration::from_secs(5))? {
    match event {
        Event::Data { stream, payload } => { /* ... */ }
        Event::End { stream } => { /* このストリームにはもうデータが来ない */ }
        Event::Bye { reason } => break,
    }
}
tx.bye("done")?;
```

- `Sender` と `Receiver` は別々のスレッドで使用できます。
- `send` は大きなデータを 64 KiB 単位のフレームに分割します。
- `recv` は、時間内に何も受信しなければ `Ok(None)` を返します。接続はそのまま使用できます。

### Windows

Windows は Android スマホに MTP ドライバーを割り当てます。ドライバーのないデバイスは、開くこと自体ができません。aoa-link 自身はドライバーを変更しないため、[winusb-swap](https://github.com/Capitata-dev/winusb-swap) を使用します。

1. スマホの MTP デバイス（`USB\VID_18D1&PID_4EE1\<シリアル番号>`）に WinUSB を割り当て、切り替えを要求してから解放します。
2. アクセサリーデバイスは **ドライバーなしで** 現れるため、nusb の一覧にはまだ表示されません。`winusb_swap::android_accessories()` で検索します。
3. アクセサリーデバイスに WinUSB を割り当て、接続中はそのままにします。ドライバーを戻すと USB 接続がリセットされ、スマホがアクセサリーモードを終了することがあります。

一連の流れは `examples/common/mod.rs` を参照してください。アプリを毎回管理者権限で実行しなくて済むよう、インストール時に winusb-swap のサービスを一度だけ登録します。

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

`res/xml/accessory_filter.xml`（PC 側の `Identity` と一致させる）:

```xml
<resources>
    <usb-accessory manufacturer="Example" model="MyApp" />
</resources>
```

コード:

```kotlin
// onCreate / onNewIntent で intent.action == UsbManager.ACTION_USB_ACCESSORY_ATTACHED のとき:
val accessory = intent.getParcelableExtra<UsbAccessory>(UsbManager.EXTRA_ACCESSORY)!!
val fd = usbManager.openAccessory(accessory)   // 許可はインテントとともに付与される

thread {
    AccessoryLink(fd, "com.example.myapp").use { link ->
        link.accept()                          // HELLO を待ち、HELLO_ACK を返す（ハンドシェイク）
        while (true) {
            when (val e = link.receive()) {    // 受信を待つ。ケーブルが抜かれると IOException
                is Event.Data -> link.send(e.stream, e.payload)
                is Event.End -> link.end(e.stream)
                is Event.Bye -> break
            }
        }
    }
}
```

実機で確認した注意点:

- アクセサリーは `USB_ACCESSORY_ATTACHED` のインテントから開いてください。インテントとともに使用許可が付与されるため、許可ダイアログは不要です。
- 自ら許可を要求する（`UsbManager.requestPermission`）場合は、`PendingIntent` に `FLAG_MUTABLE` を付け、`setPackage` で宛先を明示しないと結果を受け取れません。
- 読み込みには常に 16 KiB のバッファーを使用します。アクセサリーのドライバーが一度に扱えるのは最大 16 KiB です。
- 画面に表示されていない間も接続を維持するには、接続をフォアグラウンドサービス（タイプ `connectedDevice`）で保持します。試験アプリ（`LinkService`）では、アプリを最近のアプリ一覧からスワイプで終了しても、画面を消しても、転送は継続しました。
- `USB_ACCESSORY_ATTACHED` はアクティビティにしか届かないため、接続した時点で必ずアプリの画面が前面に表示されます。透明なアクティビティを使っても、直前に使っていたアプリはフォーカスを失います（YouTube はピクチャーインピクチャーに切り替わりました）。

## 他のアプリとの競合を避けるために

aoa-link を使用するアプリは、次の2点を自アプリ用に定めてください。

- **製造元とモデル**の文字列。Android が他のアプリではなく自アプリのスマホ側アプリを起動するために必要です。
- ハンドシェイクに使う **アプリ ID**（`A-Z`、`a-z`、`0-9`、`.`、`_`、`-` の1〜64文字。逆ドメイン名など）。

他のアプリが使用中のスマホは奪わないでください。Windows では1つのデバイスを開けるのは1つのプロセスだけであり、winusb-swap のデバイスごとのロックも2つ目の割り当てを拒否します。ユーザーの選択も尊重してください。スマホで「ファイル転送」が選ばれた場合は、ケーブルが抜かれるまで AOA を使用しないでください。

## サンプルと試験用アプリ

| | |
|---|---|
| `examples/ping.rs` | AOA への切り替えとハンドシェイクを行い、`ping` を送って応答を表示する |
| `examples/transfer.rs` | さまざまなサイズのデータを両方向に転送して検証し、速度を測定する。`--seconds <秒>` を付けると、その時間だけ 64 MiB の往復転送を続ける |
| `android/testapp` | 上記2つのサンプルに対応するスマホ側アプリ（`Capitata` / `AoaLinkTest`、アプリ ID `aoa-link-test`） |

Windows では、winusb-swap をこのリポジトリの隣（`../winusb-swap`）に配置し、管理者権限で実行します。`<app>` 用のサービスを登録してあれば、`--service <app>` を付けることで管理者権限なしでも実行できます。

```powershell
cargo run --release --example transfer
```

試験アプリは Gradle ラッパーでビルドします（JDK 17 と Android SDK が必要です）。

```powershell
cd android
.\gradlew.bat :testapp:assembleDebug
```

APK はスマホにコピーしてタップすればインストールできます。USB デバッグは不要です。

## ビルドとテスト

```powershell
cargo test
cargo clippy --all-targets
cd android; .\gradlew.bat :lib:testDebugUnitTest
```

Rust 側と Kotlin 側のテストは同じバイト列を検証するため、両側の互換性が保たれます。

## 資料

- [docs/protocol.md](docs/protocol.md): フレーム、ハンドシェイク、ストリームに関する通信プロトコルの仕様（英語）。
- [docs/design.md](docs/design.md): 設計方針と実機での検証結果。

## ライセンス

Apache-2.0 です。詳細は [LICENSE](LICENSE) を参照してください。
