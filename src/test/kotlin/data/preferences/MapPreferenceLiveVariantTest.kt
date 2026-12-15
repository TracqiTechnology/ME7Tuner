package data.preferences

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.MapAssignment
import domain.math.map.Map3d
import domain.model.calibration.MapSlotResolver
import domain.port.CalibrationMapSlot
import replay.ReplayFixtures
import support.TestCarFixture
import java.io.FileInputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame

/**
 * Review finding profile-before-bin: a selection that names one of the 2019 551M XDF's
 * two same-titled KFZW tables must show the one whose load axis is real in the parsed
 * BIN, and must not move anywhere else.
 *
 * Axis facts come from the BIN bytes: @0x100FF (8-bit KFZW) holds 0D..FF in both BINs;
 * @0x10032 (16-bit KFZW) holds 12 x 0xFFFF in the stock BIN and u16 LE 0x01A0..0x1FDF in
 * the (16Bit KFZW) BIN.
 *
 * Since #132 (InlineLayout, AXIS_FROM_ALTERNATE) the parse itself gives the 16-bit entry
 * the 8-bit load axis on a BIN without the 16-bit patch (the count byte 0x0C at 0x100FE
 * matches; 0x10032 has no count word). On the stock BIN the slot then reads the 8-bit
 * KFZW's storage whichever same-titled entry carries it. The [MapSlotResolver.liveVariant]
 * fallback itself is exercised with the 16-bit entry as the XDF defines it ([unpatched16Bit]).
 */
class MapPreferenceLiveVariantTest {

    private val xdf2019 = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf")
    private val binStock = ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin")
    private val bin16 = ReplayFixtures.file("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
    private val fixtures = mutableListOf<TestCarFixture>()

    private fun newFixture(): TestCarFixture = TestCarFixture.unconfined().also { fixtures += it }

    @AfterTest
    fun tearDown() {
        fixtures.forEach { it.close() }
        fixtures.clear()
    }

    private fun parse(bin: java.io.File, extra: List<TableDefinition> = emptyList()): List<Pair<TableDefinition, Map3d>> {
        ReplayFixtures.require(xdf2019)
        ReplayFixtures.require(bin)
        val merged = BinParser.mergeDefinitions(XdfParser.parseToList(FileInputStream(xdf2019)).second, emptyList()) + extra
        return BinParser.parseToList(FileInputStream(bin), merged)
    }

    private fun List<Pair<TableDefinition, Map3d>>.kfzw(description: String) =
        first { it.first.tableName == "KFZW" && it.first.tableDescription == description }

    private fun TableDefinition.asAssignment(): MapAssignment =
        MapAssignment(title = tableName, description = tableDescription, unit = zAxis.unit)

    /**
     * The 2019 XDF's 16-bit KFZW as the XDF defines it (load axis @0x10032), read from
     * the stock BIN without #132's axis substitution: 12 x 0xFFFF x 0.023438.
     */
    private fun List<Pair<TableDefinition, Map3d>>.unpatched16Bit(): Pair<TableDefinition, Map3d> {
        val xdfDef = XdfParser.parseToList(FileInputStream(xdf2019)).second
            .first { it.tableName == "KFZW" && it.tableDescription == "Ignition angle map, 16 bit load" }
        assertEquals(0x10032, xdfDef.xAxis?.address)
        val parsed = kfzw("Ignition angle map, 16 bit load").second
        return xdfDef to Map3d(Array(12) { 65535 * 0.023438 }, parsed.yAxis, parsed.zAxis)
    }

    /** 8-bit KFZW load axis @0x100FF, hand-decoded: 0D 18 24 34 43 53 63 82 A1 C1 E0 FF x 0.75. */
    private val axis8Bit = listOf(9.75, 18.0, 27.0, 39.0, 50.25, 62.25, 74.25, 97.5, 120.75, 144.75, 168.0, 191.25)

    @Test
    fun `16-bit KFZW named on the stock BIN shows the 8-bit KFZW`() {
        ReplayFixtures.require(xdf2019)
        ReplayFixtures.require(binStock)
        val fixture = newFixture()
        fixture.openCar(family = EcuPlatform.ME7, bin = binStock, xdf = xdf2019, awaitParse = false)
        val maps = fixture.awaitTables()
        val sixteenDef = maps.kfzw("Ignition angle map, 16 bit load").first
        val eightBit = maps.kfzw("Ignition angle map").first

        // Direct pure MapSlotResolver check
        val resolved = assertNotNull(MapSlotResolver.resolve(sixteenDef.asAssignment(), maps))
        assertEquals("KFZW", resolved.first.tableName)
        assertEquals(eightBit.zAxis.address, resolved.first.zAxis.address)
        assertEquals(0x100FF, resolved.first.xAxis?.address)
        assertEquals(axis8Bit, resolved.second.xAxis.toList())

        // StoreCalibrationRepository.findMap end-to-end check
        fixture.selectMap(CalibrationMapSlot.KFZW, sixteenDef)
        val shown = assertNotNull(fixture.storeCalibration.findMap(CalibrationMapSlot.KFZW))
        // Changed for #132: the slot must read the 8-bit KFZW's storage (z and the load
        // axis @0x100FF), not which same-titled entry carries it.
        assertEquals("KFZW", shown.first.tableName)
        assertEquals(eightBit.zAxis.address, shown.first.zAxis.address)
        assertEquals(0x100FF, shown.first.xAxis?.address)
        assertEquals(axis8Bit, shown.second.xAxis.toList())
    }

    @Test
    fun `16-bit KFZW as the XDF defines it is replaced by the live 8-bit KFZW`() {
        val parsed = parse(binStock)
        val sixteen = parsed.unpatched16Bit()
        val maps = parsed.map {
            if (it.first.tableName == "KFZW" && it.first.tableDescription == "Ignition angle map, 16 bit load") sixteen else it
        }

        val live = MapSlotResolver.liveVariant(sixteen, maps)
        assertEquals("Ignition angle map", live.first.tableDescription)
        assertEquals(0x100FF, live.first.xAxis?.address)

        val resolved = assertNotNull(MapSlotResolver.resolve(sixteen.first.asAssignment(), maps))
        assertEquals("Ignition angle map", resolved.first.tableDescription)
        assertEquals(0x100FF, resolved.first.xAxis?.address)

        val fixture = newFixture()
        fixture.openCar(family = EcuPlatform.ME7)
        fixture.selectMap(CalibrationMapSlot.KFZW, sixteen.first)
        val shown = assertNotNull(
            fixture.storeCalibration.findMapByStorageKey(CalibrationMapSlot.KFZW.storageKey, maps)
        )
        assertEquals("Ignition angle map", shown.first.tableDescription)
        assertEquals(0x100FF, shown.first.xAxis?.address)
    }

    @Test
    fun `8-bit KFZW named on the 16Bit BIN stays the 8-bit KFZW (its axis is real there too)`() {
        ReplayFixtures.require(xdf2019)
        ReplayFixtures.require(bin16)
        val fixture = newFixture()
        fixture.openCar(family = EcuPlatform.ME7, bin = bin16, xdf = xdf2019, awaitParse = false)
        val maps = fixture.awaitTables()
        val eightBit = maps.kfzw("Ignition angle map").first
        fixture.selectMap(CalibrationMapSlot.KFZW, eightBit)

        assertEquals(0x100FF, MapSlotResolver.resolve(eightBit.asAssignment(), maps)?.first?.xAxis?.address)
        assertEquals(0x100FF, fixture.storeCalibration.findMap(CalibrationMapSlot.KFZW)?.first?.xAxis?.address)
    }

    @Test
    fun `a same-titled table with another unit is never shown instead`() {
        // A hypothetical third "KFZW" in ms over the 8-bit KFZW's storage: usable axes,
        // but another quantity — the slot keeps the table it names.
        val base = parse(binStock)
        val eightBit = base.kfzw("Ignition angle map").first
        val otherUnit = eightBit.copy(
            tableDescription = "Ignition angle map (ms)",
            zAxis = eightBit.zAxis.copy(unit = "ms")
        )
        val parsed = parse(binStock, extra = listOf(otherUnit))
        val sixteen = parsed.unpatched16Bit()
        val maps = parsed
            .filterNot { it.first.tableName == "KFZW" && it.first.tableDescription == "Ignition angle map" }
            .map { if (it.first.tableName == "KFZW" && it.first.tableDescription == "Ignition angle map, 16 bit load") sixteen else it }

        assertSame(sixteen.first, MapSlotResolver.liveVariant(sixteen, maps).first)
        assertSame(sixteen.first, MapSlotResolver.resolve(sixteen.first.asAssignment(), maps)?.first)

        val fixture = newFixture()
        fixture.openCar(family = EcuPlatform.ME7)
        fixture.selectMap(CalibrationMapSlot.KFZW, sixteen.first)
        val shown = fixture.storeCalibration.findMapByStorageKey(CalibrationMapSlot.KFZW.storageKey, maps)
        assertSame(sixteen.first, shown?.first)
    }

    @Test
    fun `a named table with no live same-titled variant is shown as named`() {
        // 2019 XDF + stock BIN without the 8-bit KFZW: nothing to move to.
        val parsed = parse(binStock)
        val sixteen = parsed.unpatched16Bit()
        val maps = parsed
            .filterNot { it.first.tableName == "KFZW" && it.first.tableDescription == "Ignition angle map" }
            .map { if (it.first.tableName == "KFZW" && it.first.tableDescription == "Ignition angle map, 16 bit load") sixteen else it }

        assertSame(sixteen.first, MapSlotResolver.liveVariant(sixteen, maps).first)
        assertSame(sixteen.first, MapSlotResolver.resolve(sixteen.first.asAssignment(), maps)?.first)

        val fixture = newFixture()
        fixture.openCar(family = EcuPlatform.ME7)
        fixture.selectMap(CalibrationMapSlot.KFZW, sixteen.first)
        val shown = fixture.storeCalibration.findMapByStorageKey(CalibrationMapSlot.KFZW.storageKey, maps)
        assertSame(sixteen.first, shown?.first)
    }
}
