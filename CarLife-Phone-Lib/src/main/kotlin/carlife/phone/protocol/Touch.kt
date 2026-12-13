package carlife.phone.protocol

/**
 * A touch from the head unit, normalized to Android `MotionEvent` terms.
 *
 * Head units send touches in one of two modes, chosen by their TRANSPARENT_SEND_TOUCH_EVENT setting:
 * - TOUCH_ACTION (0x68001) with `CarlifeTouchAction {action, x, y, pointerx, pointery}`, where `action` is a
 *   MotionEvent action: `action and 0xFF` = 0 DOWN, 1 UP, 2 MOVE, 3 CANCEL, 5 POINTER_DOWN, 6 POINTER_UP and
 *   `action shr 8` = pointer index;
 * - gesture messages (0x68002..0x6800D) with `CarlifeTouchSinglePoint {x, y, pointerx, pointery}`, mapped here to the
 *   same actions as Baidu's `CarlifeTouchManager` does. Clicks and long press become action 3.
 *
 * [x], [y] are pixels of the encoded video (the size answered in VIDEO_ENCODER_INIT_DONE), origin top left.
 * The second finger is [px], [py]; (0, 0) means there is no second finger. Baidu handles at most two fingers.
 */
data class TouchEvent(val action: Int, val x: Int, val y: Int, val px: Int = 0, val py: Int = 0, val gesture: Boolean = false) {
    /** `action and 0xFF`: the MotionEvent action code. */
    val masked: Int get() = action and 0xFF

    /** Pointer index of POINTER_DOWN / POINTER_UP. */
    val pointerIndex: Int get() = (action shr 8) and 0xFF

    /** Fingers in the event: 2 with second-finger coordinates or for POINTER_DOWN/UP. */
    val fingers: Int get() = if (px != 0 || py != 0 || masked == ACTION_POINTER_DOWN || masked == ACTION_POINTER_UP) 2 else 1

    companion object {
        const val ACTION_DOWN = 0
        const val ACTION_UP = 1
        const val ACTION_MOVE = 2
        /** Raw TOUCH_ACTION: cancel. Gesture messages: click, double click or long press. */
        const val ACTION_CANCEL_OR_CLICK = 3
        const val ACTION_POINTER_DOWN = 5
        const val ACTION_POINTER_UP = 6

        /** Null for messages that are not touches (hard keys) or bodies that do not parse. */
        fun parse(type: Int, body: ByteArray): TouchEvent? {
            val f = PbReader.parse(body) ?: return null
            if (type == MsgType.TOUCH_ACTION) {
                return TouchEvent(
                    PbReader.int(f, 1) ?: -1, PbReader.int(f, 2) ?: -1, PbReader.int(f, 3) ?: -1,
                    PbReader.int(f, 4) ?: 0, PbReader.int(f, 5) ?: 0,
                )
            }
            val action = when (type) {
                MsgType.TOUCH_ACTION_BEGIN, MsgType.TOUCH_ACTION_DOWN -> ACTION_DOWN
                MsgType.TOUCH_ACTION_UP -> ACTION_UP
                MsgType.TOUCH_ACTION_MOVE -> ACTION_MOVE
                MsgType.TOUCH_SINGLE_CLICK, MsgType.TOUCH_DOUBLE_CLICK, MsgType.TOUCH_LONG_PRESS -> ACTION_CANCEL_OR_CLICK
                MsgType.TOUCH_ACTION_POINTER_DOWN -> ACTION_POINTER_DOWN or (1 shl 8)
                MsgType.TOUCH_ACTION_POINTER_UP -> ACTION_POINTER_UP
                MsgType.TOUCH_ACTION_OTHERPOINTER_UP -> ACTION_POINTER_UP or (1 shl 8)
                else -> return null
            }
            return TouchEvent(
                action, PbReader.int(f, 1) ?: -1, PbReader.int(f, 2) ?: -1,
                PbReader.int(f, 3) ?: 0, PbReader.int(f, 4) ?: 0, gesture = true,
            )
        }
    }
}

/**
 * Hard key codes of TOUCH_CAR_HARD_KEY_CODE (`CarlifeCarHardKeyCode.keycode`, Baidu `CommonParams.KEYCODE_*`).
 * Head units handle volume themselves. Observed: VW CNS2 Delphi sends 0 while a seek key is held, and head units
 * send [MEDIA_STOP] on their own when they switch to their phone screen.
 */
object HardKey {
    const val HOME = 0x01
    const val PHONE_CALL = 0x02
    const val PHONE_END = 0x03
    const val PHONE_END_MUTE = 0x04
    const val HFP = 0x05
    const val SELECTOR_NEXT = 0x06
    const val SELECTOR_PREVIOUS = 0x07
    const val SETTING = 0x08
    const val MEDIA = 0x09
    const val RADIO = 0x0A
    const val NAVI = 0x0B
    const val SRC = 0x0C
    const val MODE = 0x0D
    const val BACK = 0x0E
    const val SEEK_SUB = 0x0F
    const val SEEK_ADD = 0x10
    const val VOLUME_SUB = 0x11
    const val VOLUME_ADD = 0x12
    const val MUTE = 0x13
    const val OK = 0x14
    const val MOVE_LEFT = 0x15
    const val MOVE_RIGHT = 0x16
    const val MOVE_UP = 0x17
    const val MOVE_DOWN = 0x18
    const val MOVE_UP_LEFT = 0x19
    const val MOVE_UP_RIGHT = 0x1A
    const val MOVE_DOWN_LEFT = 0x1B
    const val MOVE_DOWN_RIGHT = 0x1C
    const val TEL = 0x1D
    const val MAIN = 0x1E
    const val MEDIA_START = 0x1F
    const val MEDIA_STOP = 0x20
    const val VR_START = 0x21
    const val VR_STOP = 0x22
    const val NUMBER_0 = 0x23
    const val NUMBER_9 = 0x2C
    const val STAR = 0x2D
    const val POUND = 0x2E
    const val DEL = 0x2F
    const val CLEAR = 0x30
    const val ADD = 0x31

    /**
     * A suggested Android `KeyEvent` code for the key, or null when Android has no sensible equivalent (volume,
     * HOME and source keys are best left to the head unit). Rotary selectors are not keys: see [rotaryDelta].
     */
    fun toAndroidKeyCode(code: Int): Int? = when (code) {
        SEEK_ADD -> 87            // KEYCODE_MEDIA_NEXT
        SEEK_SUB -> 88            // KEYCODE_MEDIA_PREVIOUS
        MEDIA_START -> 126        // KEYCODE_MEDIA_PLAY
        MEDIA_STOP -> 127         // KEYCODE_MEDIA_PAUSE
        PHONE_CALL -> 5           // KEYCODE_CALL
        PHONE_END -> 6            // KEYCODE_ENDCALL
        BACK -> 4                 // KEYCODE_BACK
        OK -> 23                  // KEYCODE_DPAD_CENTER
        MOVE_LEFT -> 21           // KEYCODE_DPAD_LEFT
        MOVE_RIGHT -> 22          // KEYCODE_DPAD_RIGHT
        MOVE_UP -> 19             // KEYCODE_DPAD_UP
        MOVE_DOWN -> 20           // KEYCODE_DPAD_DOWN
        VR_START -> 84            // KEYCODE_SEARCH (voice assistant)
        MAIN -> 3                 // KEYCODE_HOME
        MEDIA -> 209              // KEYCODE_MUSIC
        in NUMBER_0..NUMBER_9 -> 7 + (code - NUMBER_0) // KEYCODE_0..KEYCODE_9
        STAR -> 17                // KEYCODE_STAR
        POUND -> 18               // KEYCODE_POUND
        DEL -> 67                 // KEYCODE_DEL
        else -> null
    }

    /** +1 / -1 for the rotary selector keys, null otherwise. */
    fun rotaryDelta(code: Int): Int? = when (code) {
        SELECTOR_NEXT -> 1
        SELECTOR_PREVIOUS -> -1
        else -> null
    }

    /** keycode of a TOUCH_CAR_HARD_KEY_CODE body. */
    fun parse(body: ByteArray): Int? = PbReader.parse(body)?.let { PbReader.int(it, 1) }
}
