package carlife.phone.session

import carlife.phone.protocol.FeatureConfig
import carlife.phone.protocol.HeadUnitInfo
import carlife.phone.protocol.StatisticInfo

/**
 * What is known about the connected head unit, and the workarounds it needs.
 *
 * Head units are identified by STATISTIC_INFO.channel (the firmware build, the most reliable key) and by HU_INFO
 * manufacturer/model/product/board. Every workaround below was found on a real car by the Headswap, Stream and FT
 * projects; the comments say what breaks without it. Unknown head units get Baidu's default behaviour.
 *
 * Updated on the session's reader thread; read from any thread.
 */
class HeadUnitProfile {
    @Volatile var protocolMajor: Int = 0
        internal set
    @Volatile var protocolMinor: Int = 0
        internal set
    @Volatile var info: HeadUnitInfo? = null
        internal set
    @Volatile var statistic: StatisticInfo? = null
        internal set
    @Volatile var features: FeatureConfig? = null
        internal set

    /** Set by the session when the link is the six-socket wireless transport. */
    @Volatile var wireless: Boolean = false
        internal set

    val channel: String? get() = statistic?.channel
    private val manufacturer: String? get() = info?.manufacturer
    private val model: String? get() = info?.model

    /** CarLife "new vehicle" protocol (4.x or 3.2): 1080p and ultrawide streams. */
    val newVehicle: Boolean get() = protocolMajor == 4 || (protocolMajor == 3 && protocolMinor == 2)

    // ---------------- identification ----------------

    /**
     * Hyundai/Kia Mobis CCNC (Tucson NX4 and others; HU_INFO board or model "CCNC", channel 20022188). Behaves
     * exactly like Baidu's phone app or it drops the link: whole AOA writes, an empty VIDEO_DATA after 200 ms without
     * video, no answer to a plain authentication value, BT identify reply, encoder at 20 fps / 3.84 Mbit/s VBR, IDR
     * frames above ~600 KB break the USB link.
     */
    val mobisCcnc: Boolean get() = info?.board == MOBIS_BOARD || model == MOBIS_BOARD || channel == MOBIS_CHANNEL

    /** Desay SV G6S (Mazda CX-5 and others). */
    val desayG6S: Boolean
        get() = (manufacturer == DESAY_MANUFACTURER && model == DESAY_G6S_MODEL) || channel == DESAY_G6S_CHANNEL

    /** Toyota with Desay G6SA (RAV4 XA50, bZ4X, Venza). */
    val toyotaDesay: Boolean get() = channel in TOYOTA_DESAY_CHANNELS

    /** Honda (channel 2077xxxx / 2083xxxx; HU_INFO is empty). Instrument clusters need the PNG turn icon. */
    val honda: Boolean
        get() = channel?.let { c -> c.length == 8 && HONDA_CHANNEL_PREFIXES.any { c.startsWith(it) } } ?: false

    /** Honda XR-V 2022 (20772122): an IDR of ~600 KiB or more resets the USB link. */
    val hondaXrv: Boolean get() = channel == HONDA_XRV_CHANNEL

    /** VW / Skoda head units that drop the link within 3.6-8 s of VIDEO_ENCODER_PAUSE without VIDEO_HEARTBEAT. */
    val vwPauseHeartbeat: Boolean get() = channel in VW_PAUSE_HEARTBEAT_CHANNELS

    /**
     * VW CNS2 Delphi (20082114) and Skoda CNS3 (21290002) also drop USB after ~6 s without video outside a pause,
     * for example while the phone shows a static screen and the encoder emits nothing.
     */
    val idleVideoHeartbeat: Boolean get() = channel == VW_CNS2_DELPHI_CHANNEL || channel == SKODA_CNS3_CHANNEL

    /** VW CNS2 Delphi (20082114): reports phone calls through MODULE_STATUS PHONE + TELE_STATE_CHANGE_*. */
    val vwCns2Delphi: Boolean get() = channel == VW_CNS2_DELPHI_CHANNEL

    /**
     * Head units on which reporting the phone's calls (MODULE_STATUS PHONE + TELE_STATE_CHANGE_*) was verified in a
     * car: VW CNS2 Delphi (20082114) and VW CNS3 (20082122). They switch to their own call screen and stop reading
     * MEDIA during the call, so queued music should be dropped ([carlife.phone.session.CarLifeSession.dropQueuedMedia]).
     */
    val reportsCalls: Boolean get() = channel == VW_CNS2_DELPHI_CHANNEL || channel == VW_CNS3_CHANNEL

    /** VW head unit "VW BT 1420": over Wi-Fi it closes the session about a minute into a pause without heartbeat. */
    val vwBt1420: Boolean get() = manufacturer == VW_BT_1420

    /**
     * VW ID (channel 20082138 with any Bluetooth name except "VW BT 1420"; ID.6 Crozz: 20082128 + "VW BT 9491"):
     * an IDR above ~600 KiB breaks USB (EIO). Keep the bitrate at 2 Mbit/s or lower.
     */
    val vwIdIdrLimit: Boolean
        get() {
            val name = manufacturer ?: return false
            val ch = channel ?: return false
            if (name == VW_BT_1420) return false
            return ch == VW_ID_CHANNEL || VW_ID_PAIRS[name] == ch
        }

    /** Mazda Connect 2 (China, 20622111): a VIDEO_DATA above ~16 KiB stops the head unit reading USB. */
    val mazda20622111: Boolean get() = channel == MAZDA_SMALL_PACKET_CHANNEL

    /** Bon-Auto (Mitsubishi Outlander, 20362105): same small-packet limit, garbage at 1.5+ Mbit/s. */
    val bonAuto20362105: Boolean get() = channel == BONAUTO_CHANNEL

    /** SEMIDRIVE X9 (Honda CR-V 6, 21580005): the cluster updates the cover only on a repeated MEDIA_INFO. */
    val semidriveX9: Boolean get() = channel == SEMIDRIVE_X9_CHANNEL

    /** Pioneer RM56E8B (Dongfeng): 4-5 Mbit/s break USB within 30 s; stable at 800 kbit/s and 10 fps. */
    val pioneerRm56: Boolean get() = manufacturer == PIONEER_MANUFACTURER && model == PIONEER_RM56_MODEL

    /**
     * Hyundai Elantra CN7 (product wp_cn7cpe_cn): music at 32 kHz. After a Bluetooth call (BT_HFP_INDICATION 1..3,
     * then 4) it asks for music with MODULE_CONTROL MUSIC=1 when it is ready; MEDIA sent before that is lost, so wait
     * for it up to [CN7_CALL_HOLD_MS].
     */
    val hyundaiCn7: Boolean get() = info?.product == HYUNDAI_CN7_PRODUCT

    /**
     * Desay G6S, Toyota Desay G6SA and Honda Vezel (20832125) send MODULE_CONTROL MUSIC=0 when they switch to their own
     * source or a call, and MUSIC=1 when they come back (Toyota repeats 0 once right after a call, then 1 about 1.4 s
     * later). Pause the player on 0 and resume it on 1 when it was playing before.
     */
    val musicControlResume: Boolean get() = desayG6S || toyotaDesay || channel == HONDA_VEZEL_CHANNEL

    /** Kia Seltos (20032131): the steering wheel phone key arrives as LAUNCH_MODE_PHONE (twice within ~200 ms). */
    val kiaLaunchModePhoneKey: Boolean get() = channel == KIA_20032131_CHANNEL

    // ---------------- recommendations ----------------

    /** VIDEO_DATA (and every other message) must not exceed this many body bytes; null = no limit. */
    val maxVideoPacket: Int? get() = if (mazda20622111 || bonAuto20362105) SMALL_VIDEO_PACKET else null

    /** Encoder bitrate ceiling in bit/s, or null. */
    val maxBitrate: Int?
        get() = listOfNotNull(
            PIONEER_CEILING_BPS.takeIf { pioneerRm56 },
            BONAUTO_CEILING_BPS.takeIf { bonAuto20362105 },
            MAZDA_CEILING_BPS.takeIf { mazda20622111 },
            VW_ID_CEILING_BPS.takeIf { vwIdIdrLimit },
            MOBIS_BITRATE.takeIf { mobisCcnc },
            HONDA_XRV_CEILING_BPS.takeIf { hondaXrv },
        ).minOrNull()

    /** Encoder frame rate ceiling, or null. */
    val maxFps: Int?
        get() = listOfNotNull(PIONEER_MAX_FPS.takeIf { pioneerRm56 }, MOBIS_FPS.takeIf { mobisCcnc }).minOrNull()

    /**
     * Key frames above this size lower the bitrate ceiling (VW ID, Honda XR-V: 450 KB; Mobis: 300 KB), or null.
     * The session does it itself and reports the new ceiling through [SessionListener.onBitrateCeiling].
     */
    val idrSoftLimit: Int?
        get() = when {
            mobisCcnc -> MOBIS_IDR_LIMIT
            vwIdIdrLimit || hondaXrv -> IDR_LIMIT
            else -> null
        }

    /** Key frames above this size are not sent at all (a new IDR is requested instead), or null. */
    val idrHardLimit: Int? get() = if (hondaXrv) HONDA_XRV_IDR_HARD_LIMIT else null

    /** Recommended MEDIA sample rate when 48 kHz is a problem, or null. */
    val musicSampleRate: Int?
        get() = when {
            pioneerRm56 -> 22050
            hyundaiCn7 -> 32000
            else -> null
        }

    /** Largest album art JPEG for MEDIA_INFO. */
    val albumArtLimit: Int
        get() = when {
            mazda20622111 || bonAuto20362105 -> SMALL_PACKET_ART_BYTES
            semidriveX9 -> 16384
            else -> 30720
        }

    /** Repeat MEDIA_INFO after this delay (ms), or null. */
    val mediaInfoRepeatMs: Long? get() = if (semidriveX9) 700L else null

    /** Writes as Baidu's phone app does: outer header and whole inner message as two writes (AOA only). */
    val wholeWrites: Boolean get() = mobisCcnc

    /** On VIDEO_ENCODER_PAUSE send VIDEO_HEARTBEAT every 100 ms (instead of an empty VIDEO_DATA every 2 s). */
    val pauseHeartbeat: Boolean get() = vwPauseHeartbeat || (wireless && (vwBt1420 || desayG6S))

    /** Field 6 of NAVI_NEXT_TURN_INFO must carry the icon bytes. */
    val needsTurnIcon: Boolean get() = honda

    override fun toString(): String = buildString {
        append("protocol ").append(protocolMajor).append('.').append(protocolMinor)
        append(", channel ").append(channel ?: "?")
        info?.let { append(", ").append(it.manufacturer ?: "?").append(' ').append(it.model ?: "?") }
        val flags = quirks()
        if (flags.isNotEmpty()) append(", quirks: ").append(flags.joinToString(","))
    }

    /** Names of the workarounds in effect, for logs. */
    fun quirks(): List<String> = listOfNotNull(
        "mobis-ccnc".takeIf { mobisCcnc },
        "desay-g6s".takeIf { desayG6S },
        "toyota-desay".takeIf { toyotaDesay },
        "honda".takeIf { honda },
        "honda-xrv-idr".takeIf { hondaXrv },
        "pause-heartbeat".takeIf { pauseHeartbeat },
        "idle-heartbeat".takeIf { idleVideoHeartbeat },
        "vw-cns2-delphi".takeIf { vwCns2Delphi },
        "reports-calls".takeIf { reportsCalls },
        "vw-id-idr".takeIf { vwIdIdrLimit },
        "small-packets".takeIf { maxVideoPacket != null },
        "semidrive-x9".takeIf { semidriveX9 },
        "pioneer-rm56".takeIf { pioneerRm56 },
        "hyundai-cn7".takeIf { hyundaiCn7 },
        "music-control-resume".takeIf { musicControlResume },
        "kia-phone-key".takeIf { kiaLaunchModePhoneKey },
    )

    companion object {
        const val MOBIS_BOARD = "CCNC"
        const val MOBIS_CHANNEL = "20022188"
        /** Baidu's encoder runs at 20 fps whatever INIT_DONE says (`MediaFormatUtils`). */
        const val MOBIS_FPS = 20
        /** Baidu `Recorder.getBitRate` for widths above 1280. */
        const val MOBIS_BITRATE = 3_840_000
        const val MOBIS_IDR_LIMIT = 300_000
        /** Mobis: empty VIDEO_DATA after this much video silence while started (Baidu `sendEmptyPacketForeground`). */
        const val MOBIS_KEEPALIVE_MS = 200L

        const val DESAY_MANUFACTURER = "Desay SV Automotive"
        const val DESAY_G6S_MODEL = "G6S"
        const val DESAY_G6S_CHANNEL = "20622116"
        val TOYOTA_DESAY_CHANNELS = setOf("21050015", "21050016", "21050023")

        val HONDA_CHANNEL_PREFIXES = listOf("2077", "2083")
        const val HONDA_XRV_CHANNEL = "20772122"
        const val HONDA_VEZEL_CHANNEL = "20832125"
        const val HONDA_XRV_CEILING_BPS = 6_000_000
        const val HONDA_XRV_IDR_HARD_LIMIT = 580_000

        const val VW_CNS2_DELPHI_CHANNEL = "20082114"
        const val VW_CNS3_CHANNEL = "20082122"
        const val SKODA_CNS3_CHANNEL = "21290002"
        val VW_PAUSE_HEARTBEAT_CHANNELS = setOf("20082120", VW_CNS3_CHANNEL, "20082134", VW_CNS2_DELPHI_CHANNEL, SKODA_CNS3_CHANNEL)
        const val VW_ID_CHANNEL = "20082138"
        const val VW_BT_1420 = "VW BT 1420"
        val VW_ID_PAIRS = mapOf("VW BT 9491" to "20082128")
        const val VW_ID_CEILING_BPS = 2_000_000
        const val IDR_LIMIT = 450_000

        const val MAZDA_SMALL_PACKET_CHANNEL = "20622111"
        const val BONAUTO_CHANNEL = "20362105"
        const val SMALL_VIDEO_PACKET = 15_000
        const val SMALL_PACKET_ART_BYTES = 12_000
        const val MAZDA_CEILING_BPS = 1_500_000
        const val BONAUTO_CEILING_BPS = 1_000_000

        const val SEMIDRIVE_X9_CHANNEL = "21580005"

        const val PIONEER_MANUFACTURER = "Pioneer"
        const val PIONEER_RM56_MODEL = "RM56E8B"
        const val PIONEER_CEILING_BPS = 800_000
        const val PIONEER_MAX_FPS = 10

        const val HYUNDAI_CN7_PRODUCT = "wp_cn7cpe_cn"
        const val CN7_CALL_HOLD_MS = 5_000L
        const val KIA_20032131_CHANNEL = "20032131"
        /** Kia 20032131 sends LAUNCH_MODE_PHONE twice per key press; a repeat within this window is the same press. */
        const val KIA_PHONE_KEY_DEBOUNCE_MS = 1_000L
    }
}
