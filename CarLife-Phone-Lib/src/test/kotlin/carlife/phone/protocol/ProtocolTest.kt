package carlife.phone.protocol

import carlife.phone.video.AnnexB
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Byte layouts of the CarLife wire format, framing, reassembly and message bodies. */
class ProtocolTest {

    private fun hex(s: String) = Hex.parse(s)

    private fun frame(chan: Int, inner: ByteArray) = Wire.outerHeader(chan, inner.size) + inner

    @Test
    fun huProtocolVersion() {
        val body = Msgs.protocolVersion(1, 0)
        assertArrayEquals(hex("08 01 10 00"), body)
        val inner = Wire.cmdInner(MsgType.HU_PROTOCOL_VERSION, body)
        assertArrayEquals(hex("00 04 00 00 00 01 80 01 08 01 10 00"), inner)
        assertArrayEquals(hex("00 00 00 01 00 00 00 0C"), Wire.outerHeader(Channel.CMD, inner.size))
    }

    @Test
    fun matchStatus() {
        val inner = Wire.cmdInner(MsgType.PROTOCOL_VERSION_MATCH_STATUS, Msgs.matchStatus(1))
        assertArrayEquals(hex("00 02 00 00 00 01 00 02 08 01"), inner)
        assertArrayEquals(hex("00 00 00 01 00 00 00 0A"), Wire.outerHeader(Channel.CMD, inner.size))
    }

    @Test
    fun videoEncoderInit() {
        val inner = Wire.cmdInner(MsgType.VIDEO_ENCODER_INIT, Msgs.videoEncoderInfo(1280, 720, 0))
        assertArrayEquals(hex("00 08 00 00 00 01 80 07 08 80 0A 10 D0 05 18 00"), inner)
        assertArrayEquals(hex("00 00 00 01 00 00 00 10"), Wire.outerHeader(Channel.CMD, inner.size))
    }

    @Test
    fun videoEncoderInitDone() {
        assertArrayEquals(hex("08 80 0A 10 D0 05 18 1E"), Msgs.videoEncoderInfo(1280, 720, 30))
        val inner = Wire.cmdInner(MsgType.VIDEO_ENCODER_INIT_DONE, Msgs.videoEncoderInfo(1280, 720, 30))
        assertArrayEquals(hex("00 08 00 00 00 01 00 08 08 80 0A 10 D0 05 18 1E"), inner)
    }

    @Test
    fun videoEncoderStartEmptyBody() {
        val inner = Wire.cmdInner(MsgType.VIDEO_ENCODER_START, null)
        assertArrayEquals(hex("00 00 00 00 00 01 80 09"), inner)
        assertArrayEquals(hex("00 00 00 01 00 00 00 08"), Wire.outerHeader(Channel.CMD, inner.size))
    }

    @Test
    fun foregroundIsEightBytes() {
        assertArrayEquals(hex("00 00 00 00 00 01 00 1B"), Wire.cmdInner(MsgType.FOREGROUND, null))
    }

    @Test
    fun authenMessages() {
        assertArrayEquals(hex("08 01"), Msgs.authenResult(true))
        assertArrayEquals(hex("08 00"), Msgs.authenResult(false))
        assertArrayEquals(
            hex("00 02 00 00 00 01 00 4B 08 01"),
            Wire.cmdInner(MsgType.MD_AUTHEN_RESULT, Msgs.authenResult(true)),
        )
        assertArrayEquals(hex("0A 00"), Msgs.authenResponse(""))
        assertArrayEquals(hex("0A 03 61 62 63"), Msgs.authenResponse("abc"))
        val req = PbReader.parse(Msgs.authenRequest("CarLife_1.0.0"))!!
        assertEquals("CarLife_1.0.0", PbReader.str(req, 1))
        assertEquals(
            "{randomValue=\"CarLife_1.0.0\"}",
            PbText.render(Msgs.authenRequest("CarLife_1.0.0"), Schemas.authenRequest),
        )
    }

    @Test
    fun touchActionDown() {
        val body = hex("08 00 10 80 05 18 E8 02")
        assertArrayEquals(body, Msgs.touchAction(0, 640, 360))
        val inner = Wire.cmdInner(MsgType.TOUCH_ACTION, body)
        assertArrayEquals(hex("00 08 00 00 00 06 80 01 08 00 10 80 05 18 E8 02"), inner)
        assertArrayEquals(hex("00 00 00 06 00 00 00 10"), Wire.outerHeader(Channel.TOUCH, inner.size))

        val m = Wire.parseCmd(inner)!!
        assertEquals(MsgType.TOUCH_ACTION, m.type)
        val f = PbReader.parse(m.body)!!
        assertEquals(0, PbReader.int(f, 1))
        assertEquals(640, PbReader.int(f, 2))
        assertEquals(360, PbReader.int(f, 3))
        assertEquals("{action=0 x=640 y=360}", PbText.render(m.body, Schemas.touchAction))
    }

    @Test
    fun touchActionParse() {
        val one = TouchEvent.parse(MsgType.TOUCH_ACTION, Msgs.touchAction(2, 640, 360))!!
        assertEquals(TouchEvent(2, 640, 360), one)
        assertEquals(1, one.fingers)

        // POINTER_DOWN of index 1 (261) with the second finger in fields 4 and 5
        val body = Msgs.touchAction(261, 100, 200, 300, 400)
        assertArrayEquals(hex("08 85 02 10 64 18 C8 01 20 AC 02 28 90 03"), body)
        val two = TouchEvent.parse(MsgType.TOUCH_ACTION, body)!!
        assertEquals(TouchEvent(261, 100, 200, 300, 400), two)
        assertEquals(5, two.masked)
        assertEquals(1, two.pointerIndex)
        assertEquals(2, two.fingers)
        assertEquals("{action=261 x=100 y=200 pointerx=300 pointery=400}", PbText.render(body, Schemas.touchAction))

        assertEquals(2, TouchEvent.parse(MsgType.TOUCH_ACTION, Msgs.touchAction(2, 1, 2, 3, 4))!!.fingers)
        // POINTER_UP of index 0 without second-finger coordinates: still two fingers
        val up0 = TouchEvent.parse(MsgType.TOUCH_ACTION, Msgs.touchAction(6, 1, 2))!!
        assertEquals(6, up0.action)
        assertEquals(2, up0.fingers)
    }

    @Test
    fun touchGestureParse() {
        val p = PbWriter().int32(1, 10).int32(2, 20).toByteArray()
        assertEquals(TouchEvent(0, 10, 20, gesture = true), TouchEvent.parse(MsgType.TOUCH_ACTION_DOWN, p))
        assertEquals(TouchEvent(3, 10, 20, gesture = true), TouchEvent.parse(MsgType.TOUCH_SINGLE_CLICK, p))
        assertEquals(TouchEvent(261, 10, 20, gesture = true), TouchEvent.parse(MsgType.TOUCH_ACTION_POINTER_DOWN, p))
        assertEquals(TouchEvent(6, 10, 20, gesture = true), TouchEvent.parse(MsgType.TOUCH_ACTION_POINTER_UP, p))
        assertEquals(TouchEvent(262, 10, 20, gesture = true), TouchEvent.parse(MsgType.TOUCH_ACTION_OTHERPOINTER_UP, p))
        val move2 = PbWriter().int32(1, 10).int32(2, 20).int32(3, 30).int32(4, 40).toByteArray()
        assertEquals(TouchEvent(2, 10, 20, 30, 40, gesture = true), TouchEvent.parse(MsgType.TOUCH_ACTION_MOVE, move2))
        assertNull(TouchEvent.parse(MsgType.TOUCH_CAR_HARD_KEY_CODE, p))
    }

    @Test
    fun hardKeys() {
        assertEquals(HardKey.SEEK_ADD, HardKey.parse(Msgs.hardKey(HardKey.SEEK_ADD)))
        assertEquals(87, HardKey.toAndroidKeyCode(HardKey.SEEK_ADD))
        assertEquals(7, HardKey.toAndroidKeyCode(HardKey.NUMBER_0))
        assertEquals(16, HardKey.toAndroidKeyCode(HardKey.NUMBER_9))
        assertNull(HardKey.toAndroidKeyCode(HardKey.VOLUME_ADD))
        assertEquals(1, HardKey.rotaryDelta(HardKey.SELECTOR_NEXT))
        assertEquals(-1, HardKey.rotaryDelta(HardKey.SELECTOR_PREVIOUS))
        assertNull(HardKey.rotaryDelta(HardKey.OK))
    }

    @Test
    fun videoDataHeader() {
        val h264 = hex("00 00 00 01 67 AA 00 00 00 01 68 BB 00 00 00 01 65 CC DD")
        val inner = Wire.dataInner(MsgType.VIDEO_DATA, 0x11223344, h264)
        assertArrayEquals(hex("00 00 00 13  11 22 33 44  00 02 00 01") + h264, inner)
        val m = Wire.parseData(inner)!!
        assertEquals(MsgType.VIDEO_DATA, m.type)
        assertEquals(0x11223344, m.timestamp)
        assertEquals(h264.size, m.declaredLength)
        assertArrayEquals(h264, m.data)
        assertFalse(m.truncated)
        assertArrayEquals(hex("00 00 00 00  00 00 00 01  00 02 00 02"), Wire.dataInner(MsgType.VIDEO_HEARTBEAT, 1, null))
        assertEquals(MsgType.VIDEO_DATA, Wire.typeOf(Channel.VIDEO, inner))
        assertNull(Wire.typeOf(Channel.VIDEO, ByteArray(11)))
    }

    @Test
    fun parserHandlesAnySplit() {
        val a = frame(Channel.CMD, Wire.cmdInner(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(1, 0)))
        val b = frame(Channel.TOUCH, Wire.cmdInner(MsgType.TOUCH_ACTION, Msgs.touchAction(0, 640, 360)))
        val c = frame(Channel.CMD, Wire.cmdInner(MsgType.VIDEO_ENCODER_START, null))
        val all = a + b + c

        for (step in listOf(1, 2, 3, 7, 8, 9, 16, 1000)) {
            val p = FrameParser()
            val got = ArrayList<Pair<Int, ByteArray>>()
            var o = 0
            while (o < all.size) {
                val n = minOf(step, all.size - o)
                p.feed(all, o, n) { ch, inner -> got.add(ch to inner) }
                o += n
            }
            assertEquals("step=$step", 3, got.size)
            assertEquals(Channel.CMD, got[0].first)
            assertEquals(Channel.TOUCH, got[1].first)
            assertEquals(MsgType.TOUCH_ACTION, Wire.parseCmd(got[1].second)!!.type)
            assertEquals(MsgType.VIDEO_ENCODER_START, Wire.parseCmd(got[2].second)!!.type)
            assertEquals(0, p.pending())
        }
    }

    @Test
    fun parserDetectsDesync() {
        val p = FrameParser()
        p.feed(hex("FF FF FF FF 00 00 00 04 00 00 00 00"), 0, 12) { _, _ -> fail("garbage delivered") }
        assertTrue(p.searching)
        assertEquals(0, p.resyncs)
    }

    private fun heartbeat() = frame(Channel.VIDEO, Wire.dataInner(MsgType.VIDEO_HEARTBEAT, 0, null))
    private fun version() = frame(Channel.CMD, Wire.cmdInner(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(4, 2)))

    private fun types(p: FrameParser, data: ByteArray, step: Int = data.size): List<Pair<Int, Int>> {
        val got = ArrayList<Pair<Int, Int>>()
        var o = 0
        while (o < data.size) {
            val n = minOf(step, data.size - o)
            p.feed(data, o, n) { ch, inner ->
                val at = if (Channel.isCmdStyle(ch)) 4 else 8
                // Shifted bytes delivered before the parser notices can be shorter than a header.
                if (inner.size >= at + 4) got.add(ch to Wire.u32(inner, at))
            }
            o += n
        }
        return got
    }

    /** The 12-byte inner message of one heartbeat transfer was lost; framing must come back on its own. */
    @Test
    fun parserResyncsAfterLostTransfer() {
        val hb = heartbeat()
        val lost = hb.copyOfRange(0, 8) // outer header whose inner message never arrived
        val after = version() + heartbeat() + version()
        for (step in listOf(1, 7, 8, 12, 20, 1000)) {
            val skipped = ArrayList<Long>()
            var losses = 0
            val p = FrameParser(onDesync = { losses++ }) { skipped.add(it) }
            val got = types(p, hb + lost + heartbeat() + after, step)
            assertEquals("step=$step", 1, p.resyncs)
            assertFalse(p.searching)
            assertEquals(0, p.pending())
            assertEquals(
                "step=$step",
                listOf(
                    Channel.CMD to MsgType.HU_PROTOCOL_VERSION, Channel.VIDEO to MsgType.VIDEO_HEARTBEAT,
                    Channel.CMD to MsgType.HU_PROTOCOL_VERSION,
                ),
                got.takeLast(3),
            )
            assertTrue(skipped.single() > 0)
            assertEquals("step=$step", 1, losses)
        }
    }

    @Test
    fun parserResyncsAfterStaleBytesAtSessionStart() {
        // The previous session's heartbeat with its first four bytes already consumed.
        val stale = heartbeat().copyOfRange(4, 20)
        val p = FrameParser()
        val got = types(p, stale + version() + heartbeat())
        assertEquals(listOf(Channel.CMD to MsgType.HU_PROTOCOL_VERSION, Channel.VIDEO to MsgType.VIDEO_HEARTBEAT), got)
        assertEquals(1, p.resyncs)
    }

    @Test
    fun parserResyncKeepsHeaderOnlyFrames() {
        // A header-only frame with the body in the next outer frame is a valid resync point.
        val inner = Wire.cmdInner(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(4, 2))
        val split = frame(Channel.CMD, inner.copyOfRange(0, 8)) + frame(Channel.CMD, inner.copyOfRange(8, inner.size))
        val p = FrameParser()
        val got = ArrayList<Pair<Int, ByteArray>>()
        p.feed(hex("FF FF FF FF 01") + split, 0, 5 + split.size) { ch, b -> got.add(ch to b) }
        assertEquals(1, p.resyncs)
        assertEquals(2, got.size)
        val assembled = ArrayList<ByteArray>()
        val a = InnerAssembler()
        got.forEach { (ch, b) -> a.feed(ch, b) { _, m -> assembled.add(m) } }
        assertArrayEquals(inner, assembled.single())
    }

    @Test
    fun parserDoesNotResyncInsidePcm() {
        val rnd = java.util.Random(7)
        val noise = ByteArray(256 * 1024).also { rnd.nextBytes(it) }
        val p = FrameParser()
        p.feed(hex("FF FF FF FF"), 0, 4) { _, _ -> }
        p.feed(hex("00 00 00 00"), 0, 4) { _, _ -> }
        val got = types(p, noise, 4096)
        assertTrue("random bytes produced $got", got.isEmpty())
        assertTrue(p.searching)
        assertTrue("parser keeps only a possible header tail", p.pending() < 64)
        assertEquals(listOf(Channel.CMD to MsgType.HU_PROTOCOL_VERSION), types(p, version()))
    }

    @Test
    fun writeSequenceSplitsHeaderAndChunks() {
        val small = Wire.cmdInner(MsgType.VIDEO_ENCODER_START, null)
        val s = Wire.writeSequence(Channel.CMD, small)
        assertEquals(2, s.size)
        assertEquals(8, s[0].size)
        assertArrayEquals(small, s[1])

        val big = Wire.dataInner(MsgType.VIDEO_DATA, 0, ByteArray(40000) { 1 })
        val seq = Wire.writeSequence(Channel.VIDEO, big)
        assertEquals(8, seq[0].size)
        assertEquals(big.size, Wire.u32(seq[0], 4))
        assertEquals(Channel.VIDEO, Wire.u32(seq[0], 0))
        assertTrue(seq.drop(1).all { it.size <= Wire.CHUNK })
        assertEquals(4, seq.size) // header + 16384 + 16384 + 7244
        val joined = seq.drop(1).fold(ByteArray(0)) { acc, x -> acc + x }
        assertArrayEquals(big, joined)
    }

    @Test
    fun writeWholeIsHeaderPlusOneBody() {
        val big = Wire.dataInner(MsgType.VIDEO_DATA, 0, ByteArray(40000) { 1 })
        val w = Wire.writeWhole(Channel.VIDEO, big)
        assertEquals(2, w.size)
        assertEquals(8, w[0].size)
        assertEquals(big.size, Wire.u32(w[0], 4))
        assertEquals(Channel.VIDEO, Wire.u32(w[0], 0))
        assertTrue(w[1] === big)
        assertEquals(1, Wire.writeWhole(Channel.CMD, ByteArray(0)).size)
    }

    @Test
    fun cmdTruncationAndShort() {
        assertNull(Wire.parseCmd(hex("00 00 00")))
        val m = Wire.parseCmd(hex("00 05 00 00 00 01 80 01 08 01"))!!
        assertTrue(m.truncated)
        assertEquals(2, m.body.size)
        assertEquals(5, m.declaredLength)
        try {
            Wire.cmdInner(MsgType.MEDIA_INFO, ByteArray(0x10000))
            fail("a CMD body above 64 KiB must not be encoded")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun deviceInfoRoundTrip() {
        val info = Msgs.deviceInfo(DeviceInfo(os = "Android", brand = "Xiaomi", sdk = "36", sdkInt = 36, serial = "unknown"))
        val f = PbReader.parse(info)!!
        assertEquals("Android", PbReader.str(f, 1))
        assertEquals("Xiaomi", PbReader.str(f, 4))
        assertEquals("unknown", PbReader.str(f, 16))
        assertEquals("36", PbReader.str(f, 20))
        assertEquals(36, PbReader.int(f, 21))
        assertNull(PbReader.str(f, 2)) // empty fields are not written
    }

    @Test
    fun negativeInt32IsTenBytes() {
        val b = PbWriter().int32(1, -1).toByteArray()
        assertArrayEquals(hex("08 FF FF FF FF FF FF FF FF FF 01"), b)
        assertEquals(-1, PbReader.int(PbReader.parse(b)!!, 1))
    }

    @Test
    fun protobufReaderRejectsGarbage() {
        assertNull(PbReader.parse(hex("0A 05 01"))) // length beyond the end
        assertNull(PbReader.parse(hex("1F 00")))    // unknown wire type
        assertEquals(0, PbReader.parse(ByteArray(0))!!.size)
    }

    @Test
    fun featureConfigNestedRender() {
        val inner = PbWriter().string(1, "VOICE_MIC").int32(2, 1).toByteArray()
        val body = PbWriter().int32(1, 1).bytes(2, inner).toByteArray()
        assertEquals("{cnt=1 featureConfig={key=\"VOICE_MIC\" value=1}}", PbText.render(body, Schemas.featureConfigList))
        assertEquals(PbText.render(body, Schemas.featureConfigList), PbText.render(MsgType.HU_FEATURE_CONFIG_RESPONSE, body))
    }

    @Test
    fun featureConfigParse() {
        fun item(k: String, v: Int) = PbWriter().string(1, k).int32(2, v).toByteArray()
        val body = PbWriter().int32(1, 3)
            .bytes(2, item("CONTENT_ENCRYPTION", 1))
            .bytes(2, item("CONNECT_TYPE", 0))
            .bytes(2, item("BLUETOOTH_AUTO_PAIR", 1))
            .bool(3, true).string(4, "HU-BT").string(5, "AA:BB")
            .toByteArray()
        val fc = FeatureConfig.parse(body)!!
        assertEquals(3, fc.items.size)
        assertEquals(1, fc.value(FeatureConfig.CONTENT_ENCRYPTION))
        assertEquals(0, fc.value(FeatureConfig.CONNECT_TYPE))
        assertNull(fc.value("NOPE"))
        assertEquals(true, fc.huBtAudioSupport)
        assertEquals("HU-BT", fc.huBtName)
        assertEquals("AA:BB", fc.huBtMac)
    }

    @Test
    fun annexBFixSpsExynos() {
        // Exynos 1280x720: 67 42 00 34 -> the Qualcomm signature 67 42 80 1F; PPS and IDR untouched
        val exynos = hex("00 00 00 01 67 42 00 34 AB CD 00 00 00 01 68 CE 3C 80 00 00 00 01 65 88 84")
        val fixed = AnnexB.fixSps(exynos, 1280, 720)
        assertArrayEquals(hex("00 00 00 01 67 42 80 1F AB CD 00 00 00 01 68 CE 3C 80 00 00 00 01 65 88 84"), fixed)
        assertArrayEquals(hex("00 00 00 01 67 42 00 34 AB CD 00 00 00 01 68 CE 3C 80 00 00 00 01 65 88 84"), exynos)
        // 1728x648 and 1920x720 have more than 3600 macroblocks: level 4.0
        assertEquals(0x28, AnnexB.fixSps(exynos, 1728, 648)[7].toInt())
        assertEquals(0x28, AnnexB.fixSps(exynos, 1920, 720)[7].toInt())
        // 2240x976 (8540 MB) is above MaxFS of level 4.0: level 4.2; 2560x1440 (14400 MB): level 5.0
        assertEquals(0x2A, AnnexB.fixSps(exynos, 2240, 976)[7].toInt())
        assertEquals(0x32, AnnexB.fixSps(exynos, 2560, 1440)[7].toInt())
        assertEquals(0x28, AnnexB.fixSps(exynos, 1920, 1080)[7].toInt())
        // Qualcomm (80/31), MediaTek (level 40), passthrough (00/31) and frames without SPS: the same array
        for (s in listOf("00 00 00 01 67 42 80 1F AB", "00 00 00 01 67 42 C0 28 AB", "00 00 00 01 67 42 00 1F AB", "00 00 00 01 41 9A 00 34")) {
            val d = hex(s)
            assertTrue(AnnexB.fixSps(d, 1280, 720) === d)
        }
        // nothing to change: the same array, not an identical copy
        val qti976 = hex("00 00 00 01 67 42 80 2A AB")
        assertTrue(AnnexB.fixSps(qti976, 2240, 976) === qti976)
        val kirin = hex("00 00 00 01 67 42 C0 32 AB 00 00 00 01 68 CE")
        assertTrue(AnnexB.fixSps(kirin, 2560, 1440) === kirin)
        // the same SPS at 1280x720: the level goes down to 3.1
        assertArrayEquals(hex("00 00 00 01 67 42 C0 1F AB 00 00 00 01 68 CE"), AnnexB.fixSps(kirin, 1280, 720))
    }

    /** Reference start-code finder: the straightforward byte-by-byte scan the fast scanner must match. */
    private fun referenceTypes(d: ByteArray): List<Int> {
        val res = ArrayList<Int>()
        var prevEnd = Int.MIN_VALUE
        var i = 0
        while (i + 2 < d.size) {
            if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) {
                val s = if (i > 0 && d[i - 1].toInt() == 0 && prevEnd <= i - 1) i - 1 else i
                prevEnd = i + 3
                if (i + 3 < d.size) res.add(d[i + 3].toInt() and 0x1F)
                i += 3
                continue
            }
            i++
        }
        return res
    }

    @Test
    fun annexBFastScanMatchesReferenceOnSeededInput() {
        val rnd = java.util.Random(0xC0FFEE)
        repeat(20_000) {
            // bytes drawn mostly from {0, 1, x} so start codes, runs of zeros and edge positions are frequent
            val d = ByteArray(rnd.nextInt(64)) { when (rnd.nextInt(4)) { 0, 1 -> 0; 2 -> 1; else -> rnd.nextInt(256).toByte() } }
            val ref = referenceTypes(d)
            assertEquals(ref, AnnexB.nalTypes(d))
            assertEquals(ref.firstOrNull() == AnnexB.NAL_SPS, AnnexB.startsWithSps(d))
            assertEquals(ref.isNotEmpty() && ref.all { it == AnnexB.NAL_SPS || it == AnnexB.NAL_PPS }, AnnexB.isConfigOnly(d))
            val firstVcl = ref.firstOrNull { it in AnnexB.NAL_SLICE..AnnexB.NAL_IDR }
            assertEquals(firstVcl == AnnexB.NAL_IDR, AnnexB.isKeyFrame(d))
        }
    }

    @Test
    fun annexBKeyFrameAndConfigDetection() {
        assertTrue(AnnexB.isKeyFrame(hex("00 00 00 01 06 05 00 00 00 01 67 AA 00 00 00 01 68 BB 00 00 00 01 65 CC")))
        assertFalse(AnnexB.isKeyFrame(hex("00 00 00 01 09 F0 00 00 00 01 41 9A")))
        assertFalse(AnnexB.isKeyFrame(ByteArray(0)))
        assertTrue(AnnexB.isConfigOnly(hex("00 00 00 01 67 AA 00 00 01 68 BB")))
        assertFalse(AnnexB.isConfigOnly(hex("00 00 00 01 67 AA 00 00 00 01 65 CC")))
        assertFalse(AnnexB.isConfigOnly(hex("AA BB CC")))
        assertEquals("profile_idc=66 constraints=0x80 level_idc=31", AnnexB.describeSps(hex("00 00 00 01 06 00 00 00 01 67 42 80 1F")))
        assertNull(AnnexB.describeSps(hex("00 00 00 01 41 9A")))
    }

    @Test
    fun annexBNormalizeAndGlue() {
        val three = hex("00 00 01 67 AA 00 00 01 68 BB 00 00 00 01 65 CC")
        val norm = AnnexB.normalize(three)
        assertArrayEquals(hex("00 00 00 01 67 AA 00 00 00 01 68 BB 00 00 00 01 65 CC"), norm)
        assertEquals(listOf(7, 8, 5), AnnexB.nalTypes(norm))
        assertTrue(AnnexB.startsWithSps(norm))
        assertTrue(AnnexB.isKeyFrame(norm))
        val four = hex("00 00 00 01 41 11 22")
        assertTrue(AnnexB.normalize(four) === four)
        assertFalse(AnnexB.startsWithSps(four))
        assertFalse(AnnexB.isKeyFrame(four))

        val csd = hex("00 00 00 01 67 AA 00 00 00 01 68 BB")
        val idr = hex("00 00 00 01 65 CC DD")
        val glued = AnnexB.glue(csd, idr)
        assertEquals(listOf(7, 8, 5), AnnexB.nalTypes(glued))
        assertEquals(csd.size + idr.size, glued.size)
    }

    @Test
    fun mdInfoReportsSdk29OnAndroid13AndLater() {
        assertEquals(Pair("29", 29), DeviceInfo.reportedSdk(36))
        assertEquals(Pair("29", 29), DeviceInfo.reportedSdk(33))
        assertEquals(Pair("32", 32), DeviceInfo.reportedSdk(32))
    }

    @Test
    fun mdInfoBody() {
        val (sdk, sdkInt) = DeviceInfo.reportedSdk(36)
        val body = Msgs.deviceInfo(
            DeviceInfo(brand = "Xiaomi", model = "TestPhone-1", manufacturer = "Xiaomi", release = "16", sdk = sdk, sdkInt = sdkInt),
        )
        val f = PbReader.parse(body)!!
        assertEquals("Android", PbReader.str(f, 1))
        assertEquals("29", PbReader.str(f, 20))
        assertEquals(29, PbReader.int(f, 21))
        assertEquals("unknown", PbReader.str(f, 16))
        assertEquals("unknown", PbReader.str(f, 23))
        assertEquals("8.6.7", PbReader.str(f, 24))
        assertEquals(1, PbReader.int(f, 25))
        assertEquals("Xiaomi", PbReader.str(f, 4))
        val txt = PbText.render(body, Schemas.deviceInfo)
        assertTrue(txt.contains("carlifeversion=\"8.6.7\""))
        assertTrue(txt.contains("carlifeType=1"))
    }

    @Test
    fun moduleStatusIs44BytesForHuV2() {
        val body = Msgs.moduleStatusList(2)
        assertEquals(44, body.size)
        val f = PbReader.parse(body)!!
        assertEquals(7, PbReader.int(f, 1))
        val pairs = PbReader.all(f, 2).map { PbReader.parse(it.data!!)!! }.map { PbReader.int(it, 1) to PbReader.int(it, 2) }
        assertEquals(listOf(1, 2, 3, 4, 6, 8, 9).map { it to 0 }, pairs)
        assertArrayEquals(hex("08 07 12 04 08 01 10 00"), body.copyOf(8))
        // head unit major 1: without 8 and 9
        assertEquals(5, PbReader.int(PbReader.parse(Msgs.moduleStatusList(1))!!, 1))
        val inner = Wire.cmdInner(MsgType.MODULE_STATUS, body)
        assertEquals(0x2C, Wire.u16(inner, 0))
        assertEquals(0x00010026, Wire.u32(inner, 4))
        // values recorded before the list keep their state
        val withMusic = PbReader.parse(Msgs.moduleStatusList(2, mapOf(Module.MUSIC to 1)))!!
        assertEquals(
            listOf(1 to 0, 2 to 0, 3 to 1, 4 to 0, 6 to 0, 8 to 0, 9 to 0),
            PbReader.all(withMusic, 2).map { PbReader.parse(it.data!!)!! }.map { PbReader.int(it, 1) to PbReader.int(it, 2) },
        )
        assertArrayEquals(hex("08 01 12 04 08 03 10 01"), Msgs.moduleStatusSingle(Module.MUSIC, 1))
    }

    @Test
    fun subscribeDoneMirrorsRequest() {
        // request from a field log: cnt=1 {moduleID=0}
        assertArrayEquals(hex("08 01 12 04 08 00 10 01"), Msgs.subscribeDone(hex("08 01 12 02 08 00")))
        val req = PbWriter().int32(1, 4)
            .bytes(2, PbWriter().int32(1, 0).toByteArray())
            .bytes(2, PbWriter().int32(1, 1).toByteArray())
            .bytes(2, PbWriter().int32(1, 2).toByteArray())
            .bytes(2, PbWriter().int32(1, 3).toByteArray())
            .toByteArray()
        val done = Msgs.subscribeDone(req)!!
        val f = PbReader.parse(done)!!
        assertEquals(4, PbReader.int(f, 1))
        val flags = PbReader.all(f, 2).map { PbReader.parse(it.data!!)!! }.map { PbReader.int(it, 1) to PbReader.int(it, 2) }
        assertEquals(listOf(0 to 1, 1 to 0, 2 to 1, 3 to 0), flags)
        val musicOnly = PbReader.parse(Msgs.subscribeDone(req, navigation = false, music = true)!!)!!
        assertEquals(listOf(0, 0, 1, 0), PbReader.all(musicOnly, 2).map { PbReader.int(PbReader.parse(it.data!!)!!, 2) })
        // garbage is not answered
        assertNull(Msgs.subscribeDone(hex("12 05 01")))
        assertEquals(listOf(0), Msgs.subscribeIds(hex("08 01 12 02 08 00")))
        val inner = Wire.cmdInner(MsgType.CARLIFE_DATA_SUBSCRIBE_DONE, done)
        assertEquals(0x00010044, Wire.u32(inner, 4))
    }

    @Test
    fun metadataBodies() {
        val info = MediaInfo("Player", "Song", "Artist", "", 215)
        val f = PbReader.parse(Msgs.mediaInfo(info))!!
        // all nine required fields are present, empty ones included
        assertEquals((1..9).toList(), f.map { it.number })
        assertEquals("", PbReader.str(f, 4))
        assertEquals(0, PbReader.bytes(f, 5)!!.size)
        assertEquals(215, PbReader.int(f, 6))
        assertEquals("-1", PbReader.str(f, 8))
        assertArrayEquals(hex("08 E8 07"), Msgs.mediaProgress(1000))

        val turn = NaviTurn(NaviTurn.ACTION_SHOW, TurnCode.LEFT, "Main St", 1200, 300, 25)
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())
        val both = PbReader.parse(Msgs.naviNextTurn(turn, NaviField6.BOTH, png))!!
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 6), both.map { it.number })
        assertEquals(listOf(0, 2), both.filter { it.number == 6 }.map { it.wire })
        assertEquals(25, PbReader.int(both, 6))
        assertArrayEquals(png, PbReader.bytes(both, 6))
        assertEquals(listOf(1, 2, 3, 4, 5), PbReader.parse(Msgs.naviNextTurn(turn, NaviField6.NONE))!!.map { it.number })
        assertEquals("{action=1 nextTurn=7 roadName=\"Main St\" totalDistance=1200 remainDistance=300 time|turnIconData=<4 bytes PNG>}",
            PbText.render(Msgs.naviNextTurn(turn, NaviField6.ICON, png), Schemas.naviNextTurnInfo))
        assertEquals(NaviField6.ICON, NaviField6.of(icon = true, time = false))
        assertEquals(NaviField6.BOTH, NaviField6.of(icon = true, time = true))
        val end = NaviTurn.end()
        assertEquals(NaviTurn.ACTION_END, end.action)
        assertEquals(TurnCode.DESTINATION, end.nextTurn)
    }

    @Test
    fun btBodies() {
        assertArrayEquals(hex("08 00 12 04 41 42 43 44"), Msgs.btIdentifyResult(0, "ABCD"))
        val pair = BtPairInfo.parse(Msgs.btPairInfo("AA:BB:CC:DD:EE:FF", "Phone", status = 1))!!
        assertEquals("AA:BB:CC:DD:EE:FF", pair.address)
        assertEquals("", pair.passKey)
        assertEquals(Msgs.SPP_UUID, pair.uuid)
        assertEquals("Phone", pair.name)
        assertEquals(1, pair.status)
    }

    @Test
    fun headUnitBodies() {
        val stat = PbWriter().string(1, "cuid").string(2, "2.1").int32(3, 2).string(4, "20082122").toByteArray()
        val s = StatisticInfo.parse(stat)!!
        assertEquals("20082122", s.channel)
        assertEquals("2.1", s.versionName)
        val info = PbWriter().string(1, "Linux").string(13, "Volkswagen").string(14, "CNS3").int32(21, 8).toByteArray()
        val hu = HeadUnitInfo.parse(info)!!
        assertEquals("Volkswagen", hu.manufacturer)
        assertEquals("CNS3", hu.model)
        assertEquals(8, hu.sdkInt)
    }

    @Test
    fun messageNamesAndDirections() {
        assertEquals("RESPONSE_MD_THEME_STATE", MsgType.name(0x10080))
        assertEquals("REQUEST_MD_THEME_STATE", MsgType.name(0x18079))
        assertEquals("HU_GEAR_INFO", MsgType.name(MsgType.HU_GEAR_INFO))
        assertEquals("MD_MANUAL_DISCONNECT", MsgType.name(MsgType.MD_MANUAL_DISCONNECT))
        assertNotNull(Schemas.byType[MsgType.HU_GEAR_INFO])
        // Types carry the channel in the upper 16 bits; 0x8000 marks messages from the head unit.
        for (t in listOf(MsgType.HU_GEAR_INFO, MsgType.CAR_GPS, MsgType.CAR_VELOCITY, MsgType.PAUSE_MEDIA, MsgType.VEHICLE_BACKGROUND)) {
            assertEquals(Channel.CMD, t ushr 16)
            assertEquals(0x8000, t and 0x8000)
        }
        assertEquals(0, MsgType.MD_MANUAL_DISCONNECT and 0x8000)
        assertEquals(Channel.VR, MsgType.VR_MIC_DATA ushr 16)
        assertEquals(Channel.TOUCH, MsgType.TOUCH_ACTION ushr 16)
    }

    @Test
    fun hexDump() {
        val d = Hex.dump(ByteArray(300) { it.toByte() }, 256)
        assertTrue(d.startsWith("0000  00 01 02 03 04 05 06 07  08 09 0A 0B 0C 0D 0E 0F  |"))
        assertTrue(d.endsWith("... 44 more bytes"))
        assertEquals("00 01 02 ...(+3)", Hex.compact(ByteArray(6) { it.toByte() }, 3))
        assertEquals("<3 bytes JPEG>", PbText.blob(hex("FF D8 FF")))
    }

    // ---------------- inner message reassembly ----------------

    private class Got(val chan: Int, val msg: CmdMsg)

    private fun runAssembler(all: ByteArray, step: Int): List<Got> {
        val p = FrameParser()
        val a = InnerAssembler()
        val got = ArrayList<Got>()
        var o = 0
        while (o < all.size) {
            val n = minOf(step, all.size - o)
            p.feed(all, o, n) { ch, inner -> a.feed(ch, inner) { c, i -> got.add(Got(c, Wire.parseCmd(i)!!)) } }
            o += n
        }
        assertEquals("step=$step pending", 0, p.pending())
        assertEquals("step=$step waiting", 0, a.waiting())
        return got
    }

    @Test
    fun splitVersionGivesMajor2AndFullModuleList() {
        // HU_PROTOCOL_VERSION as a header frame and a body frame (VW Tharu XR 2026)
        val got = runAssembler(hex("00 00 00 01 00 00 00 08 00 04 00 64 00 01 80 01 00 00 00 01 00 00 00 04 08 02 10 01"), 3)
        assertEquals(1, got.size)
        val f = PbReader.parse(got[0].msg.body)!!
        assertEquals(2, PbReader.int(f, 1))
        assertEquals(1, PbReader.int(f, 2))
        val ids = PbReader.parse(Msgs.moduleStatusList(PbReader.int(f, 1)!!))!!
            .filter { it.number == 2 }.map { PbReader.int(PbReader.parse(it.data!!)!!, 1) }
        assertEquals(listOf(1, 2, 3, 4, 6, 8, 9), ids)
    }

    @Test
    fun assemblerJoinsSplitHeaderAndBody() {
        val rnd = "txGaIEnzYVCaFOEArS9O_0"
        val all = hex("00 00 00 01 00 00 00 08  00 04 00 64 00 01 80 01") +
            hex("00 00 00 01 00 00 00 04  08 02 10 01") +
            hex("00 00 00 01 00 00 00 08  00 18 00 64 00 01 80 48") +
            hex("00 00 00 01 00 00 00 18  0A 16") + rnd.toByteArray(Charsets.UTF_8)
        for (step in listOf(1, 2, 3, 7, 8, 9, 12, 16, 1000)) {
            val got = runAssembler(all, step)
            assertEquals("step=$step", 2, got.size)
            assertEquals(Channel.CMD, got[0].chan)
            assertEquals(MsgType.HU_PROTOCOL_VERSION, got[0].msg.type)
            assertEquals(100, got[0].msg.reserved)
            assertFalse(got[0].msg.truncated)
            assertArrayEquals(hex("08 02 10 01"), got[0].msg.body)
            assertEquals(MsgType.HU_AUTHEN_REQUEST, got[1].msg.type)
            assertFalse(got[1].msg.truncated)
            assertEquals(24, got[1].msg.body.size)
            assertEquals(rnd, PbReader.str(PbReader.parse(got[1].msg.body)!!, 1))
        }
    }

    @Test
    fun assemblerSplitsTailOfBodyWithFollowingMessages() {
        // The header of MODULE_CONTROL alone, then 154 bytes = its body + HU_AUTHEN_RESULT + STATISTIC_INFO + HU_INFO.
        // (The cuid in STATISTIC_INFO is replaced by a test value of the same length.)
        val rest = hex(
            "08 06 10 00 00 02 00 68 00 01 80 4A 08 01 00 31 00 68 00 01 80 27 0A 14 " +
                "54 45 53 54 48 55 30 30 30 30 30 30 30 20 20 20 20 20 20 20 12 03 32 2E 31 18 02 22 08 32 30 30 " +
                "38 32 31 32 32 28 01 30 01 38 F1 AC 01 42 00 00 4B 00 68 00 01 80 03 0A 05 4C 69 6E 75 78 12 00 " +
                "1A 00 22 00 2A 00 32 00 42 00 4A 00 52 00 5A 00 62 00 6A 0A 56 6F 6C 6B 73 77 61 67 65 6E 72 04 " +
                "43 4E 53 33 7A 00 82 01 00 8A 01 00 92 01 00 9A 01 04 30 38 37 35 A2 01 00 A8 01 08 B2 01 00 BA 01 00",
        )
        assertEquals(154, rest.size)
        val all = frame(Channel.CMD, hex("00 04 00 68 00 01 80 28")) + frame(Channel.CMD, rest)
        for (step in listOf(1, 7, 16, 1000)) {
            val got = runAssembler(all, step)
            assertEquals(
                "step=$step",
                listOf(MsgType.MODULE_CONTROL, MsgType.HU_AUTHEN_RESULT, MsgType.STATISTIC_INFO, MsgType.HU_INFO),
                got.map { it.msg.type },
            )
            assertTrue(got.none { it.msg.truncated })
            assertArrayEquals(hex("08 01"), got[1].msg.body)
            val stat = StatisticInfo.parse(got[2].msg.body)!!
            assertEquals("2.1", stat.versionName)
            assertEquals("20082122", stat.channel)
            assertEquals("Volkswagen", HeadUnitInfo.parse(got[3].msg.body)!!.manufacturer)
        }
    }

    @Test
    fun assemblerSplitsWholeMessageWithTrailingHeader() {
        val all = frame(Channel.CMD, hex("00 04 00 68 00 01 80 28 08 06 10 00 00 02 00 68 00 01 80 4A")) +
            frame(Channel.CMD, hex("08 01")) +
            frame(Channel.CMD, Wire.cmdInner(MsgType.STATISTIC_INFO, null))
        val got = runAssembler(all, 1000)
        assertEquals(listOf(MsgType.MODULE_CONTROL, MsgType.HU_AUTHEN_RESULT, MsgType.STATISTIC_INFO), got.map { it.msg.type })
        assertArrayEquals(hex("08 01"), got[1].msg.body)
    }

    @Test
    fun assemblerKeepsFrameWithForeignTailWhole() {
        val whole = Wire.cmdInner(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2, 0)) + hex("01 02 03 04 05 06 07 08 09")
        val got = runAssembler(frame(Channel.CMD, whole), 1000)
        assertEquals(1, got.size)
        assertEquals(MsgType.HU_PROTOCOL_VERSION, got[0].msg.type)
    }

    @Test
    fun assemblerJoinsBodyInSeveralFramesAndKeepsChannelsApart() {
        val body = ByteArray(10) { (it + 1).toByte() }
        val hdr = hex("00 0A 00 00 00 01 80 01")
        val touch = Wire.cmdInner(MsgType.TOUCH_ACTION, Msgs.touchAction(0, 640, 360))
        val all = frame(Channel.CMD, hdr) +
            frame(Channel.CMD, body.copyOfRange(0, 3)) +
            frame(Channel.TOUCH, touch) +
            frame(Channel.CMD, body.copyOfRange(3, 4)) +
            frame(Channel.CMD, body.copyOfRange(4, 10))
        val got = runAssembler(all, 5)
        assertEquals(listOf(Channel.TOUCH, Channel.CMD), got.map { it.chan })
        assertEquals(MsgType.TOUCH_ACTION, got[0].msg.type)
        assertArrayEquals(body, got[1].msg.body)
        assertFalse(got[1].msg.truncated)
    }

    @Test
    fun assemblerJoinsDataChannelHeaderAndBody() {
        val h264 = hex("00 00 00 01 67 AA BB")
        val full = Wire.dataInner(MsgType.VIDEO_DATA, 5, h264)
        val all = frame(Channel.VIDEO, full.copyOfRange(0, 12)) + frame(Channel.VIDEO, h264)
        val p = FrameParser()
        val a = InnerAssembler()
        val got = ArrayList<ByteArray>()
        p.feed(all, 0, all.size) { c, i -> a.feed(c, i) { _, x -> got.add(x) } }
        assertEquals(1, got.size)
        assertArrayEquals(full, got[0])
        assertFalse(Wire.parseData(got[0])!!.truncated)
    }

    @Test
    fun assemblerPassesWholeFramesAsBefore() {
        val whole = Wire.cmdInner(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(1, 0))
        val bad = hex("00 05 00 00 00 01 80 01 08 01")
        val empty = Wire.cmdInner(MsgType.VIDEO_ENCODER_START, null)
        val all = frame(Channel.CMD, whole) + frame(Channel.CMD, bad) + frame(Channel.CMD, empty)
        val got = runAssembler(all, 1000)
        assertEquals(3, got.size)
        assertFalse(got[0].msg.truncated)
        assertTrue(got[1].msg.truncated)
        assertEquals(5, got[1].msg.declaredLength)
        assertEquals(MsgType.VIDEO_ENCODER_START, got[2].msg.type)
        val a = InnerAssembler()
        val seen = ArrayList<ByteArray>()
        a.feed(Channel.CMD, hex("00 01 02")) { _, i -> seen.add(i) }
        assertEquals(1, seen.size)
    }

    @Test
    fun assemblerDoesNotHoldAbsurdDeclaredLength() {
        val a = InnerAssembler()
        val seen = ArrayList<ByteArray>()
        a.feed(Channel.VIDEO, hex("7F FF FF FF 00 00 00 01 00 02 00 01")) { _, i -> seen.add(i) }
        a.feed(Channel.VIDEO, hex("FF FF FF FF 00 00 00 01 00 02 00 01")) { _, i -> seen.add(i) }
        assertEquals(2, seen.size)
        assertEquals(0, a.waiting())
    }

    @Test
    fun reassemblesVrMicDataSplitInto256ByteFrames() {
        // VW CNS2 Delphi sends MIC_DATA [12 + 1024] in 256-byte frames
        val pcm = ByteArray(1024) { (it * 7).toByte() }
        val inner = Wire.dataInner(MsgType.VR_MIC_DATA, 0, pcm)
        val r = DataReassembler()
        val parts = inner.toList().chunked(256).map { it.toByteArray() }
        assertEquals(5, parts.size)
        for (p in parts.dropLast(1)) assertNull(r.feed(p))
        val whole = r.feed(parts.last())
        assertNotNull(whole)
        val m = Wire.parseData(whole!!)!!
        assertFalse(m.truncated)
        assertEquals(MsgType.VR_MIC_DATA, m.type)
        assertArrayEquals(pcm, m.data)
        assertEquals(1, r.assembled)
        assertEquals(256, r.firstFragment)
        val small = Wire.dataInner(MsgType.VR_MIC_DATA, 0, ByteArray(200))
        assertTrue(r.feed(small) === small)
    }

    @Test
    fun reassemblerPassesInsaneLengthThrough() {
        val bad = ByteArray(256).also { Wire.putU32(it, 0, 10 * 1024 * 1024) }
        assertTrue(DataReassembler().feed(bad) === bad)
    }

    // ---------------- inbound limits ----------------

    private fun dataHeader(declared: Int, type: Int = MsgType.VIDEO_HEARTBEAT) = ByteArray(12).also {
        Wire.putU32(it, 0, declared)
        Wire.putU32(it, 8, type)
    }

    @Test
    fun frameParserRejectsOuterAboveLimit() {
        val h = Wire.outerHeader(Channel.CMD, Wire.MAX_OUTER_LEN + 1)
        val p = FrameParser()
        p.feed(h, 0, h.size) { _, _ -> fail("oversized frame accepted") }
        assertTrue("an oversized frame starts a resync", p.searching)
    }

    @Test
    fun frameParserWaitsForFrameAtLimit() {
        val h = Wire.outerHeader(Channel.VR, Wire.MAX_OUTER_LEN)
        val p = FrameParser()
        p.feed(h, 0, h.size) { _, _ -> fail("incomplete frame delivered") }
        assertEquals(8, p.pending())
    }

    @Test
    fun assemblerHoldsSaneHeaderButNotOversizedOne() {
        val a = InnerAssembler()
        val seen = ArrayList<ByteArray>()
        a.feed(Channel.VR, dataHeader(InnerAssembler.MAX_STREAM_DECLARED + 1, MsgType.VR_MIC_DATA)) { _, i -> seen += i }
        assertEquals(0, a.waiting())
        assertEquals(1, seen.size)
        a.feed(Channel.VR, dataHeader(320, MsgType.VR_MIC_DATA)) { _, i -> seen += i }
        assertEquals(1, a.waiting())
    }
}
