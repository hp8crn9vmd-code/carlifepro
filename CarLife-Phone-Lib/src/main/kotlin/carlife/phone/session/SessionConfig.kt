package carlife.phone.session

import carlife.phone.protocol.Channel
import carlife.phone.protocol.DeviceInfo
import carlife.phone.protocol.MsgType
import carlife.phone.protocol.NaviField6
import carlife.phone.video.VideoSizePolicy
import carlife.phone.video.WriteStallGuard

/** Settings of one [CarLifeSession]. The defaults behave like the Baidu CarLife 8.6.7 phone app. */
data class SessionConfig(
    /** MD_INFO. Also the key of the CarLife 2.0 authentication, so it must not change during the session. */
    val deviceInfo: DeviceInfo,
    /** Whether the phone screen is on; SCREEN_ON is part of the initial batch only then. */
    val screenOn: () -> Boolean = { true },
    /** Size answered in VIDEO_ENCODER_INIT_DONE. */
    val videoSize: VideoSizePolicy = VideoSizePolicy.BAIDU,
    /** fps answered in INIT_DONE regardless of the request, or null to answer like Baidu (1..30 as requested, else 30). */
    val fixedFps: Int? = null,
    /**
     * Negotiate content encryption when the head unit requires it (FEATURE_CONFIG CONTENT_ENCRYPTION=1), and probe
     * for it [Handshake.CONTENT_ENCRYPTION_PROBE_MS] after the handshake when no VIDEO_ENCODER_INIT arrived.
     */
    val contentEncryption: Boolean = true,
    /** Send MD_FEATURE_CONFIG_REQUEST after STATISTIC_INFO (Baidu does). */
    val featureConfigRequest: Boolean = true,
    /** Send MODULE_STATUS VR=1 / VR=0 with MIC_RECORD_RECOG_START / MIC_RECORD_END (Baidu `prepareShowVr`). */
    val micVrStatus: Boolean = true,
    /** Offer navigation data (NAVI_NEXT_TURN_INFO) when the head unit subscribes. */
    val navigationMetadata: Boolean = true,
    /** Offer music data (MEDIA_INFO, MEDIA_PROGRESS_BAR) when the head unit subscribes. */
    val musicMetadata: Boolean = true,
    /** Which head units learn about the phone's calls ([CarLifeSession.setCallState]). */
    val callReporting: CallReporting = CallReporting.VERIFIED_HEAD_UNITS,
    /** Keep the video channel alive during VIDEO_ENCODER_PAUSE and on head units that need it while video is idle. */
    val videoKeepalive: Boolean = true,
    /** Start video without VIDEO_ENCODER_START [Handshake.START_FALLBACK_MS] after INIT_DONE (VW Tharu XR needs it). */
    val startFallback: Boolean = true,
    /** Field 6 of NAVI_NEXT_TURN_INFO. Honda head units always get the icon variant. */
    val naviField6: NaviField6 = NaviField6.BOTH,
    /** Rewrite Exynos SPS headers that older head units cannot decode ([carlife.phone.video.AnnexB.fixSps]). */
    val fixSps: Boolean = true,
    /** Report a video write blocked this long through [SessionListener.onVideoStall]; 0 disables it. */
    val writeStallMs: Long = WriteStallGuard.SUSPEND_AFTER_MS,
    /** Answer for REQUEST_MD_THEME_STATE when the listener does not know better (0 = day). */
    val themeMode: Int = 0,
    /** Lower the encoder bitrate to what a slow link carries ([SessionListener.onLinkBitrate]) instead of dropping frames. */
    val adaptiveBitrate: Boolean = true,
)

/** Which head units get MODULE_STATUS PHONE + TELE_STATE_CHANGE_* for the phone's calls. */
enum class CallReporting {
    /** Only head units where it was verified in a car ([HeadUnitProfile.reportsCalls]). */
    VERIFIED_HEAD_UNITS,
    /** Every head unit, as Baidu's phone app does. */
    ALWAYS,
    NEVER,
}

/** Phone call state, as Android's `TelephonyManager.CALL_STATE_*`. */
enum class CallState { IDLE, RINGING, OFFHOOK }

/** Outbound audio streams. PCM only: head units do not decode compressed audio. */
enum class AudioStream(val channel: Int, val initType: Int, val dataType: Int, val stopType: Int) {
    /** Music, typically 48 kHz stereo 16-bit (see [HeadUnitProfile.musicSampleRate]). */
    MEDIA(Channel.MEDIA, MsgType.MEDIA_INIT, MsgType.MEDIA_DATA, MsgType.MEDIA_STOP),
    /** Navigation prompts, typically 16 kHz mono 16-bit. Report MODULE_STATUS NAVI=1 before, 0 after. */
    TTS(Channel.TTS, MsgType.TTS_INIT, MsgType.TTS_DATA, MsgType.TTS_STOP),
    /** Voice assistant replies, 16 kHz mono 16-bit. */
    VR(Channel.VR, MsgType.VR_INIT, MsgType.VR_DATA, MsgType.VR_STOP),
}

/**
 * The answer to VIDEO_ENCODER_INIT: what the head unit will decode, and what the encoder should produce.
 *
 * @property width encoded width (touch coordinates arrive in this size)
 * @property height encoded height
 * @property fps frame rate announced in VIDEO_ENCODER_INIT_DONE
 * @property encoderFps frame rate to configure in the encoder (lower than [fps] on head units that need it)
 * @property bitrate suggested encoder bitrate: Baidu's tier for the width, capped by the head unit's limits
 * @property maxBitrate the head unit's bitrate ceiling, or null
 * @property maxPacketBytes largest VIDEO_DATA body; the session splits larger frames itself
 * @property requestedWidth width the head unit asked for (0 = none)
 * @property requestedHeight height the head unit asked for (0 = none)
 * @property requestedFps fps the head unit asked for (0 = none)
 */
data class VideoConfig(
    val width: Int,
    val height: Int,
    val fps: Int,
    val encoderFps: Int,
    val bitrate: Int,
    val maxBitrate: Int?,
    val maxPacketBytes: Int?,
    val requestedWidth: Int,
    val requestedHeight: Int,
    val requestedFps: Int,
)
