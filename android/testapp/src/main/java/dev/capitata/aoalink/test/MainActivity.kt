package dev.capitata.aoalink.test

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.ScrollView
import android.widget.TextView
import dev.capitata.aoalink.AccessoryLink
import dev.capitata.aoalink.Event

/**
 * Started by Android when the PC switches the phone to accessory mode with the
 * manufacturer/model in res/xml/accessory_filter.xml, or opened by hand. While open it
 * looks for the accessory every second and asks for permission if needed.
 * Answers each piece of data with "pong: <data>" on the same stream.
 */
class MainActivity : Activity() {
    private lateinit var log: TextView
    private lateinit var usb: UsbManager
    private val main = Handler(Looper.getMainLooper())
    private var worker: Thread? = null
    private var askedAt = 0L
    private var lastNote = ""

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            askedAt = 0L
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            say(if (granted) "使用が許可されました" else "使用が許可されませんでした")
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            check()
            main.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usb = getSystemService(UsbManager::class.java)
        log = TextView(this).apply { setPadding(32, 32, 32, 32); textSize = 14f }
        setContentView(ScrollView(this).apply { addView(log) })
        registerReceiver(permissionReceiver, IntentFilter(ACTION_PERMISSION), RECEIVER_NOT_EXPORTED)
        say("起動しました（${intent.action}）")
        attached(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        say("通知を受けました（${intent.action}）")
        attached(intent)
    }

    /** Android grants access to the accessory that started (or was delivered to) this activity. */
    private fun attached(intent: Intent) {
        if (intent.action != UsbManager.ACTION_USB_ACCESSORY_ATTACHED) return
        askedAt = 0L
        @Suppress("DEPRECATION")
        val accessory: UsbAccessory? = intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
        if (accessory == null) {
            say("通知にアクセサリーが入っていません")
            return
        }
        open(accessory)
    }

    private fun note(s: String) {
        if (s != lastNote) say(s)
        lastNote = s
    }

    override fun onResume() {
        super.onResume()
        main.post(poll)
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(poll)
    }

    override fun onDestroy() {
        unregisterReceiver(permissionReceiver)
        super.onDestroy()
    }

    private fun say(s: String) = runOnUiThread { log.append(s + "\n") }

    private fun check() {
        if (worker?.isAlive == true) return
        if (askedAt != 0L && System.currentTimeMillis() - askedAt < 30_000) return
        val accessory = usb.accessoryList?.firstOrNull()
        if (accessory == null) {
            note("アクセサリーを待っています")
            return
        }
        if (!usb.hasPermission(accessory)) {
            note("使用許可を求めます: ${accessory.manufacturer} ${accessory.model}")
            askedAt = System.currentTimeMillis()
            // The system adds the result to this intent, so it must be mutable (and explicit).
            val pi = PendingIntent.getBroadcast(
                this, 0, Intent(ACTION_PERMISSION).setPackage(packageName),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            usb.requestPermission(accessory, pi)
            return
        }
        open(accessory)
    }

    private fun open(accessory: UsbAccessory) {
        if (worker?.isAlive == true) {
            say("すでに接続中です")
            return
        }
        val fd = try {
            usb.openAccessory(accessory)
        } catch (e: SecurityException) {
            say("開く権限がありません: ${e.message}")
            return
        }
        if (fd == null) {
            say("開けませんでした")
            return
        }
        say("開きました: ${accessory.manufacturer} ${accessory.model}")
        worker = Thread {
            AccessoryLink(fd, "aoa-link-test").use { link ->
                try {
                    val hello = link.accept()
                    say("あいさつ完了: ${hello.app} v${hello.protocol}")
                    while (true) {
                        when (val e = link.receive()) {
                            is Event.Data -> {
                                val text = String(e.payload)
                                say("受信 ${e.stream}: $text")
                                link.send(e.stream, "pong: $text".toByteArray())
                            }
                            is Event.End -> link.end(e.stream)
                            is Event.Bye -> {
                                say("終了: ${e.reason}")
                                break
                            }
                        }
                    }
                } catch (e: Exception) {
                    say("切断: ${e.message}")
                }
            }
        }.apply { start() }
    }

    private companion object {
        const val ACTION_PERMISSION = "dev.capitata.aoalink.test.USB_PERMISSION"
    }
}
