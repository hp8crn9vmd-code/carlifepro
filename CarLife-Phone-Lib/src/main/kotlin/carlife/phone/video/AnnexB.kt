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

    /** Start code positions: (start of the code, code length 3 or 4). */
    private fun startCodes(d: ByteArray): List<IntArray> {
        val res = ArrayList<IntArray>()
        var i = 0
        while (i + 2 < d.size) {
            if (d[i].toInt() == 0 && d[i + 1].toInt() == 0) {
                if (d[i + 2].toInt() == 1) {
                    val s = if (i > 0 && d[i - 1].toInt() == 0 && (res.isEmpty() || res.last()[0] + res.last()[1] <= i - 1)) i - 1 else i
                    res.add(intArrayOf(s, i + 3 - s))
                    i += 3
                    continue
                }
            }
            i++
        }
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
        for (s in startCodes(d)) {
            val p = s[0] + s[1]
            if (p < d.size) res.add(d[p].toInt() and 0x1F)
        }
        return res
    }

    fun startsWithSps(d: ByteArray): Boolean = nalTypes(d).firstOrNull() == NAL_SPS

    fun isKeyFrame(d: ByteArray): Boolean = NAL_IDR in nalTypes(d)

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
        for (s in startCodes(d)) {
            val p = s[0] + s[1]
            if (p + 3 >= d.size || (d[p].toInt() and 0x1F) != NAL_SPS) continue
            val profile = d[p + 1].toInt() and 0xFF
            val level = d[p + 3].toInt() and 0xFF
            if (level <= 41) continue
            val cons = if (profile == 66) (d[p + 2].toInt() or 0x80).toByte() else d[p + 2]
            val lvl = levelFor(w, h).toByte()
            if (cons == d[p + 2] && lvl == d[p + 3]) continue
            if (out === d) out = d.copyOf()
            out[p + 2] = cons
            out[p + 3] = lvl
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
        for (s in startCodes(d)) {
            val p = s[0] + s[1]
            if (p + 3 >= d.size || (d[p].toInt() and 0x1F) != NAL_SPS) continue
            return "profile_idc=${d[p + 1].toInt() and 0xFF} constraints=0x%02X level_idc=${d[p + 3].toInt() and 0xFF}"
                .format(d[p + 2].toInt() and 0xFF)
        }
        return null
    }
}
