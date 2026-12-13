package carlife.phone.transport

import carlife.phone.CarLifeLogger
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** An IPv4 interface of a local network where the beacon goes: the phone's hotspot or the head unit's network. */
class LanIface(val name: String, val ip: Inet4Address, val prefix: Int, val broadcast: Inet4Address) {
    /** True when [a] is in this interface's subnet (head unit sockets are accepted from there). */
    fun contains(a: InetAddress): Boolean {
        if (a !is Inet4Address) return false
        val mask = if (prefix == 0) 0 else -1 shl (32 - prefix)
        return (toInt(a) and mask) == (toInt(ip) and mask)
    }

    /** Hosts of the subnet without our own address, the network and the broadcast address; only /24 to /30. */
    fun hosts(): List<Inet4Address> {
        if (prefix < 24 || prefix > 30) return emptyList()
        val mask = -1 shl (32 - prefix)
        val net = toInt(ip) and mask
        val n = 1 shl (32 - prefix)
        val me = toInt(ip)
        return (1 until n - 1).map { net + it }.filter { it != me }.map { fromInt(it) }
    }

    override fun toString() = "$name ${ip.hostAddress}/$prefix"

    companion object {
        fun toInt(a: Inet4Address): Int = a.address.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) }

        fun fromInt(v: Int): Inet4Address = InetAddress.getByAddress(
            byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte()),
        ) as Inet4Address

        private val EXCLUDED_PREFIXES =
            listOf("rmnet", "ccmni", "lo", "dummy", "tun", "ppp", "p2p", "ip6tnl", "sit", "v4-", "clat")

        /**
         * Whether an interface may carry the beacon: not mobile data (rmnet, ccmni), loopback, tunnels or dummies, and
         * not Wi-Fi Direct (p2p: the head unit finds the phone there by itself).
         */
        fun eligibleName(name: String): Boolean = EXCLUDED_PREFIXES.none { name.startsWith(it) }

        /**
         * Unicast sweeps go only to hotspot interfaces, never into the network the phone joined as a client (wlan0 on
         * most phones): a home network should not get a datagram to every host.
         */
        fun sweepName(name: String): Boolean = name != "wlan0"

        /** The eligible IPv4 interfaces with a broadcast address right now. */
        fun scan(): List<LanIface> {
            val out = ArrayList<LanIface>()
            for (ni in NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()) {
                try {
                    if (!ni.isUp || ni.isLoopback || !eligibleName(ni.name)) continue
                } catch (_: SocketException) {
                    continue
                }
                for (ia in ni.interfaceAddresses) {
                    val a = ia.address as? Inet4Address ?: continue
                    val b = ia.broadcast as? Inet4Address ?: continue
                    out += LanIface(ni.name, a, ia.networkPrefixLength.toInt(), b)
                }
            }
            return out
        }
    }
}

/** Bytes of hotspot discovery: the phone's beacon and the answer to a head unit probe. */
object BeaconCodec {
    const val BEACON_PORT = 7999
    const val PROBE_PORT = 8999

    /** What Baidu's phone app 8.6.7 sends (`ConnectManager.sendHotspotUdp`); the head unit only uses the sender address. */
    val BEACON: ByteArray = "CarlifeHost".toByteArray(Charsets.US_ASCII)

    /** Answer to a probe on UDP 8999 (an extension some head units use; Baidu's phone app has no such listener). */
    val READY: ByteArray = """{"carlifehost":"carlife","status":"ready"}""".toByteArray(Charsets.US_ASCII)

    /** A head unit probe: a datagram containing "carlifehost" (case-sensitive). */
    fun isProbe(data: ByteArray, len: Int): Boolean = String(data, 0, len, Charsets.ISO_8859_1).contains("carlifehost")
}

/**
 * Hotspot discovery for wireless CarLife when the phone shares its hotspot and the head unit joins it as a client.
 *
 * Every [intervalMs] the beacon "CarlifeHost" goes to UDP 7999 on the broadcast address of every eligible interface,
 * and every [sweepMs] as unicast to every host of the hotspot subnet (some head units miss broadcasts). A responder on
 * UDP 8999 answers probes. Run it until [Tcp6Listener.await] returns, then [stop] it.
 *
 * On Android, a phone that joined the head unit's own access point through `WifiNetworkSpecifier` should bind the
 * sockets to that network: pass [socketFactory] that calls `Network.bindSocket` and an [ifaces] list narrowed to that
 * network, and set [sweep] to false.
 */
class HotspotBeacon(
    private val ifaces: () -> List<LanIface> = { LanIface.scan() },
    private val intervalMs: Long = 2_000,
    private val sweepMs: Long = 12_000,
    private val beaconPort: Int = BeaconCodec.BEACON_PORT,
    private val probePort: Int = BeaconCodec.PROBE_PORT,
    private val sweep: Boolean = true,
    private val log: CarLifeLogger = CarLifeLogger.NONE,
    private val clock: () -> Long = ::monotonicMs,
    /** Called when the set of interfaces changes (hotspot switched on or off). */
    private val onIfaces: (List<LanIface>) -> Unit = {},
    /** Creates an unbound datagram socket; override to bind it to a specific network first. */
    private val socketFactory: () -> DatagramSocket = { DatagramSocket(null) },
) {
    private val running = AtomicBoolean(false)
    private var sender: Thread? = null
    private var responder: Thread? = null
    @Volatile private var probeSocket: DatagramSocket? = null
    @Volatile private var known: Set<String>? = null

    private val sentCount = AtomicLong()
    private val failedCount = AtomicLong()
    private val probeCount = AtomicLong()

    val sent: Long get() = sentCount.get()
    val failed: Long get() = failedCount.get()
    val probes: Long get() = probeCount.get()

    /** Actual port of the probe responder (tests bind 0); -1 until it is open. */
    val probePortBound: Int get() = probeSocket?.localPort ?: -1

    /** Subnets the beacon goes to now; use them as the peer filter of [Tcp6Listener]. */
    @Volatile var current: List<LanIface> = emptyList()
        private set

    fun start() {
        if (!running.compareAndSet(false, true)) return
        sender = Thread({ sendLoop() }, "carlife-beacon").apply { isDaemon = true; start() }
        responder = Thread({ probeLoop() }, "carlife-probe").apply { isDaemon = true; start() }
    }

    fun stop(why: String = "stopped") {
        if (!running.compareAndSet(true, false)) return
        probeSocket?.close()
        sender?.interrupt()
        log.info("beacon: stop ($why), sent ${sentCount.get()}, failed ${failedCount.get()}, probes ${probeCount.get()}")
    }

    private fun refresh(): List<LanIface> {
        val list = try {
            ifaces()
        } catch (e: Exception) {
            log.debug("beacon: interface scan failed: ${e.javaClass.simpleName}")
            current
        }
        val keys = list.map { it.toString() }.toSet()
        if (keys != known) {
            val was = known.orEmpty()
            for (k in keys - was) log.info("beacon: interface up $k")
            for (k in was - keys) log.info("beacon: interface down $k")
            if (keys.isEmpty()) log.info("beacon: no eligible interface (hotspot off?)")
            known = keys
            try {
                onIfaces(list)
            } catch (_: Exception) {
            }
        }
        current = list
        return list
    }

    private fun sendLoop() {
        val firstErr = HashSet<String>()
        var lastSweep = Long.MIN_VALUE / 2
        try {
            socketFactory().use { s ->
                s.broadcast = true
                if (!s.isBound) s.bind(InetSocketAddress(0))
                while (running.get()) {
                    val now = clock()
                    val list = refresh()
                    val sweepNow = sweep && now - lastSweep >= sweepMs
                    if (sweepNow) lastSweep = now
                    for (i in list) {
                        val targets = ArrayList<InetAddress>()
                        targets += i.broadcast
                        if (sweepNow && LanIface.sweepName(i.name)) targets += i.hosts()
                        for (t in targets) {
                            if (!running.get()) return
                            try {
                                s.send(DatagramPacket(BeaconCodec.BEACON, BeaconCodec.BEACON.size, t, beaconPort))
                                sentCount.incrementAndGet()
                            } catch (e: Exception) {
                                failedCount.incrementAndGet()
                                if (firstErr.add(i.name)) log.info("beacon: send on $i failed: ${e.javaClass.simpleName}: ${e.message}")
                            }
                        }
                    }
                    Thread.sleep(intervalMs)
                }
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            if (running.get()) log.error("beacon: sender stopped", e)
        }
    }

    private fun probeLoop() {
        try {
            val s = socketFactory()
            probeSocket = s
            s.reuseAddress = true
            s.bind(InetSocketAddress(probePort))
            log.debug("beacon: probe responder on UDP ${s.localPort}")
            val buf = ByteArray(1500)
            s.use {
                while (running.get()) {
                    val p = DatagramPacket(buf, buf.size)
                    try {
                        s.receive(p)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    probeCount.incrementAndGet()
                    if (!BeaconCodec.isProbe(p.data, p.length)) continue
                    try {
                        s.send(DatagramPacket(BeaconCodec.READY, BeaconCodec.READY.size, p.socketAddress))
                    } catch (e: Exception) {
                        log.debug("beacon: probe reply failed: ${e.javaClass.simpleName}")
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) log.error("beacon: probe responder on $probePort failed", e)
        }
    }
}
