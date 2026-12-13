package carlife.phone.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetryAndRoadTest {

    // ---------------- vehicle data ----------------

    private fun gps(
        lat: Int = 39_906_000, lon: Int = 116_397_000, speed: Int = 42, heading: Int = 90_000,
        used: Int? = 9, visible: Int? = 14,
    ) = PbWriter().int32(1, 1).int32(2, 30).int32(3, lat).int32(4, lon).int32(5, 50)
        .int32(6, speed).int32(7, heading)
        .apply { used?.let { int32(18, it) }; visible?.let { int32(19, it) } }
        .int32(25, 1_700_000_000)
        .toByteArray()

    @Test
    fun parsesBaiduGps() {
        val g = Telemetry.parseGps(gps())!!
        assertEquals(39_906_000, g.rawLatitude)
        assertEquals(116_397_000, g.rawLongitude)
        assertEquals(42L, g.speedRaw)
        assertEquals(90_000L, g.headingRaw)
        assertEquals(9, g.satellitesUsed)
        assertEquals(14, g.satellitesVisible)
        assertEquals(1_700_000_000L, g.deviceTimestampRaw)
    }

    @Test
    fun keepsNegativeCoordinates() {
        val g = Telemetry.parseGps(gps(lat = -33_868_000, lon = -151_209_000))!!
        assertEquals(-33_868_000, g.rawLatitude)
        assertEquals(-151_209_000, g.rawLongitude)
    }

    @Test
    fun rejectsGpsWithoutRequiredFields() {
        assertNull(Telemetry.parseGps(PbWriter().int32(3, 1).int32(4, 2).int32(6, 3).toByteArray()))
        assertNull(Telemetry.parseGps(ByteArray(0)))
        assertNull(Telemetry.parseGps(ByteArray(Telemetry.MAX_GPS_BYTES + 1) { 8 }))
        assertNull(Telemetry.parseGps(byteArrayOf(0x1F, 0x00)))
    }

    @Test
    fun outOfRangeOptionalValuesAreDropped() {
        val g = Telemetry.parseGps(gps(speed = 200_000, heading = 400_000, used = 300, visible = null))!!
        assertNull(g.speedRaw)
        assertNull(g.headingRaw)
        assertNull(g.satellitesUsed)
        assertNull(g.satellitesVisible)
    }

    @Test
    fun parsesSpeed() {
        assertEquals(87L, Telemetry.parseSpeed(PbWriter().int32(1, 87).int32(2, 123).toByteArray()))
        assertEquals(0L, Telemetry.parseSpeed(PbWriter().int32(1, 0).toByteArray()))
        assertNull(Telemetry.parseSpeed(PbWriter().int32(2, 5).toByteArray()))
        assertNull(Telemetry.parseSpeed(PbWriter().int32(1, 5).int32(1, 6).toByteArray()))
        assertNull(Telemetry.parseSpeed(PbWriter().int32(1, 5).int32(3, 1).toByteArray()))
        assertNull(Telemetry.parseSpeed(PbWriter().string(1, "5").toByteArray()))
        assertNull(Telemetry.parseSpeed(PbWriter().int32(1, -1).toByteArray()))
    }

    @Test
    fun parsesGear() {
        assertEquals(Telemetry.Gear.REVERSE, Telemetry.parseGear(Msgs.gearInfo(5)))
        assertEquals(Telemetry.Gear.PARK, Telemetry.parseGear(Msgs.gearInfo(2)))
        assertEquals("D", Telemetry.parseGear(Msgs.gearInfo(3))!!.label)
        assertNull(Telemetry.parseGear(Msgs.gearInfo(0))) // ignition off on Kia
        assertNull(Telemetry.parseGear(Msgs.gearInfo(9)))
        assertNull(Telemetry.parseGear(ByteArray(0)))
    }

    // ---------------- road names ----------------

    private fun honda(value: String) = RoadName.clean(value, honda = true)

    @Test
    fun controlCharactersAndWhitespaceAreCleaned() {
        assertEquals("ул. Ленина", RoadName.clean("  ул.\n Ленина\u0000\u0007 "))
        assertEquals("AB", RoadName.clean("A\uD800B"))
        assertEquals("Main St", RoadName.clean("Main\t\tSt"))
        assertEquals("", RoadName.clean("\u0000\u0001"))
        val long = RoadName.clean("Long Road " + "A".repeat(400))
        assertEquals(RoadName.MAX_CODE_POINTS, long.codePointCount(0, long.length))
        assertEquals("Long Road " + "A".repeat(60), RoadName.clean("Long Road " + "A".repeat(60)))
    }

    @Test
    fun longNamesKeepARecognizablePrefixWithinTheHondaClusterWidth() {
        assertEquals("Минская", honda("Минская"))
        assertEquals("Нахимовский", honda("Нахимовский проспект"))
        assertEquals("ул. Октябрьск", honda("ул. Октябрьская"))
        assertEquals("Спасо-Тушинс", honda("Спасо-Тушинский бул."))
        assertEquals("abcdefghijklm", honda("abcdefghijklm nop"))
        assertEquals("A".repeat(14), honda("A".repeat(40)))
        assertEquals("Я".repeat(12), honda("Я".repeat(25)))
    }

    @Test
    fun hondaByteLimitNeverSplitsACodePoint() {
        assertEquals("🚙".repeat(7), honda("🚙".repeat(10)))
        assertEquals("A".repeat(14), honda("A".repeat(35) + "🚙"))
        assertEquals("中".repeat(10), honda("中".repeat(13)))
    }

    @Test
    fun invisibleCharactersCannotUseUpTheHondaBudget() {
        assertEquals(honda("Нахимовский"), honda("‎Нахи­мовский‏"))
        assertEquals(honda("ул. Ленина"), honda("ул. Ленина"))
        assertEquals("", honda("‏\u0000\uD800"))
    }

    @Test
    fun hondaTextMeetsEveryLimitAcrossUnicode() {
        val samples = buildList {
            addAll(listOf("Мира", "Нахимовский проспект", "ул. Октябрьская", "人民路", "Ленина 🚙 улица"))
            for (count in 0..80) for (unit in listOf("A", "Я", "中", "🚙", "Я🚙Main路 ")) add(unit.repeat(count))
        }
        for (source in samples) {
            val wire = honda(source)
            val bytes = wire.toByteArray(Charsets.UTF_8)
            assertTrue(source, bytes.size <= RoadName.HONDA_MAX_BYTES)
            assertEquals(source, wire, bytes.toString(Charsets.UTF_8))
            assertEquals(source, wire, honda(wire))
            assertFalse(source, wire.contains('\u0000'))
            if (wire.isEmpty()) continue
            assertTrue(source, wire.codePointCount(0, wire.length) <= RoadName.HONDA_MAX_CHARS)
            assertTrue(source, wire.codePoints().map { if (it < 0x80) 1 else 2 }.sum() <= RoadName.HONDA_MAX_CELLS)
            assertEquals(source, wire.trimEnd(' '), wire)
        }
    }
}
