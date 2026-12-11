package dev.capitata.aoalink

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Calls [onDetach] once, on the main thread, when [accessory] is gone: on Android's
 * `ACTION_USB_ACCESSORY_DETACHED` broadcast, or when the accessory is no longer in
 * `UsbManager.getAccessoryList()` (checked every [pollMs], in case the broadcast is missed).
 *
 * Close the accessory's descriptor (the [AccessoryLink]) in [onDetach]. A read on it may not
 * return when the cable is pulled, and while the descriptor stays open Android does not enter
 * accessory mode again: the next start request from a PC is ignored (seen on a Pixel 7a,
 * Android 17). Closing it also ends the blocked read with an [java.io.IOException].
 *
 * Close the watcher when the link is no longer needed.
 */
class DetachWatcher(
    context: Context,
    private val accessory: UsbAccessory,
    private val pollMs: Long = 2000,
    private val onDetach: () -> Unit,
) : Closeable {
    private val app = context.applicationContext
    private val usb = app.getSystemService(Context.USB_SERVICE) as UsbManager
    private val main = Handler(Looper.getMainLooper())
    private val fired = AtomicBoolean(false)

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            @Suppress("DEPRECATION")
            val gone: UsbAccessory? = intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
            if (gone == null || sameAccessory(gone, accessory)) fire()
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            if (usb.accessoryList?.any { sameAccessory(it, accessory) } == true) main.postDelayed(this, pollMs) else fire()
        }
    }

    /** True once the accessory was seen gone. */
    val detached: Boolean get() = fired.get()

    init {
        val filter = IntentFilter(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
        // A receiver that is not exported still gets broadcasts from the system.
        if (Build.VERSION.SDK_INT >= 33) {
            app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            app.registerReceiver(receiver, filter)
        }
        main.postDelayed(poll, pollMs)
    }

    private fun fire() {
        if (!fired.compareAndSet(false, true)) return
        main.removeCallbacks(poll)
        if (Looper.myLooper() == Looper.getMainLooper()) onDetach() else main.post(onDetach)
    }

    override fun close() {
        main.removeCallbacks(poll)
        try {
            app.unregisterReceiver(receiver)
        } catch (_: IllegalArgumentException) {
            // Already unregistered.
        }
    }
}

/**
 * Whether two [UsbAccessory] objects describe the same accessory. Use this instead of `==`:
 * `UsbAccessory.equals` reads the serial number, which throws [SecurityException] once the
 * app has lost access, for example when the accessory was just detached. Only one accessory
 * can be connected at a time, so the strings without the serial number are enough.
 */
fun sameAccessory(a: UsbAccessory, b: UsbAccessory): Boolean =
    a.manufacturer == b.manufacturer && a.model == b.model && a.version == b.version &&
        a.description == b.description && a.uri == b.uri
