package dev.capitata.aoalink.test

import android.app.Activity
import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.widget.ScrollView
import android.widget.TextView
import dev.capitata.aoalink.AccessoryLink
import dev.capitata.aoalink.Event

/**
 * Started by Android when the PC switches the phone to accessory mode with the
 * manufacturer/model in res/xml/accessory_filter.xml. Answers each piece of data
 * with "pong: <data>" on the same stream.
 */
class MainActivity : Activity() {
    private lateinit var log: TextView
    private var worker: Thread? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        log = TextView(this).apply { setPadding(32, 32, 32, 32); textSize = 14f }
        setContentView(ScrollView(this).apply { addView(log) })
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun say(s: String) = runOnUiThread { log.append(s + "\n") }

    private fun handle(intent: Intent) {
        val usb = getSystemService(UsbManager::class.java)
        @Suppress("DEPRECATION")
        val accessory: UsbAccessory? =
            intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY) ?: usb.accessoryList?.firstOrNull()
        if (accessory == null) {
            say("アクセサリーがありません。PC から切り替えてください。")
            return
        }
        if (worker?.isAlive == true) return
        if (!usb.hasPermission(accessory)) {
            say("使用許可がありません: ${accessory.manufacturer} ${accessory.model}")
            return
        }
        val fd = usb.openAccessory(accessory)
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
}
