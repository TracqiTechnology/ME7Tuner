package agent

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.kp.KpDefinitionAdapter
import data.parser.kp.KpHintParser
import data.parser.kp.LegacyKpFixtures
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import domain.model.kfmirl.KfmirlInverse
import ecu.registry.EcuModules
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileInputStream
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Reproduce-first TDD regression tests for Group 1 safety & calibration bugs in
 * [MxTAgentCalibrators] and [MxTAgentEngine]:
 * 1. `calcKfzw` Y-axis (RPM) rescale must resample Z values onto the new RPM breakpoints.
 * 2. `calcKfmirl` without a pending KFMIOP proposal must normalize transposed MED17 KFMIOP axes.
 * 3. `commitOrPreviewBatch` must refuse resampling unreliable heuristic KP siblings (`kpAddressNote == true`).
 * 4. `commitMultiTableBatch` must resample shared-axis siblings atomically and refuse unreliable KP siblings.
 */
class MxTAgentSafetyBugTddTest {

    private fun simpleTableDef(
        name: String,
        rows: Int,
        cols: Int,
        xUnit: String,
        yUnit: String,
        zUnit: String,
        xAddr: Int = 0x100,
        yAddr: Int = 0x200,
        zAddr: Int = 0x300
    ): TableDefinition {
        fun axis(id: String, addr: Int, count: Int, unit: String, r: Int = 1, c: Int = count) = AxisDefinition(
            id = id,
            type = 0,
            address = addr,
            indexCount = count,
            sizeBits = 16,
            rowCount = r,
            columnCount = c,
            unit = unit,
            equation = "X",
            varId = "X",
            axisValues = emptyList()
        )
        return TableDefinition(
            tableName = name,
            tableDescription = name,
            xAxis = axis("x", xAddr, cols, xUnit),
            yAxis = axis("y", yAddr, rows, yUnit),
            zAxis = axis("z", zAddr, rows * cols, zUnit, r = rows, c = cols)
        )
    }

    @Test
    fun `calcKfzw resamples ignition timing Z values when RPM Y-axis changes`(@TempDir tempDir: Path) {
        val engine = MxTAgentEngine(storeRoot = File(tempDir.toFile(), "store"))
        engine.platform = EcuPlatform.ME7

        // Realistic ME7 KFZW slice: 4 load cols × 4 RPM rows; timing advances +6° per 1500 RPM step.
        val kfzwDef = simpleTableDef("KFZW", rows = 4, cols = 4, xUnit = "%", yUnit = "1/min", zUnit = "°KW")
        val kfzwMap = Map3d(
            xAxis = arrayOf(40.0, 80.0, 120.0, 160.0),
            yAxis = arrayOf(2000.0, 3500.0, 5000.0, 6500.0),
            zAxis = arrayOf(
                arrayOf(18.0, 14.0, 10.0, 6.0),   // 2000 RPM
                arrayOf(24.0, 20.0, 16.0, 12.0),  // 3500 RPM
                arrayOf(30.0, 26.0, 22.0, 18.0),  // 5000 RPM
                arrayOf(36.0, 32.0, 28.0, 24.0),  // 6500 RPM
            )
        )
        engine.tableDefs = listOf(kfzwDef)
        engine.mapList = listOf(kfzwDef to kfzwMap)

        val newRpm = listOf(2000.0, 4250.0, 5750.0, 7250.0)
        val response = MxTAgentCalibrators.calibrateMe7(
            engine,
            buildJsonObject {
                put("calculator", "kfzw")
                put("new_y_axis", JsonArray(newRpm.map { JsonPrimitive(it) }))
            }
        )
        assertEquals("true", response["ok"]?.jsonPrimitive?.content, "Unexpected error: $response")

        val proposed = engine.pendingProposals["KFZW"]?.second
        assertNotNull(proposed, "Expected KFZW proposal to be staged")
        assertEquals(newRpm, proposed.yAxis.toList())

        // At 4250 RPM (midpoint of 3500 & 5000), timing at 160% load must be 15.0° (NOT unresampled 12.0°).
        assertEquals(15.0, proposed.zAxis[1][3], 1e-6, "4250 RPM / 160% load must be interpolated from 12° and 18°")
        // At 5750 RPM (midpoint of 5000 & 6500), timing at 160% load must be 21.0° (NOT unresampled 18.0°).
        assertEquals(21.0, proposed.zAxis[2][3], 1e-6, "5750 RPM / 160% load must be interpolated from 18° and 24°")
        // At 7250 RPM (above 6500 RPM), edge-clamped to 6500 RPM value = 24.0°.
        assertEquals(24.0, proposed.zAxis[3][3], 1e-6, "7250 RPM / 160% load must clamp to 6500 RPM edge (24°)")
        // At 2000 RPM (exact match), preserved unchanged = 6.0°.
        assertEquals(6.0, proposed.zAxis[0][3], 1e-6)
    }

    @Test
    fun `calcKfmirl normalizes transposed MED17 KFMIOP when computing without pending proposal`(@TempDir tempDir: Path) {
        val engine = MxTAgentEngine(storeRoot = File(tempDir.toFile(), "store"))
        engine.platform = EcuPlatform.MED17

        // Realistic transposed MED17 KFMIOP: X = RPM (1/min), Y = Load (%), Z[loadRow][rpmCol] = Torque (%)
        val kfmiopDef = simpleTableDef(
            name = "KFMIOP",
            rows = 4,
            cols = 4,
            xUnit = "1/min",
            yUnit = "%",
            zUnit = "%",
            xAddr = 0x100,
            yAddr = 0x120,
            zAddr = 0x140
        )
        val rawTransposedKfmiop = Map3d(
            xAxis = arrayOf(1500.0, 3000.0, 4500.0, 6000.0), // RPM on X (transposed)
            yAxis = arrayOf(25.0, 75.0, 140.0, 210.0),       // Load on Y (transposed)
            zAxis = arrayOf(
                arrayOf(12.0, 14.0, 15.0, 13.0), // 25% load
                arrayOf(38.0, 42.0, 44.0, 40.0), // 75% load
                arrayOf(70.0, 76.0, 79.0, 74.0), // 140% load
                arrayOf(95.0, 99.0, 99.5, 96.0), // 210% load
            )
        )

        val kfmirlDef = simpleTableDef(
            name = "KFMIRL",
            rows = 4,
            cols = 4,
            xUnit = "%",
            yUnit = "1/min",
            zUnit = "%",
            xAddr = 0x200,
            yAddr = 0x220,
            zAddr = 0x240
        )
        val baseKfmirl = Map3d(
            xAxis = arrayOf(15.0, 40.0, 75.0, 95.0),         // Torque % on X
            yAxis = arrayOf(1500.0, 3000.0, 4500.0, 6000.0), // RPM on Y
            zAxis = Array(4) { arrayOf(25.0, 75.0, 140.0, 200.0) }
        )

        engine.tableDefs = listOf(kfmiopDef, kfmirlDef)
        engine.mapList = listOf(kfmiopDef to rawTransposedKfmiop, kfmirlDef to baseKfmirl)

        val normalizedIop = EcuModules.forPlatform(EcuPlatform.MED17).physics.normalizeKfmiop(rawTransposedKfmiop, kfmiopDef)
        val expectedKfmirl = KfmirlInverse.calculate(normalizedIop, baseKfmirl)

        val response = MxTAgentCalibrators.calibrateMed17(
            engine,
            buildJsonObject {
                put("calculator", "kfmirl")
                put("use_pending_kfmiop", false)
            }
        )
        assertEquals("true", response["ok"]?.jsonPrimitive?.content, "Unexpected error: $response")

        val actualKfmirl = engine.pendingProposals["KFMIRL"]?.second
        assertNotNull(actualKfmirl, "Expected KFMIRL proposal to be staged")

        // Top load of normalized KFMIOP is 210% (not 6000 RPM!).
        assertEquals(210.0, response["source_kfmiop_top_load"]?.jsonPrimitive?.content?.toDouble() ?: Double.NaN, 0.1)
        for (r in expectedKfmirl.zAxis.indices) {
            for (c in expectedKfmirl.zAxis[r].indices) {
                assertEquals(
                    expectedKfmirl.zAxis[r][c],
                    actualKfmirl.zAxis[r][c],
                    1e-4,
                    "KFMIRL cell [$r][$c] must match inverse of normalized MED17 KFMIOP"
                )
            }
        }
    }

    @Test
    fun `commitOrPreviewBatch refuses resampling heuristic KP sibling and leaves draft BIN untouched`(@TempDir tempDir: Path) {
        val kpFile = File("example/me7/kp/8D0907551M-20190711.kp")
        val binSrc = File("example/me7/bin/8D0907551M-0002.bin")
        assertTrue(kpFile.isFile && binSrc.isFile, "Expected bundled ME7 fixtures")

        val draftBin = File(tempDir.toFile(), "draft.bin")
        binSrc.copyTo(draftBin, overwrite = true)
        val beforeBytes = draftBin.readBytes()

        val legacyDefs = KpDefinitionAdapter.toTableDefinitions(
            KpHintParser.parseFileDefinitions(LegacyKpFixtures.legacyKfzwms(kpFile))
        )
        val parsed = FileInputStream(draftBin).use { BinParser.parseToList(it, legacyDefs) }
        val (kfzwDef, kfzwMap) = parsed.single { it.first.tableName == "KFZW" && it.first.zAxis.address == 0x11C72 }
        assertTrue(
            legacyDefs.single { it.tableName == "KFZWMS" && it.zAxis.address == 0x11BB0 }.kpAddressNote,
            "Premise: legacy KFZWMS carries kpAddressNote"
        )

        val engine = MxTAgentEngine(storeRoot = File(tempDir.toFile(), "store"))
        engine.platform = EcuPlatform.ME7
        engine.standaloneDraftBin = draftBin
        engine.activeBinFile = draftBin
        engine.tableDefs = legacyDefs
        engine.mapList = parsed

        val rescaledX = kfzwMap.xAxis.copyOf().also { it[2] = it[2] + 3.0 }
        val updatedKfzw = Map3d(rescaledX, kfzwMap.yAxis, kfzwMap.zAxis)

        val ex = assertFailsWith<IllegalArgumentException> {
            engine.commitOrPreviewBatch(
                primary = kfzwDef to updatedKfzw,
                currentPrimary = kfzwMap,
                dryRun = false,
                confirmSharedAxes = true
            )
        }
        assertTrue(
            ex.message.orEmpty().contains("KFZWMS") && ex.message.orEmpty().contains("KP"),
            "Expected KP reliability refusal naming KFZWMS, got: ${ex.message}"
        )
        assertContentEquals(beforeBytes, draftBin.readBytes(), "Refused write must not modify draft BIN bytes")
    }

    @Test
    fun `commitMultiTableBatch resamples reliable shared-axis siblings and refuses heuristic KP siblings`(@TempDir tempDir: Path) {
        val binSrc = File("example/me7/bin/8D0907551M-0002.bin")
        val xdfFile = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val kpFile = File("example/me7/kp/8D0907551M-20190711.kp")
        assertTrue(binSrc.isFile && xdfFile.isFile && kpFile.isFile, "Expected bundled ME7 fixtures")

        // 1. Reliable XDF definitions: KFZW shares its X load axis with KFZW2.
        //    commitMultiTableBatch([KFZW]) must resample & include KFZW2 atomically instead of failing shared-axis validation.
        val draftBinReliable = File(tempDir.toFile(), "draft_reliable.bin")
        binSrc.copyTo(draftBinReliable, overwrite = true)
        val (_, xdfDefs) = FileInputStream(xdfFile).use { XdfParser.parseToList(it) }
        val xdfParsed = FileInputStream(draftBinReliable).use { BinParser.parseToList(it, xdfDefs) }
        val (kfzwDef, kfzwMap) = xdfParsed.first { it.first.tableName == "KFZW" }
        val (kfzw2Def, _) = xdfParsed.first { it.first.tableName == "KFZW2" }
        assertEquals(kfzwDef.xAxis?.address, kfzw2Def.xAxis?.address, "Premise: KFZW and KFZW2 share load axis")

        val engine = MxTAgentEngine(storeRoot = File(tempDir.toFile(), "store-reliable"))
        engine.platform = EcuPlatform.ME7
        engine.standaloneDraftBin = draftBinReliable
        engine.activeBinFile = draftBinReliable
        engine.tableDefs = xdfDefs
        engine.mapList = xdfParsed

        val shiftedX = kfzwMap.xAxis.copyOf().also { it[2] = it[2] + 3.0 }
        val res = engine.commitMultiTableBatch(
            writes = listOf(kfzwDef to Map3d(shiftedX, kfzwMap.yAxis, kfzwMap.zAxis)),
            dryRun = false
        )
        assertEquals("true", res["ok"]?.jsonPrimitive?.content, "Expected atomic sibling resample to succeed: $res")
        assertTrue(
            (res["tables_written"]?.jsonPrimitive?.content?.toInt() ?: 0) >= 2,
            "Expected KFZW + shared-axis siblings written atomically: $res"
        )

        // 2. Unreliable heuristic KP sibling (legacy KFZWMS): commitMultiTableBatch MUST refuse without touching BIN.
        val draftBinKp = File(tempDir.toFile(), "draft_kp.bin")
        binSrc.copyTo(draftBinKp, overwrite = true)
        val beforeKpBytes = draftBinKp.readBytes()
        val legacyDefs = KpDefinitionAdapter.toTableDefinitions(
            KpHintParser.parseFileDefinitions(LegacyKpFixtures.legacyKfzwms(kpFile))
        )
        val kpParsed = FileInputStream(draftBinKp).use { BinParser.parseToList(it, legacyDefs) }
        val (kpKfzwDef, kpKfzwMap) = kpParsed.single { it.first.tableName == "KFZW" && it.first.zAxis.address == 0x11C72 }

        val kpEngine = MxTAgentEngine(storeRoot = File(tempDir.toFile(), "store-kp"))
        kpEngine.platform = EcuPlatform.ME7
        kpEngine.standaloneDraftBin = draftBinKp
        kpEngine.activeBinFile = draftBinKp
        kpEngine.tableDefs = legacyDefs
        kpEngine.mapList = kpParsed

        val kpShiftedX = kpKfzwMap.xAxis.copyOf().also { it[2] = it[2] + 3.0 }
        val ex = assertFailsWith<IllegalArgumentException> {
            kpEngine.commitMultiTableBatch(
                writes = listOf(kpKfzwDef to Map3d(kpShiftedX, kpKfzwMap.yAxis, kpKfzwMap.zAxis)),
                dryRun = false
            )
        }
        assertTrue(ex.message.orEmpty().contains("KFZWMS"), "Expected KP refusal naming KFZWMS, got: ${ex.message}")
        assertContentEquals(beforeKpBytes, draftBinKp.readBytes(), "Refused multi-table write must not modify BIN bytes")
    }
}
