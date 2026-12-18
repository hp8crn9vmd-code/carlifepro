package carlife.phone.sdk

import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import carlife.phone.protocol.TouchEvent
import carlife.phone.session.*
import carlife.phone.transport.*
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal fun accepts(accessory: UsbAccessory) =
    accessory.manufacturer == "Baidu" && accessory.model == "CarLife"

class Routes(private val config: SessionConfig, private val setupTimeoutMs: Long = 30000) {
    init { require(setupTimeoutMs in 100..120000) }

    fun usb(manager: UsbManager, accessory: UsbAccessory): Endpoint {
        require(accepts(accessory))
        return endpoint(Mode.USB_ONLY) {
            if (!manager.hasPermission(accessory)) throw SecurityException()
            val fd = manager.openAccessory(accessory) ?: throw IOException()
            try {
                StreamTransport(FileInputStream(fd.fileDescriptor), FileOutputStream(fd.fileDescriptor),
                    closeAction = { fd.close() })
            } catch (e: Exception) { fd.close(); throw e }
        }
    }

    /** Authorized reverse tunnel to a CarLife outer-header stream peer. */
    fun debug(mode: Mode, port: Int): Endpoint {
        require(mode == Mode.USB_DEBUGGING || mode == Mode.WIRELESS_DEBUGGING)
        require(port in 1..65535)
        return endpoint(mode) {
            val socket = it.tunnel(port)
            StreamTransport(socket.getInputStream(), socket.getOutputStream(), TransportKind.TCP_STREAM,
                closeAction = { socket.close() })
        }
    }

    fun wireless(local: Inet4Address, peer: Inet4Address): Endpoint {
        require(!peer.isAnyLocalAddress && !peer.isMulticastAddress)
        return listen(local, null) { it == peer }
    }

    /** Advertise on one approved LAN. No address sweep. Approval runs on an accept thread. */
    fun wireless(network: LanIface, approve: (Inet4Address) -> Boolean) =
        listen(network.ip, network) { network.contains(it) && approve(it) }

    fun wireless(target: WirelessTarget, approve: (Inet4Address) -> Boolean) =
        wireless(target.network, approve)

    private fun listen(local: Inet4Address, network: LanIface?, allow: (Inet4Address) -> Boolean): Endpoint {
        require(!local.isAnyLocalAddress && !local.isMulticastAddress)
        return endpoint(Mode.WIRELESS) { run ->
            val listener = Tcp6Listener(local, peerOk = { address ->
                address is Inet4Address && runCatching { allow(address) }.getOrDefault(false)
            }).open()
            run.own { listener.abort() }
            val beacon = network?.let { lan ->
                HotspotBeacon(ifaces = { listOf(lan) }, sweep = false).also { beacon ->
                    run.own { beacon.stop() }
                    beacon.start()
                }
            }
            try { listener.await(setupTimeoutMs) }
            catch (_: LinkSetupException) { throw java.net.SocketTimeoutException() }
            finally { beacon?.stop() }
        }
    }

    internal fun endpoint(mode: Mode, open: (Attempt) -> Transport) = Endpoint(mode) { run ->
        val transport = open(run)
        run.own { transport.close() }
        val adapter = Adapter(run)
        val session = CarLifeSession(transport, config, adapter)
        adapter.session = session
        run.own { synchronized(session) { session.close() } }
        run.phase(Phase.NEGOTIATING)
        synchronized(session) {
            if (!run.active) return@Endpoint Reason.CANCELLED
            session.start()
        }
        try {
            // A greeting alone does not establish a projection. Bound both stages independently.
            for (stage in listOf(adapter.connected, adapter.playingReady)) {
                CompletableFuture.anyOf(stage, adapter.end).get(setupTimeoutMs, TimeUnit.MILLISECONDS)
            }
            adapter.end.get()
        } catch (_: TimeoutException) { adapter.end.getNow(Reason.TIMEOUT) }
    }
}

private class Adapter(private val run: Attempt) : SessionListener {
    lateinit var session: CarLifeSession
    val connected = CompletableFuture<Unit>()
    val playingReady = CompletableFuture<Unit>()
    val end = CompletableFuture<Reason>()
    private var video: VideoConfig? = null
    private var playing = false
    private var stalled = false
    private var link: Int? = null
    private var audioRate = 0

    override fun onConnected(major: Int, minor: Int) {
        connected.complete(Unit)
        run.phase(Phase.CONNECTED)
    }
    override fun onAuthenticationResult(ok: Boolean?) {
        if (ok == false && end.complete(Reason.REJECTED)) session.close()
    }
    override fun onClosed(reason: String, byHeadUnit: Boolean) {
        end.complete(when {
            !byHeadUnit -> Reason.CANCELLED
            reason == "the head unit sent MD_EXIT" -> Reason.DISCONNECTED
            else -> Reason.LOST
        })
    }
    override fun onVideoConfig(config: VideoConfig) { video = config; refresh() }
    override fun onVideoStart() { playing = true; refresh() }
    override fun onVideoPause() { playing = false; refresh() }
    override fun onVideoStall(stalled: Boolean) { this.stalled = stalled; refresh() }
    override fun onFrameRateChange(fps: Int) { video = video?.copy(encoderFps = fps); refresh() }
    override fun onBitrateCeiling(bitrate: Int, reason: String) {
        video = video?.copy(bitrate = bitrate)
        refresh()
    }
    override fun onLinkBitrate(bitrate: Int) = applyLink(bitrate)

    @Synchronized private fun applyLink(bitrate: Int) {
        link = bitrate
        run.output?.let { it.targetBitrate = minOf(it.format.bitrate, bitrate) }
    }
    override fun onHeadUnitIdentified(profile: HeadUnitProfile) { refresh() }
    override fun onKeyFrameRequest() = run.signal { onKeyFrameRequest() }
    override fun onHardKey(code: Int) {
        if (!end.isDone && connected.isDone) run.signal { onKey(code, null, 0) }
    }
    override fun onTouch(event: TouchEvent) {
        if (end.isDone || run.output == null) return
        val cfg = video ?: return
        val points = mutableListOf(Point(0, event.x, event.y))
        if (event.fingers > 1) points.add(Point(1, event.px, event.py))
        run.signal { onTouch(Touch(event.action, cfg.width, cfg.height, points, event.gesture)) }
    }

    @Synchronized private fun refresh() {
        val cfg = video ?: return
        if (!playing || stalled || end.isDone) {
            if (run.output != null) run.pause()
            return
        }
        val rate = session.profile.musicSampleRate ?: 48000
        val format = Format(cfg.width, cfg.height, cfg.encoderFps, cfg.bitrate, Avc.BASELINE, Audio.PCM16_LE, rate)
        if (format == run.output?.format) return
        playingReady.complete(Unit)
        val output = Output(format, run, session::setCodecConfig, { data, _, key ->
            !end.isDone && session.sendVideoFrame(data, key)
        }, { packet, _ -> !end.isDone && sendPcm(rate, packet) })
        link?.let { output.targetBitrate = minOf(format.bitrate, it) }
        run.publish(output)
    }

    @Synchronized private fun sendPcm(rate: Int, packet: ByteArray): Boolean {
        if (audioRate != rate) {
            if (!session.audioInit(AudioStream.MEDIA, rate, 2)) return false
            audioRate = rate
        }
        return session.audioData(AudioStream.MEDIA, packet)
    }
}
