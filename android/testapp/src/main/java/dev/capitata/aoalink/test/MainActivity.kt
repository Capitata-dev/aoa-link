package dev.capitata.aoalink.test

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.widget.ScrollView
import android.widget.TextView

/**
 * Test app for aoa-link: the screen only shows what [LinkService] is doing.
 *
 * Android starts [AttachActivity] (not this screen) when the PC switches the phone to
 * accessory mode. If this screen is opened by hand while an accessory is attached and
 * nothing holds it, it asks for permission and starts the service.
 */
class MainActivity : Activity() {
    private lateinit var usb: UsbManager
    private lateinit var stateView: TextView
    private lateinit var dot: View
    private lateinit var detailView: TextView
    private lateinit var receivedView: TextView
    private lateinit var sentView: TextView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView

    private val main = Handler(Looper.getMainLooper())
    private var shown = -1
    private var askedAt = 0L

    // Serial of the accessory whose link has ended. While that same accessory
    // is still attached, do not restart the service; a re-attach (or a
    // different accessory) clears this.
    private var closedForSerial: String? = null

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            askedAt = 0L
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            Status.say(if (granted) "使用許可: 許可" else "使用許可: 拒否")
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            check()
            show()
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

        // The service's notification is hidden without this permission (the service still runs).
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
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

    /** Starts the service for an attached accessory that nothing holds yet. */
    private fun check() {
        val s = Status.state
        if (s == Status.State.Opening || s == Status.State.Connected) return
        if (askedAt != 0L && System.currentTimeMillis() - askedAt < 30_000) return
        val accessory = usb.accessoryList?.firstOrNull()
        if (accessory == null) {
            closedForSerial = null
            return
        }
        if (s == Status.State.Closed) {
            // The link ended. Restarting for the same still-attached accessory
            // would loop against a PC that has gone away, so wait until it is
            // unplugged or a different accessory appears.
            if (closedForSerial == null) closedForSerial = accessory.serial
            if (closedForSerial == accessory.serial) return
            closedForSerial = null
        }
        if (!usb.hasPermission(accessory)) {
            Status.set(Status.State.Asking, "${accessory.manufacturer} ${accessory.model}")
            Status.say("使用許可を要求")
            askedAt = System.currentTimeMillis()
            // The system adds the result to this intent, so it must be mutable (and explicit).
            val pi = PendingIntent.getBroadcast(
                this, 0, Intent(ACTION_PERMISSION).setPackage(packageName),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            usb.requestPermission(accessory, pi)
            return
        }
        Status.set(Status.State.Opening, "${accessory.manufacturer} ${accessory.model}")
        LinkService.start(this, accessory)
    }

    private fun show() {
        receivedView.text = Status.bytes(Status.received.get())
        sentView.text = Status.bytes(Status.sent.get())
        val rev = Status.revision.get()
        if (rev == shown) return
        shown = rev
        val s = Status.state
        stateView.text = s.label
        dot.backgroundTintList = ColorStateList.valueOf(getColor(s.color))
        detailView.text = Status.detail
        detailView.visibility = if (Status.detail.isEmpty()) View.GONE else View.VISIBLE
        logView.text = Status.log()
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private companion object {
        const val ACTION_PERMISSION = "dev.capitata.aoalink.test.USB_PERMISSION"
    }
}
