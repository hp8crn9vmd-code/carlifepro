package carlife.phone.protocol

/** Kind of a protobuf field, used only to render messages for logs. BYTES = binary blob (image): size and format only. */
enum class Kind { INT, BOOL, STR, MSG, BYTES }

class FieldDef(val name: String, val kind: Kind, val sub: Schema? = null)

/** Field names of one message, used only to render it readably. */
class Schema(val name: String, val fields: Map<Int, FieldDef>)

private fun int(n: String) = FieldDef(n, Kind.INT)
private fun bool(n: String) = FieldDef(n, Kind.BOOL)
private fun str(n: String) = FieldDef(n, Kind.STR)
private fun schema(name: String, vararg f: Pair<Int, FieldDef>) = Schema(name, f.toMap())

/** Message bodies of the CMD and TOUCH channels (Baidu `.proto` names and field numbers). */
object Schemas {
    val protocolVersion = schema("CarlifeProtocolVersion", 1 to int("majorVersion"), 2 to int("minorVersion"))
    val matchStatus = schema("CarlifeProtocolVersionMatchStatus", 1 to int("matchStatus"))
    val videoEncoderInfo = schema("CarlifeVideoEncoderInfo", 1 to int("width"), 2 to int("height"), 3 to int("frameRate"))
    val videoFrameRate = schema("CarlifeVideoFrameRate", 1 to int("frameRate"))
    val authenRequest = schema("CarlifeAuthenRequest", 1 to str("randomValue"))
    val authenResponse = schema("CarlifeAuthenResponse", 1 to str("encryptValue"))
    val authenResult = schema("CarlifeAuthenResult", 1 to bool("authenResult"))
    val btStartIdentifyReq = schema("CarlifeBTStartIdentifyReq", 1 to str("address"))
    val btIdentifyResultInd = schema("CarlifeBTIdentifyResultInd", 1 to int("status"), 2 to str("address"))
    val btHfpIndication = schema("CarlifeBTHfpIndication", 1 to int("state"))
    val btHfpConnection = schema("CarlifeBTHfpConnection", 1 to int("state"))
    val moduleStatus = schema("CarlifeModuleStatus", 1 to int("moduleID"), 2 to int("statusID"))
    val moduleStatusList = schema(
        "CarlifeModuleStatusList",
        1 to int("cnt"), 2 to FieldDef("moduleStatus", Kind.MSG, moduleStatus),
    )
    val featureConfig = schema("CarlifeFeatureConfig", 1 to str("key"), 2 to int("value"))
    val featureConfigList = schema(
        "CarlifeFeatureConfigList",
        1 to int("cnt"), 2 to FieldDef("featureConfig", Kind.MSG, featureConfig),
        3 to bool("huBtAudioSupport"), 4 to str("huBtName"), 5 to str("huBtMAC"),
    )
    val touchAction = schema(
        "CarlifeTouchAction",
        1 to int("action"), 2 to int("x"), 3 to int("y"), 4 to int("pointerx"), 5 to int("pointery"),
    )
    val touchPoint = schema("CarlifeTouchSinglePoint", 1 to int("x"), 2 to int("y"), 3 to int("pointerx"), 4 to int("pointery"))
    val hardKey = schema("CarlifeCarHardKeyCode", 1 to int("keycode"))
    val connectException = schema("CarlifeConnectException", 1 to int("exceptionType"))
    val errorCode = schema("CarlifeErrorCode", 1 to str("errorCode"))
    val gearInfo = schema("CarlifeGearInfo", 1 to int("gear"))
    val musicInit = schema("CarlifeMusicInit", 1 to int("sampleRate"), 2 to int("channelConfig"), 3 to int("sampleFormat"))
    val btPairInfo = schema(
        "CarlifeBTPairInfo",
        1 to str("address"), 2 to str("passKey"), 3 to str("hash"), 4 to str("randomizer"),
        5 to str("uuid"), 6 to str("name"), 7 to int("status"),
    )
    val statisticsInfo = schema(
        "CarlifeStatisticsInfo",
        1 to str("cuid"), 2 to str("versionName"), 3 to int("versionCode"), 4 to str("channel"),
        5 to int("connectCount"), 6 to int("connectSuccessCount"), 7 to int("connectTime"), 8 to str("crashLog"),
    )
    val deviceInfo = schema(
        "CarlifeDeviceInfo",
        1 to str("os"), 2 to str("board"), 3 to str("bootloader"), 4 to str("brand"), 5 to str("cpu_abi"),
        6 to str("cpu_abi2"), 7 to str("device"), 8 to str("display"), 9 to str("fingerprint"),
        10 to str("hardware"), 11 to str("host"), 12 to str("cid"), 13 to str("manufacturer"),
        14 to str("model"), 15 to str("product"), 16 to str("serial"), 17 to str("codename"),
        18 to str("incremental"), 19 to str("release"), 20 to str("sdk"), 21 to int("sdk_int"),
        22 to str("token"), 23 to str("btaddress"), 24 to str("carlifeversion"), 25 to int("carlifeType"),
        26 to str("year"),
    )
    val subscribeInfo = schema(
        "CarlifeSubscribeMobileCarLifeInfo",
        1 to int("moduleID"), 2 to bool("supportFlag"), 3 to int("frequency"),
    )
    val subscribeList = schema(
        "CarlifeSubscribeMobileCarLifeInfoList",
        1 to int("cnt"), 2 to FieldDef("subscribemobileCarLifeInfo", Kind.MSG, subscribeInfo),
    )
    val themeState = schema("CarlifeThemeState", 1 to int("themeModes"))
    val mediaInfo = schema(
        "CarlifeMediaInfo",
        1 to str("source"), 2 to str("song"), 3 to str("artist"), 4 to str("album"),
        5 to FieldDef("albumArt", Kind.BYTES), 6 to int("duration"), 7 to int("playlistNum"), 8 to str("songId"),
        9 to int("mode"),
    )
    val mediaProgressBar = schema("CarlifeMediaProgressBar", 1 to int("progressBar"))

    /** Field 6 is `bytes turnIconData` in Baidu 8.6.7 and `int32 time` in the open-source references. */
    val naviNextTurnInfo = schema(
        "CarlifeNaviNextTurnInfo",
        1 to int("action"), 2 to int("nextTurn"), 3 to str("roadName"), 4 to int("totalDistance"),
        5 to int("remainDistance"), 6 to FieldDef("time|turnIconData", Kind.BYTES),
    )

    /** Message type -> body schema. */
    val byType: Map<Int, Schema> = mapOf(
        MsgType.HU_PROTOCOL_VERSION to protocolVersion,
        MsgType.PROTOCOL_VERSION_MATCH_STATUS to matchStatus,
        MsgType.HU_INFO to deviceInfo,
        MsgType.MD_INFO to deviceInfo,
        MsgType.HU_BT_PAIR_INFO to btPairInfo,
        MsgType.MD_BT_PAIR_INFO to btPairInfo,
        MsgType.VIDEO_ENCODER_INIT to videoEncoderInfo,
        MsgType.VIDEO_ENCODER_INIT_DONE to videoEncoderInfo,
        MsgType.VIDEO_ENCODER_FRAME_RATE_CHANGE to videoFrameRate,
        MsgType.VIDEO_ENCODER_FRAME_RATE_CHANGE_DONE to videoFrameRate,
        MsgType.MODULE_STATUS to moduleStatusList,
        MsgType.STATISTIC_INFO to statisticsInfo,
        MsgType.MODULE_CONTROL to moduleStatus,
        MsgType.GEAR_INFO to gearInfo,
        MsgType.HU_GEAR_INFO to gearInfo,
        MsgType.CONNECT_EXCEPTION to connectException,
        MsgType.CARLIFE_DATA_SUBSCRIBE to subscribeList,
        MsgType.CARLIFE_DATA_SUBSCRIBE_DONE to subscribeList,
        MsgType.CARLIFE_DATA_SUBSCRIBE_START to subscribeList,
        MsgType.CARLIFE_DATA_SUBSCRIBE_STOP to subscribeList,
        MsgType.MEDIA_INFO to mediaInfo,
        MsgType.MEDIA_PROGRESS_BAR to mediaProgressBar,
        MsgType.NAVI_NEXT_TURN_INFO to naviNextTurnInfo,
        MsgType.CHANGE_MD_THEME to themeState,
        MsgType.RESPONSE_MD_THEME_STATE to themeState,
        MsgType.HU_AUTHEN_REQUEST to authenRequest,
        MsgType.MD_AUTHEN_RESPONSE to authenResponse,
        MsgType.HU_AUTHEN_RESULT to authenResult,
        MsgType.MD_AUTHEN_RESULT to authenResult,
        MsgType.BT_START_IDENTIFY_REQ to btStartIdentifyReq,
        MsgType.BT_IDENTIFY_RESULT_IND to btIdentifyResultInd,
        MsgType.BT_HFP_INDICATION to btHfpIndication,
        MsgType.BT_HFP_CONNECTION to btHfpConnection,
        MsgType.HU_FEATURE_CONFIG_RESPONSE to featureConfigList,
        MsgType.ERROR_CODE to errorCode,
        MsgType.MEDIA_INIT to musicInit,
        MsgType.TTS_INIT to musicInit,
        MsgType.VR_INIT to musicInit,
        MsgType.TOUCH_ACTION to touchAction,
        MsgType.TOUCH_ACTION_BEGIN to touchPoint,
        MsgType.TOUCH_ACTION_DOWN to touchPoint,
        MsgType.TOUCH_ACTION_UP to touchPoint,
        MsgType.TOUCH_ACTION_MOVE to touchPoint,
        MsgType.TOUCH_SINGLE_CLICK to touchPoint,
        MsgType.TOUCH_DOUBLE_CLICK to touchPoint,
        MsgType.TOUCH_LONG_PRESS to touchPoint,
        MsgType.TOUCH_ACTION_POINTER_DOWN to touchPoint,
        MsgType.TOUCH_ACTION_POINTER_UP to touchPoint,
        MsgType.TOUCH_ACTION_OTHERPOINTER_UP to touchPoint,
        MsgType.TOUCH_CAR_HARD_KEY_CODE to hardKey,
    )
}

/** Text rendering of protobuf bodies for logs and debugging. */
object PbText {
    fun render(body: ByteArray, schema: Schema?, depth: Int = 0): String {
        if (body.isEmpty()) return "{}"
        val fields = PbReader.parse(body) ?: return "<not protobuf: ${Hex.compact(body, 64)}>"
        val sb = StringBuilder("{")
        for ((i, f) in fields.withIndex()) {
            if (i > 0) sb.append(' ')
            val def = schema?.fields?.get(f.number)
            sb.append(def?.name ?: "f${f.number}").append('=')
            when (f.wire) {
                0 -> sb.append(if (def?.kind == Kind.BOOL) (f.num != 0L).toString() else f.num.toInt().toString())
                1, 5 -> sb.append("0x").append(java.lang.Long.toHexString(f.num))
                2 -> {
                    val d = f.data!!
                    when {
                        def?.kind == Kind.MSG && depth < 4 -> sb.append(render(d, def.sub, depth + 1))
                        def?.kind == Kind.BYTES -> sb.append(blob(d))
                        else -> sb.append(quote(d))
                    }
                }
            }
        }
        return sb.append('}').toString()
    }

    /** Render a CMD/TOUCH body by its message type. */
    fun render(type: Int, body: ByteArray): String = render(body, Schemas.byType[type])

    /** "<N bytes PNG>": size and format by signature. */
    fun blob(d: ByteArray): String {
        val kind = when {
            d.isEmpty() -> "empty"
            d.size >= 4 && d[0] == 0x89.toByte() && d[1] == 'P'.code.toByte() && d[2] == 'N'.code.toByte() -> "PNG"
            d.size >= 3 && d[0] == 0xFF.toByte() && d[1] == 0xD8.toByte() -> "JPEG"
            else -> "bin"
        }
        return "<${d.size} bytes $kind>"
    }

    /** Quoted string; non-printable bytes as \xNN. */
    fun quote(d: ByteArray): String {
        val sb = StringBuilder("\"")
        for (b in d) {
            val c = b.toInt() and 0xFF
            if (c in 0x20..0x7E && c != '"'.code && c != '\\'.code) sb.append(c.toChar())
            else sb.append("\\x").append("%02x".format(c))
        }
        return sb.append('"').toString()
    }
}

object Hex {
    /** "0A 1B ..." of the first [max] bytes. */
    fun compact(b: ByteArray, max: Int = 256): String {
        val n = minOf(b.size, max)
        val sb = StringBuilder(n * 3)
        for (i in 0 until n) {
            if (i > 0) sb.append(' ')
            sb.append("%02X".format(b[i].toInt() and 0xFF))
        }
        if (b.size > n) sb.append(" ...(+${b.size - n})")
        return sb.toString()
    }

    /** Classic 16-bytes-per-line dump of the first [max] bytes. */
    fun dump(b: ByteArray, max: Int = 256): String {
        val n = minOf(b.size, max)
        val sb = StringBuilder()
        var o = 0
        while (o < n) {
            val l = minOf(16, n - o)
            sb.append("%04X  ".format(o))
            for (i in 0 until 16) {
                if (i < l) sb.append("%02X ".format(b[o + i].toInt() and 0xFF)) else sb.append("   ")
                if (i == 7) sb.append(' ')
            }
            sb.append(" |")
            for (i in 0 until l) {
                val c = b[o + i].toInt() and 0xFF
                sb.append(if (c in 0x20..0x7E) c.toChar() else '.')
            }
            sb.append('|')
            o += l
            if (o < n) sb.append('\n')
        }
        if (b.size > n) sb.append("\n... ${b.size - n} more bytes")
        return sb.toString()
    }

    fun parse(s: String): ByteArray {
        val clean = s.filterNot { it.isWhitespace() }
        require(clean.length % 2 == 0) { "odd number of hex digits" }
        return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
