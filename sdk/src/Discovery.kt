package carlife.phone.sdk

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Looper

interface DiscoveryListener {
    fun onUsb(accessory: UsbAccessory, permitted: Boolean) {}
    fun onDetached(accessory: UsbAccessory) {}
    fun onWireless(target: WirelessTarget) {}
    fun onUnavailable(mode: Mode) {}
}

/** Main-thread, one discovery window. Results are candidates only. */
class AutoDiscovery(context: Context, private val listener: DiscoveryListener) : AutoCloseable {
    private val app = context.applicationContext
    private val manager = app.getSystemService(UsbManager::class.java)
    private val radio = WirelessSearch(app, listener)
    private var started = false
    private var registered = false
    private var closed = false
    private var seen = emptyMap<UsbAccessory, Boolean>()
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { if (!closed) refreshUsb() }
    }

    fun start(wireless: Boolean = true): AutoDiscovery {
        check(Looper.myLooper() == Looper.getMainLooper() && !started && !closed)
        started = true
        val filter = IntentFilter(UsbManager.ACTION_USB_ACCESSORY_ATTACHED).apply {
            addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else app.registerReceiver(receiver, filter)
            registered = true
            refreshUsb()
            if (wireless && !closed) radio.start()
            return this
        } catch (e: Exception) { close(); throw e }
    }

    /** Re-read system state, including after a host Activity receives an attach intent or permission result. */
    fun refreshUsb() {
        check(Looper.myLooper() == Looper.getMainLooper() && started && !closed)
        val now = try {
            val usb = manager ?: return listener.onUnavailable(Mode.USB_ONLY)
            usb.accessoryList.orEmpty().filter(::accepts).associateWith { usb.hasPermission(it) }
        } catch (_: SecurityException) { return listener.onUnavailable(Mode.USB_ONLY) }
        val old = seen
        seen = now
        for (item in old.keys - now.keys) if (!closed) listener.onDetached(item)
        for ((item, allowed) in now) if (!closed && old[item] != allowed) listener.onUsb(item, allowed)
    }

    override fun close() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (closed) return
        closed = true
        seen = emptyMap()
        try { if (registered) app.unregisterReceiver(receiver) } finally { radio.close() }
    }
}
