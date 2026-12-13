package carlife.phone.sdk

import android.content.Context
import android.os.Handler
import android.os.Looper
import carlife.phone.transport.LanIface
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The phone advertises on a selected network and the head unit initiates TCP6. */
class WirelessTarget internal constructor(val network: LanIface, val name: String)

internal class WirelessSearch(@Suppress("UNUSED_PARAMETER") context: Context,
                              private val listener: DiscoveryListener) {
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "carlife-discovery").apply { isDaemon = true }
    }
    private var seen = emptySet<String>()
    private var closed = false
    fun start() {
        executor.scheduleWithFixedDelay({
            val networks = runCatching { LanIface.scan() }.getOrNull()
            main.post {
                if (closed) return@post
                if (networks == null) {
                    executor.shutdown()
                    listener.onUnavailable(Mode.WIRELESS)
                    return@post
                }
                val keys = networks.map { it.toString() }.toSet()
                for (lan in networks) if (!closed && lan.toString() !in seen)
                    listener.onWireless(WirelessTarget(lan, lan.name))
                seen = keys
            }
        }, 0, 2, TimeUnit.SECONDS)
        executor.schedule({ executor.shutdown() }, 15, TimeUnit.SECONDS)
    }
    fun close() {
        closed = true
        executor.shutdownNow()
    }
}
