package dev.capitata.aoalink.test

import android.app.Activity
import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Bundle

/**
 * Receives USB_ACCESSORY_ATTACHED, which Android delivers only to activities.
 *
 * It has no window (transparent theme, its own task, not in recents): it hands the
 * accessory to [LinkService] and closes at once, so whatever app is in front stays there.
 */
class AttachActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Status.say("USB_ACCESSORY_ATTACHED を受信（透明な画面）")
        @Suppress("DEPRECATION")
        val accessory: UsbAccessory? = intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
        if (accessory == null) {
            Status.say("USB_ACCESSORY_ATTACHED にアクセサリーの情報がありません")
        } else {
            LinkService.start(this, accessory)
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // singleInstance: a reconnect while this screen still exists arrives
        // here instead of onCreate, and must be handed over the same way.
        Status.say("USB_ACCESSORY_ATTACHED を受信（透明な画面）")
        @Suppress("DEPRECATION")
        val accessory: UsbAccessory? = intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
        if (accessory == null) {
            Status.say("USB_ACCESSORY_ATTACHED にアクセサリーの情報がありません")
        } else {
            LinkService.start(this, accessory)
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
