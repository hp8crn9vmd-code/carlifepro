package carlife.phone.session

import carlife.phone.protocol.BtPairInfo
import carlife.phone.protocol.FeatureConfig
import carlife.phone.protocol.Telemetry
import carlife.phone.protocol.TouchEvent

/**
 * What the head unit asks of the phone. All methods have empty defaults; override what the app supports.
 *
 * Calls come from the session's reader thread (messages from the head unit) or its scheduler thread (timers), one at a
 * time. Return quickly: the reader thread also reads touch and microphone data. Calling [CarLifeSession] methods from a
 * callback is allowed; they only queue messages.
 */
interface SessionListener {
    // ---------------- connection ----------------

    /** HU_PROTOCOL_VERSION was accepted and the initial batch sent. Called once; a repeated greeting is answered silently. */
    fun onConnected(major: Int, minor: Int) {}

    /** The head unit identified itself (HU_INFO, STATISTIC_INFO). [profile] holds its known workarounds. */
    fun onHeadUnitIdentified(profile: HeadUnitProfile) {}

    /** HU_FEATURE_CONFIG_RESPONSE: the head unit's features (microphone, audio over Bluetooth, encryption...). */
    fun onFeatureConfig(config: FeatureConfig) {}

    /** HU_AUTHEN_RESULT: whether the head unit accepted the phone's authentication response (null = no value). */
    fun onAuthenticationResult(ok: Boolean?) {}

    /** Content encryption is active from now on. */
    fun onEncryptionActive() {}

    /**
     * The session ended. [byHeadUnit] is true when the head unit or the link ended it (MD_EXIT, socket closed, USB
     * error), false after [CarLifeSession.close] / [CarLifeSession.closeByUser]. Called once.
     */
    fun onClosed(reason: String, byHeadUnit: Boolean) {}

    // ---------------- video ----------------

    /**
     * VIDEO_ENCODER_INIT was answered: configure the H.264 encoder (Baseline or Main profile, Annex-B output) for
     * [config]. Frames go to [CarLifeSession.sendVideoFrame] once [onVideoStart] is called.
     */
    fun onVideoConfig(config: VideoConfig) {}

    /** VIDEO_ENCODER_START (or the start fallback): send frames from now on, starting with a key frame. */
    fun onVideoStart() {}

    /** VIDEO_ENCODER_PAUSE: the head unit shows its own screen. Frames are not sent until the next start. */
    fun onVideoPause() {}

    /** Produce a key frame as soon as possible (VIDEO_ENCODER_RESET, a dropped frame, encryption switched on...). */
    fun onKeyFrameRequest() {}

    /** VIDEO_ENCODER_FRAME_RATE_CHANGE was accepted: set the encoder to [fps]. */
    fun onFrameRateChange(fps: Int) {}

    /**
     * Keep the encoder bitrate at or below [bitrate] bit/s: the head unit's known limit, or a limit learned from key
     * frame sizes (Mobis CCNC can also raise it again). [reason] is for logs.
     */
    fun onBitrateCeiling(bitrate: Int, reason: String) {}

    /**
     * Bandwidth-adaptive bitrate ([SessionConfig.adaptiveBitrate]): the link carries about [bitrate] bit/s. Apply it to
     * the running encoder without a restart (Android: `MediaCodec.setParameters` with `PARAMETER_KEY_VIDEO_BITRATE`).
     * It never exceeds the negotiated bitrate; when it equals [VideoConfig.bitrate] again the link limit has ended.
     */
    fun onLinkBitrate(bitrate: Int) {}

    /**
     * One video write has been blocked for [SessionConfig.writeStallMs] (true): the head unit stopped reading, suspend
     * the encoder. False: writes move again; resume, a key frame request follows.
     */
    fun onVideoStall(stalled: Boolean) {}

    // ---------------- input ----------------

    /** A touch in the coordinates of the encoded video ([VideoConfig.width] x [VideoConfig.height]). */
    fun onTouch(event: TouchEvent) {}

    /** A hard key of the head unit or the steering wheel ([carlife.phone.protocol.HardKey]). */
    fun onHardKey(code: Int) {}

    /** Microphone PCM from the head unit (16 kHz mono 16-bit), while recording ([CarLifeSession.requestMicRecording]). */
    fun onMicData(pcm: ByteArray) {}

    /** The voice key of the head unit (MODULE_CONTROL VR=1 that is not the echo of the phone's own VR=1). */
    fun onVoiceKey() {}

    // ---------------- head unit requests ----------------

    /**
     * MODULE_CONTROL MUSIC: the head unit wants music on (1) or off (0). Return whether music plays now; the session
     * answers MODULE_STATUS MUSIC with it. Null sends no answer.
     */
    fun onMusicControl(status: Int): Boolean? = null

    /** MODULE_CONTROL for modules the session does not handle itself (other than MUSIC and VR). */
    fun onModuleControl(module: Int, status: Int) {}

    /** PAUSE_MEDIA: pause the phone's music. */
    fun onPauseMedia() {}

    /**
     * LAUNCH_MODE_NORMAL / PHONE / MAP / MUSIC: the head unit opened CarLife through one of its menu entries.
     * On Kia 20032131 LAUNCH_MODE_PHONE is the steering wheel phone key; the session reports it as
     * [onHardKey] PHONE_CALL instead (once per press).
     */
    fun onLaunchMode(type: Int) {}

    /** The head unit subscribed to (true) or unsubscribed from navigation or music data. */
    fun onSubscriptionChanged(navigation: Boolean, music: Boolean) {}

    /** CHANGE_MD_THEME: the head unit switched day (0) / night (1) mode. */
    fun onThemeChange(mode: Int) {}

    /** The theme for REQUEST_MD_THEME_STATE; null answers [SessionConfig.themeMode]. */
    fun themeMode(): Int? = null

    /** VEHICLE_FOREGROUND (true) / VEHICLE_BACKGROUND (false): CarLife is shown on the head unit or hidden. */
    fun onVehicleForeground(foreground: Boolean) {}

    /** BT_HFP_INDICATION from the head unit: 1 incoming call, 2 outgoing, 3 talking, 4 ended. */
    fun onBtHfpIndication(state: Int) {}

    /** BT_HFP_CONNECTION from the head unit: 2 = the phone is connected to it over Bluetooth, 0 = disconnected. */
    fun onBtHfpConnection(state: Int) {}

    /** HU_BT_PAIR_INFO: the head unit's Bluetooth identity for automatic pairing. */
    fun onBtPairInfo(info: BtPairInfo) {}

    /** The phone's Bluetooth identity for MD_BT_PAIR_INFO (empty values are sent when unknown). */
    fun phoneBluetooth(): PhoneBluetooth? = null

    /** CAR_GPS from the head unit. Personal data: do not log the coordinates. */
    fun onCarGps(gps: Telemetry.Gps) {}

    /** CAR_VELOCITY from the head unit (raw speed value). */
    fun onCarSpeed(speedRaw: Long) {}

    /** HU_GEAR_INFO from the head unit. */
    fun onGear(gear: Telemetry.Gear) {}

    /** Any other CMD message from the head unit, for apps that handle more of the protocol. */
    fun onCommand(type: Int, body: ByteArray) {}
}

/** The phone's Bluetooth address and name for MD_BT_PAIR_INFO. */
data class PhoneBluetooth(val address: String, val name: String)
