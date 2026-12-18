package demo.consumer

import android.content.Context
import android.hardware.usb.UsbAccessory
import android.util.Log
import carlinkpro.sdk.AutoDiscovery as LinkDiscovery
import carlinkpro.sdk.DiscoveryListener as LinkDiscoveryListener
import carlinkpro.sdk.Listener as LinkListener
import carlinkpro.sdk.Mode as LinkMode
import carlinkpro.sdk.ProjectionSession as LinkSession
import carlinkpro.sdk.Routes as LinkRoutes
import carlife.phone.sdk.AutoDiscovery as LifeDiscovery
import carlife.phone.sdk.DiscoveryListener as LifeDiscoveryListener

/** QA-31: one app with both SDKs. Each discovery offers only its own head units; the app starts whichever answers. */
class BothSdks(context: Context, private val app: MainActivity) : AutoCloseable {
    private val linkRoutes = LinkRoutes({ null })
    private var link: LinkSession? = null
    private val life = LifeDiscovery(context, object : LifeDiscoveryListener {
        override fun onUsb(accessory: UsbAccessory, permitted: Boolean) { Log.i(MainActivity.TAG, "CarLife head unit") }
    }).start(wireless = false)
    private val linkDiscovery = LinkDiscovery(context, object : LinkDiscoveryListener {
        override fun onUsb(accessory: UsbAccessory, permitted: Boolean) { Log.i(MainActivity.TAG, "CarLink head unit") }
    }).start(wireless = false)

    fun debugLink(port: Int) {
        link = LinkSession(linkRoutes.debug(LinkMode.USB_DEBUGGING, port), object : LinkListener {}, 2).start()
    }

    override fun close() { link?.close(); life.close(); linkDiscovery.close() }
}
