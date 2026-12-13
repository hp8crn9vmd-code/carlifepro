package carlife.phone.protocol

/**
 * Road names for NAVI_NEXT_TURN_INFO. Head units copy the string into fixed native buffers, some with `strlen`, so
 * control characters (NUL included) are removed, whitespace is collapsed and the length is bounded.
 */
object RoadName {
    /** Upper bound for head units without a known limit. */
    const val MAX_CODE_POINTS = 256

    /**
     * Honda instrument cluster: at most 31 UTF-8 bytes, 14 code points and 24 display cells (ASCII = 1 cell, anything
     * else = 2). These are the limits of the cluster, not of the protocol (the head unit buffer holds 36 bytes); longer
     * names are cut, not padded.
     */
    const val HONDA_MAX_BYTES = 31
    const val HONDA_MAX_CHARS = 14
    const val HONDA_MAX_CELLS = 24

    fun clean(value: String, honda: Boolean = false): String {
        val cleaned = StringBuilder()
        var offset = 0
        while (offset < value.length) {
            val cp = value.codePointAt(offset)
            offset += Character.charCount(cp)
            when {
                cp in 0xD800..0xDFFF -> Unit // An unpaired UTF-16 surrogate is not a character.
                Character.isWhitespace(cp) || Character.isSpaceChar(cp) ->
                    if (cleaned.isNotEmpty() && cleaned.last() != ' ') cleaned.append(' ')
                Character.isISOControl(cp) -> Unit
                // Invisible formatting must not use up the cluster's small budget.
                honda && Character.getType(cp) == Character.FORMAT.toInt() -> Unit
                else -> cleaned.appendCodePoint(cp)
            }
        }
        val source = cleaned.toString().trim()
        return if (honda) fitHonda(source) else limit(source, MAX_CODE_POINTS)
    }

    private fun limit(s: String, maxPoints: Int): String {
        val out = StringBuilder()
        var points = 0
        var offset = 0
        while (offset < s.length && points < maxPoints) {
            val cp = s.codePointAt(offset)
            out.appendCodePoint(cp)
            points++
            offset += Character.charCount(cp)
        }
        return out.toString().trimEnd()
    }

    private fun fitHonda(s: String): String {
        var end = 0
        var cells = 0
        var points = 0
        var bytes = 0
        while (end < s.length) {
            val cp = s.codePointAt(end)
            val nextCells = cells + if (cp < 0x80) 1 else 2
            val nextBytes = bytes + when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            if (nextCells > HONDA_MAX_CELLS || points + 1 > HONDA_MAX_CHARS || nextBytes > HONDA_MAX_BYTES) break
            end += Character.charCount(cp)
            cells = nextCells
            points++
            bytes = nextBytes
        }
        return s.substring(0, end).trimEnd(' ')
    }
}
