package carlife.phone.protocol

/**
 * The phone's `CarlifeDeviceInfo`, sent as MD_INFO.
 *
 * Field set and defaults follow `CarlifeDeviceInfoManager.getCarlifeDeviceInfoBuilder` of the Baidu CarLife 8.6.7
 * phone app. Empty strings are omitted on the wire (all fields except `os` are optional). On Android fill it from
 * `android.os.Build`; see [reportedSdk] for the SDK fields.
 *
 * `brand + model + sdk` is also the key of the CarLife 2.0 authentication ([carlife.phone.security.HuAuth.mdInfoKey]),
 * so the values must stay byte-identical for the whole session.
 */
data class DeviceInfo(
    val os: String = "Android",
    val board: String = "",
    val bootloader: String = "",
    val brand: String = "",
    val cpuAbi: String = "",
    val cpuAbi2: String = "",
    val device: String = "",
    val display: String = "",
    val fingerprint: String = "",
    val hardware: String = "",
    val host: String = "",
    val cid: String = "",
    val manufacturer: String = "",
    val model: String = "",
    val product: String = "",
    /** Baidu sends "unknown": Android no longer exposes the serial number to apps. */
    val serial: String = "unknown",
    val codename: String = "",
    val incremental: String = "",
    val release: String = "",
    val sdk: String = "",
    val sdkInt: Int = 0,
    /** Baidu sends "unknown" when the Bluetooth address is not available (the normal case on Android 6+). */
    val btAddress: String = "unknown",
    val carlifeVersion: String = MD_VERSION,
    /** 1 = the CarLife app itself (`MixConfig.isCarLifeApp`). */
    val carlifeType: Int = MD_TYPE_CARLIFE_APP,
) {
    companion object {
        /** The phone app version the library behaves like. Head units compare it in the authentication. */
        const val MD_VERSION = "8.6.7"

        const val MD_TYPE_CARLIFE_APP = 1

        /**
         * The SDK pair Baidu 8.6.7 reports: on API 33 and later it reports "29"/29 (head units written before
         * Android 13 reject unknown versions), otherwise the real value. Returns (sdk, sdkInt).
         */
        fun reportedSdk(realSdkInt: Int): Pair<String, Int> =
            if (realSdkInt >= 33) Pair("29", 29) else Pair(realSdkInt.toString(), realSdkInt)
    }
}

/** Builders of message bodies sent by the phone (protobuf). Byte layouts are covered by the unit tests. */
object Msgs {
    fun protocolVersion(major: Int, minor: Int): ByteArray = PbWriter().int32(1, major).int32(2, minor).toByteArray()

    /** 1 = versions match, 2 = they do not (Baidu `PROTOCOL_VERSION_MATCH` / `NOT_MATCH`). */
    fun matchStatus(status: Int): ByteArray = PbWriter().int32(1, status).toByteArray()

    fun videoEncoderInfo(width: Int, height: Int, fps: Int): ByteArray =
        PbWriter().int32(1, width).int32(2, height).int32(3, fps).toByteArray()

    fun frameRate(fps: Int): ByteArray = PbWriter().int32(1, fps).toByteArray()

    fun authenResult(ok: Boolean): ByteArray = PbWriter().bool(1, ok).toByteArray()

    fun authenResponse(encryptValue: String): ByteArray = PbWriter().string(1, encryptValue).toByteArray()

    fun authenRequest(random: String): ByteArray = PbWriter().string(1, random).toByteArray()

    /** `CarlifeBTIdentifyResultInd {required int32 status = 1; required string address = 2}`. */
    fun btIdentifyResult(status: Int, address: String): ByteArray =
        PbWriter().int32(1, status).string(2, address).toByteArray()

    /**
     * MD_BT_PAIR_INFO `CarlifeBTPairInfo`: the phone's Bluetooth identity for the head unit's automatic pairing.
     * Baidu sends an empty pass key and the serial-port profile UUID.
     */
    fun btPairInfo(
        address: String,
        name: String,
        status: Int = 0,
        passKey: String = "",
        uuid: String = SPP_UUID,
    ): ByteArray = PbWriter().string(1, address).string(2, passKey).string(5, uuid).string(6, name).int32(7, status)
        .toByteArray()

    const val SPP_UUID = "00001101-0000-1000-8000-00805F9B34FB"

    /** `CarlifeTouchAction`; pointerx/pointery (second finger) are optional. */
    fun touchAction(action: Int, x: Int, y: Int, pointerX: Int? = null, pointerY: Int? = null): ByteArray {
        val w = PbWriter().int32(1, action).int32(2, x).int32(3, y)
        if (pointerX != null) w.int32(4, pointerX)
        if (pointerY != null) w.int32(5, pointerY)
        return w.toByteArray()
    }

    fun hardKey(keycode: Int): ByteArray = PbWriter().int32(1, keycode).toByteArray()

    fun deviceInfo(d: DeviceInfo): ByteArray {
        val w = PbWriter()
        fun s(f: Int, v: String) {
            if (v.isNotEmpty()) w.string(f, v)
        }
        s(1, d.os); s(2, d.board); s(3, d.bootloader); s(4, d.brand)
        s(5, d.cpuAbi); s(6, d.cpuAbi2); s(7, d.device); s(8, d.display)
        s(9, d.fingerprint); s(10, d.hardware); s(11, d.host); s(12, d.cid)
        s(13, d.manufacturer); s(14, d.model); s(15, d.product); s(16, d.serial)
        s(17, d.codename); s(18, d.incremental); s(19, d.release); s(20, d.sdk)
        w.int32(21, d.sdkInt)
        s(23, d.btAddress); s(24, d.carlifeVersion)
        if (d.carlifeType != 0) w.int32(25, d.carlifeType)
        return w.toByteArray()
    }

    /**
     * `CarlifeModuleStatusList` for MODULE_STATUS (`ModuleStatusManage.sendCarlifeModuleListStatus`): modules
     * 1, 2, 3, 4, 6 always, 8 and 9 only when the head unit speaks protocol major version 2 or later. A module
     * without a value in [statuses] reports 0.
     */
    fun moduleStatusList(huMajor: Int, statuses: Map<Int, Int> = emptyMap()): ByteArray {
        val ids = if (huMajor >= 2) intArrayOf(1, 2, 3, 4, 6, 8, 9) else intArrayOf(1, 2, 3, 4, 6)
        val w = PbWriter().int32(1, ids.size)
        for (id in ids) w.bytes(2, PbWriter().int32(1, id).int32(2, statuses[id] ?: 0).toByteArray())
        return w.toByteArray()
    }

    /** MODULE_STATUS for one module (`ModuleStatusManage.sendCarlifeModuleStatus`): cnt = 1 and {moduleID, statusID}. */
    fun moduleStatusSingle(moduleId: Int, statusId: Int): ByteArray =
        PbWriter().int32(1, 1).bytes(2, PbWriter().int32(1, moduleId).int32(2, statusId).toByteArray()).toByteArray()

    /**
     * CARLIFE_DATA_SUBSCRIBE_DONE for a head unit request (`CarlifeDataSubscribe.handleMobileCarLifeInfoList`):
     * every moduleID is mirrored; supportFlag is true for 0 (navigation) and 2 (music) when enabled, false otherwise.
     * Null when the request does not parse (Baidu does not answer then).
     */
    fun subscribeDone(request: ByteArray, navigation: Boolean = true, music: Boolean = true): ByteArray? {
        val f = PbReader.parse(request) ?: return null
        val items = PbReader.all(f, 2)
        val w = PbWriter().int32(1, items.size)
        for (item in items) {
            val sub = item.data?.let { d -> PbReader.parse(d) } ?: return null
            val id = PbReader.int(sub, 1) ?: return null
            val supported = (id == Subscription.NAVIGATION && navigation) || (id == Subscription.MUSIC && music)
            w.bytes(2, PbWriter().int32(1, id).bool(2, supported).toByteArray())
        }
        return w.toByteArray()
    }

    /** moduleIDs of a subscribe request, START or STOP. */
    fun subscribeIds(request: ByteArray): List<Int> {
        val f = PbReader.parse(request) ?: return emptyList()
        return PbReader.all(f, 2).mapNotNull { it.data?.let { d -> PbReader.parse(d) }?.let { s -> PbReader.int(s, 1) } }
    }

    fun themeState(mode: Int): ByteArray = PbWriter().int32(1, mode).toByteArray()

    /** `CarlifeMusicInit` / `CarlifeTTSInit`: sample rate, channel count (1 or 2), bits per sample (8 or 16). */
    fun audioInit(sampleRate: Int, channels: Int, bitsPerSample: Int): ByteArray =
        PbWriter().int32(1, sampleRate).int32(2, channels).int32(3, bitsPerSample).toByteArray()

    /**
     * `CarlifeMediaInfo` (`MusicInfoSender.sendMusicInfoToVehicle`). All nine proto2 fields are required, so they
     * are always written, empty strings included; a head unit built with required fields drops a message without them.
     */
    fun mediaInfo(info: MediaInfo, albumArt: ByteArray = ByteArray(0)): ByteArray =
        PbWriter().string(1, info.source).string(2, info.song).string(3, info.artist).string(4, info.album)
            .bytes(5, albumArt).int32(6, info.durationSeconds).int32(7, info.playlistNum).string(8, info.songId)
            .int32(9, info.mode).toByteArray()

    /** `CarlifeMediaProgressBar`: playback position in milliseconds. */
    fun mediaProgress(positionMs: Int): ByteArray = PbWriter().int32(1, positionMs).toByteArray()

    /**
     * `CarlifeNaviNextTurnInfo` (`RGEventHUDCollection`). Fields 1-5 always; field 6 per [field6]: `bytes turnIconData`
     * (Baidu 8.6.7) and/or `int32 time` (open-source references) under the same number.
     */
    fun naviNextTurn(turn: NaviTurn, field6: NaviField6 = NaviField6.BOTH, icon: ByteArray = ByteArray(0)): ByteArray {
        val w = PbWriter().int32(1, turn.action).int32(2, turn.nextTurn).string(3, turn.roadName)
            .int32(4, turn.totalDistance).int32(5, turn.remainDistance)
        if (field6.time) w.int32(6, turn.timeSeconds)
        if (field6.icon) w.bytes(6, icon)
        return w.toByteArray()
    }

    fun gearInfo(gear: Int): ByteArray = PbWriter().int32(1, gear).toByteArray()
}

/** moduleIDs of CARLIFE_DATA_SUBSCRIBE (`CarlifeDataSubscribe`). */
object Subscription {
    const val NAVIGATION = 0
    const val MUSIC = 2
}

/** moduleIDs of MODULE_STATUS and MODULE_CONTROL (`ModuleStatusManage`). */
object Module {
    /** Status 0 idle, 1 incoming call, 2 outgoing call or in a call. */
    const val PHONE = 1
    /** Status 1 while route guidance (or a navigation prompt) is active. */
    const val NAVI = 2
    /** Status 1 while music plays on the MEDIA channel. */
    const val MUSIC = 3
    /** Status 1 while the voice assistant is open. */
    const val VR = 4
    const val CONNECT = 5
    /** Microphone: the value of the head unit's VOICE_MIC feature (0 head unit mic, 1 phone mic, 2 none). */
    const val MIC = 6
}

/** One MEDIA_INFO. [durationSeconds] in seconds; [songId] is "-1" when unknown, as Baidu sends it. */
data class MediaInfo(
    val source: String,
    val song: String,
    val artist: String,
    val album: String,
    val durationSeconds: Int,
    val playlistNum: Int = 0,
    val songId: String = "-1",
    val mode: Int = 0,
)

/**
 * One NAVI_NEXT_TURN_INFO. [action]: 1 show, 2 update distance, 3 end of route. [nextTurn]: Baidu turn code
 * ([TurnCode]). Distances in meters, [timeSeconds] to the maneuver.
 */
data class NaviTurn(
    val action: Int,
    val nextTurn: Int,
    val roadName: String,
    val totalDistance: Int,
    val remainDistance: Int,
    val timeSeconds: Int = 0,
) {
    companion object {
        const val ACTION_SHOW = 1
        const val ACTION_UPDATE = 2
        const val ACTION_END = 3

        /** End of route as Baidu sends it (`onNaviStateChange(false)`): destination code and road "目的地". */
        fun end(): NaviTurn = NaviTurn(ACTION_END, TurnCode.DESTINATION, "目的地", 0, 0, 0)
    }
}

/** Turn codes of NAVI_NEXT_TURN_INFO.nextTurn (Baidu `RouteGuideParams`). Unknown maneuvers go as [FRONT]. */
object TurnCode {
    const val FRONT = 1
    const val RIGHT_FRONT = 2
    const val RIGHT = 3
    const val RIGHT_BACK = 4
    const val BACK = 5
    const val LEFT_BACK = 6
    const val LEFT = 7
    const val LEFT_FRONT = 8
    const val RING = 9
    const val RING_OUT = 10
    const val LEFT_SIDE = 11
    const val RIGHT_SIDE = 12
    const val LEFT_SIDE_MAIN = 13
    const val BRANCH_LEFT_STRAIGHT = 14
    const val RIGHT_SIDE_MAIN = 15
    const val BRANCH_RIGHT_STRAIGHT = 16
    const val BRANCH_CENTER = 17
    const val LEFT_SIDE_IC = 18
    const val RIGHT_SIDE_IC = 19
    const val BRANCH_LEFT = 20
    const val BRANCH_RIGHT = 21
    const val START = 23
    const val DESTINATION = 24
    const val IN_FERRY = 29
}

/**
 * What goes into field 6 of NAVI_NEXT_TURN_INFO: Baidu 8.6.7 puts a PNG turn icon there (`bytes turnIconData`), the
 * older open-source definitions an `int32 time`. BOTH writes both under number 6: a parser that expects the other
 * wire type keeps the extra one as an unknown field. Honda instrument clusters need the bytes variant.
 */
enum class NaviField6(val icon: Boolean, val time: Boolean) {
    BOTH(true, true), ICON(true, false), TIME(false, true), NONE(false, false);

    companion object {
        fun of(icon: Boolean, time: Boolean): NaviField6 = entries.first { it.icon == icon && it.time == time }
    }
}

/** Parsed HU_FEATURE_CONFIG_RESPONSE (`CarlifeFeatureConfigList`). */
class FeatureConfig(
    val items: List<Pair<String, Int>>,
    val huBtAudioSupport: Boolean?,
    val huBtName: String?,
    val huBtMac: String?,
) {
    fun value(key: String): Int? = items.firstOrNull { it.first == key }?.second

    override fun toString(): String =
        items.joinToString(" ") { "${it.first}=${it.second}" } +
            " btAudio=$huBtAudioSupport btName=$huBtName btMac=$huBtMac"

    companion object {
        /** 1 = the head unit requires content encryption before it sends VIDEO_ENCODER_INIT. */
        const val CONTENT_ENCRYPTION = "CONTENT_ENCRYPTION"
        /** 1 = audio goes over Bluetooth A2DP; the head unit drops PCM received over the CarLife link. */
        const val AUDIO_TRANSMISSION_MODE = "AUDIO_TRANSMISSION_MODE"
        /** 0 head unit microphone (default), 1 phone microphone, 2 the head unit does not support voice. */
        const val VOICE_MIC = "VOICE_MIC"
        const val VOICE_WAKEUP = "VOICE_WAKEUP"
        const val ALL_VOICE_WAKEUP_DISABLE = "ALL_VOICE_WAKEUP_DISABLE"
        const val CONNECT_TYPE = "CONNECT_TYPE"

        fun parse(body: ByteArray): FeatureConfig? {
            val f = PbReader.parse(body) ?: return null
            val items = ArrayList<Pair<String, Int>>()
            for (e in PbReader.all(f, 2)) {
                val sub = e.data?.let { PbReader.parse(it) } ?: continue
                items.add(Pair(PbReader.str(sub, 1) ?: "?", PbReader.int(sub, 2) ?: -1))
            }
            return FeatureConfig(items, PbReader.int(f, 3)?.let { it != 0 }, PbReader.str(f, 4), PbReader.str(f, 5))
        }
    }
}

/** Parsed HU_INFO (`CarlifeDeviceInfo` of the head unit). Many head units leave most fields empty. */
class HeadUnitInfo(
    val os: String?,
    val board: String?,
    val brand: String?,
    val manufacturer: String?,
    val model: String?,
    val product: String?,
    val sdkInt: Int?,
    val btAddress: String?,
    val carlifeVersion: String?,
) {
    override fun toString(): String =
        "manufacturer=$manufacturer model=$model product=$product board=$board brand=$brand os=$os sdk=$sdkInt " +
            "carlife=$carlifeVersion"

    companion object {
        fun parse(body: ByteArray): HeadUnitInfo? {
            val f = PbReader.parse(body) ?: return null
            return HeadUnitInfo(
                os = PbReader.str(f, 1), board = PbReader.str(f, 2), brand = PbReader.str(f, 4),
                manufacturer = PbReader.str(f, 13), model = PbReader.str(f, 14), product = PbReader.str(f, 15),
                sdkInt = PbReader.int(f, 21), btAddress = PbReader.str(f, 23), carlifeVersion = PbReader.str(f, 24),
            )
        }
    }
}

/**
 * Parsed STATISTIC_INFO (`CarlifeStatisticsInfo`). [channel] identifies the head unit firmware build
 * (for example 20082122 = VW CNS3) and is the most reliable key for head unit quirks.
 */
class StatisticInfo(
    val cuid: String?,
    val versionName: String?,
    val versionCode: Int?,
    val channel: String?,
    val connectCount: Int?,
    val connectSuccessCount: Int?,
    val connectTime: Int?,
) {
    override fun toString(): String =
        "channel=$channel versionName=$versionName versionCode=$versionCode connects=$connectCount/$connectSuccessCount"

    companion object {
        fun parse(body: ByteArray): StatisticInfo? {
            val f = PbReader.parse(body) ?: return null
            return StatisticInfo(
                cuid = PbReader.str(f, 1), versionName = PbReader.str(f, 2), versionCode = PbReader.int(f, 3),
                channel = PbReader.str(f, 4), connectCount = PbReader.int(f, 5),
                connectSuccessCount = PbReader.int(f, 6), connectTime = PbReader.int(f, 7),
            )
        }
    }
}

/** Parsed `CarlifeBTPairInfo` (HU_BT_PAIR_INFO). */
class BtPairInfo(
    val address: String?,
    val passKey: String?,
    val uuid: String?,
    val name: String?,
    val status: Int?,
) {
    companion object {
        fun parse(body: ByteArray): BtPairInfo? {
            val f = PbReader.parse(body) ?: return null
            return BtPairInfo(PbReader.str(f, 1), PbReader.str(f, 2), PbReader.str(f, 5), PbReader.str(f, 6), PbReader.int(f, 7))
        }
    }
}
