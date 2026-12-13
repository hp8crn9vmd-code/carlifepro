package carlife.phone.session

import carlife.phone.protocol.CmdMsg
import carlife.phone.protocol.DeviceInfo
import carlife.phone.protocol.Hex
import carlife.phone.protocol.Msgs
import carlife.phone.protocol.MsgType
import carlife.phone.protocol.PbWriter
import carlife.phone.protocol.Wire
import carlife.phone.video.VideoPlan
import carlife.phone.video.VideoSizePolicy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HandshakeTest {
    private fun hex(s: String) = Hex.parse(s)

    private fun mdInfo() = DeviceInfo(brand = "Xiaomi", model = "TestPhone-1", manufacturer = "Xiaomi", sdk = "29", sdkInt = 29)

    @Test
    fun startBatchOrder() {
        val batch = Handshake.startBatch(true, mdInfo())
        assertEquals(
            listOf(MsgType.PROTOCOL_VERSION_MATCH_STATUS, MsgType.FOREGROUND, MsgType.SCREEN_ON, MsgType.MD_INFO),
            batch.map { it.type },
        )
        assertEquals(listOf(0x10002, 0x1001B, 0x10018, 0x10004), batch.map { it.type })
        assertArrayEquals(hex("08 01"), batch[0].body)
        assertNull(batch[1].body)
        assertNull(batch[2].body)
        assertTrue(batch[3].body!!.isNotEmpty())
        // screen off: no SCREEN_ON
        assertEquals(
            listOf(MsgType.PROTOCOL_VERSION_MATCH_STATUS, MsgType.FOREGROUND, MsgType.MD_INFO),
            Handshake.startBatch(false, mdInfo()).map { it.type },
        )
        assertArrayEquals(hex("00 00 00 00 00 01 00 18"), Wire.cmdInner(batch[2].type, batch[2].body))
        assertEquals(500L, Handshake.MODULE_STATUS_DELAY_MS)
        assertEquals(MsgType.MODULE_STATUS, Handshake.moduleStatus(2).type)
    }

    @Test
    fun statisticInfoReplyOrder() {
        val r = Handshake.onStatisticInfo(true)
        assertEquals(listOf(0x1004B, 0x10051, 0x10031), r.map { it.type })
        assertArrayEquals(hex("08 01"), r[0].body)
        assertNull(r[1].body)
        assertNull(r[2].body)
        assertEquals(listOf(0x1004B, 0x10031), Handshake.onStatisticInfo(false).map { it.type })
    }

    @Test
    fun baiduMicStartWithWakeupDisabledIsRecordEnd() {
        // VOICE_WAKEUP=0, BLUETOOTH_AUTO_PAIR=1, ALL_VOICE_WAKEUP_DISABLE=1, no VOICE_MIC key (Hyundai Tucson)
        val items = listOf("VOICE_WAKEUP" to 0, "BLUETOOTH_AUTO_PAIR" to 1, "ALL_VOICE_WAKEUP_DISABLE" to 1)
        assertEquals(Handshake.MicStart.END, Handshake.baiduMicStart(items))
        assertEquals(Handshake.MicStart.END, Handshake.baiduMicStart(items.reversed()))
    }

    @Test
    fun baiduMicStartOtherConfigs() {
        assertEquals(Handshake.MicStart.WAKEUP_START, Handshake.baiduMicStart(emptyList()))
        assertEquals(Handshake.MicStart.WAKEUP_START, Handshake.baiduMicStart(listOf("VOICE_WAKEUP" to 1)))
        assertEquals(Handshake.MicStart.END, Handshake.baiduMicStart(listOf("VOICE_MIC" to 2)))
        assertEquals(Handshake.MicStart.NONE, Handshake.baiduMicStart(listOf("VOICE_MIC" to 1)))
        assertEquals(Handshake.MicStart.NONE, Handshake.baiduMicStart(listOf("VOICE_MIC" to 1, "VOICE_WAKEUP" to 0)))
        assertEquals(Handshake.MicStart.END, Handshake.baiduMicStart(listOf("VOICE_WAKEUP" to 0)))
    }

    // ---------------- ProtocolHandshake ----------------

    private fun message(body: ByteArray = Msgs.protocolVersion(2, 0), truncated: Boolean = false) =
        CmdMsg(MsgType.HU_PROTOCOL_VERSION, 0, body.size, body, truncated)

    @Test
    fun repeatedGreetingReplaysTheSameBatchAndIdentity() {
        var infoReads = 0
        val handshake = ProtocolHandshake({ true }) {
            DeviceInfo(brand = "brand${++infoReads}", model = "phone", sdk = "29", sdkInt = 29)
        }
        val first = requireNotNull(handshake.accept(message()))
        assertFalse(first.repeated)
        assertEquals(2, first.major)
        assertEquals(0, first.minor)
        assertEquals(
            listOf(MsgType.PROTOCOL_VERSION_MATCH_STATUS, MsgType.FOREGROUND, MsgType.SCREEN_ON, MsgType.MD_INFO),
            first.commands.map { it.type },
        )
        assertArrayEquals(byteArrayOf(8, 1), first.commands.first().body)
        assertEquals("brand1phone29", first.mdInfoKey)

        repeat(3) {
            val replay = requireNotNull(handshake.accept(message()))
            assertTrue(replay.repeated)
            assertEquals(first.mdInfoKey, replay.mdInfoKey)
            assertEquals(first.commands.size, replay.commands.size)
            first.commands.zip(replay.commands).forEach { (original, repeated) ->
                assertArrayEquals(Wire.cmdInner(original.type, original.body), Wire.cmdInner(repeated.type, repeated.body))
            }
        }
        assertEquals("a repeat must not change MD_INFO or the authentication identity", 1, infoReads)
        assertEquals(2, handshake.major)
    }

    @Test
    fun repeatsKeepTheScreenState() {
        val handshake = ProtocolHandshake({ false }) { DeviceInfo() }
        repeat(2) {
            val reply = requireNotNull(handshake.accept(message(Msgs.protocolVersion(1, 0))))
            assertEquals(
                listOf(MsgType.PROTOCOL_VERSION_MATCH_STATUS, MsgType.FOREGROUND, MsgType.MD_INFO),
                reply.commands.map { it.type },
            )
            assertEquals(it != 0, reply.repeated)
        }
    }

    @Test
    fun malformedVersionsCannotEstablishOrReplaceTheHandshake() {
        var infoReads = 0
        val handshake = ProtocolHandshake({ true }) { infoReads++; DeviceInfo() }
        val bad = listOf(
            message(ByteArray(0)),
            message(PbWriter().int32(1, 2).toByteArray()), // no minor
            message(PbWriter().int32(2, 0).toByteArray()),
            message(Msgs.protocolVersion(0, 0)),
            message(Msgs.protocolVersion(-1, 0)),
            message(Msgs.protocolVersion(2, -1)),
            message(byteArrayOf(8, 0x80.toByte())), // truncated varint
            message(truncated = true),
            message(PbWriter().string(1, "2").int32(2, 0).toByteArray()),
            message(PbWriter().int32(1, 2).int32(1, 4).int32(2, 0).toByteArray()),
            CmdMsg(MsgType.VIDEO_ENCODER_INIT, 0, 4, Msgs.protocolVersion(2, 0), false),
        )
        bad.forEach { assertNull(handshake.accept(it)) }
        assertEquals(0, infoReads)
        assertFalse(requireNotNull(handshake.accept(message())).repeated)
        bad.forEach { assertNull(handshake.accept(it)) }
        assertTrue(requireNotNull(handshake.accept(message())).repeated)
        assertEquals(1, infoReads)
    }

    @Test
    fun differentVersionCannotRenegotiate() {
        val handshake = ProtocolHandshake({ true }) { DeviceInfo() }
        handshake.accept(message())
        assertNull(handshake.accept(message(Msgs.protocolVersion(1, 0))))
        assertNull(handshake.accept(message(Msgs.protocolVersion(2, 1))))
        val same = requireNotNull(handshake.accept(message()))
        assertTrue(same.repeated)
        assertEquals(2, same.major)
        assertEquals(0, same.minor)
    }

    // ---------------- video parameters ----------------

    @Test
    fun chooseFpsFollowsTheRequestInRange() {
        assertEquals(30, VideoPlan.chooseFps(0))
        assertEquals(15, VideoPlan.chooseFps(15))
        assertEquals(30, VideoPlan.chooseFps(30))
        assertEquals(30, VideoPlan.chooseFps(31))
        assertEquals(30, VideoPlan.chooseFps(60))
        assertEquals(1, VideoPlan.chooseFps(1))
        assertEquals(30, VideoPlan.chooseFps(-1))
    }

    @Test
    fun chooseFpsFixedAndCapped() {
        for (req in listOf(0, 15, 30, 31, 60)) {
            assertEquals(15, VideoPlan.chooseFps(req, fixed = 15))
            assertEquals(30, VideoPlan.chooseFps(req, fixed = 30))
        }
        // Pioneer RM56E8B: cap 10 whatever the request or setting
        val cap = HeadUnitProfile.PIONEER_MAX_FPS
        assertEquals(10, VideoPlan.chooseFps(30, null, cap))
        assertEquals(10, VideoPlan.chooseFps(0, null, cap))
        assertEquals(10, VideoPlan.chooseFps(30, 30, cap))
        assertEquals(8, VideoPlan.chooseFps(8, null, cap))
        assertTrue(VideoPlan.frameRateChangeAllowed(30))
        assertTrue(VideoPlan.frameRateChangeAllowed(3))
        assertFalse(VideoPlan.frameRateChangeAllowed(2))
        assertFalse(VideoPlan.frameRateChangeAllowed(31))
    }

    @Test
    fun baiduSizesAndBitrates() {
        assertEquals(1280 to 720, VideoPlan.baiduSize(0, 0, false))
        assertEquals(768 to 432, VideoPlan.baiduSize(720, 480, false))
        assertEquals(848 to 480, VideoPlan.baiduSize(800, 480, false))
        assertEquals(1024 to 576, VideoPlan.baiduSize(1024, 600, false))
        assertEquals(1280 to 720, VideoPlan.baiduSize(1280, 720, false))
        assertEquals(1280 to 720, VideoPlan.baiduSize(1920, 720, false))
        assertEquals(1920 to 720, VideoPlan.baiduSize(1920, 720, true))
        assertEquals(1920 to 1080, VideoPlan.baiduSize(1920, 1080, true))
        assertEquals(1280 to 480, VideoPlan.baiduSize(1440, 540, true))
        assertTrue(VideoPlan.newVehicle(4, 0))
        assertTrue(VideoPlan.newVehicle(3, 2))
        assertFalse(VideoPlan.newVehicle(3, 1))
        assertEquals(2_560_000, VideoPlan.baiduBitrate(1280))
        assertEquals(3_840_000, VideoPlan.baiduBitrate(1920))
        assertEquals(1920 to 720, VideoSizePolicy.BAIDU.choose(1920, 720, 4, 0))
        assertEquals(1280 to 720, VideoSizePolicy.BAIDU.choose(1920, 720, 2, 0))
        assertEquals(1280 to 720, VideoSizePolicy.fixed(1280, 720).choose(1920, 1080, 4, 0))
        assertEquals(1904 to 720, VideoSizePolicy.AS_REQUESTED.choose(1910, 720, 1, 0))
    }
}
