package carlife.phone.session

import carlife.phone.protocol.CmdMsg
import carlife.phone.protocol.DeviceInfo
import carlife.phone.protocol.FeatureConfig
import carlife.phone.protocol.Msgs
import carlife.phone.protocol.MsgType
import carlife.phone.protocol.PbReader
import carlife.phone.security.HuAuth

/** An outbound CMD message: type and body (null = empty). */
class OutCmd(val type: Int, val body: ByteArray?)

/**
 * Phone -> head unit sequences of CarLife 2.0, as the Baidu CarLife 8.6.7 phone app sends them. Pure logic, so the
 * order and bytes are testable offline.
 */
object Handshake {
    /**
     * MODULE_STATUS goes 500 ms after the initial batch (`CarlifeConnectHsgHandler.boxDelayProtocolMatchStatus`).
     */
    const val MODULE_STATUS_DELAY_MS = 500L

    /**
     * No VIDEO_ENCODER_START this long after INIT_DONE: video starts by itself. VW Tharu XR 2026 (CarLife 2.1) never
     * sends START and drops USB after ~5.5 s without video; Baidu's own head unit sends START right after it set up
     * its decoder.
     */
    const val START_FALLBACK_MS = 1500L

    /**
     * No VIDEO_ENCODER_INIT this long after the handshake: ask for content encryption. Head units with
     * CONTENT_ENCRYPTION=1 wait for MD_ENCRYPT_READY before they send INIT, and not all of them announce the feature.
     */
    const val CONTENT_ENCRYPTION_PROBE_MS = 2500L

    /** Voice initialization after STATISTIC_INFO (`CarlifeConnectHsgHandler`, postDelayed 1000). */
    const val MIC_INIT_DELAY_MS = 1000L

    /**
     * The initial batch right after HU_PROTOCOL_VERSION, without waiting for anything from the head unit:
     * MATCH_STATUS, FOREGROUND, SCREEN_ON (when the screen is on), MD_INFO
     * (`boxDelayProtocolMatchStatus` + `sendPhoneStatusMsg`).
     */
    fun startBatch(screenOn: Boolean, info: DeviceInfo): List<OutCmd> {
        val out = ArrayList<OutCmd>(4)
        out.add(OutCmd(MsgType.PROTOCOL_VERSION_MATCH_STATUS, Msgs.matchStatus(1)))
        out.add(OutCmd(MsgType.FOREGROUND, null))
        if (screenOn) out.add(OutCmd(MsgType.SCREEN_ON, null))
        out.add(OutCmd(MsgType.MD_INFO, Msgs.deviceInfo(info)))
        return out
    }

    fun moduleStatus(huMajor: Int, statuses: Map<Int, Int> = emptyMap()) =
        OutCmd(MsgType.MODULE_STATUS, Msgs.moduleStatusList(huMajor, statuses))

    /**
     * Reply to STATISTIC_INFO (`CarlifeConnectHsgHandler`): MD_AUTHEN_RESULT{true}, then the FEATURE_CONFIG request
     * (empty), then CAR_DATA_SUBSCRIBE (empty).
     */
    fun onStatisticInfo(sendFeatureConfigRequest: Boolean = true): List<OutCmd> {
        val out = ArrayList<OutCmd>(3)
        out.add(OutCmd(MsgType.MD_AUTHEN_RESULT, Msgs.authenResult(true)))
        if (sendFeatureConfigRequest) out.add(OutCmd(MsgType.MD_FEATURE_CONFIG_REQUEST, null))
        out.add(OutCmd(MsgType.CAR_DATA_SUBSCRIBE, null))
        return out
    }

    /** What Baidu sends the head unit when it initializes voice after connecting. */
    enum class MicStart { NONE, WAKEUP_START, END }

    /**
     * What Baidu 8.6.7 sends [MIC_INIT_DELAY_MS] after STATISTIC_INFO (`VrManager.onUsbConnectedImpl`,
     * `prepareWakeUp`) for the head unit's FEATURE_CONFIG [items], in arrival order:
     * - VOICE_MIC sets micStatus (default 0 = head unit microphone; 1 = phone microphone; 2 = no voice -> MIC_RECORD_END);
     * - ALL_VOICE_WAKEUP_DISABLE=1 or VOICE_WAKEUP=0 disable the head unit's wake-up; with micStatus 0 that is
     *   MIC_RECORD_END;
     * - otherwise (wake-up allowed, head unit microphone) MIC_RECORD_WAKEUP_START.
     */
    fun baiduMicStart(items: List<Pair<String, Int>>): MicStart {
        var micStatus = 0
        var vehicleDisable = false
        for ((key, value) in items) {
            when (key) {
                FeatureConfig.VOICE_MIC -> micStatus = value
                FeatureConfig.ALL_VOICE_WAKEUP_DISABLE -> if (value == 1) vehicleDisable = true
                FeatureConfig.VOICE_WAKEUP -> vehicleDisable = value != 1
            }
        }
        if (micStatus == 2) return MicStart.END
        if (!vehicleDisable && micStatus != 1) return MicStart.WAKEUP_START
        return if (micStatus == 0 && vehicleDisable) MicStart.END else MicStart.NONE
    }
}

/**
 * Accepts HU_PROTOCOL_VERSION. A head unit can restart its CarLife client while the USB accessory stays open and
 * greet again: the same version is answered with the same initial batch ([Reply.repeated]); a different version
 * cannot replace the negotiated one and is ignored. Used only on the session's reader thread.
 */
class ProtocolHandshake(
    private val screenOn: () -> Boolean,
    private val deviceInfo: () -> DeviceInfo,
) {
    data class Reply(
        val major: Int,
        val minor: Int,
        val repeated: Boolean,
        val commands: List<OutCmd>,
        val mdInfoKey: String,
    )

    private var accepted: Reply? = null

    val major: Int get() = accepted?.major ?: 0
    val minor: Int get() = accepted?.minor ?: 0

    /** Null for an invalid message or a version different from the accepted one. */
    fun accept(message: CmdMsg): Reply? {
        if (message.type != MsgType.HU_PROTOCOL_VERSION || message.truncated) return null
        val fields = PbReader.parse(message.body) ?: return null
        fun versionField(number: Int): Int? {
            val field = fields.singleOrNull { it.number == number } ?: return null
            if (field.wire != 0 || field.num !in 0L..Int.MAX_VALUE.toLong()) return null
            return field.num.toInt()
        }
        val major = versionField(1)?.takeIf { it > 0 } ?: return null
        val minor = versionField(2) ?: return null
        accepted?.let {
            return if (it.major == major && it.minor == minor) it.copy(repeated = true) else null
        }
        val info = deviceInfo()
        return Reply(major, minor, false, Handshake.startBatch(screenOn(), info), HuAuth.mdInfoKey(info))
            .also { accepted = it }
    }
}
