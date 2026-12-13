package carlife.phone.video

/**
 * How the phone answers the head unit's VIDEO_ENCODER_INIT size request.
 *
 * The head unit asks for its screen size; the phone answers with the size it will actually encode in
 * VIDEO_ENCODER_INIT_DONE, and the head unit scales that picture to its screen. Touch coordinates come back in the
 * answered size.
 */
fun interface VideoSizePolicy {
    /**
     * @param requestedWidth  width from VIDEO_ENCODER_INIT, 0 when the head unit sent none (or START came first)
     * @param requestedHeight height from VIDEO_ENCODER_INIT, 0 when unknown
     * @param huMajor protocol major version of the head unit
     * @param huMinor protocol minor version of the head unit
     * @return the encoded size (both even, preferably multiples of 16)
     */
    fun choose(requestedWidth: Int, requestedHeight: Int, huMajor: Int, huMinor: Int): Pair<Int, Int>

    companion object {
        /** The Baidu CarLife phone app's size tiers ([VideoPlan.baiduSize]). */
        val BAIDU = VideoSizePolicy { w, h, major, minor -> VideoPlan.baiduSize(w, h, VideoPlan.newVehicle(major, minor)) }

        /** Always the same size; 1280x720 is shown completely by every head unit tested. */
        fun fixed(width: Int, height: Int) = VideoSizePolicy { _, _, _, _ -> width to height }

        /** The requested size rounded down to multiples of 16 (falls back to 1280x720 without a request). */
        val AS_REQUESTED = VideoSizePolicy { w, h, _, _ ->
            if (w < 16 || h < 16) 1280 to 720 else (w / 16 * 16) to (h / 16 * 16)
        }
    }
}

/** Video parameters of the Baidu phone app. */
object VideoPlan {
    /** fps answered in INIT_DONE when the head unit requests none (Honda sends 0) or an invalid value. */
    const val DEFAULT_FPS = 30

    /**
     * CarLife "new vehicle" protocol (4.x or 3.2): supports 1080p and ultrawide streams. Older head units get at most
     * 1280x720.
     */
    fun newVehicle(major: Int, minor: Int): Boolean = major == 4 || (major == 3 && minor == 2)

    /** Standard Baidu CarLife stream sizes; ultrawide presets for new vehicles with aspect >= 2.3. */
    fun baiduSize(carWidth: Int, carHeight: Int, newVehicle: Boolean): Pair<Int, Int> {
        if (carWidth <= 0 || carHeight <= 0) return 1280 to 720
        val wide = newVehicle && carWidth.toFloat() / carHeight >= 2.3f
        return when {
            carWidth < 800 -> 768 to 432
            carWidth < 1024 -> if (wide) 1024 to 384 else 848 to 480
            carWidth < 1280 -> if (wide) 1024 to 384 else 1024 to 576
            carWidth < 1920 -> if (wide) 1280 to 480 else 1280 to 720
            newVehicle -> if (wide) 1920 to 720 else 1920 to 1080
            else -> 1280 to 720
        }
    }

    /** Baidu's encoder bitrate by stream width (`Recorder.getBitRate`). */
    fun baiduBitrate(streamWidth: Int): Int = when {
        streamWidth <= 768 -> 1_150_000
        streamWidth <= 848 -> 1_280_000
        streamWidth <= 1024 -> 1_920_000
        streamWidth <= 1280 -> 2_560_000
        else -> 3_840_000
    }

    /** fps for INIT_DONE as Baidu answers: the requested value when it is 1..30, otherwise 30. */
    fun chooseFps(requested: Int, fixed: Int? = null, huMaxFps: Int? = null): Int {
        val fps = fixed ?: if (requested in 1..30) requested else DEFAULT_FPS
        return huMaxFps?.let { minOf(fps, it) } ?: fps
    }

    /** Valid VIDEO_ENCODER_FRAME_RATE_CHANGE values (`VideoMsgHandler.changeFrameRate`): 3..30. */
    fun frameRateChangeAllowed(fps: Int): Boolean = fps in 3..30
}
