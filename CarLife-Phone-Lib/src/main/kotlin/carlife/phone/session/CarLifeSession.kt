package carlife.phone.session

import carlife.phone.CarLifeLogger
import carlife.phone.protocol.BtPairInfo
import carlife.phone.protocol.Channel
import carlife.phone.protocol.CmdMsg
import carlife.phone.protocol.DataReassembler
import carlife.phone.protocol.FeatureConfig
import carlife.phone.protocol.HardKey
import carlife.phone.protocol.HeadUnitInfo
import carlife.phone.protocol.MediaInfo
import carlife.phone.protocol.Module
import carlife.phone.protocol.MsgType
import carlife.phone.protocol.Msgs
import carlife.phone.protocol.NaviField6
import carlife.phone.protocol.NaviTurn
import carlife.phone.protocol.PbReader
import carlife.phone.protocol.PbText
import carlife.phone.protocol.PbWriter
import carlife.phone.protocol.RoadName
import carlife.phone.protocol.StatisticInfo
import carlife.phone.protocol.Subscription
import carlife.phone.protocol.Telemetry
import carlife.phone.protocol.TouchEvent
import carlife.phone.protocol.Wire
import carlife.phone.security.ContentCrypto
import carlife.phone.security.HuAuth
import carlife.phone.transport.Transport
import carlife.phone.transport.TransportKind
import carlife.phone.transport.monotonicMs
import carlife.phone.video.AnnexB
import carlife.phone.video.IdrBitrateCeiling
import carlife.phone.video.IdrCeilingCut
import carlife.phone.video.LinkBitrate
import carlife.phone.video.IdrSizeGuard
import carlife.phone.video.IdrThrottle
import carlife.phone.video.VideoPlan
import carlife.phone.video.VideoQueueLimit
import carlife.phone.video.WriteStallGuard
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The phone side of one CarLife connection: handshake, authentication, optional content encryption, video, audio,
 * touch, metadata and the head unit workarounds, over any [Transport].
 *
 * Usage: create it with a transport and a [SessionListener], call [start], feed encoded H.264 to [sendVideoFrame] after
 * [SessionListener.onVideoStart], PCM to [audioData], and [close] it at the end. The phone never starts the
 * conversation: it waits for HU_PROTOCOL_VERSION and answers like the Baidu CarLife 8.6.7 phone app.
 *
 * All public methods are thread-safe and do not block (except [closeByUser], up to [GOODBYE_WAIT_MS]).
 */
class CarLifeSession(
    private val transport: Transport,
    private val config: SessionConfig,
    private val listener: SessionListener = object : SessionListener {},
    private val log: CarLifeLogger = CarLifeLogger.NONE,
    /** Monotonic milliseconds. */
    private val clock: () -> Long = ::monotonicMs,
    /** Wall clock in milliseconds: audio and video timestamps on the wire are derived from it, as Baidu does. */
    private val wallClock: () -> Long = System::currentTimeMillis,
) {
    /** What is known about the head unit; filled during the handshake. */
    val profile = HeadUnitProfile()

    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val sched: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "carlife-session").apply { isDaemon = true }
    }
    private val t0 = clock()
    private val crypto = ContentCrypto { log.info(it) }
    private val handshake = ProtocolHandshake(config.screenOn) { config.deviceInfo }
    private val vrReassembler = DataReassembler()

    // ---- handshake state (reader thread, read anywhere) ----
    @Volatile private var matchSent = false
    @Volatile private var mdInfoKey = ""
    @Volatile private var encryptionNeeded: Boolean? = null
    @Volatile private var featureItems: List<Pair<String, Int>>? = null
    @Volatile private var lastHuTheme: Int? = null
    private var mobisApplied = false
    private var mobisMicScheduled = false
    private var announcedCeiling: Int? = null
    private var lastLaunchPhoneMs = NEVER

    // ---- module status ----
    private val moduleLock = Any()
    private val moduleStatuses = HashMap<Int, Int>()
    @Volatile private var lastOwnVrOnMs = NEVER

    // ---- subscriptions: CarLife's music subscription starts enabled, navigation does not ----
    @Volatile private var naviOn = false
    @Volatile private var musicOn = config.musicMetadata

    // ---- calls ----
    private val callLock = Any()
    private var callState = CallState.IDLE

    // ---- video (guarded by videoLock) ----
    private val videoLock = Any()
    @Volatile private var videoInited = false
    @Volatile private var videoStarted = false
    @Volatile private var paused = false
    private var width = 0
    private var height = 0
    private var fps = VideoPlan.DEFAULT_FPS
    private var csd: ByteArray? = null
    private var csdPending = true
    private var lastVideoTx = NEVER
    private var framesSent = 0L
    private var keyFramesSent = 0L
    /** Under videoLock: a key frame was refused and no new request could be sent for it (throttled). */
    private var keyFrameLost = false
    private var framesDropped = 0L
    private var heartbeats = 0L
    private var overflows = 0L
    private var oversizeLogged = false
    private val idrThrottle = IdrThrottle()
    private val mobisCeiling = IdrBitrateCeiling(HeadUnitProfile.MOBIS_BITRATE)
    private var idrCut: IdrCeilingCut? = null
    private val linkBitrate = LinkBitrate()
    private val audioLock = Any()
    private val touchLock = Any()
    private var fingersDown = 0
    private var lastTouch: TouchEvent? = null
    private var idrSizeGuard: IdrSizeGuard? = null
    private val stallGuard = WriteStallGuard(config.writeStallMs.coerceAtLeast(1))

    // ---- metadata ----
    private val progressLock = Any()
    private var lastProgressPos: Int? = null
    private var lastProgressMs = NEVER
    @Volatile private var mediaInfoSerial = 0L
    @Volatile private var artLimitLogged = false

    @Volatile private var goodbyeWritten: CountDownLatch? = null

    // ---------------- lifecycle ----------------

    /** Starts the transport and the session timers. Call once. */
    fun start() {
        check(started.compareAndSet(false, true)) { "session already started" }
        profile.wireless = transport.kind == TransportKind.WIFI_TCP6
        log.info("session: start on ${transport.kind.label} (${transport.label}), waiting for HU_PROTOCOL_VERSION")
        transport.start(::dispatch, ::onWritten) { reason -> closeInternal(reason, byHeadUnit = true) }
        every(KEEPALIVE_POLL_MS, KEEPALIVE_POLL_MS) { keepalive() }
        every(LINK_BITRATE_POLL_MS, LINK_BITRATE_POLL_MS) { linkBitrateTick() }
        if (config.writeStallMs > 0) every(1000L, WriteStallGuard.POLL_MS) { checkWriteStall() }
        every(1000L, 1000L) { silenceCheck() }
    }

    /** Closes the session without telling the head unit (for example when the link is already gone). */
    fun close(reason: String = "closed by the app") = closeInternal(reason, byHeadUnit = false)

    /**
     * Ends the session on the user's request. Like Baidu's phone app, the head unit first gets MD_MANUAL_DISCONNECT, so
     * it treats the end as intentional rather than as a lost link. Waits at most [GOODBYE_WAIT_MS] for that write.
     */
    fun closeByUser(reason: String = "closed by the user") {
        if (closed.get()) return
        if (matchSent) {
            val written = CountDownLatch(1)
            goodbyeWritten = written
            sendCmd(MsgType.MD_MANUAL_DISCONNECT, null)
            val ok = try {
                written.await(GOODBYE_WAIT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            log.info("session: MD_MANUAL_DISCONNECT ${if (ok) "written" else "not written within $GOODBYE_WAIT_MS ms"}")
        }
        close(reason)
    }

    private fun closeInternal(reason: String, byHeadUnit: Boolean) {
        if (!closed.compareAndSet(false, true)) return
        log.info("session: closed ($reason); ${statsLine()}")
        try {
            sched.shutdownNow()
        } catch (_: Exception) {
        }
        transport.close()
        crypto.reset()
        cancelTouch()
        tell("onClosed") { listener.onClosed(reason, byHeadUnit) }
    }

    val isClosed: Boolean get() = closed.get()

    /** HU_PROTOCOL_VERSION was answered. */
    val isConnected: Boolean get() = matchSent

    /** Video was started and is not paused. */
    val isVideoActive: Boolean get() = videoStarted && !paused

    val encryptionActive: Boolean get() = crypto.active

    /** The head unit is subscribed to navigation data ([sendNaviTurn] sends). */
    val navigationSubscribed: Boolean get() = naviOn

    /** The head unit is subscribed to music data ([sendMediaInfo], [sendMediaProgress] send). */
    val musicSubscribed: Boolean get() = musicOn

    /** Counters for diagnostics. */
    data class Stats(
        val framesSent: Long,
        val keyFramesSent: Long,
        val framesDropped: Long,
        val heartbeats: Long,
        val overflows: Long,
        val rxBytes: Long,
        val queuedVideoFrames: Int,
        val queuedVideoBytes: Long,
        val drainBytesPerSec: Double,
        val writeStalls: Int,
        val framingLost: Int,
        val framingRecovered: Int,
    )

    fun stats(): Stats = synchronized(videoLock) {
        Stats(
            framesSent, keyFramesSent, framesDropped, heartbeats, overflows, transport.rxBytes,
            transport.queuedVideoFrames, transport.queuedVideoBytes, transport.drainBytesPerSec, stallGuard.stalls,
            transport.framingLost, transport.framingRecovered,
        )
    }

    private fun statsLine(): String = stats().let {
        "video frames ${it.framesSent} (key ${it.keyFramesSent}), dropped ${it.framesDropped}, heartbeats ${it.heartbeats}, " +
            "overflows ${it.overflows}, received ${it.rxBytes} B, head unit: $profile"
    }

    // ---------------- inbound ----------------

    private fun dispatch(chan: Int, inner: ByteArray) {
        if (closed.get()) return
        if (Channel.isCmdStyle(chan)) {
            val m = crypto.decodeCommand(inner)
            if (m == null) {
                log.debug("RX ${Channel.name(chan)}: message shorter than its header (${inner.size} B)")
                return
            }
            if (chan == Channel.CMD) {
                logRx(m)
                onCmd(m)
            } else {
                onTouch(m)
            }
            return
        }
        val whole = if (chan == Channel.VR) vrReassembler.feed(inner) ?: return else inner
        if (chan == Channel.VR && vrReassembler.assembled == 1 && whole !== inner) {
            log.info("RX VR: the head unit splits messages into ${vrReassembler.firstFragment}-byte pieces; reassembling")
        }
        val m = Wire.parseData(whole) ?: return
        if (chan == Channel.VR && m.type == MsgType.VR_MIC_DATA) {
            if (!m.truncated && m.data.isNotEmpty()) tell("onMicData") { listener.onMicData(m.data) }
            return
        }
        log.debug("RX ${Channel.name(chan)} ${MsgType.name(m.type)} ${m.data.size} B")
    }

    private fun logRx(m: CmdMsg) {
        when (m.type) {
            // Position and speed are personal data: never logged.
            MsgType.CAR_GPS, MsgType.CAR_VELOCITY, MsgType.CAR_GYROSCOPE, MsgType.CAR_ACCELERATION -> return
        }
        val body = if (m.body.isEmpty()) "" else " " + PbText.render(m.type, m.body)
        val note = if (m.truncated) " [truncated, declared ${m.declaredLength}]" else ""
        log.debug("RX CMD ${MsgType.name(m.type)} ${MsgType.hex(m.type)}$body$note")
    }

    private fun onCmd(m: CmdMsg) {
        when (m.type) {
            MsgType.HU_PROTOCOL_VERSION -> onProtocolVersion(m)
            MsgType.HU_INFO -> {
                HeadUnitInfo.parse(m.body)?.let { profile.info = it }
                log.info("head unit info: ${profile.info}")
                onIdentityChanged()
            }
            MsgType.STATISTIC_INFO -> {
                StatisticInfo.parse(m.body)?.let { profile.statistic = it }
                log.info("head unit statistics: ${profile.statistic}")
                onIdentityChanged()
                scheduleMobisMic()
                for (c in Handshake.onStatisticInfo(config.featureConfigRequest)) sendCmd(c.type, c.body)
            }
            MsgType.HU_AUTHEN_REQUEST -> onAuthenRequest(m)
            MsgType.HU_AUTHEN_RESULT -> {
                val ok = PbReader.parse(m.body)?.let { PbReader.bool(it, 1) }
                log.info("authentication result: $ok")
                tell("onAuthenticationResult") { listener.onAuthenticationResult(ok) }
            }
            MsgType.HU_FEATURE_CONFIG_RESPONSE -> onFeatureConfig(m)
            MsgType.BT_START_IDENTIFY_REQ -> {
                // Baidu answers status 0 with the head unit's address when there is no HFP link yet; only Mobis CCNC
                // is known to need it, other head units run without an answer.
                val address = PbReader.parse(m.body)?.let { PbReader.str(it, 1) }
                if (profile.mobisCcnc && !address.isNullOrEmpty()) {
                    sendCmd(MsgType.BT_IDENTIFY_RESULT_IND, Msgs.btIdentifyResult(0, address))
                }
            }
            MsgType.HU_BT_PAIR_INFO -> {
                BtPairInfo.parse(m.body)?.let { info -> tell("onBtPairInfo") { listener.onBtPairInfo(info) } }
                val phone = query("phoneBluetooth") { listener.phoneBluetooth() } ?: PhoneBluetooth("", "")
                sendCmd(MsgType.MD_BT_PAIR_INFO, Msgs.btPairInfo(phone.address, phone.name, status = 1))
            }
            MsgType.CARLIFE_DATA_SUBSCRIBE -> {
                val done = Msgs.subscribeDone(m.body, config.navigationMetadata, config.musicMetadata)
                if (done == null) log.info("CARLIFE_DATA_SUBSCRIBE did not parse; not answering (as Baidu)")
                else sendCmd(MsgType.CARLIFE_DATA_SUBSCRIBE_DONE, done)
            }
            MsgType.CARLIFE_DATA_SUBSCRIBE_START, MsgType.CARLIFE_DATA_SUBSCRIBE_STOP -> {
                val on = m.type == MsgType.CARLIFE_DATA_SUBSCRIBE_START
                val ids = Msgs.subscribeIds(m.body)
                if (Subscription.NAVIGATION in ids) naviOn = on && config.navigationMetadata
                if (Subscription.MUSIC in ids) {
                    musicOn = on && config.musicMetadata
                    synchronized(progressLock) { lastProgressPos = null }
                }
                log.info("subscription ${if (on) "start" else "stop"} $ids: navigation=$naviOn music=$musicOn")
                tell("onSubscriptionChanged") { listener.onSubscriptionChanged(naviOn, musicOn) }
            }
            MsgType.VIDEO_ENCODER_JPEG -> sendCmd(MsgType.VIDEO_ENCODER_JPEG_ACK, null) // H.264 is sent all the same
            MsgType.REQUEST_MD_THEME_STATE -> {
                val mode = query("themeMode") { listener.themeMode() } ?: lastHuTheme ?: config.themeMode
                sendCmd(MsgType.RESPONSE_MD_THEME_STATE, Msgs.themeState(mode))
            }
            MsgType.CHANGE_MD_THEME -> PbReader.parse(m.body)?.let { PbReader.int(it, 1) }?.let { mode ->
                lastHuTheme = mode
                tell("onThemeChange") { listener.onThemeChange(mode) }
            }
            MsgType.HU_RSA_PUBLIC_KEY_RESPONSE -> {
                if (!m.truncated && crypto.negotiating && !crypto.hasPendingKey) {
                    val publicKey = PbReader.parse(m.body)?.let { PbReader.str(it, 1) }
                    val request = publicKey?.let(crypto::aesKeyRequest)
                    if (request == null) {
                        log.info("encryption: invalid public key from the head unit")
                    } else {
                        crypto.armIncoming()
                        sendCmd(MsgType.MD_AES_KEY_SEND_REQUEST, PbWriter().string(1, request).toByteArray())
                    }
                }
            }
            MsgType.HU_AES_REC_RESPONSE -> {
                if (!m.truncated && crypto.enableOutgoing { sendCmd(MsgType.MD_ENCRYPT_READY, null) }) {
                    log.info("encryption: active")
                    tell("onEncryptionActive") { listener.onEncryptionActive() }
                    if (videoStarted) requestKeyFrame()
                }
            }
            MsgType.VIDEO_ENCODER_INIT -> onVideoInit(m)
            MsgType.VIDEO_ENCODER_START -> onVideoStart()
            MsgType.GO_TO_FOREGROUND -> if (videoInited) {
                onVideoStart()
                sendCmd(MsgType.FOREGROUND, null)
            }
            MsgType.VEHICLE_FOREGROUND -> {
                tell("onVehicleForeground") { listener.onVehicleForeground(true) }
                if (videoInited && paused) onVideoStart()
            }
            MsgType.VEHICLE_BACKGROUND -> tell("onVehicleForeground") { listener.onVehicleForeground(false) }
            MsgType.VIDEO_ENCODER_PAUSE -> onVideoPause()
            MsgType.VIDEO_ENCODER_RESET -> {
                val stale = synchronized(videoLock) {
                    csdPending = true // in the same step as the drop: no P frame may slip in between
                    keyFrameLost = false
                    transport.dropQueuedVideo()
                }
                log.info("video: RESET, requesting a key frame${staleNote(stale)}")
                tell("onKeyFrameRequest") { listener.onKeyFrameRequest() }
            }
            MsgType.VIDEO_ENCODER_FRAME_RATE_CHANGE -> onFrameRateChange(m)
            MsgType.MODULE_CONTROL -> onModuleControl(m)
            MsgType.BT_HFP_INDICATION -> PbReader.parse(m.body)?.let { PbReader.int(it, 1) }?.let { state ->
                tell("onBtHfpIndication") { listener.onBtHfpIndication(state) }
            }
            MsgType.BT_HFP_CONNECTION -> PbReader.parse(m.body)?.let { PbReader.int(it, 1) }?.let { state ->
                tell("onBtHfpConnection") { listener.onBtHfpConnection(state) }
            }
            MsgType.MD_EXIT -> closeInternal("the head unit sent MD_EXIT", byHeadUnit = true)
            MsgType.HU_GEAR_INFO -> if (!m.truncated) Telemetry.parseGear(m.body)?.let { gear ->
                tell("onGear") { listener.onGear(gear) }
            }
            MsgType.CAR_GPS -> if (!m.truncated) Telemetry.parseGps(m.body)?.let { gps ->
                tell("onCarGps") { listener.onCarGps(gps) }
            }
            MsgType.CAR_VELOCITY -> if (!m.truncated) Telemetry.parseSpeed(m.body)?.let { speed ->
                tell("onCarSpeed") { listener.onCarSpeed(speed) }
            }
            MsgType.PAUSE_MEDIA -> tell("onPauseMedia") { listener.onPauseMedia() }
            MsgType.LAUNCH_MODE_NORMAL, MsgType.LAUNCH_MODE_PHONE, MsgType.LAUNCH_MODE_MAP, MsgType.LAUNCH_MODE_MUSIC ->
                onLaunchMode(m.type)
            else -> tell("onCommand") { listener.onCommand(m.type, m.body) }
        }
    }

    private fun onProtocolVersion(m: CmdMsg) {
        val reply = handshake.accept(m)
        if (reply == null) {
            log.info("HU_PROTOCOL_VERSION invalid or different from the accepted ${handshake.major}.${handshake.minor}; ignored")
            return
        }
        if (reply.repeated) {
            // A head unit can restart its CarLife client while the link stays open: greet again, keep the video.
            log.info("repeated HU_PROTOCOL_VERSION ${reply.major}.${reply.minor}: sending the initial batch again")
            for (c in reply.commands) sendCmd(c.type, c.body)
            return
        }
        profile.protocolMajor = reply.major
        profile.protocolMinor = reply.minor
        mdInfoKey = reply.mdInfoKey
        matchSent = true
        log.info("head unit protocol ${reply.major}.${reply.minor}: initial batch sent")
        for (c in reply.commands) sendCmd(c.type, c.body)
        schedule(Handshake.MODULE_STATUS_DELAY_MS) {
            synchronized(moduleLock) {
                val cmd = Handshake.moduleStatus(reply.major, moduleStatuses)
                sendCmd(cmd.type, cmd.body)
            }
        }
        if (config.contentEncryption) {
            schedule(Handshake.CONTENT_ENCRYPTION_PROBE_MS) {
                if (!videoInited && !videoStarted && encryptionNeeded != false) {
                    log.info("encryption: no VIDEO_ENCODER_INIT ${Handshake.CONTENT_ENCRYPTION_PROBE_MS} ms after the handshake, probing")
                    requestContentEncryption()
                }
            }
        }
        tell("onConnected") { listener.onConnected(reply.major, reply.minor) }
    }

    private fun onAuthenRequest(m: CmdMsg) {
        val random = PbReader.parse(m.body)?.firstOrNull { it.number == 1 && it.wire == 2 }?.data?.toString(Charsets.UTF_8)
        // Baidu's app throws on a value without "2.0;" and "_" and sends nothing; Mobis CCNC ("1") expects that silence.
        // Other head units accept the RSA answer.
        val silent = random != null && profile.mobisCcnc && HuAuth.baiduStaysSilent(random)
        val answer = if (random == null || silent) null else try {
            HuAuth.encryptValue(random, mdInfoKey)
        } catch (e: Exception) {
            log.error("authentication response", e)
            null
        }
        val variant = when {
            random == null -> "no random value"
            HuAuth.isV2Branch(random) -> "2.0"
            else -> "RSA"
        }
        if (answer == null) {
            log.info("HU_AUTHEN_REQUEST ($variant): not answering${if (silent) " (Mobis CCNC, as Baidu)" else ""}")
            return
        }
        log.info("HU_AUTHEN_REQUEST ($variant): answering")
        sendCmd(MsgType.MD_AUTHEN_RESPONSE, Msgs.authenResponse(answer))
    }

    private fun onFeatureConfig(m: CmdMsg) {
        val fc = FeatureConfig.parse(m.body)
        if (fc == null) {
            log.info("HU_FEATURE_CONFIG_RESPONSE did not parse (${m.body.size} B)")
            return
        }
        profile.features = fc
        featureItems = fc.items
        log.info("head unit features: $fc")
        // Baidu FeatureConfigManager: VOICE_MIC -> MODULE_STATUS {moduleID 6, statusID value} right away.
        val voiceMic = fc.value(FeatureConfig.VOICE_MIC)
        if (profile.mobisCcnc && voiceMic != null) sendModuleStatus(Module.MIC, voiceMic)
        val enc = fc.value(FeatureConfig.CONTENT_ENCRYPTION)
        if (enc != null && config.contentEncryption) encryptionNeeded = enc == 1
        tell("onFeatureConfig") { listener.onFeatureConfig(fc) }
        if (enc == 1 && config.contentEncryption) requestContentEncryption()
    }

    private fun requestContentEncryption() {
        if (closed.get() || !crypto.beginNegotiation()) return
        log.info("encryption: requesting the head unit's public key")
        sendCmd(MsgType.MD_RSA_PUBLIC_KEY_REQUEST, null)
    }

    /** HU_INFO or STATISTIC_INFO arrived: apply the workarounds that must act before the video starts. */
    private fun onIdentityChanged() {
        if (profile.mobisCcnc && !mobisApplied) {
            mobisApplied = true
            transport.setWholeWrites(true)
            log.info("Mobis CCNC: whole AOA writes, empty VIDEO_DATA after ${HeadUnitProfile.MOBIS_KEEPALIVE_MS} ms without video")
        }
        val quirks = profile.quirks()
        if (quirks.isNotEmpty()) log.info("head unit workarounds: ${quirks.joinToString(", ")}")
        tell("onHeadUnitIdentified") { listener.onHeadUnitIdentified(profile) }
        val ceiling = profile.maxBitrate
        if (ceiling != null && ceiling != announcedCeiling) {
            announcedCeiling = ceiling
            tell("onBitrateCeiling") { listener.onBitrateCeiling(ceiling, "head unit limit ($quirks)") }
        }
    }

    private fun scheduleMobisMic() {
        if (!profile.mobisCcnc || mobisMicScheduled) return
        mobisMicScheduled = true
        schedule(Handshake.MIC_INIT_DELAY_MS) {
            when (Handshake.baiduMicStart(featureItems ?: emptyList())) {
                Handshake.MicStart.END -> sendCmd(MsgType.MIC_RECORD_END, null)
                Handshake.MicStart.WAKEUP_START -> sendCmd(MsgType.MIC_RECORD_WAKEUP_START, null)
                Handshake.MicStart.NONE -> Unit
            }
        }
    }

    private fun onModuleControl(m: CmdMsg) {
        val f = PbReader.parse(m.body) ?: return
        val module = PbReader.int(f, 1) ?: return
        val status = PbReader.int(f, 2) ?: -1
        when (module) {
            Module.MUSIC -> {
                val on = query("onMusicControl") { listener.onMusicControl(status) } ?: return
                sendModuleStatus(Module.MUSIC, if (on) 1 else 0)
            }
            Module.VR -> {
                // The voice key: VR=1 opens the assistant. A VR=1 right after the phone's own VR=1 is the echo.
                val sinceOwn = clock() - lastOwnVrOnMs
                when {
                    status != 1 -> Unit
                    lastOwnVrOnMs != NEVER && sinceOwn < VR_ECHO_MS -> log.debug("MODULE_CONTROL VR=1 $sinceOwn ms after our VR=1: echo")
                    else -> tell("onVoiceKey") { listener.onVoiceKey() }
                }
            }
            else -> tell("onModuleControl") { listener.onModuleControl(module, status) }
        }
    }

    private fun onLaunchMode(type: Int) {
        if (type == MsgType.LAUNCH_MODE_PHONE && profile.kiaLaunchModePhoneKey) {
            val now = clock()
            val since = now - lastLaunchPhoneMs
            lastLaunchPhoneMs = now
            if (since >= HeadUnitProfile.KIA_PHONE_KEY_DEBOUNCE_MS) tell("onHardKey") { listener.onHardKey(HardKey.PHONE_CALL) }
            return
        }
        tell("onLaunchMode") { listener.onLaunchMode(type) }
    }

    private fun onTouch(m: CmdMsg) {
        if (m.type == MsgType.TOUCH_CAR_HARD_KEY_CODE) {
            val code = HardKey.parse(m.body) ?: return
            log.debug("RX hard key $code")
            tell("onHardKey") { listener.onHardKey(code) }
            return
        }
        val t = TouchEvent.parse(m.type, m.body) ?: return
        synchronized(touchLock) { trackTouch(t) }
        tell("onTouch") { listener.onTouch(t) }
    }

    /** Fingers the listener has seen go down and not up (0..2), and the last touch while any was down. */
    private fun trackTouch(t: TouchEvent) {
        when (t.masked) {
            TouchEvent.ACTION_DOWN -> fingersDown = 1
            TouchEvent.ACTION_POINTER_DOWN -> fingersDown = minOf(2, maxOf(fingersDown, 1) + 1)
            TouchEvent.ACTION_POINTER_UP -> fingersDown = if (fingersDown > 1) 1 else fingersDown
            TouchEvent.ACTION_UP -> fingersDown = 0
            TouchEvent.ACTION_CANCEL_OR_CLICK -> if (!t.gesture) fingersDown = 0 // a gesture click is a whole tap
        }
        lastTouch = if (fingersDown > 0) t else null
    }

    /**
     * The head unit stopped showing the phone (VIDEO_ENCODER_PAUSE) or the session ended while a finger was down: the
     * UP will never come, so the listener gets a raw CANCEL at the last position. Without it an app that injects the
     * touches keeps a pressed view or a half-done gesture (QA-21).
     */
    private fun cancelTouch() {
        val cancel = synchronized(touchLock) {
            val last = lastTouch
            fingersDown = 0
            lastTouch = null
            last?.let { TouchEvent(TouchEvent.ACTION_CANCEL_OR_CLICK, it.x, it.y, it.px, it.py) }
        } ?: return
        log.info("touch: CANCEL for a finger still down")
        tell("onTouch") { listener.onTouch(cancel) }
    }

    // ---------------- video control ----------------

    private fun onVideoInit(m: CmdMsg) {
        val f = PbReader.parse(m.body)
        val rw = f?.let { PbReader.int(it, 1) } ?: 0
        val rh = f?.let { PbReader.int(it, 2) } ?: 0
        val rf = f?.let { PbReader.int(it, 3) } ?: 0
        log.info("video: head unit asks for ${rw}x$rh at $rf fps")
        val cfg = synchronized(videoLock) {
            if (videoInited && width > 0) {
                // Baidu VideoMsgHandler: a repeated INIT only gets INIT_DONE with the size already chosen.
                sendCmd(MsgType.VIDEO_ENCODER_INIT_DONE, Msgs.videoEncoderInfo(width, height, fps))
                return
            }
            val c = chooseVideo(rw, rh, rf)
            videoInited = true
            c
        }
        log.info("video: INIT_DONE ${cfg.width}x${cfg.height} at ${cfg.fps} fps (encoder ${cfg.encoderFps} fps, ${cfg.bitrate / 1000} kbit/s)")
        sendCmd(MsgType.VIDEO_ENCODER_INIT_DONE, Msgs.videoEncoderInfo(cfg.width, cfg.height, cfg.fps))
        sendCmd(MsgType.FOREGROUND, null)
        tell("onVideoConfig") { listener.onVideoConfig(cfg) }
        if (config.startFallback) {
            schedule(Handshake.START_FALLBACK_MS) {
                if (!videoStarted) {
                    log.info("video: no START ${Handshake.START_FALLBACK_MS} ms after INIT_DONE, starting anyway")
                    onVideoStart()
                }
            }
        }
    }

    /** Under videoLock: the answer to INIT (or to START without INIT). */
    private fun chooseVideo(rw: Int, rh: Int, rf: Int): VideoConfig {
        val (w, h) = config.videoSize.choose(rw, rh, profile.protocolMajor, profile.protocolMinor)
        // Mobis CCNC: INIT_DONE announces the requested fps while the encoder runs at 20, as Baidu's.
        val answerCap = if (profile.mobisCcnc) null else profile.maxFps
        val answered = VideoPlan.chooseFps(rf, config.fixedFps, answerCap)
        val encoderFps = profile.maxFps?.let { minOf(answered, it) } ?: answered
        width = w
        height = h
        fps = answered
        val ceiling = currentCeiling()
        val bitrate = minOf(VideoPlan.baiduBitrate(w), ceiling ?: Int.MAX_VALUE)
        return VideoConfig(w, h, answered, encoderFps, bitrate, ceiling, profile.maxVideoPacket, rw, rh, rf)
    }

    /** Under videoLock: the bitrate negotiated for the current size, capped by the head unit ceilings. */
    private fun negotiatedBitrate(): Int = minOf(VideoPlan.baiduBitrate(width), currentCeiling() ?: Int.MAX_VALUE)

    private fun announceLinkBitrate(bps: Int) {
        log.info("video: link bitrate ${bps / 1000} kbit/s (drain ${(transport.drainBytesPerSec * 8 / 1000).toLong()} kbit/s)")
        tell("onLinkBitrate") { listener.onLinkBitrate(bps) }
    }

    /** Lowers the link bitrate further while the queue stays backed up, raises it again once the link has been calm. */
    private fun linkBitrateTick() {
        if (!config.adaptiveBitrate || linkBitrate.target == null) return
        val up = synchronized(videoLock) {
            if (!videoStarted || paused) null else linkBitrate.onTick(
                clock(), negotiatedBitrate(), transport.linkBusy, transport.drainBytesPerSec, transport.oldestVideoAgeMs,
            )
        }
        up?.let { announceLinkBitrate(it) }
    }

    private fun currentCeiling(): Int? = when {
        profile.mobisCcnc -> mobisCeiling.current
        else -> listOfNotNull(profile.maxBitrate, idrCut?.ceiling).minOrNull()
    }

    private fun onVideoStart() {
        var cfg: VideoConfig? = null
        val stale = synchronized(videoLock) {
            if (width <= 0) cfg = chooseVideo(0, 0, 0) // START without INIT
            paused = false
            videoStarted = true
            csdPending = true
            idrSizeGuard?.reset()
            lastVideoTx = clock()
            keyFrameLost = false
            transport.dropQueuedVideo()
        }
        cfg?.let {
            log.info("video: START without INIT, encoding ${it.width}x${it.height} at ${it.fps} fps")
            tell("onVideoConfig") { listener.onVideoConfig(it) }
        }
        log.info("video: START${staleNote(stale)}")
        tell("onVideoStart") { listener.onVideoStart() }
        tell("onKeyFrameRequest") { listener.onKeyFrameRequest() }
    }

    private fun onVideoPause() {
        val stale = synchronized(videoLock) {
            paused = true
            // Head units that need heartbeats during a pause get the first one right away.
            if (profile.pauseHeartbeat) lastVideoTx = NEVER
            transport.dropQueuedVideo()
        }
        log.info("video: PAUSE${staleNote(stale)}")
        cancelTouch()
        tell("onVideoPause") { listener.onVideoPause() }
        if (profile.pauseHeartbeat) keepalive()
    }

    /**
     * Video still queued when the head unit pauses, (re)starts or resets its decoder was encoded for the picture it
     * no longer shows: sent later it would reach the decoder ahead of the next key frame (P frames it cannot decode,
     * up to [VideoQueueLimit.MAX_BACKLOG_MS] of an old screen) and hold back the new frames behind it (QA-22 D).
     * Those messages are dropped; the one being written finishes.
     */
    private fun staleNote(dropped: Int) = if (dropped > 0) ", dropped $dropped queued video messages" else ""

    private fun onFrameRateChange(m: CmdMsg) {
        val requested = PbReader.parse(m.body)?.let { PbReader.int(it, 1) } ?: -1
        if (!VideoPlan.frameRateChangeAllowed(requested)) {
            log.info("video: FRAME_RATE_CHANGE $requested outside 3..30, ignored")
            return
        }
        sendCmd(MsgType.VIDEO_ENCODER_FRAME_RATE_CHANGE_DONE, Msgs.frameRate(requested))
        if (config.fixedFps != null || profile.mobisCcnc) {
            log.info("video: FRAME_RATE_CHANGE $requested acknowledged, encoder rate kept")
            return
        }
        val applied = profile.maxFps?.let { minOf(requested, it) } ?: requested
        log.info("video: FRAME_RATE_CHANGE $requested -> encoder $applied fps")
        tell("onFrameRateChange") { listener.onFrameRateChange(applied) }
    }

    /** The next frame sent must be a key frame preceded by SPS/PPS. */
    private fun requestKeyFrame() {
        synchronized(videoLock) {
            csdPending = true
            keyFrameLost = false
        }
        tell("onKeyFrameRequest") { listener.onKeyFrameRequest() }
    }

    // ---------------- video data ----------------

    /**
     * Codec configuration (SPS + PPS, Annex-B), for example the `BUFFER_FLAG_CODEC_CONFIG` buffer of Android's
     * MediaCodec. It is put in front of key frames that do not carry it.
     *
     * A configuration that differs from the previous one (the encoder was reconfigured, for example for a new size
     * or profile) is sent again in front of the next key frame; frames before that key frame are held back, because
     * they would be decoded against the old parameter sets.
     */
    fun setCodecConfig(csd: ByteArray) {
        val normalized = AnnexB.normalize(csd)
        synchronized(videoLock) {
            val old = this.csd
            if (old != null && !old.contentEquals(normalized)) csdPending = true
            this.csd = normalized
        }
        log.info("video: codec config ${csd.size} B ${AnnexB.describeSps(csd) ?: ""}".trimEnd())
    }

    /**
     * Sends one H.264 access unit (Annex-B). Returns false when the frame was not sent: video not started or paused,
     * waiting for a key frame or for the content key, or the queue is full (a key frame is then requested). After a
     * false return keep sending: the session itself waits for the next key frame.
     */
    fun sendVideoFrame(frame: ByteArray, keyFrame: Boolean = AnnexB.isKeyFrame(frame)): Boolean {
        if (closed.get() || frame.isEmpty()) return false
        if (!keyFrame && AnnexB.isConfigOnly(frame)) {
            setCodecConfig(frame)
            return true
        }
        val now = clock()
        var requestIdr = false
        var ceiling: Pair<Int, String>? = null
        var linkChange: Int? = null
        val sent = synchronized(videoLock) {
            run {
                if (!videoStarted || paused || waitingForContentKey()) {
                    if (waitingForContentKey()) csdPending = true
                    framesDropped++
                    return@run false
                }
                sizeGuard()?.let { guard ->
                    when (guard.decide(frame.size, keyFrame)) {
                        IdrSizeGuard.Verdict.SEND -> Unit
                        IdrSizeGuard.Verdict.DROP -> {
                            framesDropped++
                            return@run false
                        }
                        IdrSizeGuard.Verdict.DROP_REQUEST_IDR -> {
                            log.info("video: key frame ${frame.size} B above the head unit limit ${profile.idrHardLimit}, not sent")
                            framesDropped++
                            csdPending = true
                            ceiling = keyFrameCeiling(frame.size, now)
                            requestIdr = idrThrottle.tryRequest(now)
                            keyFrameLost = !requestIdr
                            return@run false
                        }
                    }
                }
                if (!keyFrame && csdPending) {
                    framesDropped++ // nothing before the first key frame: the head unit decodes SPS + PPS + IDR first
                    // The key frame that answered the last request was refused while a new request was throttled: ask
                    // again once the interval has passed (QA-22 E). Without this the picture stayed frozen until the
                    // encoder's next periodic key frame, or for good with an encoder that only makes them on request.
                    if (keyFrameLost && idrThrottle.tryRequest(now)) {
                        keyFrameLost = false
                        requestIdr = true
                    }
                    return@run false
                }
                if (VideoQueueLimit.overflow(
                        transport.queuedVideoFrames, transport.queuedVideoBytes, transport.drainBytesPerSec,
                        transport.oldestVideoAgeMs,
                    )) {
                    // The frame is lost, so the P frames after it cannot be decoded: wait for the next key frame.
                    framesDropped++
                    overflows++
                    csdPending = true
                    requestIdr = idrThrottle.tryRequest(now)
                    if (keyFrame) keyFrameLost = !requestIdr
                    if (config.adaptiveBitrate) {
                        linkChange = linkBitrate.onCongestion(
                            now, transport.drainBytesPerSec, negotiatedBitrate(), transport.videoWriteAgeMs,
                        )
                    }
                    return@run false
                }
                var payload = frame
                if (keyFrame) {
                    val c = csd
                    if (csdPending && c != null && !AnnexB.startsWithSps(frame)) payload = AnnexB.glue(c, frame)
                    csdPending = false
                    keyFrameLost = false
                    keyFramesSent++
                    ceiling = keyFrameCeiling(frame.size, now)
                }
                if (config.fixSps) payload = AnnexB.fixSps(payload, width, height)
                lastVideoTx = now
                framesSent++
                sendVideoData(payload)
                true
            }
        }
        if (requestIdr) tell("onKeyFrameRequest") { listener.onKeyFrameRequest() }
        ceiling?.let { (bps, why) -> tell("onBitrateCeiling") { listener.onBitrateCeiling(bps, why) } }
        linkChange?.let { announceLinkBitrate(it) }
        return sent
    }

    private fun sizeGuard(): IdrSizeGuard? {
        val limit = profile.idrHardLimit ?: return null
        return idrSizeGuard ?: IdrSizeGuard(limit).also { idrSizeGuard = it }
    }

    /** Under videoLock: a key frame of [size] bytes may move the bitrate ceiling. */
    private fun keyFrameCeiling(size: Int, now: Long): Pair<Int, String>? = when {
        profile.mobisCcnc -> mobisCeiling.onKeyFrame(size)?.let { it to "Mobis CCNC: key frame $size B" }
        profile.vwIdIdrLimit || profile.hondaXrv -> {
            val cut = idrCut ?: IdrCeilingCut(
                profile.maxBitrate ?: VideoPlan.baiduBitrate(width), HeadUnitProfile.IDR_LIMIT, MIN_IDR_CUT_BPS,
            ).also { idrCut = it }
            cut.onKeyFrame(size, now)?.let { it to "key frame $size B above ${HeadUnitProfile.IDR_LIMIT}" }
        }
        else -> null
    }

    /** Under videoLock. Mazda / Bon-Auto: frames above the head unit's packet limit go as several VIDEO_DATA. */
    private fun sendVideoData(data: ByteArray) {
        val limit = profile.maxVideoPacket
        val time = unixSeconds()
        val max = when {
            limit == null -> Int.MAX_VALUE
            crypto.active -> ContentCrypto.maxPlaintextFor(limit) // every piece needs room for its own padding
            else -> limit
        }
        if (data.size <= max) {
            send(Channel.VIDEO, crypto.stream(MsgType.VIDEO_DATA, time, data, true))
            return
        }
        if (!oversizeLogged) {
            oversizeLogged = true
            log.info("video: frames above $max B are split for this head unit")
        }
        var off = 0
        while (off < data.size) {
            val end = minOf(off + max, data.size)
            send(Channel.VIDEO, crypto.stream(MsgType.VIDEO_DATA, time, data.copyOfRange(off, end), true))
            off = end
        }
    }

    // ---------------- audio ----------------

    /** MEDIA_INIT / TTS_INIT / VR_INIT: the PCM format of the stream that follows. */
    fun audioInit(stream: AudioStream, sampleRate: Int, channels: Int, bitsPerSample: Int = 16): Boolean =
        sendAudio(stream, stream.initType, Msgs.audioInit(sampleRate, channels, bitsPerSample))

    /**
     * PCM of an initialized stream. Large buffers are split. A buffer is queued whole or not at all: returns false when
     * it was dropped (queue full, waiting for the content key, closed), and then no part of it reaches the head unit,
     * so the caller can retry it or skip it without a duplicate or a gap. Audio must never hold back the video.
     */
    fun audioData(stream: AudioStream, pcm: ByteArray): Boolean {
        if (pcm.isEmpty()) return true
        val limit = minOf(
            if (stream == AudioStream.MEDIA) MAX_MEDIA_PACKET else MAX_VOICE_PACKET,
            profile.maxVideoPacket ?: Int.MAX_VALUE,
        )
        synchronized(audioLock) {
            val max = ((if (crypto.active) ContentCrypto.maxPlaintextFor(limit) else limit) / 4 * 4).coerceAtLeast(4)
            val pieces = (pcm.size + max - 1) / max
            if (!audioAllowed(stream, stream.dataType, pieces)) return false
            if (pieces == 1) {
                emitAudio(stream, stream.dataType, pcm)
                return true
            }
            var off = 0
            while (off < pcm.size) {
                val end = minOf(off + max, pcm.size)
                emitAudio(stream, stream.dataType, pcm.copyOfRange(off, end))
                off = end
            }
            return true
        }
    }

    /** MEDIA_STOP / TTS_STOP / VR_STOP: the stream ended. */
    fun audioStop(stream: AudioStream): Boolean = sendAudio(stream, stream.stopType, ByteArray(0))

    /** MEDIA_PAUSE: music paused (the head unit keeps the MEDIA format). */
    fun mediaPause(): Boolean = sendAudio(AudioStream.MEDIA, MsgType.MEDIA_PAUSE, ByteArray(0))

    /** MEDIA_RESUME_PLAY: music resumes in the format of the last MEDIA_INIT. */
    fun mediaResume(): Boolean = sendAudio(AudioStream.MEDIA, MsgType.MEDIA_RESUME_PLAY, ByteArray(0))

    /**
     * Drops MEDIA_DATA that is queued but not written yet, for example when a call starts and the head unit stops
     * reading music. Returns the number of dropped messages.
     */
    fun dropQueuedMedia(): Int {
        if (closed.get()) return 0
        return transport.dropQueued(Channel.MEDIA) { it.size >= 12 && Wire.u32(it, 8) == MsgType.MEDIA_DATA }
    }

    private fun sendAudio(stream: AudioStream, type: Int, payload: ByteArray): Boolean = synchronized(audioLock) {
        if (!audioAllowed(stream, type, if (payload.isEmpty()) 0 else 1)) return false
        emitAudio(stream, type, payload)
        true
    }

    /** Whether [pieces] non-empty messages of [type] may be queued now: all of them, or none. */
    private fun audioAllowed(stream: AudioStream, type: Int, pieces: Int): Boolean {
        if (closed.get() || !matchSent) return false
        // The queue only shrinks meanwhile (writes), and audioLock keeps other audio out: the check holds for all pieces.
        if (pieces > 0 && transport.queueSize(stream.channel) + pieces - 1 > MAX_AUDIO_QUEUE) return false
        return !(type == stream.dataType && waitingForContentKey())
    }

    private fun emitAudio(stream: AudioStream, type: Int, payload: ByteArray) {
        val data = type == stream.dataType
        // Baidu: DATA carries wall-clock milliseconds, INIT and STOP carry 0.
        val time = if (data) (wallClock() and 0xFFFFFFFFL).toInt() else 0
        val encrypt = type == MsgType.MEDIA_DATA || type == MsgType.TTS_DATA
        send(stream.channel, crypto.stream(type, time, payload, encrypt))
    }

    // ---------------- phone state ----------------

    /**
     * MODULE_STATUS of one module ([Module]): PHONE, NAVI (1 while a navigation prompt plays or guidance runs), MUSIC
     * (1 while music plays), VR (1 while the voice assistant is open). The value is also kept for the full list sent
     * after the handshake.
     */
    fun sendModuleStatus(module: Int, status: Int): Boolean {
        if (closed.get()) return false
        synchronized(moduleLock) {
            moduleStatuses[module] = status
            if (matchSent) sendCmd(MsgType.MODULE_STATUS, Msgs.moduleStatusSingle(module, status))
        }
        return true
    }

    /**
     * The phone's call state, as Baidu's `PhoneManager` reports it: RINGING -> MODULE_STATUS PHONE=1 +
     * TELE_STATE_CHANGE_INCOMING, OFFHOOK -> PHONE=2 + TELE_STATE_CHANGE_OUTGOING, IDLE -> PHONE=0 +
     * TELE_STATE_CHANGE_IDLE + FOREGROUND. Only for head units allowed by [SessionConfig.callReporting].
     */
    fun setCallState(state: CallState) {
        if (closed.get()) return
        synchronized(callLock) {
            if (state == callState) return
            callState = state
            if (!matchSent) return
            val report = when (config.callReporting) {
                CallReporting.ALWAYS -> true
                CallReporting.NEVER -> false
                CallReporting.VERIFIED_HEAD_UNITS -> profile.reportsCalls
            }
            if (!report) return
            log.info("call: $state reported to the head unit")
            when (state) {
                CallState.RINGING -> {
                    sendModuleStatus(Module.PHONE, 1)
                    sendCmd(MsgType.TELE_STATE_CHANGE_INCOMING, null)
                }
                CallState.OFFHOOK -> {
                    sendModuleStatus(Module.PHONE, 2)
                    sendCmd(MsgType.TELE_STATE_CHANGE_OUTGOING, null)
                }
                CallState.IDLE -> {
                    sendModuleStatus(Module.PHONE, 0)
                    sendCmd(MsgType.TELE_STATE_CHANGE_IDLE, null)
                    sendCmd(MsgType.FOREGROUND, null)
                }
            }
            // The head unit shows its call screen and stops reading MEDIA: drop the queued tail.
            if (state != CallState.IDLE) dropQueuedMedia()
        }
    }

    /**
     * Starts (true) or stops recording on the head unit's microphone, as Baidu's voice assistant: MIC_RECORD_RECOG_START
     * + MODULE_STATUS VR=1, then MIC_RECORD_END + VR=0. PCM arrives in [SessionListener.onMicData].
     */
    fun requestMicRecording(start: Boolean): Boolean {
        if (closed.get() || !matchSent) return false
        if (start) {
            sendCmd(MsgType.MIC_RECORD_RECOG_START, null)
            if (config.micVrStatus) {
                lastOwnVrOnMs = clock()
                sendModuleStatus(Module.VR, 1)
            }
        } else {
            sendCmd(MsgType.MIC_RECORD_END, null)
            if (config.micVrStatus) sendModuleStatus(Module.VR, 0)
        }
        return true
    }

    /** GO_TO_DESKTOP: the head unit shows its own home screen. */
    fun goToDesktop(): Boolean = sendCommand(MsgType.GO_TO_DESKTOP, null)

    /** REQUEST_GO_TO_FOREGROUND: asks the head unit to show CarLife. */
    fun requestForeground(): Boolean = sendCommand(MsgType.REQUEST_GO_TO_FOREGROUND, null)

    /** SCREEN_ON / SCREEN_OFF of the phone. */
    fun sendScreenState(on: Boolean): Boolean = sendCommand(if (on) MsgType.SCREEN_ON else MsgType.SCREEN_OFF, null)

    /** Any CMD message, for parts of the protocol the session does not cover. */
    fun sendCommand(type: Int, body: ByteArray?): Boolean {
        if (closed.get() || !matchSent) return false
        return sendCmd(type, body)
    }

    // ---------------- metadata ----------------

    /**
     * MEDIA_INFO for the instrument cluster or the head unit's music widget, while the head unit is subscribed to music.
     * [albumArt] is a JPEG of at most [HeadUnitProfile.albumArtLimit] bytes; a larger one is left out.
     */
    fun sendMediaInfo(info: MediaInfo, albumArt: ByteArray = ByteArray(0)): Boolean {
        if (closed.get() || !matchSent || !config.musicMetadata || !musicOn) return false
        val limit = profile.albumArtLimit
        val art = if (albumArt.size <= limit) albumArt else {
            if (!artLimitLogged) {
                artLimitLogged = true
                log.info("metadata: album art ${albumArt.size} B above the head unit limit $limit B, sent without it")
            }
            ByteArray(0)
        }
        val body = Msgs.mediaInfo(info, art)
        if (!sendCmd(MsgType.MEDIA_INFO, body)) return false
        val serial = ++mediaInfoSerial
        profile.mediaInfoRepeatMs?.let { delay ->
            // SEMIDRIVE X9: the cluster takes the cover only from a repeated MEDIA_INFO.
            schedule(delay) { if (mediaInfoSerial == serial && musicOn) sendCmd(MsgType.MEDIA_INFO, body) }
        }
        synchronized(progressLock) { lastProgressPos = null }
        return true
    }

    /**
     * MEDIA_PROGRESS_BAR: the playback position in milliseconds. Forward moves go at most once a second, jumps back
     * immediately.
     */
    fun sendMediaProgress(positionMs: Int): Boolean {
        if (closed.get() || !matchSent || !config.musicMetadata || !musicOn) return false
        val now = clock()
        synchronized(progressLock) {
            val last = lastProgressPos
            if (last != null && positionMs >= last && now - lastProgressMs < PROGRESS_INTERVAL_MS) return false
            lastProgressPos = positionMs
            lastProgressMs = now
        }
        return sendCmd(MsgType.MEDIA_PROGRESS_BAR, Msgs.mediaProgress(positionMs))
    }

    /**
     * NAVI_NEXT_TURN_INFO while the head unit is subscribed to navigation. [icon] is a small PNG of the maneuver
     * (Honda clusters need the field; it may be empty). The road name is cleaned for the head unit.
     */
    fun sendNaviTurn(turn: NaviTurn, icon: ByteArray = ByteArray(0)): Boolean {
        if (closed.get() || !matchSent || !config.navigationMetadata || !naviOn) return false
        val honda = profile.needsTurnIcon
        val field6 = if (honda) NaviField6.of(icon = true, time = config.naviField6.time) else config.naviField6
        val iconBytes = if (!field6.icon || turn.action == NaviTurn.ACTION_END) ByteArray(0) else icon
        val clean = turn.copy(roadName = RoadName.clean(turn.roadName, honda))
        return sendCmd(MsgType.NAVI_NEXT_TURN_INFO, Msgs.naviNextTurn(clean, field6, iconBytes))
    }

    // ---------------- outbound ----------------

    private fun waitingForContentKey() = encryptionNeeded == true && !crypto.active

    private fun sendCmd(type: Int, body: ByteArray?): Boolean {
        if (closed.get()) return false
        val n = body?.size ?: 0
        if (n > MAX_CMD_BODY) {
            log.info("TX ${MsgType.name(type)}: body of $n B does not fit a CMD message, not sent")
            return false
        }
        return send(Channel.CMD, crypto.command(type, body))
    }

    private fun send(chan: Int, inner: ByteArray): Boolean {
        if (closed.get()) return false
        val limit = profile.maxVideoPacket
        if (limit != null && inner.size > limit + 12) {
            // Mazda 20622111 / Bon-Auto stop reading the link after a larger message; VIDEO_DATA is split already.
            log.info("TX ${Channel.name(chan)}: ${inner.size} B above the head unit packet limit, not sent")
            return false
        }
        transport.send(chan, inner)
        return true
    }

    /** Writer thread(s), after a message left the transport. */
    private fun onWritten(chan: Int, inner: ByteArray) {
        if (chan != Channel.CMD || inner.size < 8) return
        val type = Wire.u32(inner, 4)
        if (type == MsgType.MD_MANUAL_DISCONNECT) goodbyeWritten?.countDown()
        if (type == MsgType.MEDIA_PROGRESS_BAR) return
        log.debug("TX CMD ${MsgType.name(type)} ${MsgType.hex(type)} ${inner.size - 8} B")
    }

    // ---------------- timers ----------------

    /**
     * Keeps the video channel alive when no frames flow:
     * - during PAUSE an empty VIDEO_DATA every 2 s over USB / 0.9 s over Wi-Fi (Baidu `sendEmptyPacketBackground`;
     *   Desay G6S drops USB after ~22 s of silence), or VIDEO_HEARTBEAT every 100 ms for head units that drop the link
     *   3.6-8 s into a pause without it ([HeadUnitProfile.pauseHeartbeat]);
     * - Mobis CCNC: an empty VIDEO_DATA after every 200 ms without video while started (Baidu `sendEmptyPacketForeground`);
     * - VW CNS2 Delphi / Skoda CNS3: VIDEO_HEARTBEAT after 1 s without frames while started (a static screen gives none).
     */
    private fun keepalive() {
        if (closed.get() || !config.videoKeepalive) return
        val now = clock()
        val type = synchronized(videoLock) {
            when {
                paused -> {
                    val (beat, period) = if (profile.pauseHeartbeat) MsgType.VIDEO_HEARTBEAT to PAUSE_HEARTBEAT_MS
                        else MsgType.VIDEO_DATA to (if (profile.wireless) PAUSE_KEEPALIVE_WIFI_MS else PAUSE_KEEPALIVE_MS)
                    if (lastVideoTx != NEVER && now - lastVideoTx < period) return
                    beat
                }
                !videoStarted -> return
                profile.mobisCcnc -> {
                    if (now - lastVideoTx < HeadUnitProfile.MOBIS_KEEPALIVE_MS) return
                    MsgType.VIDEO_DATA
                }
                profile.idleVideoHeartbeat && framesSent > 0 -> {
                    if (now - lastVideoTx < IDLE_HEARTBEAT_MS) return
                    MsgType.VIDEO_HEARTBEAT
                }
                else -> return
            }.also {
                lastVideoTx = now
                heartbeats++
            }
        }
        send(Channel.VIDEO, Wire.dataInner(type, unixSeconds(), ByteArray(0)))
    }

    private fun checkWriteStall() {
        if (closed.get()) return
        when (stallGuard.update(transport.videoWriteAgeMs)) {
            WriteStallGuard.Action.SUSPEND -> {
                log.info("video: the head unit has not read for ${transport.videoWriteAgeMs} ms, encoder should pause")
                tell("onVideoStall") { listener.onVideoStall(true) }
            }
            WriteStallGuard.Action.RESUME -> {
                log.info("video: writes move again")
                tell("onVideoStall") { listener.onVideoStall(false) }
                requestKeyFrame()
            }
            null -> Unit
        }
    }

    private fun silenceCheck() {
        if (closed.get() || transport.rxBytes != 0L) return
        val silent = clock() - t0
        if (silent >= SILENCE_LOG_MS && silent % SILENCE_LOG_MS < 1000) {
            log.info("no byte from the head unit for ${silent / 1000} s (waiting for HU_PROTOCOL_VERSION)")
        }
    }

    // ---------------- helpers ----------------

    private fun unixSeconds(): Int = (wallClock() / 1000).toInt()

    private fun schedule(delayMs: Long, task: () -> Unit) {
        try {
            sched.schedule({ guarded(task) }, delayMs, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            // closing
        }
    }

    private fun every(initialMs: Long, periodMs: Long, task: () -> Unit) {
        try {
            sched.scheduleWithFixedDelay({ guarded(task) }, initialMs, periodMs, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun guarded(task: () -> Unit) {
        if (closed.get()) return
        try {
            task()
        } catch (e: Throwable) {
            log.error("session task failed", e)
        }
    }

    private inline fun tell(what: String, f: () -> Unit) {
        try {
            f()
        } catch (e: Exception) {
            log.error("listener $what failed", e)
        }
    }

    private inline fun <T> query(what: String, f: () -> T): T? = try {
        f()
    } catch (e: Exception) {
        log.error("listener $what failed", e)
        null
    }

    companion object {
        /** Upper bound for delivering MD_MANUAL_DISCONNECT in [closeByUser]. */
        const val GOODBYE_WAIT_MS = 300L

        private const val NEVER = Long.MIN_VALUE / 4
        private const val KEEPALIVE_POLL_MS = 50L
        private const val LINK_BITRATE_POLL_MS = 250L
        private const val PAUSE_KEEPALIVE_MS = 2_000L
        private const val PAUSE_KEEPALIVE_WIFI_MS = 900L
        private const val PAUSE_HEARTBEAT_MS = 100L
        private const val IDLE_HEARTBEAT_MS = 1_000L
        private const val SILENCE_LOG_MS = 10_000L
        private const val VR_ECHO_MS = 1_500L
        private const val PROGRESS_INTERVAL_MS = 1_000L
        private const val MIN_IDR_CUT_BPS = 1_500_000

        /** Queued messages above which audio is dropped rather than delaying video. */
        private const val MAX_AUDIO_QUEUE = 180

        /** Largest PCM bodies: 100 KiB of music, 50 KiB of voice (head unit buffers). */
        private const val MAX_MEDIA_PACKET = 100 * 1024
        private const val MAX_VOICE_PACKET = 50 * 1024

        /** A CMD body plus AES padding must fit the 16-bit length field. */
        private const val MAX_CMD_BODY = 0xFFFF - 16
    }
}
