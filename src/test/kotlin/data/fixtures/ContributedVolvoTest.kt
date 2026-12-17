package data.fixtures

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.mlhfm.MlhfmCurve
import domain.model.simulator.plant.EcuCalibrationSnapshot
import ecu.registry.EcuModules
import org.junit.jupiter.api.Tag
import kotlin.test.*

@Tag("contributed-fixture")
class ContributedVolvoTest {
    @Test
    fun `Volvo signed horizontal MLHFM round trips but missing voltage labels block correction`() {
        val bin = ContributedFixtures.file("VVT16.bin")
        val (_, defs) = ContributedFixtures.file("2350WRHJ.xdf").inputStream().use(XdfParser::parseToList)
        val def = defs.single { it.tableName.startsWith("[MLHFM]") }
        val map = bin.inputStream().use { BinParser.parseToList(it, listOf(def)).single().second }
        assertEquals(129, map.xAxis.size)
        assertTrue(map.xAxis.all { it == 0.0 }, "Upstream XDF has empty voltage labels")
        assertEquals(1, map.zAxis.size)
        assertEquals(129, map.zAxis[0].size)
        assertEquals(-100.2, map.zAxis[0][0], 0.00001)
        assertEquals(2388.6, map.zAxis[0][128], 0.00001)
        assertFailsWith<IllegalArgumentException> { MlhfmCurve.toColumn(map) }
        val temp = kotlin.io.path.createTempFile("volvo-roundtrip", ".bin").toFile()
        try {
            bin.copyTo(temp, overwrite = true)
            val before = temp.readBytes()
            BinWriter.write(temp, def, map)
            assertTrue(before.contentEquals(temp.readBytes()), "Identity write must preserve all BIN bytes")
            val edited = Map3d(map).apply { zAxis[0][64] += 1.0 }
            BinWriter.write(temp, def, edited)
            val after = temp.readBytes()
            val changed = before.indices.filter { before[it] != after[it] }
            assertTrue(changed.isNotEmpty())
            assertTrue(changed.all { it in (def.zAxis.address + 128)..(def.zAxis.address + 129) })
            val reread = temp.inputStream().use { BinParser.parseToList(it, listOf(def)).single().second }
            assertEquals(edited.zAxis[0][64], reread.zAxis[0][64], 0.00001)
            assertEquals(map.zAxis[0][0], reread.zAxis[0][0], "Signed reverse-flow cells survive editing")
        } finally { temp.delete() }
    }

    @Test
    fun `2350WRHJ resolves stock KFLDRL and KFZW instead of unpatched MapSwitching or ADV tables`() {
        val bin = ContributedFixtures.file("VVT16.bin")
        val (_, defs) = ContributedFixtures.file("2350WRHJ.xdf").inputStream().use(XdfParser::parseToList)
        val mapList = bin.inputStream().use { BinParser.parseToList(it, defs) }
        val me7Catalog = EcuModules.forPlatform(EcuPlatform.ME7).mapCatalog

        // Hand-verified stock addresses in 2350WRHJ.xdf + VVT16.bin:
        // [KFLDRL] z=0x2C152 (0.0..100.0%), vs unpatched %MapSwitching KFLDRL 0xE8600 / - ADV 0xE8740 (>320%)
        // [KFZW]   z=0x1322E (-9.75..46.50°), vs unpatched %MapSwitching KFZW 0xE8000 / - ADV 0xE8300 (-96..95.25°)
        val kfldrl = assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRL", mapList))
        assertEquals(0x2C152, kfldrl.first.zAxis.address, "Must resolve stock [KFLDRL] (0x2C152), got ${kfldrl.first.tableName}")
        val kfldrlVals = kfldrl.second.zAxis.flatMap { it.asList() }
        assertTrue(kfldrlVals.min() >= 0.0 && kfldrlVals.max() <= 100.0 + 1e-6, "KFLDRL must be in 0..100%")

        val kfzw = assertNotNull(me7Catalog.resolveCanonicalMap("KFZW", mapList))
        assertEquals(0x1322E, kfzw.first.zAxis.address, "Must resolve stock [KFZW] (0x1322E), got ${kfzw.first.tableName}")
        val kfzwVals = kfzw.second.zAxis.flatMap { it.asList() }
        assertTrue(kfzwVals.min() >= -15.0 && kfzwVals.max() <= 55.0, "KFZW must be in -15..55°")

        val snap = EcuCalibrationSnapshot.fromMapList(mapList, EcuPlatform.ME7, "VVT16")
        val snapLdrlVals = assertNotNull(snap.kfldrl).zAxis.flatMap { it.asList() }
        assertTrue(snapLdrlVals.max() <= 100.0 + 1e-6, "Snapshot KFLDRL must be stock 0..100%, got max=${snapLdrlVals.max()}")
        val snapKfzwVals = assertNotNull(snap.kfzw).zAxis.flatMap { it.asList() }
        assertTrue(snapKfzwVals.min() >= -15.0 && snapKfzwVals.max() <= 55.0, "Snapshot KFZW must be stock -15..55°, got ${snapKfzwVals.min()}..${snapKfzwVals.max()}")
    }
}
