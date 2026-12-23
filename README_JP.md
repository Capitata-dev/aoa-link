<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/aoa-link-logotype-dark.svg">
    <img src="docs/assets/aoa-link-logotype.svg" alt="aoa-link" width="360">
  </picture>
</p>

<p align="center">
  PC のアプリと Android のアプリを、USB ケーブルでつなぐライブラリです。<br>
  スマートフォンの「ファイル転送」も USB デバッグも設定も不要で、<br>
  ケーブルを接続するだけで 2 つのアプリが通信できます。
</p>

<p align="center">
  <a href="README.md">English</a> ·
  <a href="#pc-側rust">PC 側</a> ·
  <a href="#スマートフォン側kotlin">スマートフォン側</a> ·
  <a href="#ビルドとテスト">ビルド</a> ·
  <a href="https://capitata.dev">capitata.dev</a>
</p>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/how-it-works-dark.svg">
    <img src="docs/assets/how-it-works.svg" alt="PC のアプリが Android Open Accessory への切り替えを要求し、スマートフォンがアクセサリーとして再接続して、Android が対応するアプリを起動する。2 つのアプリは HELLO と HELLO_ACK を交換し、番号付きのストリームで DATA と END のフレームを両方向に送り、BYE で終了する。" width="820">
  </picture><br>
  <sub>切り替えの要求から BYE まで</sub>
</p>

aoa-link を使うと、PC のアプリと Android のアプリが、Android に組み込まれているアクセサリーのプロトコル Android Open Accessory で、USB ケーブルを通してデータをやり取りできます。aoa-link は次の 2 つで構成されています。

- **PC 側:** [nusb](https://github.com/kevinmehall/nusb) を使った Rust のクレートです。
- **スマートフォン側:** `UsbAccessory` を使う Kotlin のライブラリです。Android 5.0（API レベル 21）以降に対応しています。

スマートフォンは、ロックしたままでも、USB の設定が「充電のみ」のままでも通信できます。Windows では、スマートフォンへの最初の要求を [winusb-swap](https://github.com/Capitata-dev/winusb-swap) を介して送ります。winusb-swap は、スマートフォンに WinUSB ドライバーを一時的に割り当てます。同じ PC とスマートフォンで複数のアプリが aoa-link を使っても、接続を取り違えることはありません。

## 仕組み

1. **切り替え。** PC のアプリは、6 つの識別文字列（製造元、モデル、説明、バージョン、URI、シリアル番号）をスマートフォンに送り、アクセサリーモードへの切り替えを要求します。スマートフォンは一度 USB から切断され、同じシリアル番号のまま、アクセサリーのデバイス（`VID 18D1`、`PID 2D00`〜`2D05`）として再接続します。スマートフォンがロック中でも、「充電のみ」でも切り替わります。
2. **アプリの起動。** Android は、`accessory_filter.xml` に同じ製造元とモデルが書かれたスマートフォンのアプリを起動します。初回は、どのアプリで開くかを Android がユーザーに確認します。
3. **ハンドシェイク。** 2 つのアプリは、アプリ ID とプロトコルのバージョンを交換します。どちらかが一致しなければ、接続はすぐに閉じます。アプリ ID はアプリどうしの取り違えを防ぐためのもので、ID をまねた悪意のあるアプリに対する認証ではありません。
4. **データ。** フレームは、番号付きのストリームで両方向に流れます。データの意味は aoa-link ではなく、あなたのアプリが決めます。
5. **BYE。** どちらのアプリからでも接続を終了できます。

フレームの形式とハンドシェイクの仕様は、[プロトコル](docs/protocol.md)（英語）にあります。

## PC 側（Rust）

```toml
[dependencies]
aoa-link = { git = "https://github.com/Capitata-dev/aoa-link" }
nusb = "0.2"
```

処理の流れの概略です。そのまま動くコードは `examples/` にあります。

```rust
use std::time::Duration;
use aoa_link::{accessory, Event, Identity, Link};
use nusb::MaybeFuture;

// 製造元とモデルはアプリごとに決める。スマートフォンのアプリの accessory_filter.xml と一致させる。
let identity = Identity {
    manufacturer: "Example".into(),
    model: "MyApp".into(),
    description: "My app".into(),
    version: "1".into(),
    uri: "https://example.com/get-the-app".into(), // 一致するアプリがないときに Android が表示する
    serial: "0".into(),
};

// 1. 切り替えを要求する。Windows では、先にスマートフォンに WinUSB を割り当てる（下の「Windows」を参照）。
let phone = nusb::list_devices().wait()?.find(|d| d.vendor_id() == 0x18D1).unwrap();
let interface = phone.open().wait()?.claim_interface(0).wait()?;
accessory::start(&interface, &identity)?;

// 2. スマートフォンがアクセサリーとして再接続するのを待って、開く。
let acc = /* 同じシリアル番号のものを accessory::list_accessories() で待つ */;
let device = acc.open().wait()?;

// 3. ハンドシェイクする。待ち時間には、ユーザーがアプリを選ぶまでの時間も含まれる。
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

| API | 動作 |
| --- | --- |
| `Sender`、`Receiver` | 別々のスレッドで使えます。 |
| `send` | 大きなデータを 64 KiB ごとのフレームに分けて送ります。 |
| `recv` | 時間内に何も届かなければ `Ok(None)` を返します。接続はそのまま使えます。 |
| BYE | `Event::Bye` として 1 回だけ届きます。BYE、プロトコルのエラー、書き込みの失敗のあとは接続が閉じ、`recv` と `send` は `Error::Closed` を返します。BYE のあとに届いたデータは渡しません。 |
| `accessory::start` | 送る前に識別文字列を検証します。各文字列は 255 バイト以内で NUL を含まず、製造元とモデルは空でない必要があります。 |
| ケーブルの取り外し | 読み書きは切断のエラーを返します。スマートフォンが応答しなくなった場合は、取り外しで途中まで届いたフレームも、壊れたデータではなく切断として返します。 |

### Windows

Windows は Android スマートフォンに MTP のドライバーを割り当てるため、アプリからスマートフォンに切り替えの要求を送れません。また、切り替えたあとのアクセサリーのデバイスにはドライバーがまったく割り当てられないため、アプリから開くこともできません。aoa-link 自身はドライバーを変更しないので、次の 3 つの手順に [winusb-swap](https://github.com/Capitata-dev/winusb-swap) を使ってください。

1. スマートフォンの MTP デバイス（`USB\VID_18D1&PID_4EE1\<シリアル番号>`）に WinUSB を割り当て、切り替えを要求してから、MTP のドライバーに戻します。
2. アクセサリーのデバイスはドライバーのない状態で現れるため、まだ nusb の一覧には出てきません。`winusb_swap::android_accessories()` で探します。
3. アクセサリーのデバイスに WinUSB を割り当て、接続している間はそのままにします。ドライバーを戻すと USB の接続がリセットされ、スマートフォンがアクセサリーモードを終了することがあります。

この手順全体は `examples/common/mod.rs` に実装してあります。アプリを毎回管理者権限で実行しなくて済むように、アプリのインストーラーで winusb-swap のサービスを 1 回インストールしてください。

## スマートフォン側（Kotlin）

ライブラリは [`android/lib`](android/lib) にあります。パッケージは `dev.capitata.aoalink`、最小 SDK は 21 です。

**`AndroidManifest.xml`**

```xml
<!-- USB_ACCESSORY_ATTACHED を受け取る。画面なし、独自のタスク、最近使ったアプリに出さない。 -->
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

このインテントは、メインの `singleTask` のアクティビティではなく、専用の透明なアクティビティで受け取ってください。スマートフォンがロック中の間、Android は既存のタスクへのインテントの配信をロックが解除されるまで止めるため、ハンドシェイクが止まってしまいます。独立したアクティビティならすぐに受け取れます。受け取ったら、アクセサリーをサービスに渡すか接続を開始して、アクティビティを終了してください。試験アプリの `AttachActivity` がこの形になっています。

**`res/xml/accessory_filter.xml`**（PC 側の `Identity` と一致させます）

```xml
<resources>
    <usb-accessory manufacturer="Example" model="MyApp" />
</resources>
```

**コード**

```kotlin
// AttachActivity の onCreate / onNewIntent（USB_ACCESSORY_ATTACHED）で:
val accessory = intent.getParcelableExtra<UsbAccessory>(UsbManager.EXTRA_ACCESSORY)!!
val fd = usbManager.openAccessory(accessory)   // 使用の許可はインテントと一緒に与えられる

val link = AccessoryLink(fd, "com.example.myapp")
val watcher = DetachWatcher(context, accessory) { link.close() }   // 取り外されたら接続を閉じる

thread {
    link.use { link ->
        link.accept()                          // HELLO を待ち（既定は 60 秒）、HELLO_ACK を返す
        while (true) {
            when (val e = link.receive()) {    // 届くまで待つ。取り外されると IOException
                is Event.Data -> link.send(e.stream, e.payload)
                is Event.End -> link.end(e.stream)
                is Event.Bye -> break
            }
        }
    }
    watcher.close()
}
```

| API | 動作 |
| --- | --- |
| `accept(timeoutMillis)` | HELLO を最大でその時間まで待ちます。時間切れになると、接続を閉じて `SocketTimeoutException` を投げます。 |
| `receive(timeoutMillis)` | 時間内に何も届かなければ `SocketTimeoutException` を投げます。接続は開いたままです。引数なしの `receive()` は期限なく待ちます。 |
| ハンドシェイクの状態 | `accept()` の前に呼んだ `receive()`、`send()`、`end()` と、2 回目の `accept()` は `IllegalStateException` を投げます。そのため、ハンドシェイクを終えていない相手のデータを渡すことはありません。 |
| BYE | `Event.Bye` として 1 回だけ届きます。BYE やプロトコルのエラーのあとは接続が閉じ、以降の呼び出しは `IOException` を投げます。 |
| `close()` | 待機中の `accept()` や `receive()` をすぐに終わらせます。そのため、`DetachWatcher` のように別のスレッドから呼べます。 |

### 設計の際に考慮すべき Android の動作

- **アクセサリーはインテントから開いてください。** Android は `USB_ACCESSORY_ATTACHED` と一緒にアクセサリーの使用を許可するため、許可のダイアログは必要ありません。アプリが `UsbManager.requestPermission` で自分で許可を求める場合は、`PendingIntent` を `FLAG_MUTABLE` にし、`setPackage` で宛先を明示してください。そうしないと、結果が届きません。
- **読み込みは 16 KiB ずつ行ってください。** アクセサリーのドライバーは 1 回の読み込みで最大 16 KiB しか扱わないため、ライブラリは常に 16 KiB のバッファーで読み込みます。
- **接続は種類が `connectedDevice` のフォアグラウンドサービスで保持してください。** そうすれば、画面を消しても、ユーザーが最近使ったアプリの一覧からアプリを消しても、転送が続きます。試験アプリの `LinkService` がこの形になっています。
- **取り外されたら、アクセサリーを閉じてください。** ケーブルを抜いても、読み込みが戻らないことがあります。アプリがアクセサリーを開いたままにしていると、Android は PC からの次の切り替えの要求を無視します。スマートフォンは制御の要求には応答しますが、切り替わりません。これは「充電のみ」でも「ファイル転送」でも同じです。`DetachWatcher` を使えば、取り外したときに接続を閉じます。
- **BYE のあとは USB を操作しないでください。** スマートフォンがアクセサリーモードのままでいるのは、PC がデバイスを再構成しない間だけです。切り替えから 10 秒を過ぎたあとで PC が再構成すると、Android はアクセサリーモードを終了して充電に戻ります。Windows では、WinUSB の割り当てや解除も再構成にあたります。前から接続されていたアクセサリーとハンドシェイクする前には、そのアクセサリーがまだ存在するかを確かめてください。
- **アクティビティが必ず前面に出ます。** Android は `USB_ACCESSORY_ATTACHED` をアクティビティにしか配信しないため、スマートフォンを接続すると、必ずあなたのアプリのアクティビティが前面に出ます。透明なアクティビティでも、ユーザーが使っていたアプリからフォーカスを奪います。たとえば動画のアプリは、ピクチャー・イン・ピクチャーに切り替わることがあります。

## ほかのアプリとスマートフォンを共有するために

aoa-link を使うアプリでは、次の 2 つをアプリ独自のものにしてください。

- **製造元とモデルの文字列。** Android がほかのアプリではなく、あなたのスマートフォンのアプリを起動するようにするためです。
- **ハンドシェイクのアプリ ID。** `A-Z a-z 0-9 . _ -` からなる 1〜64 文字で、逆ドメイン名などを使います。

ほかのアプリが使っているスマートフォンを横取りしないでください。Windows では、1 つのデバイスを開けるのは 1 つのプロセスだけで、winusb-swap もデバイスごとのロックで 2 つ目の割り当ての変更を拒否します。ユーザーの選択も尊重してください。ユーザーがスマートフォンで「ファイル転送」を選んだ場合は、スマートフォンが取り外されるまで Android Open Accessory を使わないでください。

## 試験用のプログラムとアプリ

| プログラム | 内容 |
| --- | --- |
| `examples/ping.rs` | スマートフォンを切り替えてハンドシェイクし、`ping` を送って応答を表示します。 |
| `examples/transfer.rs` | さまざまな大きさのデータを両方向に送り、SHA-256 で照合して、速度を測ります。`--seconds <秒数>` を付けると、その秒数の間、64 MiB の往復を続けます。 |
| `android/testapp` | 上の 2 つのプログラムの相手になるスマートフォンのアプリです。製造元は `Capitata`、モデルは `AoaLinkTest`、アプリ ID は `aoa-link-test` です。 |

Windows で試験用のプログラムを実行するには、winusb-swap をこのリポジトリの隣に `../winusb-swap` としてチェックアウトし、管理者権限で実行してください。`--service <アプリ名>` を付けると、インストール済みの winusb-swap のサービスを使います。サービスが受け付けるのは、インストール時に `--allow` で登録したプログラムだけで、インストールの際には、標準ユーザーが置き換えられるプログラムの登録を拒否します。サービスを使う場合は、試験用のプログラムの実行ファイルを `Program Files` の下など、管理者だけが書き込めるフォルダーにコピーし、そのコピーを登録して、そこから実行してください。`target\release\examples\` から直接実行したプログラムは、サービスが拒否します。

```powershell
cargo run --release --example transfer
```

試験アプリは Gradle ラッパーでビルドします。JDK 17 と Android SDK が必要です。APK はスマートフォンにコピーしてタップすればインストールできます。USB デバッグは必要ありません。

```powershell
cd android
.\gradlew.bat :testapp:assembleDebug
```

## ビルドとテスト

```powershell
cargo test
cargo clippy --all-targets
cd android
.\gradlew.bat :lib:testDebugUnitTest
```

Rust のテストと Kotlin のテストは同じバイト列を検証するため、2 つの側の互換性が保たれます。GitHub Actions は、すべてのプルリクエストで同じ確認を実行します。

| パス | 内容 |
| --- | --- |
| `src` | Rust のクレート。アクセサリーモードへの切り替え（`accessory`）、フレーム、ハンドシェイク（`hello`）、接続。 |
| `examples` | `ping` と `transfer`、およびその 2 つが共有する Windows の手順（`common`）。 |
| `android/lib` | Kotlin のライブラリ。`AccessoryLink`、`DetachWatcher`、フレーム、ハンドシェイク。 |
| `android/testapp` | 試験用のプログラムの相手になるスマートフォンのアプリ。 |
| `docs` | [プロトコル](docs/protocol.md)（英語）と[設計メモ](docs/design.md)。 |

## セキュリティ

セキュリティ上の問題は、公開の Issue ではなく、GitHub の非公開の報告機能から報告してください：[脆弱性を報告する](https://github.com/Capitata-dev/aoa-link/security/advisories/new)。

## ライセンス

aoa-link は [Apache License 2.0](LICENSE) の下で公開しています。
aoa-link は [Capitata](https://capitata.dev) が開発しています。

Copyright 2026 Capitata

<p align="center">
  <a href="https://capitata.dev">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="docs/assets/capitata-dark.png">
      <img src="docs/assets/capitata-light.png" alt="Capitata" width="160">
    </picture>
  </a>
</p>
