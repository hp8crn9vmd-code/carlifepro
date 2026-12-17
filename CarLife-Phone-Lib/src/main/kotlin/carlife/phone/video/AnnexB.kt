package carlife.phone.video

import java.io.ByteArrayOutputStream

/**
 * H.264 Annex-B helpers. Head units decode VIDEO_DATA as Annex-B with 4-byte start codes; Baidu's head unit requires
 * the first frame to start with SPS + PPS and keeps that prefix for later decoder resets.
 */
object AnnexB {
    private val SC4 = byteArrayOf(0, 0, 0, 1)

    /** NAL unit types. */
    const val NAL_SLICE = 1
    const val NAL_IDR = 5
    const val NAL_SEI = 6
    const val NAL_SPS = 7
    const val NAL_PPS = 8

    /**
     * Calls [f] with (start of the code, code length 3 or 4) for every start code, in order, until [f] returns false.
     * Allocation free; skips three bytes at a time where no start code can begin (hot path: every video frame).
     */
    private inline fun scan(d: ByteArray, f: (start: Int, len: Int) -> Boolean) {
        var prevEnd = Int.MIN_VALUE
        var i = 0
        val last = d.size - 2
        while (i < last) {
            val c = d[i + 2].toInt()
            if (c != 0 && c != 1) {
                i += 3
                continue
            }
            if (c == 1 && d[i].toInt() == 0 && d[i + 1].toInt() == 0) {
                val s = if (i > 0 && d[i - 1].toInt() == 0 && prevEnd <= i - 1) i - 1 else i
                prevEnd = i + 3
                if (!f(s, i + 3 - s)) return
                i += 3
                continue
            }
            i++
        }
    }

    /** Start code positions: (start of the code, code length 3 or 4). */
    private fun startCodes(d: ByteArray): List<IntArray> {
        val res = ArrayList<IntArray>()
        scan(d) { s, len -> res.add(intArrayOf(s, len)); true }
        return res
    }

    /** Converts every start code to the 4-byte form 00 00 00 01. Data without start codes is returned unchanged. */
    fun normalize(d: ByteArray): ByteArray {
        val sc = startCodes(d)
        if (sc.isEmpty() || sc.all { it[1] == 4 }) return d
        val out = ByteArrayOutputStream(d.size + sc.size)
        if (sc[0][0] > 0) out.write(d, 0, sc[0][0])
        for ((idx, s) in sc.withIndex()) {
            out.write(SC4, 0, 4)
            val from = s[0] + s[1]
            val to = if (idx + 1 < sc.size) sc[idx + 1][0] else d.size
            out.write(d, from, to - from)
        }
        return out.toByteArray()
    }

    /** nal_unit_type of every NAL unit, in order. */
    fun nalTypes(d: ByteArray): List<Int> {
        val res = ArrayList<Int>()
        scan(d) { s, len ->
            val p = s + len
            if (p < d.size) res.add(d[p].toInt() and 0x1F)
            true
        }
        return res
    }

    /** nal_unit_type of the first NAL unit, or -1. */
    private fun firstType(d: ByteArray): Int {
        var t = -1
        scan(d) { s, len ->
            val p = s + len
            if (p < d.size) {
                t = d[p].toInt() and 0x1F
                false
            } else true
        }
        return t
    }

    fun startsWithSps(d: ByteArray): Boolean = firstType(d) == NAL_SPS

    /**
     * True when the access unit holds an IDR slice. All slices of one picture share the NAL type, so the scan stops
     * at the first slice instead of walking the whole frame.
     */
    fun isKeyFrame(d: ByteArray): Boolean {
        var key = false
        scan(d) { s, len ->
            val p = s + len
            if (p >= d.size) return@scan true
            val t = d[p].toInt() and 0x1F
            if (t == NAL_IDR) key = true
            !key && t !in NAL_SLICE..NAL_IDR
        }
        return key
    }

    /** True when [d] holds only SPS/PPS NAL units (a codec configuration buffer). Stops at the first other unit. */
    fun isConfigOnly(d: ByteArray): Boolean {
        var any = false
        var only = true
        scan(d) { s, len ->
            val p = s + len
            if (p >= d.size) return@scan true
            val t = d[p].toInt() and 0x1F
            any = true
            only = t == NAL_SPS || t == NAL_PPS
            only
        }
        return any && only
    }

    /**
     * Minimal H.264 level_idc for a w x h frame at 30 fps by MaxFS: 31 up to 720p (3600 MBs), 40 up to 8192 MBs
     * (1080p), 42 up to 8704 MBs, 50 up to 22080 MBs (1440p), 51 above.
     */
    fun levelFor(w: Int, h: Int): Int {
        val mb = ((w + 15) / 16) * ((h + 15) / 16)
        return when {
            mb <= 3600 -> 31
            mb <= 8192 -> 40
            mb <= 8704 -> 42
            mb <= 22080 -> 50
            else -> 51
        }
    }

    /**
     * Older CarLife head units cannot decode the SPS signature of Exynos encoders (Baseline, constraint flags 0x00,
     * level_idc 52): the screen stays black (Desay G6S and others). The SPS is rewritten to the Qualcomm signature:
     * constraint_set0 = 1 and the level by frame size. Only SPS with level_idc > 41 are touched (for CarLife sizes
     * that level is wrong anyway). The profile/constraints/level bytes follow the NAL header directly, no emulation
     * prevention bytes precede them, and the new values (constraints 0x80, level >= 31) cannot form 00 00.
     * Returns the same array when nothing changes.
     */
    fun fixSps(d: ByteArray, w: Int, h: Int): ByteArray {
        var out = d
        scan(d) { s, len ->
            val p = s + len
            if (p + 3 >= d.size || (d[p].toInt() and 0x1F) != NAL_SPS) return@scan true
            val profile = d[p + 1].toInt() and 0xFF
            val level = d[p + 3].toInt() and 0xFF
            if (level <= 41) return@scan true
            val cons = if (profile == 66) (d[p + 2].toInt() or 0x80).toByte() else d[p + 2]
            val lvl = levelFor(w, h).toByte()
            if (cons == d[p + 2] && lvl == d[p + 3]) return@scan true
            if (out === d) out = d.copyOf()
            out[p + 2] = cons
            out[p + 3] = lvl
            true
        }
        return out
    }

    fun glue(a: ByteArray, b: ByteArray): ByteArray {
        val r = ByteArray(a.size + b.size)
        System.arraycopy(a, 0, r, 0, a.size)
        System.arraycopy(b, 0, r, a.size, b.size)
        return r
    }

    /** "profile_idc=66 constraints=0x80 level_idc=31" of the first SPS, or null. */
    fun describeSps(d: ByteArray): String? {
        var r: String? = null
        scan(d) { s, len ->
            val p = s + len
            if (p + 3 >= d.size || (d[p].toInt() and 0x1F) != NAL_SPS) return@scan true
            r = "profile_idc=${d[p + 1].toInt() and 0xFF} constraints=0x%02X level_idc=${d[p + 3].toInt() and 0xFF}"
                .format(d[p + 2].toInt() and 0xFF)
            false
        }
        return r
    }
}
