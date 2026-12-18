package carlife.phone.session

import carlife.phone.protocol.Channel
import carlife.phone.protocol.DeviceInfo
import carlife.phone.protocol.FeatureConfig
import carlife.phone.protocol.HardKey
import carlife.phone.protocol.Hex
import carlife.phone.protocol.MediaInfo
import carlife.phone.protocol.Module
import carlife.phone.protocol.Msgs
import carlife.phone.protocol.MsgType
import carlife.phone.protocol.NaviTurn
import carlife.phone.protocol.PbReader
import carlife.phone.protocol.PbWriter
import carlife.phone.protocol.Subscription
import carlife.phone.protocol.TouchEvent
import carlife.phone.protocol.TurnCode
import carlife.phone.protocol.Wire
import carlife.phone.security.HuAuth
import carlife.phone.transport.TransportKind
import carlife.phone.video.AnnexB
import carlife.phone.video.IdrThrottle
import carlife.phone.video.LinkBitrate
import carlife.phone.video.VideoQueueLimit
import java.security.KeyPairGenerator
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarLifeSessionTest {
    private val device = DeviceInfo(brand = "Xiaomi", model = "TestPhone-1", manufacturer = "Xiaomi", sdk = "29", sdkInt = 29)
    private val now = AtomicLong(100_000L)
    private val wallMs = 1_700_000_123_456L
    private val sessions = ArrayList<CarLifeSession>()

    private val sps = Hex.parse("00 00 00 01 67 42 80 1F AB")
    private val pps = Hex.parse("00 00 00 01 68 CE 3C 80")
    private val idr = Hex.parse("00 00 00 01 65 88 84 00 11")
    private val pFrame = Hex.parse("00 00 00 01 41 9A 00 22")

    private fun session(
        config: SessionConfig = SessionConfig(device, contentEncryption = false),
        kind: TransportKind = TransportKind.USB_AOA,
    ): Triple<CarLifeSession, FakeTransport, RecordingListener> {
        val t = FakeTransport(kind)
        val l = RecordingListener()
        val s = CarLifeSession(t, config, l, clock = { now.get() }, wallClock = { wallMs })
        sessions += s
        s.start()
        return Triple(s, t, l)
    }

    @After
    fun closeAll() = sessions.forEach { it.close("test end") }

    /** HU_PROTOCOL_VERSION, then the head unit's identity. */
    private fun connect(t: FakeTransport, channel: String? = null, major: Int = 2, minor: Int = 0, info: ByteArray? = null) {
        t.cmd(MsgType.HU_PROTOCOL_VERSION, HuMsgs.version(major, minor))
        info?.let { t.cmd(MsgType.HU_INFO, it) }
        channel?.let { t.cmd(MsgType.STATISTIC_INFO, HuMsgs.statistic(it)) }
    }

    /** Waits for the module list sent 500 ms after the greeting, then forgets everything sent so far. */
    private fun settle(t: FakeTransport) {
        t.awaitCmd(MsgType.MODULE_STATUS, 2000)
        t.clear()
    }

    private fun startVideo(s: CarLifeSession, t: FakeTransport, w: Int = 1280, h: Int = 720) {
        t.cmd(MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(w, h, 30))
        t.cmd(MsgType.VIDEO_ENCODER_START)
        s.setCodecConfig(sps + pps)
    }

    private fun videoData(t: FakeTransport) = t.on(Channel.VIDEO).mapNotNull { it.data }.filter { it.type == MsgType.VIDEO_DATA }

    // ---------------- handshake ----------------

    @Test
    fun handshakeLikeBaidu() {
        val (s, t, l) = session()
        assertFalse(s.isConnected)
        t.cmd(MsgType.HU_PROTOCOL_VERSION, HuMsgs.version(2, 0))
        assertTrue(s.isConnected)
        assertEquals(
            listOf(MsgType.PROTOCOL_VERSION_MATCH_STATUS, MsgType.FOREGROUND, MsgType.SCREEN_ON, MsgType.MD_INFO),
            t.cmdTypes(),
        )
        assertArrayEquals(Msgs.deviceInfo(device), t.cmds()[3].body)
        l.await("connected 2.0")
        assertEquals(2, s.profile.protocolMajor)

        // MODULE_STATUS with modules 1, 2, 3, 4, 6, 8, 9 half a second later
        val modules = t.awaitCmd(MsgType.MODULE_STATUS, 2000)
        assertEquals(7, PbReader.int(PbReader.parse(modules.body)!!, 1))

        t.cmd(MsgType.HU_INFO, HuMsgs.huInfo(manufacturer = "Test", model = "HU"))
        t.cmd(MsgType.STATISTIC_INFO, HuMsgs.statistic("12345678"))
        val afterStat = t.cmdTypes().takeLast(3)
        assertEquals(listOf(MsgType.MD_AUTHEN_RESULT, MsgType.MD_FEATURE_CONFIG_REQUEST, MsgType.CAR_DATA_SUBSCRIBE), afterStat)
        assertEquals("12345678", s.profile.channel)
        assertTrue(l.has("identified"))

        // CarLife 2.0 authentication: md5 of the MD_INFO key and the value after "2.0;"
        t.cmd(MsgType.HU_AUTHEN_REQUEST, Msgs.authenRequest("2.0;2026-01-01-00-00-00"))
        val response = t.awaitCmd(MsgType.MD_AUTHEN_RESPONSE)
        assertEquals(
            HuAuth.verifyCode("XiaomiTestPhone-1292026-01-01-00-00-00"),
            PbReader.str(PbReader.parse(response.body)!!, 1),
        )
        t.cmd(MsgType.HU_AUTHEN_RESULT, Msgs.authenResult(true))
        l.await("auth true")
    }

    @Test
    fun screenOffSkipsScreenOnAndRepeatedGreetingIsAnsweredAgain() {
        val (_, t, l) = session(SessionConfig(device, screenOn = { false }, contentEncryption = false))
        t.cmd(MsgType.HU_PROTOCOL_VERSION, HuMsgs.version(1, 0))
        assertEquals(listOf(MsgType.PROTOCOL_VERSION_MATCH_STATUS, MsgType.FOREGROUND, MsgType.MD_INFO), t.cmdTypes())
        t.clear()
        t.cmd(MsgType.HU_PROTOCOL_VERSION, HuMsgs.version(1, 0))
        assertEquals(listOf(MsgType.PROTOCOL_VERSION_MATCH_STATUS, MsgType.FOREGROUND, MsgType.MD_INFO), t.cmdTypes())
        t.clear()
        t.cmd(MsgType.HU_PROTOCOL_VERSION, HuMsgs.version(2, 0)) // a different version is ignored
        assertTrue(t.cmds().isEmpty())
        assertEquals(1, l.count("connected 1.0"))
        // the module list of a 1.x head unit has five entries
        assertEquals(5, PbReader.int(PbReader.parse(t.awaitCmd(MsgType.MODULE_STATUS, 2000).body)!!, 1))
    }

    @Test
    fun moduleStatusBeforeTheHandshakeGoesIntoTheList() {
        val (s, t, _) = session()
        s.sendModuleStatus(Module.MUSIC, 1)
        s.sendModuleStatus(Module.NAVI, 1)
        assertTrue(t.cmds().isEmpty())
        connect(t)
        val list = PbReader.parse(t.awaitCmd(MsgType.MODULE_STATUS, 2000).body)!!
        val pairs = PbReader.all(list, 2).map { PbReader.parse(it.data!!)!! }.map { PbReader.int(it, 1) to PbReader.int(it, 2) }
        assertEquals(listOf(1 to 0, 2 to 1, 3 to 1, 4 to 0, 6 to 0, 8 to 0, 9 to 0), pairs)
        // after the handshake a single module goes right away
        s.sendModuleStatus(Module.MUSIC, 0)
        assertArrayEquals(Msgs.moduleStatusSingle(Module.MUSIC, 0), t.cmds().last().body)
    }

    @Test
    fun authenticationVariants() {
        val (_, t, _) = session()
        connect(t, "12345678")
        t.cmd(MsgType.HU_AUTHEN_REQUEST, Msgs.authenRequest("abc_1.0.0"))
        val rsa = PbReader.str(PbReader.parse(t.awaitCmd(MsgType.MD_AUTHEN_RESPONSE).body)!!, 1)!!
        assertEquals(HuAuth.encryptValue("abc_1.0.0").length, rsa.length)

        // Mobis CCNC sends "1" and expects no answer, like Baidu's app
        val (_, mobis, _) = session()
        connect(mobis, info = HuMsgs.huInfo(board = "CCNC"))
        mobis.cmd(MsgType.HU_AUTHEN_REQUEST, Msgs.authenRequest("1"))
        Thread.sleep(50)
        assertFalse(MsgType.MD_AUTHEN_RESPONSE in mobis.cmdTypes())
    }

    // ---------------- video ----------------

    @Test
    fun videoInitStartAndKeyFrameGating() {
        val (s, t, l) = session()
        connect(t)
        // a 1.x/2.x head unit asking for 1920x720 gets Baidu's 1280x720
        t.cmd(MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1920, 720, 30))
        val done = t.awaitCmd(MsgType.VIDEO_ENCODER_INIT_DONE)
        assertArrayEquals(Msgs.videoEncoderInfo(1280, 720, 30), done.body)
        assertEquals(MsgType.FOREGROUND, t.cmdTypes().last())
        val cfg = l.videoConfig!!
        assertEquals(1280, cfg.width)
        assertEquals(2_560_000, cfg.bitrate)
        assertEquals(1920, cfg.requestedWidth)

        assertFalse("no video before START", s.sendVideoFrame(idr))
        t.cmd(MsgType.VIDEO_ENCODER_START)
        assertTrue(s.isVideoActive)
        l.await("video start")
        l.await("key frame")

        // SPS + PPS alone are stored as codec configuration
        assertTrue(s.sendVideoFrame(sps + pps))
        assertTrue(videoData(t).isEmpty())
        // P frames wait for the first key frame
        assertFalse(s.sendVideoFrame(pFrame))
        assertTrue(s.sendVideoFrame(idr))
        assertTrue(s.sendVideoFrame(pFrame))
        val frames = videoData(t)
        assertEquals(2, frames.size)
        assertArrayEquals("the key frame carries SPS + PPS", sps + pps + idr, frames[0].data)
        assertArrayEquals(pFrame, frames[1].data)
        assertEquals("VIDEO_DATA time is Unix seconds", (wallMs / 1000).toInt(), frames[0].timestamp)
        val stats = s.stats()
        assertEquals(2L, stats.framesSent)
        assertEquals(1L, stats.keyFramesSent)
        assertEquals("one frame before START, one P frame before the key frame", 2L, stats.framesDropped)

        // a repeated INIT gets the size already chosen
        t.cmd(MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(800, 480, 15))
        assertArrayEquals(Msgs.videoEncoderInfo(1280, 720, 30), t.cmds().last().body)

        // RESET: the next frame must be a key frame again
        t.cmd(MsgType.VIDEO_ENCODER_RESET)
        assertFalse(s.sendVideoFrame(pFrame))
        assertTrue(s.sendVideoFrame(idr))
    }

    @Test
    fun newVehicleGetsUltrawideAndJpegRequestIsAcknowledged() {
        val (_, t, l) = session()
        connect(t, major = 4, minor = 0)
        t.cmd(MsgType.VIDEO_ENCODER_JPEG)
        assertEquals(MsgType.VIDEO_ENCODER_JPEG_ACK, t.cmdTypes().last())
        t.cmd(MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1920, 720, 0))
        assertArrayEquals(Msgs.videoEncoderInfo(1920, 720, 30), t.awaitCmd(MsgType.VIDEO_ENCODER_INIT_DONE).body)
        assertEquals(3_840_000, l.videoConfig!!.bitrate)
    }

    @Test
    fun startArrivesByItselfWhenTheHeadUnitNeverSendsIt() {
        val (s, t, l) = session()
        connect(t)
        t.cmd(MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1280, 720, 30))
        assertFalse(l.has("video start"))
        l.await("video start", 4000)
        assertTrue(s.isVideoActive)
    }

    @Test
    fun startWithoutInitChoosesASize() {
        val (s, t, l) = session(SessionConfig(device, contentEncryption = false, videoSize = { _, _, _, _ -> 1024 to 576 }))
        connect(t)
        t.cmd(MsgType.VIDEO_ENCODER_START)
        l.await("video start")
        assertEquals(1024, l.videoConfig!!.width)
        assertTrue(s.isVideoActive)
    }

    @Test
    fun frameRateChange() {
        val (_, t, l) = session()
        connect(t)
        settle(t)
        t.cmd(MsgType.VIDEO_ENCODER_FRAME_RATE_CHANGE, Msgs.frameRate(15))
        assertArrayEquals(Msgs.frameRate(15), t.cmds().last().body)
        l.await("fps 15")
        t.clear()
        t.cmd(MsgType.VIDEO_ENCODER_FRAME_RATE_CHANGE, Msgs.frameRate(31))
        assertTrue(t.cmds().isEmpty())
    }

    @Test
    fun pauseKeepaliveOverUsb() {
        val (s, t, l) = session()
        connect(t, "12345678")
        startVideo(s, t)
        t.cmd(MsgType.VIDEO_ENCODER_PAUSE)
        l.await("video pause")
        assertFalse(s.isVideoActive)
        assertFalse(s.sendVideoFrame(idr))
        Thread.sleep(150)
        assertTrue(t.on(Channel.VIDEO).isEmpty())
        now.addAndGet(2_000)
        t.await(what = "empty VIDEO_DATA") { all -> all.any { it.channel == Channel.VIDEO && it.type == MsgType.VIDEO_DATA } }
        val beat = t.on(Channel.VIDEO).first().data!!
        assertEquals(0, beat.data.size)
        // VEHICLE_FOREGROUND resumes a paused stream with a key frame
        t.cmd(MsgType.VEHICLE_FOREGROUND)
        assertTrue(s.isVideoActive)
        assertTrue(l.has("vehicle foreground true"))
    }

    @Test
    fun pauseHeartbeatForVwStartsImmediately() {
        val (s, t, _) = session()
        connect(t, HeadUnitProfile.VW_CNS3_CHANNEL)
        startVideo(s, t)
        t.cmd(MsgType.VIDEO_ENCODER_PAUSE)
        val first = t.on(Channel.VIDEO).single()
        assertEquals(MsgType.VIDEO_HEARTBEAT, first.type)
        now.addAndGet(100)
        t.await(what = "second heartbeat") { all -> all.count { it.type == MsgType.VIDEO_HEARTBEAT } >= 2 }
    }

    @Test
    fun idleHeartbeatForVwCns2DelphiOnlyAfterTheFirstFrame() {
        val (s, t, _) = session()
        connect(t, HeadUnitProfile.VW_CNS2_DELPHI_CHANNEL)
        startVideo(s, t)
        now.addAndGet(1_500)
        Thread.sleep(150)
        assertTrue(t.on(Channel.VIDEO).isEmpty())
        assertTrue(s.sendVideoFrame(idr))
        now.addAndGet(1_000)
        t.await(what = "idle heartbeat") { all -> all.any { it.type == MsgType.VIDEO_HEARTBEAT } }
    }

    @Test
    fun mazdaGetsSmallPacketsAndSmallArt() {
        val (s, t, l) = session()
        connect(t, HeadUnitProfile.MAZDA_SMALL_PACKET_CHANNEL)
        assertEquals(HeadUnitProfile.MAZDA_CEILING_BPS, l.ceilings.single())
        startVideo(s, t)
        val big = Hex.parse("00 00 00 01 65") + ByteArray(40_000) { 7 }
        assertTrue(s.sendVideoFrame(big))
        val pieces = videoData(t)
        assertEquals(3, pieces.size)
        assertTrue(pieces.all { it.data.size <= HeadUnitProfile.SMALL_VIDEO_PACKET })
        assertArrayEquals(sps + pps + big, pieces.fold(ByteArray(0)) { acc, m -> acc + m.data })
        // MEDIA_INFO art above 12000 bytes is left out
        val art = ByteArray(20_000) { 1 }
        assertTrue(s.sendMediaInfo(MediaInfo("p", "s", "a", "b", 100), art))
        assertEquals(0, PbReader.bytes(PbReader.parse(t.cmds().last().body)!!, 5)!!.size)
        // PCM is split to the packet limit too
        assertTrue(s.audioInit(AudioStream.MEDIA, 48_000, 2))
        assertTrue(s.audioData(AudioStream.MEDIA, ByteArray(40_000)))
        val media = t.on(Channel.MEDIA).mapNotNull { it.data }.filter { it.type == MsgType.MEDIA_DATA }
        assertTrue(media.size >= 3)
        assertTrue(media.all { it.data.size <= HeadUnitProfile.SMALL_VIDEO_PACKET })
        assertEquals(40_000, media.sumOf { it.data.size })
    }

    @Test
    fun hondaXrvDropsOversizedKeyFramesAndCutsTheCeiling() {
        val (s, t, l) = session()
        connect(t, HeadUnitProfile.HONDA_XRV_CHANNEL)
        assertEquals(HeadUnitProfile.HONDA_XRV_CEILING_BPS, l.ceilings.single())
        startVideo(s, t)
        val huge = Hex.parse("00 00 00 01 65") + ByteArray(600_000)
        val keyRequests = l.count("key frame")
        assertFalse(s.sendVideoFrame(huge))
        assertEquals(keyRequests + 1, l.count("key frame"))
        assertTrue("the ceiling drops after an IDR above 450 KB", l.ceilings.size >= 2)
        assertTrue(l.ceilings.last() < HeadUnitProfile.HONDA_XRV_CEILING_BPS)
        assertFalse("P frames wait for a key frame that fits", s.sendVideoFrame(pFrame))
        assertTrue(s.sendVideoFrame(idr))
        assertTrue(s.sendVideoFrame(pFrame))
        assertTrue(videoData(t).none { it.data.size > HeadUnitProfile.HONDA_XRV_IDR_HARD_LIMIT })
    }

    @Test
    fun mobisCcncWholeWritesKeepaliveMicAndBtIdentify() {
        val (s, t, l) = session()
        connect(t, info = HuMsgs.huInfo(board = "CCNC", model = "CCNC"))
        assertTrue(t.wholeWrites)
        assertEquals(HeadUnitProfile.MOBIS_BITRATE, l.ceilings.single())
        t.cmd(MsgType.HU_FEATURE_CONFIG_RESPONSE, HuMsgs.features(FeatureConfig.VOICE_MIC to 0, "VOICE_WAKEUP" to 0))
        // VOICE_MIC -> MODULE_STATUS MIC right away
        val mic = Msgs.moduleStatusSingle(Module.MIC, 0)
        assertTrue(t.cmds().any { it.type == MsgType.MODULE_STATUS && it.body.contentEquals(mic) })
        t.cmd(MsgType.STATISTIC_INFO, HuMsgs.statistic(HeadUnitProfile.MOBIS_CHANNEL))
        t.awaitCmd(MsgType.MIC_RECORD_END, 3000)
        t.cmd(MsgType.BT_START_IDENTIFY_REQ, PbWriter().string(1, "11:22:33:44:55:66").toByteArray())
        assertArrayEquals(Msgs.btIdentifyResult(0, "11:22:33:44:55:66"), t.awaitCmd(MsgType.BT_IDENTIFY_RESULT_IND).body)

        // INIT_DONE announces the requested fps while the encoder runs at 20
        t.cmd(MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1280, 720, 30))
        assertArrayEquals(Msgs.videoEncoderInfo(1280, 720, 30), t.awaitCmd(MsgType.VIDEO_ENCODER_INIT_DONE).body)
        assertEquals(20, l.videoConfig!!.encoderFps)
        t.cmd(MsgType.VIDEO_ENCODER_START)
        s.setCodecConfig(sps + pps)
        assertTrue(s.sendVideoFrame(idr))
        now.addAndGet(250)
        t.await(what = "empty VIDEO_DATA after 200 ms") { all ->
            all.count { it.type == MsgType.VIDEO_DATA && it.data!!.data.isEmpty() } >= 1
        }
    }

    // ---------------- content encryption ----------------

    @Test
    fun contentEncryptionNegotiation() {
        val (s, t, l) = session(SessionConfig(device))
        connect(t, "12345678")
        t.cmd(MsgType.HU_FEATURE_CONFIG_RESPONSE, HuMsgs.features(FeatureConfig.CONTENT_ENCRYPTION to 1))
        t.awaitCmd(MsgType.MD_RSA_PUBLIC_KEY_REQUEST)
        t.cmd(MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1280, 720, 30))
        t.cmd(MsgType.VIDEO_ENCODER_START)
        s.setCodecConfig(sps + pps)
        assertFalse("no video before the key", s.sendVideoFrame(idr))

        val hu = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        t.cmd(MsgType.HU_RSA_PUBLIC_KEY_RESPONSE, PbWriter().string(1, Base64.getEncoder().encodeToString(hu.public.encoded)).toByteArray())
        val wrapped = PbReader.str(PbReader.parse(t.awaitCmd(MsgType.MD_AES_KEY_SEND_REQUEST).body)!!, 1)!!
        val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.DECRYPT_MODE, hu.private) }
        val key = SecretKeySpec(rsa.doFinal(Base64.getDecoder().decode(wrapped)), "AES")
        fun aes(mode: Int, b: ByteArray) = Cipher.getInstance("AES/ECB/PKCS5Padding").apply { init(mode, key) }.doFinal(b)

        // the head unit encrypts from now on; the session decrypts
        t.cmd(MsgType.HU_AES_REC_RESPONSE)
        assertEquals(MsgType.MD_ENCRYPT_READY, t.cmdTypes().last())
        assertTrue(t.cmds().last().body.isEmpty())
        l.await("encryption")
        assertTrue(s.encryptionActive)

        t.cmd(MsgType.HU_AUTHEN_RESULT, aes(Cipher.ENCRYPT_MODE, Msgs.authenResult(true)))
        l.await("auth true")
        t.cmd(MsgType.VIDEO_ENCODER_FRAME_RATE_CHANGE, aes(Cipher.ENCRYPT_MODE, Msgs.frameRate(20)))
        val doneMsg = t.cmds().last()
        assertEquals(MsgType.VIDEO_ENCODER_FRAME_RATE_CHANGE_DONE, doneMsg.type)
        assertArrayEquals(Msgs.frameRate(20), aes(Cipher.DECRYPT_MODE, doneMsg.body))

        assertTrue(s.sendVideoFrame(idr))
        val frame = videoData(t).single()
        assertArrayEquals(sps + pps + idr, aes(Cipher.DECRYPT_MODE, frame.data))
    }

    @Test
    fun encryptionProbeWhenNoInitArrives() {
        val (_, t, _) = session(SessionConfig(device))
        connect(t, "12345678")
        t.awaitCmd(MsgType.MD_RSA_PUBLIC_KEY_REQUEST, 4000)
    }

    // ---------------- audio ----------------

    @Test
    fun aFingerStillDownIsCancelledOnPauseAndClose() {
        fun raw(action: Int, x: Int, y: Int, px: Int = 0, py: Int = 0) =
            PbWriter().int32(1, action).int32(2, x).int32(3, y).int32(4, px).int32(5, py).toByteArray()
        val (s, t, l) = session()
        connect(t)
        t.receive(Channel.TOUCH, Wire.cmdInner(MsgType.TOUCH_ACTION, raw(TouchEvent.ACTION_DOWN, 10, 20)))
        t.receive(Channel.TOUCH, Wire.cmdInner(MsgType.TOUCH_ACTION, raw(TouchEvent.ACTION_POINTER_DOWN or (1 shl 8), 10, 20, 30, 40)))
        t.cmd(MsgType.VIDEO_ENCODER_PAUSE)
        l.await("video pause")
        assertEquals(TouchEvent(TouchEvent.ACTION_CANCEL_OR_CLICK, 10, 20, 30, 40), l.touches.last())
        assertEquals(3, l.touches.size)
        // nothing down: no CANCEL on close; a gesture click is a whole tap
        t.receive(Channel.TOUCH, Wire.cmdInner(MsgType.TOUCH_SINGLE_CLICK, PbWriter().int32(1, 5).int32(2, 6).toByteArray()))
        // a finger down at close: CANCEL before onClosed
        t.receive(Channel.TOUCH, Wire.cmdInner(MsgType.TOUCH_ACTION, raw(TouchEvent.ACTION_DOWN, 7, 8)))
        t.receive(Channel.TOUCH, Wire.cmdInner(MsgType.TOUCH_ACTION, raw(TouchEvent.ACTION_UP, 7, 8)))
        assertEquals(6, l.touches.size)
        t.receive(Channel.TOUCH, Wire.cmdInner(MsgType.TOUCH_ACTION, raw(TouchEvent.ACTION_DOWN, 1, 2)))
        s.close()
        assertEquals(TouchEvent(TouchEvent.ACTION_CANCEL_OR_CLICK, 1, 2), l.touches.last())
        assertEquals(8, l.touches.size)
    }

    @Test
    fun aSplitAudioBufferIsQueuedWholeOrNotAtAll() {
        val (s, t, _) = session()
        connect(t)
        assertTrue(s.audioInit(AudioStream.MEDIA, 48_000, 2))
        // 250 KiB = 3 messages; the queue takes up to 181 messages (a new one while 180 or fewer are queued)
        t.queuedAudio = 179
        assertFalse(s.audioData(AudioStream.MEDIA, ByteArray(250 * 1024)))
        assertTrue(t.on(Channel.MEDIA).none { it.type == MsgType.MEDIA_DATA })
        assertTrue("a single message still fits", s.audioData(AudioStream.MEDIA, ByteArray(4096)))
        t.queuedAudio = 178
        assertTrue(s.audioData(AudioStream.MEDIA, ByteArray(250 * 1024)))
        assertEquals(4, t.on(Channel.MEDIA).count { it.type == MsgType.MEDIA_DATA })
        t.queuedAudio = 181
        assertFalse(s.audioData(AudioStream.MEDIA, ByteArray(4096)))
        assertTrue("INIT/STOP are not held back by a full queue", s.audioStop(AudioStream.MEDIA))
    }

    @Test
    fun audioTimestampsAndSplitting() {
        val (s, t, _) = session()
        assertFalse("no audio before the handshake", s.audioInit(AudioStream.MEDIA, 48_000, 2))
        connect(t)
        assertTrue(s.audioInit(AudioStream.MEDIA, 48_000, 2))
        assertTrue(s.audioData(AudioStream.MEDIA, ByteArray(250 * 1024)))
        assertTrue(s.audioStop(AudioStream.MEDIA))
        val media = t.on(Channel.MEDIA).map { it.data!! }
        assertEquals(MsgType.MEDIA_INIT, media.first().type)
        assertEquals(0, media.first().timestamp)
        assertArrayEquals(Msgs.audioInit(48_000, 2, 16), media.first().data)
        val data = media.filter { it.type == MsgType.MEDIA_DATA }
        assertEquals(3, data.size)
        assertTrue(data.all { it.data.size <= 100 * 1024 && it.timestamp == (wallMs and 0xFFFFFFFFL).toInt() })
        assertEquals(MsgType.MEDIA_STOP, media.last().type)
        assertEquals(0, media.last().timestamp)

        assertTrue(s.audioInit(AudioStream.TTS, 16_000, 1))
        assertTrue(s.audioData(AudioStream.TTS, ByteArray(120 * 1024)))
        assertTrue(t.on(Channel.TTS).map { it.data!! }.filter { it.type == MsgType.TTS_DATA }.all { it.data.size <= 50 * 1024 })
        assertTrue(s.mediaPause())
        assertTrue(s.mediaResume())
        assertEquals(listOf(MsgType.MEDIA_PAUSE, MsgType.MEDIA_RESUME_PLAY), t.on(Channel.MEDIA).takeLast(2).map { it.type })
    }

    @Test
    fun micRecordingAndMicData() {
        val (s, t, l) = session()
        assertFalse("no recording before the handshake", s.requestMicRecording(true))
        connect(t)
        // VW CNS2 Delphi cuts MIC_DATA into 256-byte frames
        val pcm = ByteArray(1024) { (it * 3).toByte() }
        val inner = Wire.dataInner(MsgType.VR_MIC_DATA, 0, pcm)
        for (piece in inner.toList().chunked(256)) t.receive(Channel.VR, piece.toByteArray())
        assertArrayEquals(pcm, l.mic.single())
        assertTrue(s.requestMicRecording(true))
        assertEquals(listOf(MsgType.MIC_RECORD_RECOG_START, MsgType.MODULE_STATUS), t.cmdTypes().takeLast(2))
        assertArrayEquals(Msgs.moduleStatusSingle(Module.VR, 1), t.cmds().last().body)
        // the head unit echoes VR=1: not a voice key
        t.cmd(MsgType.MODULE_CONTROL, HuMsgs.moduleControl(Module.VR, 1))
        assertFalse(l.has("voice key"))
        assertTrue(s.requestMicRecording(false))
        assertEquals(listOf(MsgType.MIC_RECORD_END, MsgType.MODULE_STATUS), t.cmdTypes().takeLast(2))
        now.addAndGet(2_000)
        t.cmd(MsgType.MODULE_CONTROL, HuMsgs.moduleControl(Module.VR, 1))
        assertTrue(l.has("voice key"))
    }

    // ---------------- calls ----------------

    @Test
    fun callsAreReportedOnlyToVerifiedHeadUnits() {
        val (unknown, t1, _) = session()
        connect(t1, "12345678")
        settle(t1)
        unknown.setCallState(CallState.RINGING)
        assertTrue(t1.cmds().isEmpty())

        val (vw, t2, _) = session()
        connect(t2, HeadUnitProfile.VW_CNS2_DELPHI_CHANNEL)
        settle(t2)
        vw.setCallState(CallState.RINGING)
        assertEquals(listOf(MsgType.MODULE_STATUS, MsgType.TELE_STATE_CHANGE_INCOMING), t2.cmdTypes())
        assertArrayEquals(Msgs.moduleStatusSingle(Module.PHONE, 1), t2.cmds()[0].body)
        vw.setCallState(CallState.OFFHOOK)
        vw.setCallState(CallState.OFFHOOK) // no change, nothing sent
        vw.setCallState(CallState.IDLE)
        assertEquals(
            listOf(
                MsgType.MODULE_STATUS, MsgType.TELE_STATE_CHANGE_INCOMING,
                MsgType.MODULE_STATUS, MsgType.TELE_STATE_CHANGE_OUTGOING,
                MsgType.MODULE_STATUS, MsgType.TELE_STATE_CHANGE_IDLE, MsgType.FOREGROUND,
            ),
            t2.cmdTypes(),
        )

        val (always, t3, _) = session(SessionConfig(device, contentEncryption = false, callReporting = CallReporting.ALWAYS))
        connect(t3, "12345678")
        settle(t3)
        always.setCallState(CallState.RINGING)
        assertEquals(listOf(MsgType.MODULE_STATUS, MsgType.TELE_STATE_CHANGE_INCOMING), t3.cmdTypes())
    }

    // ---------------- metadata ----------------

    @Test
    fun subscriptionsGateMetadata() {
        val (s, t, l) = session()
        connect(t)
        // music starts subscribed, navigation does not
        assertTrue(s.musicSubscribed)
        assertFalse(s.navigationSubscribed)
        val turn = NaviTurn(NaviTurn.ACTION_SHOW, TurnCode.RIGHT, " Main\u0000 St ", 500, 120, 10)
        assertFalse(s.sendNaviTurn(turn))

        t.cmd(MsgType.CARLIFE_DATA_SUBSCRIBE, HuMsgs.subscribe(Subscription.NAVIGATION))
        assertArrayEquals(Hex.parse("08 01 12 04 08 00 10 01"), t.awaitCmd(MsgType.CARLIFE_DATA_SUBSCRIBE_DONE).body)
        t.cmd(MsgType.CARLIFE_DATA_SUBSCRIBE_START, HuMsgs.subscribe(Subscription.NAVIGATION))
        l.await("subscription true true")
        assertTrue(s.sendNaviTurn(turn))
        val navi = PbReader.parse(t.cmds().last().body)!!
        assertEquals("Main St", PbReader.str(navi, 3))
        assertEquals(TurnCode.RIGHT, PbReader.int(navi, 2))

        assertTrue(s.sendMediaInfo(MediaInfo("Player", "Song", "Artist", "Album", 200)))
        assertEquals(MsgType.MEDIA_INFO, t.cmdTypes().last())
        t.cmd(MsgType.CARLIFE_DATA_SUBSCRIBE_STOP, HuMsgs.subscribe(Subscription.MUSIC))
        assertFalse(s.musicSubscribed)
        assertFalse(s.sendMediaInfo(MediaInfo("Player", "Song", "Artist", "Album", 200)))
        assertFalse(s.sendMediaProgress(1000))
    }

    @Test
    fun progressGoesForwardAtMostOnceASecond() {
        val (s, t, _) = session()
        connect(t)
        assertTrue(s.sendMediaProgress(1_000))
        assertFalse(s.sendMediaProgress(1_500))
        now.addAndGet(1_000)
        assertTrue(s.sendMediaProgress(2_000))
        assertTrue("a jump back goes at once", s.sendMediaProgress(0))
        assertArrayEquals(Msgs.mediaProgress(0), t.cmds().last().body)
    }

    @Test
    fun hondaClusterGetsTheIconFieldAndAShortRoad() {
        val (s, t, _) = session(SessionConfig(device, contentEncryption = false, naviField6 = carlife.phone.protocol.NaviField6.TIME))
        connect(t, "20772115")
        t.cmd(MsgType.CARLIFE_DATA_SUBSCRIBE_START, HuMsgs.subscribe(Subscription.NAVIGATION))
        assertTrue(s.sendNaviTurn(NaviTurn(NaviTurn.ACTION_SHOW, TurnCode.LEFT, "Нахимовский проспект", 900, 300, 40)))
        val f = PbReader.parse(t.cmds().last().body)!!
        assertEquals("Нахимовский", PbReader.str(f, 3))
        assertEquals(listOf(0, 2), PbReader.all(f, 6).map { it.wire })
    }

    @Test
    fun semidriveRepeatsMediaInfo() {
        val (s, t, _) = session()
        connect(t, HeadUnitProfile.SEMIDRIVE_X9_CHANNEL)
        assertTrue(s.sendMediaInfo(MediaInfo("Player", "Song", "Artist", "Album", 200), ByteArray(100)))
        t.await(2000, "repeated MEDIA_INFO") { all -> all.count { it.type == MsgType.MEDIA_INFO } == 2 }
    }

    // ---------------- input and head unit events ----------------

    @Test
    fun touchHardKeysAndKiaPhoneKey() {
        val (_, t, l) = session()
        connect(t, HeadUnitProfile.KIA_20032131_CHANNEL)
        t.receive(Channel.TOUCH, Wire.cmdInner(MsgType.TOUCH_ACTION, Msgs.touchAction(0, 640, 360)))
        assertEquals(TouchEvent(0, 640, 360), l.touches.single())
        t.receive(Channel.TOUCH, Wire.cmdInner(MsgType.TOUCH_CAR_HARD_KEY_CODE, Msgs.hardKey(HardKey.SEEK_ADD)))
        assertTrue(l.has("key ${HardKey.SEEK_ADD}"))

        // Kia Seltos: LAUNCH_MODE_PHONE twice within ~200 ms = one phone key
        t.cmd(MsgType.LAUNCH_MODE_PHONE)
        now.addAndGet(200)
        t.cmd(MsgType.LAUNCH_MODE_PHONE)
        assertEquals(1, l.count("key ${HardKey.PHONE_CALL}"))
        now.addAndGet(1_000)
        t.cmd(MsgType.LAUNCH_MODE_PHONE)
        assertEquals(2, l.count("key ${HardKey.PHONE_CALL}"))
        assertFalse(l.has("launch LAUNCH_MODE_PHONE"))

        val (_, other, ol) = session()
        connect(other, "12345678")
        other.cmd(MsgType.LAUNCH_MODE_PHONE)
        assertTrue(ol.has("launch LAUNCH_MODE_PHONE"))
    }

    @Test
    fun musicControlAndOtherEvents() {
        val (_, t, l) = session()
        connect(t)
        settle(t)
        // no answer from the app: nothing is sent
        t.cmd(MsgType.MODULE_CONTROL, HuMsgs.moduleControl(Module.MUSIC, 0))
        assertTrue(t.cmds().isEmpty())
        l.musicAnswer = true
        t.cmd(MsgType.MODULE_CONTROL, HuMsgs.moduleControl(Module.MUSIC, 1))
        assertArrayEquals(Msgs.moduleStatusSingle(Module.MUSIC, 1), t.cmds().single().body)
        t.cmd(MsgType.MODULE_CONTROL, HuMsgs.moduleControl(Module.NAVI, 0))
        assertTrue(l.has("module ${Module.NAVI}=0"))
        t.cmd(MsgType.PAUSE_MEDIA)
        assertTrue(l.has("pause media"))
        t.cmd(MsgType.BT_HFP_INDICATION, PbWriter().int32(1, 4).toByteArray())
        assertTrue(l.has("hfp indication 4"))
        t.cmd(MsgType.HU_GEAR_INFO, Msgs.gearInfo(5))
        assertTrue(l.has("gear R"))
        t.cmd(MsgType.CAR_VELOCITY, PbWriter().int32(1, 50).toByteArray())
        assertTrue(l.has("speed 50"))
        t.cmd(MsgType.HU_ACTIVE_INFO, ByteArray(0))
        assertTrue(l.has("command HU_ACTIVE_INFO"))
        t.cmd(MsgType.VEHICLE_BACKGROUND)
        assertTrue(l.has("vehicle foreground false"))
    }

    @Test
    fun themeAndBluetoothPairing() {
        val (_, t, l) = session(SessionConfig(device, contentEncryption = false, themeMode = 1))
        connect(t)
        t.cmd(MsgType.REQUEST_MD_THEME_STATE)
        assertArrayEquals(Msgs.themeState(1), t.cmds().last().body)
        t.cmd(MsgType.CHANGE_MD_THEME, Msgs.themeState(2))
        l.await("theme 2")
        t.cmd(MsgType.REQUEST_MD_THEME_STATE)
        assertArrayEquals("the head unit's last theme wins over the default", Msgs.themeState(2), t.cmds().last().body)
        l.theme = 0
        t.cmd(MsgType.REQUEST_MD_THEME_STATE)
        assertArrayEquals(Msgs.themeState(0), t.cmds().last().body)

        l.bluetooth = PhoneBluetooth("AA:BB:CC:DD:EE:FF", "Phone")
        t.cmd(MsgType.HU_BT_PAIR_INFO, Msgs.btPairInfo("11:22:33:44:55:66", "Car"))
        assertTrue(l.has("bt pair 11:22:33:44:55:66"))
        val reply = t.awaitCmd(MsgType.MD_BT_PAIR_INFO)
        assertArrayEquals(Msgs.btPairInfo("AA:BB:CC:DD:EE:FF", "Phone", status = 1), reply.body)
    }

    // ---------------- end of the session ----------------

    @Test
    fun closeByUserSendsTheGoodbyeFirst() {
        val (s, t, l) = session()
        connect(t)
        s.closeByUser()
        assertEquals(MsgType.MD_MANUAL_DISCONNECT, t.cmdTypes().last())
        assertTrue(t.closed)
        assertTrue(s.isClosed)
        assertEquals(false, l.closedByHeadUnit)
        assertFalse(s.sendCommand(MsgType.FOREGROUND, null))
    }

    @Test
    fun headUnitExitAndLinkLoss() {
        val (s, t, l) = session()
        connect(t)
        t.cmd(MsgType.MD_EXIT)
        assertTrue(s.isClosed)
        assertTrue(t.closed)
        assertEquals(true, l.closedByHeadUnit)

        val (s2, t2, l2) = session()
        t2.fail("read EOF")
        assertTrue(s2.isClosed)
        assertEquals("read EOF", l2.closedReason)
        assertEquals(1, l2.count("closed"))
        s2.close()
        assertEquals(1, l2.count("closed"))
    }

    @Test
    fun writeStallSuspendsAndResumesTheEncoder() {
        val (s, t, l) = session()
        connect(t)
        startVideo(s, t)
        t.writeAgeMs = 6_000
        l.await("stall true", 3000)
        t.writeAgeMs = 0
        l.await("stall false", 3000)
        assertEquals(1, s.stats().writeStalls)
    }

    @Test
    fun wirelessSessionUsesTheWifiPauseInterval() {
        val (s, t, _) = session(kind = TransportKind.WIFI_TCP6)
        connect(t, "12345678")
        assertTrue(s.profile.wireless)
        startVideo(s, t)
        t.cmd(MsgType.VIDEO_ENCODER_PAUSE)
        now.addAndGet(900)
        t.await(what = "empty VIDEO_DATA after 900 ms") { all -> all.any { it.type == MsgType.VIDEO_DATA } }
        assertNotNull(t.on(Channel.VIDEO).first().data)
        assertNull(s.profile.maxVideoPacket)
        assertTrue(AnnexB.isKeyFrame(idr))
    }

    @Test
    fun newCodecConfigMidStreamIsSentBeforeTheNextKeyFrame() {
        val (s, t, _) = session()
        connect(t)
        startVideo(s, t)
        assertTrue(s.sendVideoFrame(idr))
        assertTrue(s.sendVideoFrame(pFrame))
        // the encoder is reconfigured: new SPS/PPS arrive as a config-only buffer
        val sps2 = Hex.parse("00 00 00 01 67 64 00 28 AC")
        val pps2 = Hex.parse("00 00 00 01 68 EE 3C B0")
        assertTrue(s.sendVideoFrame(sps2 + pps2))
        // a P frame encoded against the old parameters must not reach the head unit after the new config
        assertFalse(s.sendVideoFrame(pFrame))
        assertTrue(s.sendVideoFrame(idr))
        val frames = videoData(t).map { it.data }
        assertEquals(3, frames.size)
        assertArrayEquals(sps + pps + idr, frames[0])
        assertArrayEquals(pFrame, frames[1])
        assertArrayEquals(sps2 + pps2 + idr, frames[2])
        // the same configuration again changes nothing
        s.setCodecConfig(sps2 + pps2)
        assertTrue(s.sendVideoFrame(pFrame))
    }

    @Test
    fun overflowLowersTheLinkBitrateAndCalmRaisesItAgain() {
        val (s, t, l) = session()
        connect(t)
        startVideo(s, t)
        assertTrue(s.sendVideoFrame(idr))
        t.queuedVideo = VideoQueueLimit.MAX_FRAMES + 1
        assertFalse(s.sendVideoFrame(pFrame))
        // drain not measured by the fake transport: 0.7 of 2.56 Mbit/s
        l.await("link 1792000")
        t.queuedVideo = 0
        // above the last cut the first step waits the probe hold after the congestion
        now.addAndGet(LinkBitrate.UP_AFTER_MS)
        Thread.sleep(300)
        assertFalse(l.events.contains("link 2240000"))
        now.addAndGet(LinkBitrate.PROBE_HOLD_MS - LinkBitrate.UP_AFTER_MS)
        l.await("link 2240000")
        repeat(2) { now.addAndGet(LinkBitrate.UP_AFTER_MS) }
        l.await("link 2560000")
        assertEquals(1, l.count("link 2560000"))
    }

    @Test
    fun queuedVideoIsDroppedWhenTheHeadUnitPausesStartsOrResets() {
        val (s, t, l) = session()
        connect(t)
        startVideo(s, t)
        l.await("video start")
        assertEquals(1, t.videoDrops)
        assertTrue(s.sendVideoFrame(idr))
        t.cmd(MsgType.VIDEO_ENCODER_PAUSE)
        l.await("video pause")
        assertEquals(2, t.videoDrops)
        t.cmd(MsgType.GO_TO_FOREGROUND)
        t.await(what = "second START") { l.count("video start") == 2 }
        assertEquals(3, t.videoDrops)
        assertTrue(s.sendVideoFrame(idr))
        val requests = l.count("key frame")
        t.cmd(MsgType.VIDEO_ENCODER_RESET)
        t.await(what = "key frame request") { l.count("key frame") > requests }
        assertEquals(4, t.videoDrops)
        assertFalse(s.sendVideoFrame(pFrame)) // after RESET only a key frame (with SPS + PPS) goes first
        assertTrue(s.sendVideoFrame(idr))
        assertArrayEquals(sps + pps + idr, videoData(t).last().data)
    }

    @Test
    fun aKeyFrameRequestLostWithTheRefusedAnswerIsSentAgain() {
        val (s, t, l) = session()
        connect(t)
        startVideo(s, t)
        l.await("key frame")
        assertTrue(s.sendVideoFrame(idr))
        now.addAndGet(IdrThrottle.MIN_INTERVAL_MS)
        t.queuedVideo = VideoQueueLimit.MAX_FRAMES + 1
        assertFalse(s.sendVideoFrame(pFrame)) // overflow: the next key frame is asked for
        t.await(what = "overflow request") { l.count("key frame") == 2 }
        now.addAndGet(100)
        assertFalse(s.sendVideoFrame(idr)) // the answer is refused as well: the queue is still full
        t.queuedVideo = 0
        now.addAndGet(100)
        assertFalse(s.sendVideoFrame(pFrame)) // waiting for a key frame; the request is still recent
        Thread.sleep(200)
        assertEquals(2, l.count("key frame"))
        now.addAndGet(IdrThrottle.MIN_INTERVAL_MS - 200)
        assertFalse(s.sendVideoFrame(pFrame)) // still waiting, the interval has passed: ask again
        t.await(what = "second request") { l.count("key frame") == 3 }
        assertTrue(s.sendVideoFrame(idr))
        assertTrue(s.sendVideoFrame(pFrame))
    }

    @Test
    fun adaptiveBitrateCanBeTurnedOff() {
        val (s, t, l) = session(SessionConfig(device, contentEncryption = false, adaptiveBitrate = false))
        connect(t)
        startVideo(s, t)
        assertTrue(s.sendVideoFrame(idr))
        t.queuedVideo = VideoQueueLimit.MAX_FRAMES + 1
        assertFalse(s.sendVideoFrame(pFrame))
        Thread.sleep(300)
        assertFalse(l.events.any { it.startsWith("link ") })
    }
}
