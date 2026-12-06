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
        val request = StringBuilder()
        while (true) {
            when (val e = link.receive()) {
                is Event.Data -> {
                    Status.received.addAndGet(e.payload.size.toLong())
                    when (e.stream) {
                        2 -> {
                            digest.update(e.payload)
                            uploaded += e.payload.size
                        }
                        3 -> request.append(String(e.payload))
                        else -> {
                            val text = String(e.payload)
                            Status.say("ストリーム ${e.stream} 受信: $text")
                            send(link, e.stream, "pong: $text".toByteArray())
                        }
                    }
                }
                is Event.End -> when (e.stream) {
                    2 -> {
                        val hex = digest.digest().joinToString("") { "%02x".format(it) }
                        send(link, 2, "$uploaded $hex".toByteArray())
                        link.end(2)
                        if (uploaded >= 1 shl 20) Status.say("ストリーム 2 受信: ${Status.bytes(uploaded)}")
                        digest = MessageDigest.getInstance("SHA-256")
                        uploaded = 0
                    }
                    3 -> {
                        val n = request.toString().trim().toLong()
                        request.setLength(0)
                        sendPattern(link, n)
                        if (n >= 1 shl 20) Status.say("ストリーム 3 送信: ${Status.bytes(n)}")
                    }
                    else -> link.end(e.stream)
                }
                is Event.Bye -> {
                    Status.say("BYE 受信: ${e.reason}")
                    return
                }
            }
        }
    }

    private fun send(link: AccessoryLink, stream: Int, data: ByteArray) {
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
            send(link, 3, if (len == chunk.size) chunk else chunk.copyOf(len))
            i += len
        }
        link.end(3)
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
