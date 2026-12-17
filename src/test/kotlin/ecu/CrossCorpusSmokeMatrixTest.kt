package ecu

import data.model.EcuPlatform
import ecu.CrossCorpusSmokeHarness.CorpusSpec
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File

/**
 * Permanent cross-corpus smoke matrix ensuring map resolution, 5120 detection, DS1 write-target
 * routing, identity BIN write round-trips, and closed-loop simulator dry-runs stay healthy across
 * every public ME7, Motronic, and MED9 corpus plus the private MED17 DAZA/DNWA corpus.
 *
 * The contributed Volvo ME7 corpus (`2350WRHJ.xdf` + `VVT16.bin`) runs through the same
 * [CrossCorpusSmokeHarness] in `ContributedCrossCorpusSmokeTest` (`contributedFixtureTest` tier).
 */
class CrossCorpusSmokeMatrixTest {

    @Test
    fun `public ME7 551M stock, stock-MAP-5120, and 16bit-KFZW pass cross-corpus smoke matrix`(@TempDir tmp: File) {
        val corpora = listOf(
            CorpusSpec(
                label = "ME7-551M-stock",
                platform = EcuPlatform.ME7,
                xdfFile = File("example/me7/xdf/8D0907551M-20190711.xdf"),
                binFile = File("example/me7/bin/8D0907551M-0002.bin"),
                expectHack5120 = false,
                requiredAgentMaps = listOf(
                    "KFLDRL", "KFZW", "KFMIOP", "KFMIRL", "KFLDIMX",
                    "KFLDHBN", "LAMFA", "KFLBTS", "MLHFM", "KRKTE", "LDRXN", "KFURL"
                ),
                expectedSnapshotMaps = setOf(
                    "KFLDRL", "KFZW", "KFMIOP", "KFMIRL", "KFLDIMX",
                    "KFLDHBN", "LAMFA", "KFLBTS", "MLHFM", "KRKTE", "LDRXN", "KFURL"
                ),
                sampleWriteMapName = "KFLDRL",
            ),
            CorpusSpec(
                label = "ME7-551M-stock-MAP-5120",
                platform = EcuPlatform.ME7,
                xdfFile = File("example/me7/xdf/8D0907551M-20190711.xdf"),
                binFile = File("example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin"),
                expectHack5120 = true,
                requiredAgentMaps = listOf(
                    "KFLDRL", "KFZW", "KFMIOP", "KFMIRL", "KFLDIMX",
                    "KFLDHBN", "LAMFA", "KFLBTS", "MLHFM", "KRKTE", "LDRXN", "KFURL"
                ),
                expectedSnapshotMaps = setOf(
                    "KFLDRL", "KFZW", "KFMIOP", "KFMIRL", "KFLDIMX",
                    "KFLDHBN", "LAMFA", "KFLBTS", "MLHFM", "KRKTE", "LDRXN", "KFURL"
                ),
                sampleWriteMapName = "KFLDIMX",
                // Native 0.039063*X max is 500.01 hPa; physical 2x un-halved axis is 1000.01 hPa
                minExpectedKfldimxXMax = 900.0,
            ),
            CorpusSpec(
                label = "ME7-551M-16bit-KFZW",
                platform = EcuPlatform.ME7,
                xdfFile = File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"),
                binFile = File("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin"),
                expectHack5120 = false,
                requiredAgentMaps = listOf(
                    "KFLDRL", "KFZW", "KFMIOP", "KFMIRL", "KFLDIMX",
                    "KFLDHBN", "LAMFA", "KFLBTS", "MLHFM", "KRKTE", "LDRXN", "KFURL"
                ),
                expectedSnapshotMaps = setOf(
                    "KFLDRL", "KFZW", "KFMIOP", "KFMIRL", "KFLDIMX",
                    "KFLDHBN", "LAMFA", "KFLBTS", "MLHFM", "KRKTE", "LDRXN", "KFURL"
                ),
                sampleWriteMapName = "KFZW",
            ),
        )
        for (spec in corpora) {
            CrossCorpusSmokeHarness.verify(spec, tmp)
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `private ME7 551M 5120-nyet overlay passes cross-corpus smoke matrix`(@TempDir tmp: File) {
        val nyetXdf = PrivateTestData.file("example/me7/s4/8D0907551M-002_5120-nyet.xdf")
        val nyetBin = File("example/me7/bin/8D0907551M-002_5120-stock_map-nyet.bin")
        CrossCorpusSmokeHarness.verify(
            CorpusSpec(
                label = "ME7-551M-5120-nyet",
                platform = EcuPlatform.ME7,
                xdfFile = nyetXdf,
                binFile = nyetBin,
                expectHack5120 = true,
                // 5120-nyet.xdf is a focused 56-table 5120 overlay (KFLDIMX is only an axis view 'Axis: hPa (KFLDIMX)')
                requiredAgentMaps = listOf("KFMIRL", "KFURL", "KFPRG", "KFDLULS", "KFLDRQ2"),
                expectedSnapshotMaps = setOf("KFMIRL", "KFURL", "KFPRG"),
                sampleWriteMapName = "KFMIRL",
            ),
            tmp
        )

        // Verify 5120-nyet.xdf's 'Axis: hPa (KFLDIMX)' view is never mistaken for the 2D KFLDIMX map
        val (_, nyetDefs) = nyetXdf.inputStream().use { data.parser.xdf.XdfParser.parseToList(it) }
        val nyetMaps = nyetBin.inputStream().use { data.parser.bin.BinParser.parseToList(it, nyetDefs) }
        kotlin.test.assertNull(
            ecu.registry.EcuModules.forPlatform(EcuPlatform.ME7).mapCatalog.resolveCanonicalMap("KFLDIMX", nyetMaps, hack5120 = true),
            "5120-nyet.xdf contains only 'Axis: hPa (KFLDIMX)' and must not resolve as a 2D KFLDIMX table"
        )
    }

    @Test
    fun `public Motronic 06A906018CG and MED9 1K090711S pass cross-corpus smoke matrix`(@TempDir tmp: File) {
        val corpora = listOf(
            CorpusSpec(
                label = "Motronic-06A906018CG",
                platform = EcuPlatform.MOTRONIC,
                xdfFile = File("example/motronic/06A906018CG.xdf"),
                binFile = File("example/motronic/06A906018CG.bin"),
                expectHack5120 = false,
                requiredAgentMaps = listOf("MLHFM"),
                expectedSnapshotMaps = setOf("MLHFM"),
                sampleWriteMapName = "MLHFM",
                expectSimulatorSupported = false,
            ),
            CorpusSpec(
                label = "MED9-1K090711S",
                platform = EcuPlatform.MED9,
                xdfFile = File("example/med9/1K090711S.xdf"),
                binFile = File("example/med9/MED9_STOCK.bin"),
                expectHack5120 = false,
                requiredAgentMaps = listOf("KFLDRL", "KFZW", "KFMIOP", "KFMIRL", "KFLDIMX", "KFLDHBN", "LAMFA", "KRKATE"),
                expectedSnapshotMaps = setOf("KFLDRL", "KFZW", "KFMIOP", "KFMIRL", "KFLDIMX", "KFLDHBN", "LAMFA", "KRKTE"),
                sampleWriteMapName = "KFMIOP",
            ),
        )
        for (spec in corpora) {
            CrossCorpusSmokeHarness.verify(spec, tmp)
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `private MED17 DAZA and DNWA corpora pass cross-corpus smoke matrix`(@TempDir tmp: File) {
        val dazaDs1Families = setOf(
            CalibrationMapFamily.PFI_SHARE_WARM,
            CalibrationMapFamily.KFZW_MAIN,
            CalibrationMapFamily.KRKATE_PFI,
            CalibrationMapFamily.KRKATE_GDI,
            CalibrationMapFamily.RKW_TRIM,
        )
        // DNWA (404H/404L) defines native HO1/HO2/HO3 RKW tables rather than DS1 switched RKW slots
        val dnwaDs1Families = setOf(
            CalibrationMapFamily.PFI_SHARE_WARM,
            CalibrationMapFamily.KFZW_MAIN,
            CalibrationMapFamily.KRKATE_PFI,
            CalibrationMapFamily.KRKATE_GDI,
        )
        data class Med17Box(val label: String, val xdfRel: String, val binRel: String, val ds1Families: Set<CalibrationMapFamily>)
        val med17Boxes = listOf(
            Med17Box("MED17-404A", "example/med17/404A/404A_normal.xdf", "example/med17/404A/MED17_1_62_STOCK.bin", dazaDs1Families),
            Med17Box("MED17-404E", "example/med17/404E/404E_normal.xdf", "example/med17/404E/MED17_1_62_STOCK.bin", dazaDs1Families),
            Med17Box("MED17-404G", "example/med17/404G/404G_normal.xdf", "example/med17/404G/MED17_1_62_STOCK.bin", dazaDs1Families),
            Med17Box("MED17-404H", "example/med17/404H/404H_normal.xdf", "example/med17/404H/MED17_1_62_STOCK.bin", dnwaDs1Families),
            Med17Box("MED17-404J", "example/med17/404J/404J_normal.xdf", "example/med17/404J/MED17_1_62_STOCK.bin", dazaDs1Families),
            Med17Box("MED17-404L", "example/med17/404L/404L_normal.xdf", "example/med17/404L/MED17_1_62_8S0907404L__0001_STOCK.bin", dnwaDs1Families),
        )
        for (box in med17Boxes) {
            CrossCorpusSmokeHarness.verify(
                CorpusSpec(
                    label = box.label,
                    platform = EcuPlatform.MED17,
                    xdfFile = PrivateTestData.file(box.xdfRel),
                    binFile = PrivateTestData.file(box.binRel),
                    expectHack5120 = false,
                    requiredAgentMaps = listOf(
                        "KFMIOP", "KFMIRL", "KFZW", "KFLDRL", "KFLDIMX",
                        "KRKTE_PFI", "KRKTE_GDI", "PFI_SPLIT_WARM", "RKW"
                    ),
                    expectedSnapshotMaps = setOf(
                        "KFMIOP", "KFMIRL", "KFZW", "KFLDRL", "KFLDIMX",
                        "KRKTE_PFI", "KRKTE_GDI", "PFI_SPLIT_WARM", "RKW",
                        "KLMDMXNMOT", "KFRLXTSRN"
                    ),
                    expectedDs1Families = box.ds1Families,
                    sampleWriteMapName = "KFZW",
                ),
                tmp
            )
        }
    }
}
