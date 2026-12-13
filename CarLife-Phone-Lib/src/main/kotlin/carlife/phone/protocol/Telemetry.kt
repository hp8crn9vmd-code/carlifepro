/*
 * Field layouts and validation adapted from FT (Copyright 2026 OneAboveAll1964, https://github.com/OneAboveAll1964),
 * revision 9a01b9e, licensed under the Apache License, Version 2.0. See NOTICE and licenses/FT-LICENSE.txt.
 */
package carlife.phone.protocol

/**
 * Vehicle data that the head unit streams on the CMD channel: GPS (CAR_GPS), speed (CAR_VELOCITY) and gear
 * (HU_GEAR_INFO). Layouts follow Baidu's `CarlifeCarGpsProto`, `CarlifeCarSpeedProto` and `CarlifeGearInfo`.
 *
 * Coordinates stay raw int32 values: their scale and datum are OEM-specific and cannot be inferred from the protobuf
 * descriptor alone. A car position is personal data: do not log it.
 */
object Telemetry {
    /** One validated `CarlifeCarGpsProto` sample. */
    data class Gps(
        val rawLatitude: Int,
        val rawLongitude: Int,
        val speedRaw: Long?,
        val headingRaw: Long?,
        val satellitesUsed: Int?,
        val satellitesVisible: Int?,
        val deviceTimestampRaw: Long?,
    )

    /** Gear codes of `CarlifeGearInfo.gear`. Kia sends 0 when the ignition is switched off; it is ignored. */
    enum class Gear(val code: Int, val label: String) {
        NEUTRAL(1, "N"), PARK(2, "P"), DRIVE(3, "D"), LOW(4, "L"), REVERSE(5, "R");

        companion object {
            fun of(code: Int): Gear? = entries.firstOrNull { it.code == code }
        }
    }

    const val MAX_GPS_BYTES = 512
    const val MAX_SPEED_BYTES = 64
    private const val MAX_SPEED = 100_000L
    private const val MAX_HEADING = 360_000L

    /** `CarlifeCarGpsProto`. Required: latitude (3), longitude (4), speed (6), heading (7). */
    fun parseGps(payload: ByteArray): Gps? {
        if (payload.isEmpty() || payload.size > MAX_GPS_BYTES) return null
        val f = PbReader.parse(payload) ?: return null
        val lat = PbReader.long(f, 3) ?: return null
        val lon = PbReader.long(f, 4) ?: return null
        val speed = PbReader.long(f, 6) ?: return null
        val heading = PbReader.long(f, 7) ?: return null
        return Gps(
            rawLatitude = lat.toInt(),
            rawLongitude = lon.toInt(),
            speedRaw = speed.takeIf { it in 0..MAX_SPEED },
            headingRaw = heading.takeIf { it in 0..MAX_HEADING },
            satellitesUsed = PbReader.long(f, 18)?.takeIf { it in 0..255L }?.toInt(),
            satellitesVisible = PbReader.long(f, 19)?.takeIf { it in 0..255L }?.toInt(),
            deviceTimestampRaw = PbReader.long(f, 25)?.takeIf { it > 0L },
        )
    }

    /** `CarlifeCarSpeedProto`: field 1 speed, field 2 timestamp; anything else is rejected. */
    fun parseSpeed(payload: ByteArray): Long? {
        if (payload.isEmpty() || payload.size > MAX_SPEED_BYTES) return null
        val f = PbReader.parse(payload) ?: return null
        if (f.any { (it.number != 1 && it.number != 2) || it.wire != 0 }) return null
        if (f.count { it.number == 1 } != 1 || f.count { it.number == 2 } > 1) return null
        return PbReader.long(f, 1)?.takeIf { it in 0..MAX_SPEED }
    }

    /** `CarlifeGearInfo`. */
    fun parseGear(payload: ByteArray): Gear? {
        if (payload.isEmpty() || payload.size > MAX_SPEED_BYTES) return null
        val f = PbReader.parse(payload) ?: return null
        val code = PbReader.long(f, 1) ?: return null
        return Gear.of(code.toInt())
    }
}
