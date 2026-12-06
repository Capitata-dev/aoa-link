package dev.capitata.aoalink.test

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import dev.capitata.aoalink.AccessoryLink
import dev.capitata.aoalink.DetachWatcher
import dev.capitata.aoalink.Event
import java.security.MessageDigest

/**
 * Foreground service (type connectedDevice) that holds the link. It runs without any
 * screen; the notification shows the state and the amounts transferred.
 *
 * Streams (see examples/ping.rs and examples/transfer.rs in the Rust crate):
 * - 1: echo, answered with "pong: <data>".
 * - 2: upload, answered with "<length> <sha256 hex>".
 * - 3: download of the requested number of pattern bytes.
 */
class LinkService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var worker: Thread? = null
    private var name = ""

    @Volatile
    private var link: AccessoryLink? = null

    private val refresh = object : Runnable {
        override fun run() {
            notifyState()
            main.postDelayed(this, 1000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Must reach startForeground quickly, whatever happens next.
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIFICATION_ID, notification())
            }
        } catch (e: Exception) {
            Status.say("フォアグラウンドサービスを開始できません: ${e.javaClass.simpleName}: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        Status.say("フォアグラウンドサービス開始")
        main.removeCallbacks(refresh)
        main.post(refresh)

        @Suppress("DEPRECATION")
        val accessory: UsbAccessory? = intent?.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
        if (accessory == null) {
            if (worker?.isAlive != true) finish()
        } else {
            open(accessory)
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        Status.say("タスクが一覧から削除された（サービスは継続）")
    }

    override fun onDestroy() {
        main.removeCallbacks(refresh)
        // Closing the link ends the worker's blocked receive() at once.
        try { link?.close() } catch (_: Exception) {}
        worker?.interrupt()
        Status.say("フォアグラウンドサービス終了")
        super.onDestroy()
    }

    private fun open(accessory: UsbAccessory) {
        if (worker?.isAlive == true) return
        val usb = getSystemService(UsbManager::class.java)
        val fd = try {
            usb.openAccessory(accessory)
        } catch (e: SecurityException) {
            Status.say("アクセサリーを開けません（権限なし）: ${e.message}")
            null
        }
        if (fd == null) {
            Status.say("アクセサリーを開けませんでした")
            finish()
            return
        }
        name = "${accessory.manufacturer} ${accessory.model}"
        Status.set(Status.State.Opening, name)
        Status.say("アクセサリーを開きました: $name")
        val link = AccessoryLink(fd, "aoa-link-test")
        this.link = link
        // ケーブルを抜いたら閉じる。開いたままだと、次に PC から AOA に切り替えられない。
        val watcher = DetachWatcher(this, accessory) {
            Status.say("アクセサリーが外れた")
            link.close()
        }
        worker = Thread {
            link.use { link ->
                try {
                    val hello = link.accept()
                    Status.set(Status.State.Connected, "$name ・ プロトコル v${hello.protocol}")
                    Status.say("ハンドシェイク完了（アプリ ID ${hello.app}、プロトコル v${hello.protocol}）")
                    serve(link)
                    Status.set(Status.State.Closed, "PC が BYE を送信")
                } catch (e: Exception) {
                    Status.set(Status.State.Closed, e.message ?: e.javaClass.simpleName)
                    Status.say("切断: ${e.message}")
                } finally {
                    this@LinkService.link = null
                }
            }
            watcher.close()
            main.post { finish() }
        }.apply { start() }
    }

    private fun finish() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun serve(link: AccessoryLink) {
        var digest = MessageDigest.getInstance("SHA-256")
        var uploaded = 0L
        var uploadActive = false
        val request = StringBuilder()
        var requestOverflow = false
        while (true) {
            when (val e = link.receive()) {
                is Event.Data -> {
                    Status.received.addAndGet(e.payload.size.toLong())
                    when (e.stream) {
                        2u -> {
                            digest.update(e.payload)
                            uploaded += e.payload.size
                            uploadActive = true
                        }
                        3u -> {
                            // The request is a short decimal number; anything
                            // longer is not a request this app answers.
                            if (request.length + e.payload.size > MAX_REQUEST_CHARS) {
                                requestOverflow = true
                            } else {
                                request.append(String(e.payload, Charsets.UTF_8))
                            }
                        }
                        else -> {
                            val text = String(e.payload, Charsets.UTF_8)
                            Status.say("ストリーム ${e.stream} 受信: ${shorten(text)}")
                            send(link, e.stream, "pong: $text".toByteArray(Charsets.UTF_8))
                        }
                    }
                }
                is Event.End -> when (e.stream) {
                    2u -> {
                        // Answer each upload once; a repeated END is not a
                        // second upload and must not shift the next answer.
                        if (uploadActive) {
                            val hex = digest.digest().joinToString("") { "%02x".format(it) }
                            send(link, 2u, "$uploaded $hex".toByteArray(Charsets.UTF_8))
                            link.end(2u)
                            if (uploaded >= 1 shl 20) Status.say("ストリーム 2 受信: ${Status.bytes(uploaded)}")
                        }
                        digest = MessageDigest.getInstance("SHA-256")
                        uploaded = 0
                        uploadActive = false
                    }
                    3u -> {
                        val n = if (requestOverflow) null else request.toString().trim().toLongOrNull()
                        request.setLength(0)
                        requestOverflow = false
                        if (n == null || n < 0 || n > MAX_PATTERN_BYTES) {
                            Status.say("ストリーム 3: 不正な要求のため送信しません")
                            link.end(3u)
                        } else {
                            sendPattern(link, n)
                            if (n >= 1 shl 20) Status.say("ストリーム 3 送信: ${Status.bytes(n)}")
                        }
                    }
                    else -> link.end(e.stream)
                }
                is Event.Bye -> {
                    Status.say("BYE 受信: ${shorten(e.reason)}")
                    return
                }
            }
        }
    }

    private fun shorten(text: String): String =
        text.replace('\n', ' ').replace('\r', ' ').take(200)

    private fun send(link: AccessoryLink, stream: UInt, data: ByteArray) {
        link.send(stream, data)
        Status.sent.addAndGet(data.size.toLong())
    }

    /** Sends [n] bytes of the test pattern on stream 3; examples/transfer.rs checks them. */
    private fun sendPattern(link: AccessoryLink, n: Long) {
        val chunk = ByteArray(64 * 1024)
        var i = 0L
        while (i < n) {
            val len = minOf(chunk.size.toLong(), n - i).toInt()
            for (k in 0 until len) chunk[k] = (((i + k).toInt() * -1640531535) ushr 24).toByte()
            send(link, 3u, if (len == chunk.size) chunk else chunk.copyOf(len))
            i += len
        }
        link.end(3u)
    }

    private fun notifyState() {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel_link), NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = "受信 ${Status.bytes(Status.received.get())} ・ 送信 ${Status.bytes(Status.sent.get())}"
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(Status.state.label)
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "link"
        private const val NOTIFICATION_ID = 1
        private const val MAX_REQUEST_CHARS = 32
        private const val MAX_PATTERN_BYTES = 1L shl 30

        fun start(context: Context, accessory: UsbAccessory) {
            val i = Intent(context, LinkService::class.java).putExtra(UsbManager.EXTRA_ACCESSORY, accessory)
            try {
                context.startForegroundService(i)
            } catch (e: Exception) {
                Status.say("サービスを起動できません: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }
}
