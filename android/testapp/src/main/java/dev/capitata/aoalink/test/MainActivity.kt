package dev.capitata.aoalink.test

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.widget.ScrollView
import android.widget.TextView
import dev.capitata.aoalink.AccessoryLink
import dev.capitata.aoalink.Event
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Test app for aoa-link.
 *
 * Started by Android when the PC switches the phone to accessory mode with the
 * manufacturer/model in res/xml/accessory_filter.xml, or opened by hand. While open it
 * looks for the accessory every second and asks for permission if needed.
 *
 * Streams (see examples/ping.rs and examples/transfer.rs in the Rust crate):
 * - 1: echo, answered with "pong: <data>".
 * - 2: upload, answered with "<length> <sha256 hex>".
 * - 3: download of the requested number of pattern bytes.
 */
class MainActivity : Activity() {
    private enum class State(val label: String, val color: Int) {
        Waiting("待機中", R.color.state_wait),
        Asking("使用許可を待っています", R.color.state_ask),
        Opening("ハンドシェイク中", R.color.state_ask),
        Connected("接続中", R.color.state_ok),
        Closed("切断", R.color.state_off),
    }

    private lateinit var usb: UsbManager
    private lateinit var stateView: TextView
    private lateinit var dot: View
    private lateinit var detailView: TextView
    private lateinit var receivedView: TextView
    private lateinit var sentView: TextView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView

    private val main = Handler(Looper.getMainLooper())
    private var worker: Thread? = null
    private var askedAt = 0L
    private var lastNote = ""
    private var state = State.Waiting
    private var detail = ""
    private val received = AtomicLong()
    private val sent = AtomicLong()
    private val lines = ArrayDeque<String>()
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.ROOT)

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            askedAt = 0L
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            say(if (granted) "使用許可: 許可" else "使用許可: 拒否")
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            check()
            showCounters()
            main.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.main)
        usb = getSystemService(UsbManager::class.java)
        stateView = findViewById(R.id.state)
        dot = findViewById(R.id.dot)
        detailView = findViewById(R.id.detail)
        receivedView = findViewById(R.id.received)
        sentView = findViewById(R.id.sent)
        logView = findViewById(R.id.log)
        logScroll = findViewById(R.id.log_scroll)

        // Android 15 draws behind the status and navigation bars; keep the content clear of them.
        val root = findViewById<View>(R.id.root)
        val (left, top, right, bottom) = listOf(root.paddingLeft, root.paddingTop, root.paddingRight, root.paddingBottom)
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(left + bars.left, top + bars.top, right + bars.right, bottom + bars.bottom)
            insets
        }

        registerReceiver(permissionReceiver, IntentFilter(ACTION_PERMISSION), RECEIVER_NOT_EXPORTED)
        setState(State.Waiting, "")
        showCounters()
        attached(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        say("USB_ACCESSORY_ATTACHED を受信")
        attached(intent)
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

    /** Android grants access to the accessory that started (or was delivered to) this activity. */
    private fun attached(intent: Intent) {
        if (intent.action != UsbManager.ACTION_USB_ACCESSORY_ATTACHED) return
        askedAt = 0L
        @Suppress("DEPRECATION")
        val accessory: UsbAccessory? = intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
        if (accessory == null) {
            say("USB_ACCESSORY_ATTACHED にアクセサリーの情報がありません")
            return
        }
        open(accessory)
    }

    private fun check() {
        if (worker?.isAlive == true) return
        if (askedAt != 0L && System.currentTimeMillis() - askedAt < 30_000) return
        val accessory = usb.accessoryList?.firstOrNull()
        if (accessory == null) {
            if (state != State.Closed) setState(State.Waiting, "")
            return
        }
        if (!usb.hasPermission(accessory)) {
            setState(State.Asking, name(accessory))
            note("使用許可を要求: ${name(accessory)}")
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
        if (worker?.isAlive == true) return
        val fd = try {
            usb.openAccessory(accessory)
        } catch (e: SecurityException) {
            say("アクセサリーを開けません（権限なし）: ${e.message}")
            return
        }
        if (fd == null) {
            say("アクセサリーを開けませんでした")
            return
        }
        val name = name(accessory)
        setState(State.Opening, name)
        say("アクセサリーを開きました: $name")
        worker = Thread {
            AccessoryLink(fd, "aoa-link-test").use { link ->
                try {
                    val hello = link.accept()
                    setState(State.Connected, "$name ・ プロトコル v${hello.protocol}")
                    say("ハンドシェイク完了（アプリ ID ${hello.app}、プロトコル v${hello.protocol}）")
                    serve(link)
                    setState(State.Closed, "PC が BYE を送信")
                } catch (e: Exception) {
                    setState(State.Closed, e.message ?: e.javaClass.simpleName)
                    say("切断: ${e.message}")
                }
            }
        }.apply { start() }
    }

    private fun serve(link: AccessoryLink) {
        var digest = MessageDigest.getInstance("SHA-256")
        var uploaded = 0L
        val request = StringBuilder()
        while (true) {
            when (val e = link.receive()) {
                is Event.Data -> {
                    received.addAndGet(e.payload.size.toLong())
                    when (e.stream) {
                        2 -> {
                            digest.update(e.payload)
                            uploaded += e.payload.size
                        }
                        3 -> request.append(String(e.payload))
                        else -> {
                            val text = String(e.payload)
                            say("ストリーム ${e.stream} 受信: $text")
                            send(link, e.stream, "pong: $text".toByteArray())
                        }
                    }
                }
                is Event.End -> when (e.stream) {
                    2 -> {
                        val hex = digest.digest().joinToString("") { "%02x".format(it) }
                        send(link, 2, "$uploaded $hex".toByteArray())
                        link.end(2)
                        if (uploaded >= 1 shl 20) say("ストリーム 2 受信: ${bytes(uploaded)}")
                        digest = MessageDigest.getInstance("SHA-256")
                        uploaded = 0
                    }
                    3 -> {
                        val n = request.toString().trim().toLong()
                        request.setLength(0)
                        sendPattern(link, n)
                        if (n >= 1 shl 20) say("ストリーム 3 送信: ${bytes(n)}")
                    }
                    else -> link.end(e.stream)
                }
                is Event.Bye -> {
                    say("BYE 受信: ${e.reason}")
                    return
                }
            }
        }
    }

    private fun send(link: AccessoryLink, stream: Int, data: ByteArray) {
        link.send(stream, data)
        sent.addAndGet(data.size.toLong())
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

    private fun name(a: UsbAccessory) = "${a.manufacturer} ${a.model}"

    private fun setState(s: State, d: String) = runOnUiThread {
        state = s
        detail = d
        stateView.text = s.label
        dot.backgroundTintList = ColorStateList.valueOf(getColor(s.color))
        detailView.text = d
        detailView.visibility = if (d.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun showCounters() {
        receivedView.text = bytes(received.get())
        sentView.text = bytes(sent.get())
    }

    private fun note(s: String) {
        if (s != lastNote) say(s)
        lastNote = s
    }

    private fun say(s: String) = runOnUiThread {
        lines.addLast("${clock.format(Date())}  $s")
        while (lines.size > MAX_LINES) lines.removeFirst()
        logView.text = lines.joinToString("\n")
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private companion object {
        const val ACTION_PERMISSION = "dev.capitata.aoalink.test.USB_PERMISSION"
        const val MAX_LINES = 300

        fun bytes(n: Long): String = when {
            n < 1024 -> "$n B"
            n < 1 shl 20 -> "%.1f KiB".format(n / 1024.0)
            n < 1L shl 30 -> "%.1f MiB".format(n / 1048576.0)
            else -> "%.2f GiB".format(n / 1073741824.0)
        }
    }
}
