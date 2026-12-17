package data.fixtures

import data.model.EcuPlatform
import data.parser.a2l.A2lParser
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import domain.model.simulator.plant.EcuCalibrationSnapshot
import ecu.CrossCorpusSmokeHarness
import ecu.CrossCorpusSmokeHarness.CorpusSpec
import ecu.registry.EcuModules
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileInputStream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Contributed-corpus extension of the cross-corpus smoke matrix (`2350WRHJ.xdf` + `VVT16.bin`,
 * Volvo ME7 with transposed `KFLDRQ0/1/2`, 1D `KFDLULS`, signed `MLHFM`, and `%MapSwitching`/`ADV`
 * flash tables).
 */
@Tag("contributed-fixture")
class ContributedCrossCorpusSmokeTest {

    @Test
    fun `contributed Volvo ME7 2350WRHJ and VVT16 pass cross-corpus smoke matrix`(@TempDir tmp: File) {
        val xdfFile = ContributedFixtures.file("2350WRHJ.xdf")
        val binFile = ContributedFixtures.file("VVT16.bin")

        CrossCorpusSmokeHarness.verify(
            CorpusSpec(
                label = "ME7-Volvo-2350WRHJ-VVT16",
                platform = EcuPlatform.ME7,
                xdfFile = xdfFile,
                binFile = binFile,
                // VVT16.bin is a big-turbo 5120 Volvo tune (doubled KFURL ~0.18..0.33, [KFLDIMX] 5120 = 1100..2500 hPa)
                expectHack5120 = true,
                requiredAgentMaps = listOf(
                    "KFLDRL", "KFZW", "KFMIOP", "KFMIRL", "KFLDIMX",
                    "KFLDHBN", "LAMFA", "KFLBTS", "MLHFM", "KRKTE", "KFURL"
                ),
                expectedSnapshotMaps = setOf(
                    "KFLDRL", "KFZW", "KFMIOP", "KFMIRL", "KFLDIMX",
                    "KFLDHBN", "LAMFA", "KFLBTS", "MLHFM", "KRKTE", "KFURL"
                ),
                sampleWriteMapName = "KFLDRL",
                // Native 0.039063*X max on VVT16 is 1250.02 hPa; physical 2x un-halved axis is 2500.03 hPa
                minExpectedKfldimxXMax = 2000.0,
            ),
            tmp
        )

        // Also verify transposed Volvo KFLDRQ0/1/2 normalize to canonical (x=lde, y=RPM) and denormalize back cleanly
        val (_, defs) = FileInputStream(xdfFile).use { XdfParser.parseToList(it) }
        val mapList = FileInputStream(binFile).use { BinParser.parseToList(it, defs) }
        val me7Catalog = EcuModules.forPlatform(EcuPlatform.ME7).mapCatalog
        val q0 = mapList.first { (d, m) ->
            (d.tableName.startsWith("KFLDRQ0", ignoreCase = true) || d.tableName.startsWith("[KFLDRQ0]", ignoreCase = true)) && m.zAxis.size >= 2
        }
        val q1 = mapList.first { (d, m) ->
            (d.tableName.startsWith("KFLDRQ1", ignoreCase = true) || d.tableName.startsWith("[KFLDRQ1]", ignoreCase = true)) && m.zAxis.size >= 2
        }
        val q2 = assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRQ2", mapList, hack5120 = true))

        val norm = me7Catalog.normalizeOptimizerMaps(
            mapList = mapList,
            kfldimxPair = null,
            kfurlPair = null,
            kfldrq0Pair = q0,
            kfldrq1Pair = q1,
            kfldrq2Pair = q2,
            hack5120 = true,
            preferExplicitPairs = true,
        )
        for ((label, origPair, pidNorm) in listOf(
            Triple("KFLDRQ0", q0, norm.kfldrq0),
            Triple("KFLDRQ1", q1, norm.kfldrq1),
            Triple("KFLDRQ2", q2, norm.kfldrq2),
        )) {
            val analysisMap = assertNotNull(pidNorm.forAnalysis, "$label forAnalysis was null")
            assertTrue(pidNorm.transposed, "$label in 2350WRHJ.xdf is stored transposed (x=RPM, y=lde)")
            assertEquals(0.5, pidNorm.zScale, 1e-6, "$label in 5120 mode must halve native 0.05*X Z scale")
            assertTrue(
                (analysisMap.yAxis.maxOrNull() ?: 0.0) > (analysisMap.xAxis.maxOrNull() ?: 0.0),
                "$label forAnalysis must have RPM on Y and lde on X"
            )
            // Verify intermediate physical normalization directly (prevents paired scale cancellation hiding bugs)
            assertEquals(origPair.second.yAxis.size, analysisMap.xAxis.size, "$label transposed lde axis length")
            for (i in origPair.second.yAxis.indices) {
                assertEquals(
                    origPair.second.yAxis[i] * 2.0,
                    analysisMap.xAxis[i],
                    1e-6,
                    "$label forAnalysis lde X axis[$i] must be doubled (2.0x) from transposed native Y axis"
                )
            }
            for (r in origPair.second.zAxis.indices) {
                for (c in origPair.second.zAxis[r].indices) {
                    assertEquals(
                        origPair.second.zAxis[r][c] * 0.5,
                        analysisMap.zAxis[c][r],
                        1e-6,
                        "$label forAnalysis cell ($c,$r) must be transposed and halved (0.5x)"
                    )
                }
            }
            val roundTrip = pidNorm.writeDenormalize(analysisMap)
            assertEquals(origPair.second.xAxis.toList(), roundTrip.xAxis.toList(), "$label X axis round-trip")
            assertEquals(origPair.second.yAxis.toList(), roundTrip.yAxis.toList(), "$label Y axis round-trip")
            assertEquals(origPair.second.zAxis.size, roundTrip.zAxis.size, "$label Z row count round-trip")
            for (r in origPair.second.zAxis.indices) {
                assertEquals(origPair.second.zAxis[r].size, roundTrip.zAxis[r].size, "$label Z col count at row $r")
                for (c in origPair.second.zAxis[r].indices) {
                    assertEquals(
                        origPair.second.zAxis[r][c],
                        roundTrip.zAxis[r][c],
                        1e-6,
                        "$label Z cell ($r,$c) must round-trip exact after 5120 + transpose denormalization"
                    )
                }
            }
        }
    }

    @Test
    fun `contributed MED9 DAMOS A2L resolves LAMFA_0_A ahead of KFSZKLAMFA_0_A`() {
        val a2lFile = ContributedFixtures.file("med9/D915A_N43J050_Golf.V.2.0.GTI.TFSI.0261S02469.387445.Damos.A2L")
        val med9Bin = File("example/med9/MED9_STOCK.bin")
        assertTrue(med9Bin.exists(), "Public MED9 stock BIN fixture missing: ${med9Bin.path}")
        val a2lDefs = A2lParser.parse(a2lFile).toTableDefinitions()
        val kfszkIdx = a2lDefs.indexOfFirst { it.tableName == "KFSZKLAMFA_0_A" }
        val lamfaIdx = a2lDefs.indexOfFirst { it.tableName == "LAMFA_0_A" }
        assertTrue(kfszkIdx >= 0 && lamfaIdx > kfszkIdx, "Fixture precondition: KFSZKLAMFA_0_A ($kfszkIdx) must precede LAMFA_0_A ($lamfaIdx)")

        val a2lMaps = med9Bin.inputStream().use { BinParser.parseToList(it, a2lDefs) }
        val med9Catalog = EcuModules.forPlatform(EcuPlatform.MED9).mapCatalog
        val resolvedLamfa = assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", a2lMaps))
        assertEquals(
            "LAMFA_0_A",
            resolvedLamfa.first.tableName,
            "MED9 A2L must resolve LAMFA_0_A, not ${resolvedLamfa.first.tableName}"
        )
        val a2lSnap = EcuCalibrationSnapshot.fromMapList(
            mapList = a2lMaps,
            platform = EcuPlatform.MED9,
            label = "MED9-A2L",
        )
        val snapLamfa = assertNotNull(a2lSnap.lamfa, "MED9 A2L snapshot.lamfa must not be null")
        assertEquals(resolvedLamfa.second.xAxis.toList(), snapLamfa.xAxis.toList(), "snapshot.lamfa X axis must match LAMFA_0_A")
        assertEquals(resolvedLamfa.second.yAxis.toList(), snapLamfa.yAxis.toList(), "snapshot.lamfa Y axis must match LAMFA_0_A")
        assertEquals(resolvedLamfa.second.zAxis.size, snapLamfa.zAxis.size, "snapshot.lamfa row count must match LAMFA_0_A")
        assertTrue(
            (snapLamfa.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0) >= 0.90,
            "snapshot.lamfa must carry lambda scale (~1.0), not KFSZKLAMFA_0_A filter constant (~0.21)"
        )
    }
}
