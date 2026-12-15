package data.profile

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import domain.port.CalibrationMapSlot
import replay.ReplayFixtures
import support.TestCarFixture
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Bug: the MBox profile's KFZW reference named a table ("KFZW (16-bit load)") that
 * exists only in the 2017 XDF; against the 2019 XDF the loose prefix fallback always
 * picked the 8-bit KFZW, even on a BIN whose 16-bit axis (0x10032) is populated.
 *
 * The resolver must pick the variant whose breakpoint axes actually parse as usable
 * from the loaded BIN, and never fall through to a different map name.
 *
 * Changed for #132 (InlineLayout, AXIS_FROM_ALTERNATE): on the stock BIN the parse gives
 * the 16-bit entry the 8-bit load axis @0x100FF, so the stock-BIN cases assert the
 * storage the KFZW slot reads (the 8-bit KFZW's z storage and load axis), not which of
 * the two same-titled entries carries it.
 */
class ProfileResolverMatrixTest {

    private val xdf2019 = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf")
    private val xdf2017 = ReplayFixtures.file("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")
    private val binStock = ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin")
    private val bin16 = ReplayFixtures.file("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
    private val bin5120 = ReplayFixtures.file("example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin")

    // The MBox profile's KFZW reference (2019 XDF's real title + description).
    private val kfzwRef = MapDefinitionRef("KFZW", "Ignition angle map, 16 bit load", "grad KW")

    private val fixtures = mutableListOf<TestCarFixture>()

    private fun newFixture(): TestCarFixture = TestCarFixture.unconfined().also { fixtures += it }

    @AfterTest
    fun tearDown() {
        fixtures.forEach { it.close() }
        fixtures.clear()
    }

    /** The KFZW slot reads the 2019 XDF's 8-bit KFZW storage: its z and its load axis @0x100FF. */
    private fun assertReadsEightBitKfzw(def: TableDefinition, defs: List<TableDefinition>, what: String) {
        val eightBit = defs.first { it.tableName == "KFZW" && it.tableDescription == "Ignition angle map" }
        assertEquals("KFZW", def.tableName, what)
        assertEquals(eightBit.zAxis.address, def.zAxis.address, "$what: z storage")
        assertEquals(0x100FF, def.xAxis?.address, "$what: load axis")
    }

    private fun openAndApply(xdf: File, bin: File): Pair<TestCarFixture, TableDefinition?> {
        ReplayFixtures.require(xdf)
        ReplayFixtures.require(bin)
        val fixture = newFixture()
        fixture.openCar(family = EcuPlatform.ME7, bin = bin, xdf = xdf, awaitParse = false)
        fixture.awaitTables()
        val refusal = fixture.applyProfile(
            ConfigurationProfile(name = "resolver-matrix", mapDefinitions = mapOf("KFZW" to kfzwRef))
        )
        assertNull(refusal)
        return fixture to fixture.findMap(CalibrationMapSlot.KFZW)?.first
    }

    @Test
    fun `2019 XDF with stock BIN resolves the 8-bit KFZW`() {
        val (fixture, found) = openAndApply(xdf2019, binStock)
        val def = assertNotNull(found)
        assertReadsEightBitKfzw(def, fixture.defs, "KFZW selected for the stock BIN")
    }

    @Test
    fun `2019 XDF with 16Bit BIN resolves the 16-bit KFZW`() {
        val (_, found) = openAndApply(xdf2019, bin16)
        val def = assertNotNull(found)
        assertEquals("KFZW", def.tableName)
        assertEquals("Ignition angle map, 16 bit load", def.tableDescription)
        assertEquals(0x10032, def.xAxis?.address)
    }

    @Test
    fun `name-only KFZW reference resolves to the exactly-named KFZW, not the first prefix hit`() {
        // Intended difference (Admiral A5): a reference with only a table name — which
        // only user-made profiles have — must pick the table with exactly that name.
        // Master's loose bidirectional prefix took the first XDF table starting with
        // "KFZW" (KFZW2, the fnwue=1 map).
        ReplayFixtures.require(xdf2019)
        ReplayFixtures.require(binStock)
        val fixture = newFixture()
        fixture.openCar(family = EcuPlatform.ME7, bin = binStock, xdf = xdf2019, awaitParse = false)
        fixture.awaitTables()
        assertNull(
            fixture.applyProfile(
                ConfigurationProfile(name = "name-only", mapDefinitions = mapOf("KFZW" to MapDefinitionRef("KFZW", "", "")))
            )
        )
        val def = assertNotNull(fixture.findMap(CalibrationMapSlot.KFZW)?.first)
        assertEquals("KFZW", def.tableName)
    }

    /**
     * Review finding (profile-before-bin): the profile can be applied while the BIN's
     * parse is still running (Quick Setup is gated on a BIN file being selected, not
     * parsed; "Load Profile..." is not gated at all), or before the user switches BIN.
     * Whatever BIN is parsed afterwards decides which same-named KFZW variant the slot
     * shows: the 8-bit one on the stock BIN (its 16-bit axis @0x10032 is 12 x 0xFFFF),
     * the 16-bit one on the (16Bit KFZW) BIN.
     */
    private fun applyMBoxKfzwBeforeParse(xdf: File): TestCarFixture {
        ReplayFixtures.require(xdf)
        val fixture = newFixture()
        fixture.openCar(family = EcuPlatform.ME7, bin = null, xdf = xdf, awaitParse = false)
        fixture.awaitDefs()
        assertTrue(fixture.tables.isEmpty(), "BIN not loaded yet")
        assertNull(
            fixture.applyProfile(
                ConfigurationProfile(name = "before-parse", mapDefinitions = mapOf("KFZW" to kfzwRef))
            )
        )
        return fixture
    }

    private fun switchToBin(fixture: TestCarFixture, bin: File) {
        ReplayFixtures.require(bin)
        fixture.workspace.selectBinFile(bin)
        fixture.awaitCalibrationState { s ->
            s.tables.isNotEmpty() && TestCarFixture.sameFile(s.mapSource, bin)
        }
    }

    @Test
    fun `MBox applied before the stock BIN is parsed - KFZW slot shows the 8-bit KFZW`() {
        val fixture = applyMBoxKfzwBeforeParse(xdf2019)
        switchToBin(fixture, binStock)
        val def = assertNotNull(fixture.findMap(CalibrationMapSlot.KFZW)?.first)
        assertReadsEightBitKfzw(def, fixture.defs, "KFZW selected for the stock BIN")
    }

    @Test
    fun `MBox applied before the 16Bit BIN is parsed - KFZW slot shows the 16-bit KFZW`() {
        val fixture = applyMBoxKfzwBeforeParse(xdf2019)
        switchToBin(fixture, bin16)
        val def = assertNotNull(fixture.findMap(CalibrationMapSlot.KFZW)?.first)
        assertEquals("Ignition angle map, 16 bit load", def.tableDescription, "KFZW selected for the 16Bit BIN")
        assertEquals(0x10032, def.xAxis?.address)
    }

    @Test
    fun `BIN switch from the 16Bit BIN to the stock BIN - KFZW slot follows to the 8-bit KFZW`() {
        val (fixture, initial) = openAndApply(xdf2019, bin16)
        assertEquals(0x10032, initial?.xAxis?.address, "precondition: 16-bit on the 16Bit BIN")
        switchToBin(fixture, binStock)
        val def = assertNotNull(fixture.findMap(CalibrationMapSlot.KFZW)?.first)
        assertReadsEightBitKfzw(def, fixture.defs, "KFZW selected after switching to the stock BIN")
    }

    @Test
    fun `BIN switch from the stock BIN to the 16Bit BIN - KFZW slot follows to the 16-bit KFZW`() {
        val (fixture, initial) = openAndApply(xdf2019, binStock)
        assertEquals(0x100FF, initial?.xAxis?.address, "precondition: 8-bit on the stock BIN")
        switchToBin(fixture, bin16)
        val def = assertNotNull(fixture.findMap(CalibrationMapSlot.KFZW)?.first)
        assertEquals("Ignition angle map, 16 bit load", def.tableDescription, "KFZW selected after switching to the 16Bit BIN")
        assertEquals(0x10032, def.xAxis?.address)
    }

    @Test
    fun `2017 XDF with 16Bit BIN resolves KFZW (16-bit load)`() {
        val (_, found) = openAndApply(xdf2017, bin16)
        val def = assertNotNull(found)
        assertEquals("KFZW (16-bit load)", def.tableName)
    }

    @Test
    fun `2017 XDF with mismatched 5120 BIN still resolves KFZW (16-bit load), never another map`() {
        // The 16-bit axis is unusable in this BIN, but there is no same-named
        // alternative: the resolver must NOT fall through to KFZWOP/KFZW_UM/KFZW2.
        // The subsequent write is rejected by BinWriter ("strictly increasing"),
        // which Me7MultiVariantTest covers.
        val (_, found) = openAndApply(xdf2017, bin5120)
        val def = assertNotNull(found)
        assertEquals("KFZW (16-bit load)", def.tableName)
    }
}
