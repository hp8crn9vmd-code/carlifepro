package carlife.phone.protocol

/**
 * CarLife channels.
 *
 * Over USB AOA (and the debug TCP stream) every message carries an 8-byte outer header `[channel u32 BE][length u32 BE]`
 * that names one of these channels. Over Wi-Fi each channel is its own TCP socket and there is no outer header.
 */
object Channel {
    const val CMD = 1
    const val VIDEO = 2
    const val MEDIA = 3
    const val TTS = 4
    const val VR = 5
    const val TOUCH = 6

    /** All six channels in wire order. */
    val ALL: IntArray get() = intArrayOf(CMD, VIDEO, MEDIA, TTS, VR, TOUCH)

    fun name(channel: Int): String = when (channel) {
        CMD -> "CMD"
        VIDEO -> "VIDEO"
        MEDIA -> "MEDIA"
        TTS -> "TTS"
        VR -> "VR"
        TOUCH -> "TOUCH"
        else -> "CH$channel"
    }

    /**
     * CMD and TOUCH use an 8-byte inner header `[length u16][reserved u16][type u32]`;
     * VIDEO, MEDIA, TTS and VR use a 12-byte one `[length u32][timestamp u32][type u32]`.
     */
    fun isCmdStyle(channel: Int): Boolean = channel == CMD || channel == TOUCH

    /** Size of the inner header on [channel]: 8 or 12 bytes. */
    fun innerHeaderSize(channel: Int): Int = if (isCmdStyle(channel)) 8 else 12
}
