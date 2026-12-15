package domain.model.med17

import data.contract.Med17LogFileContract.Header
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.med17log.Med17LogAdapter
import data.parser.med17log.Med17LogParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.profile.ProfileCatalog
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimSettings
import domain.model.kfmiop.Kfmiop
import domain.model.krkte.KrkteCalculator
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.PidGainOptimizer
import domain.model.pfi.PfiShareCalculator
import domain.model.plsol.Plsol
import domain.model.presets.InjectorPresets
import domain.model.rlsol.Rlsol
import domain.model.simulator.PidSimulator
import ecu.api.MapWriteTargetPolicy
import ecu.registry.EcuModules
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Targeted regression & feature suite for all remaining MED17 items from
 * Balazs Horvath's Mar–Nov 2026 email thread:
 *  - WOT + fuel-cut filtering eliminating PFI share dips on real DS1 logs
 *  - High-boost (>200% load) auto-selection of EXTENDED_2D_LOAD_BINS (20..360%)
 *  - Log-driven DI on-time -> suggested PFI share auto-tuner using BIN E0/E100 KRKATEs
 *  - PFI 3-bar gauge preset rating
 *  - MDNORM discovery, recommendation, Z-scaling, and atomic KFMIOP + MDNORM BIN write
 *  - MED17 native PLSOL (fupsrls_w/pbrints_w) 5200 mbar inverse + fupsrl_w parser alias
 *  - Full 20-map DS1 MAIN KFZW switch-map discovery on DAZA (404E) & DNWA (404H)
 *  - FuelTrimSettings positive outlierTolerancePercent guard
 */
class Med17BalazsAuditFixesTest {

    private fun logFile(name: String): File {
        val url = javaClass.classLoader.getResource("logs/$name")
            ?: PrivateTestData.missing("logs/$name")
        return File(url.toURI())
    }

    @Test
    @RequiresPrivateTestData
    fun `logged PFI share filters WOT and fuel-cut to eliminate artificial dips on Balazs real DS1 logs`() {
        val parser = Med17LogParser()

        // 2026-03-22 log: previously dipped to 5.1% at 5000 RPM and 9.6% at 5500 RPM
        val log2026 = parser.parseLogFile(Med17LogParser.LogType.PFI_SPLIT, logFile("2026-03-22_18.13.11_log.csv"))
        val pfi2026 = PfiShareCalculator.refineFromLog(log2026)
        val map2026 = pfi2026.loggedRpmAxis!!.zip(pfi2026.loggedPfiPercent!!.toList()).toMap()
        assertTrue((map2026[5000.0] ?: 0.0) >= 24.0, "5000 RPM must not dip to 5.1%, got ${map2026[5000.0]}")
        assertTrue((map2026[5500.0] ?: 0.0) >= 20.0, "5500 RPM must not dip to 9.6%, got ${map2026[5500.0]}")

        // 2025-01-21 log: previously dipped to 25.1% at 6500 RPM
        val log2025 = parser.parseLogFile(Med17LogParser.LogType.PFI_SPLIT, logFile("2025-01-21_16.24.32_log(1).csv"))
        val pfi2025 = PfiShareCalculator.refineFromLog(log2025)
        val map2025 = pfi2025.loggedRpmAxis!!.zip(pfi2025.loggedPfiPercent!!.toList()).toMap()
        assertTrue((map2025[6500.0] ?: 0.0) >= 65.0, "6500 RPM must not dip to 25.1%, got ${map2025[6500.0]}")

        // High-boost 2023-05-19 log (~254% load) auto-selects extended 20..360% load bins
        val log2023 = parser.parseLogFile(Med17LogParser.LogType.PFI_SPLIT, logFile("2023-05-19_21.31.12_log.csv"))
        val bins2023 = PfiShareCalculator.selectLoadBinsForLog(log2023)
        assertTrue(bins2023.contentEquals(PfiShareCalculator.EXTENDED_2D_LOAD_BINS), "High-boost log must select extended load bins up to 360%")
    }

    @Test
    @RequiresPrivateTestData
    fun `log-driven DI on-time PFI auto-tuner reads BIN E0 and E100 KRKATEs, blends by logged ethanol, and writes PFI_SPLIT_WARM`(@TempDir dir: File) {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val binSrc = PrivateTestData.file("example/med17/404E/ots/ots-stage-2-980cc.bin")
        val tmpBin = binSrc.copyTo(File(dir, "stage2_pfi_tune.bin"))
        val (_, defs) = XdfParser.parseToList(FileInputStream(xdf))
        val parsedMaps = BinParser.parseToList(FileInputStream(tmpBin), defs)

        val logData = Med17LogParser().parseLogFile(
            Med17LogParser.LogType.PFI_SPLIT,
            logFile("2025-01-21_16.24.32_log(1).csv")
        )

        val ctx = PfiShareCalculator.resolveBinKrkateContext(parsedMaps, logData)
        assertNotNull(ctx, "Must resolve DS1 KRKATE/KRKATEPFI context from 404E Stage 2 BIN")
        assertEquals(2, ctx.mapSwitchIndex, "2025-01-21 log ran Map Switch 2")
        assertNotNull(ctx.ethanolPercent)
        assertTrue(ctx.ethanolPercent!! in 75.0..90.0, "Expected E80-E85 in 2025-01-21 log, got ${ctx.ethanolPercent}")
        assertNotNull(ctx.blendedPfiKrkate)
        assertNotNull(ctx.blendedGdiKrkate)

        val tuned = PfiShareCalculator.autoTunePfiFromLog(
            logData = logData,
            targetDiOnTimeMs = 5.0,
            rpmBins = PfiShareCalculator.DEFAULT_2D_RPM_BINS,
            loadBins = PfiShareCalculator.selectLoadBinsForLog(logData),
            portKrkte = ctx.blendedPfiKrkate!!,
            directKrkte = ctx.blendedGdiKrkate!!
        )
        assertTrue(tuned.measuredCells > 0, "Must have measured (RPM, Load) cells")
        assertTrue(tuned.maxLoggedDiMs > 6.0, "2025-01-21 log hits >6ms DI on-time, got ${tuned.maxLoggedDiMs}")
        assertTrue(tuned.overTargetCells > 0, "Must identify cells exceeding 5.0 ms DI target")

        // Every measured cell must now predict DI on-time <= 5.0 ms (within floating tolerance)
        for (r in tuned.reverseResult.rpmAxis.indices) {
            for (c in tuned.reverseResult.loadAxis.indices) {
                if (tuned.sampleCounts[r][c] > 0) {
                    assertTrue(
                        tuned.predictedDiOnTime2d[r][c] <= 5.0 + 1e-4,
                        "Cell [$r][$c] predicted DI ${tuned.predictedDiOnTime2d[r][c]} ms exceeded 5.0 ms target"
                    )
                }
            }
        }

        // Resample and write directly to PFI_SPLIT_WARM with full BinWriter round-trip verification
        val splitWarm = parsedMaps.first { (d, _) ->
            d.tableDescription.contains("InjSys_facPrtnPfiGdiHomNrmWrm_GM", ignoreCase = true)
        }
        val zOnly = PfiShareCalculator.resampleForPfiSplitMap(tuned.reverseResult, splitWarm.second)
        BinWriter.write(tmpBin, splitWarm.first, Map3d(emptyArray(), emptyArray(), zOnly.zAxis))
    }

    @Test
    @RequiresPrivateTestData
    fun `MDNORM discovery, recommendation, Z-scaling, and atomic KFMIOP plus MDNORM write succeed on real 404E BIN`(@TempDir dir: File) {
        val xdfFiles = listOf(
            "example/med17/404A/404A_normal.xdf" to "example/med17/404A/MED17_1_62_STOCK.bin",
            "example/med17/404E/404E_normal.xdf" to "example/med17/404E/MED17_1_62_STOCK.bin",
            "example/med17/404G/404G_normal.xdf" to "example/med17/404G/MED17_1_62_STOCK.bin",
            "example/med17/404H/404H_normal.xdf" to "example/med17/404H/MED17_1_62_STOCK.bin",
            "example/med17/404J/404J_normal.xdf" to "example/med17/404J/MED17_1_62_STOCK.bin",
            "example/med17/404L/404L_normal.xdf" to "example/med17/404L/MED17_1_62_8S0907404L__0001_STOCK.bin",
        )
        for ((xdfRel, binRel) in xdfFiles) {
            val (_, defs) = XdfParser.parseToList(FileInputStream(PrivateTestData.file(xdfRel)))
            val parsed = BinParser.parseToList(FileInputStream(PrivateTestData.file(binRel)), defs)
            val mdnorm = Kfmiop.findMdnormMap(parsed)
            assertNotNull(mdnorm, "MDNORM must resolve in $xdfRel")
            assertTrue(mdnorm.second.zAxis[0][0] in 400.0..1500.0, "$xdfRel MDNORM=${mdnorm.second.zAxis[0][0]} Nm")
        }

        // Real 404E 5200 mbar boost on 3500 MAP sensor -> raw peak 149.55% (> 99.998%) -> raise MDNORM atomically
        val xdf404e = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val tmpBin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin").copyTo(File(dir, "404e_mdnorm.bin"))
        val (_, defs) = XdfParser.parseToList(FileInputStream(xdf404e))
        val parsed = BinParser.parseToList(FileInputStream(tmpBin), defs)
        val mdnormPair = Kfmiop.findMdnormMap(parsed)!!
        val kfmiopPair = parsed.first { it.first.tableName == "Opt eng tq" }

        val currentMdnorm = mdnormPair.second.zAxis[0][0]
        val mapLoad3500 = Rlsol.rlsol(Kfmiop.AMBIENT_PRESSURE_MBAR, 3500.0, 0.0, 96.0, 0.106, 3500.0)
        val boostLoad5200 = Rlsol.rlsol(Kfmiop.AMBIENT_PRESSURE_MBAR, 5200.0, 0.0, 96.0, 0.106, 5200.0)

        val unscaled = Kfmiop.calculateKfmiop(kfmiopPair.second, mapLoad3500, boostLoad5200)!!
        val rawPeak = unscaled.outputKfmiop.zAxis.maxOf { row -> row.max() }
        assertTrue(rawPeak > 100.0, "Unscaled 5200 mbar / 3500 MAP must exceed 100%, got $rawPeak")

        val recommendedMdnorm = Kfmiop.recommendMdnorm(currentMdnorm, rawPeak)
        assertTrue(recommendedMdnorm > currentMdnorm, "Recommended MDNORM $recommendedMdnorm must exceed $currentMdnorm")

        val scaled = Kfmiop.calculateKfmiop(
            baseKfmiop = kfmiopPair.second,
            maxMapSensorLoad = mapLoad3500,
            maxBoostPressureLoad = boostLoad5200,
            mdnormScale = currentMdnorm / recommendedMdnorm
        )!!
        val scaledPeak = scaled.outputKfmiop.zAxis.maxOf { row -> row.max() }
        assertTrue(scaledPeak <= 99.998, "MDNORM-scaled peak $scaledPeak% must fit within 16-bit 99.998% max")
        // Physical boost must remain invariant when MDNORM changes
        assertEquals(
            unscaled.outputBoost.zAxis.last().last(),
            scaled.outputBoost.zAxis.last().last(),
            1e-6,
            "Physical boost must not shift when MDNORM rescales torque %"
        )

        // Atomic write of KFMIOP + MDNORM must pass full round-trip verification
        BinWriter.writeBatch(
            tmpBin,
            listOf(
                kfmiopPair.first to scaled.outputKfmiop,
                mdnormPair.first to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(recommendedMdnorm)))
            )
        )
        val reparsed = BinParser.parseToList(ByteArrayInputStream(tmpBin.readBytes()), defs)
        val mdnormAfter = Kfmiop.findMdnormMap(reparsed)!!.second.zAxis[0][0]
        assertEquals(recommendedMdnorm, mdnormAfter, 0.5, "MDNORM on disk must read back $recommendedMdnorm Nm")
    }

    @Test
    fun `MED17 native PLSOL pressure model round-trips 5200 mbar and parser aliases fupsrl_w`(@TempDir dir: File) {
        val fupsrls = 0.1037
        val pbrints = 45.0
        val load5200 = (5200.0 - pbrints) * fupsrls
        val back = Plsol.psrs(load5200, fupsrls, pbrints)
        assertEquals(5200.0, back, 1e-6)

        val csv = File(dir, "fupsrl_alias.csv").apply {
            writeText(
                """
                DS1 firmware:test,MED17
                Time(s),Load rel(rl_w)(%),Pres(psrg_w)(hPa),Baro(pu_w)(hPa),Throttle(wdkba)(%DK),VE fac(fupsrl_w)(%/hPa),IAT(tans)(C)
                0.0,180.0,2200.0,1013.0,99.5,0.1042,28.0
                0.1,195.0,2350.0,1013.0,99.8,0.1038,29.0
                """.trimIndent()
            )
        }
        val parsed = Med17LogParser().parseLogFile(Med17LogParser.LogType.PLSOL, csv)
        val fups = parsed[Header.FUPSRLS_HEADER]!!
        assertEquals(2, fups.size)
        assertTrue(abs(fups[0] - 0.1042) < 1e-6 && abs(fups[1] - 0.1038) < 1e-6)
    }

    private fun discoverDs1MainSwitchMaps(mapList: List<Pair<TableDefinition, Map3d>>): List<TableDefinition> {
        val catalog = EcuModules.forPlatform(EcuPlatform.MED17).writeTargetPolicy.discoverTargets(
            MapWriteTargetPolicy.CalibrationMapFamily.KFZW_MAIN,
            mapList
        )
        val combined = catalog.gasolineSlots.map { Triple(it.mapSwitchIndex, 0, it.definition) } +
            catalog.ethanolSlots.map { Triple(it.mapSwitchIndex, 1, it.definition) }
        return combined.sortedWith(compareBy<Triple<Int, Int, TableDefinition>> { it.first }.thenBy { it.second })
            .map { it.third }
    }

    @Test
    @RequiresPrivateTestData
    fun `DS1 MAIN KFZW switch map auto-discovery finds all 20 maps on 404E and DNWA maps on 404H`() {
        val (_, defs404e) = XdfParser.parseToList(FileInputStream(PrivateTestData.file("example/med17/404E/404E_normal.xdf")))
        val maps404e = BinParser.parseToList(FileInputStream(PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")), defs404e)
        val discovered404e = discoverDs1MainSwitchMaps(maps404e)
        assertEquals(20, discovered404e.size, "404E must auto-discover all 20 DS1 MAIN KFZW switch maps (Gas/Eth 0..9)")
        assertTrue(discovered404e.first().tableName.endsWith("Gasoline 0"))
        assertTrue(discovered404e.last().tableName.endsWith("Ethanol 9"))

        val (_, defs404h) = XdfParser.parseToList(FileInputStream(PrivateTestData.file("example/med17/404H/404H_normal.xdf")))
        val maps404h = BinParser.parseToList(FileInputStream(PrivateTestData.file("example/med17/404H/MED17_1_62_STOCK.bin")), defs404h)
        val discovered404h = discoverDs1MainSwitchMaps(maps404h)
        assertEquals(20, discovered404h.size, "404H DNWA must auto-discover all 20 GDI+-PFI MAIN switch maps")
    }

    @Test
    fun `presets use 3 bar gauge for PFI and FuelTrimSettings rejects zero outlier tolerance`() {
        assertEquals(3.0, InjectorPresets.DAZA_PFI.fuelPressureBar)
        assertEquals(3.0, InjectorPresets.DNWA_PFI.fuelPressureBar)
        assertEquals(1077.0, InjectorPresets.DAZA_GDI.flowRateCcPerMin)
        assertEquals(1333.0, InjectorPresets.DNWA_GDI.flowRateCcPerMin)
        assertFailsWith<IllegalArgumentException> {
            FuelTrimSettings(outlierTolerancePercent = 0.0)
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `DS1 map-switched PFI share enumeration, active switch selection, and 20-table atomic Z-only BIN write on 404E and 404H`(
        @TempDir tempDir: File
    ) {
        val xdf404e = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val bin404e = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val (_, defs404e) = XdfParser.parseToList(FileInputStream(xdf404e))
        val maps404e = BinParser.parseToList(FileInputStream(bin404e), defs404e)
        val cat404e = PfiShareCalculator.enumerateDs1PfiShareTables(maps404e)

        assertNotNull(cat404e.nativeWarm, "404E must detect native PFI share normal op HOM warm")
        assertEquals(10, cat404e.warmGasoline.size, "404E must detect 10 DS1 warm Gasoline PFI share maps")
        assertEquals(10, cat404e.warmEthanol.size, "404E must detect 10 DS1 warm Ethanol PFI share maps")
        assertEquals(20, cat404e.avgTempSwitchCount, "404E DAZA must detect 20 DS1 avg-temp PFI share maps")

        // Verify active-switch targeting on real 2025-01-21 log (Map 2, E83.5%)
        val logFile = PrivateTestData.file("example/med17/logs/2025-01-21_16.24.32_log(1).csv")
        val logData = Med17LogParser().parseLogFile(Med17LogParser.LogType.PFI_SPLIT, logFile)
        val sw = PfiShareCalculator.extractLoggedMapSwitch(logData)
        val eth = PfiShareCalculator.extractLoggedEthanolPercent(logData)
        assertEquals(2, sw)
        assertTrue(eth != null && eth > 80.0)
        val activeTargets = PfiShareCalculator.resolvePfiWriteTargets(
            cat404e, PfiShareCalculator.PfiWriteScope.ACTIVE_SWITCH, sw, eth
        )
        assertEquals(1, activeTargets.size, "E83.5% Map 2 must target Ethanol 2 specifically")
        assertEquals("PFI share normal op HOM warm Ethanol 2", activeTargets.first().first.tableName)

        // Verify 404H DNWA enumeration too (20 warm switch maps, 0 avg-temp switch maps)
        val (_, defs404h) = XdfParser.parseToList(FileInputStream(PrivateTestData.file("example/med17/404H/404H_normal.xdf")))
        val maps404h = BinParser.parseToList(FileInputStream(PrivateTestData.file("example/med17/404H/MED17_1_62_STOCK.bin")), defs404h)
        val cat404h = PfiShareCalculator.enumerateDs1PfiShareTables(maps404h)
        assertEquals(20, cat404h.warmSwitchCount, "404H DNWA must detect 20 DS1 warm PFI share maps")
        assertEquals(0, cat404h.avgTempSwitchCount, "404H DNWA collapses avg-temp into warm")

        // Real atomic Z-only write of ALL 20 warm DS1 switch maps including 100% cells onto real 404E BIN copy
        val copyBin = File(tempDir, "404E_pfi_batch.bin").also { bin404e.copyTo(it, overwrite = true) }
        val originalBytes = copyBin.readBytes()
        val tuned = PfiShareCalculator.autoTunePfiFromLog(
            logData = logData,
            targetDiOnTimeMs = 6.0,
            rpmBins = PfiShareCalculator.DEFAULT_2D_RPM_BINS,
            loadBins = PfiShareCalculator.EXTENDED_2D_LOAD_BINS,
            portKrkte = 0.08,
            directKrkte = 0.0322
        )
        // Force a 100% cell to prove 8-bit 255/256 clamping prevents write overflow refusal
        tuned.reverseResult.suggestedPfiShare[tuned.reverseResult.suggestedPfiShare.lastIndex][tuned.reverseResult.loadAxis.lastIndex] = 100.0
        val allWarmTargets = PfiShareCalculator.resolvePfiWriteTargets(
            cat404e, PfiShareCalculator.PfiWriteScope.ALL_WARM_SWITCHES
        )
        assertEquals(20, allWarmTargets.size)
        val batch = allWarmTargets.map { (def, map) ->
            def to PfiShareCalculator.resampleForPfiSplitMap(tuned.reverseResult, map, zOnly = true)
        }
        BinWriter.writeBatch(copyBin, batch)
        val writtenBytes = copyBin.readBytes()
        // Shared axis storage (0x9C73AE - 0x980000 = 0x473AE, 0x9C73CA - 0x980000 = 0x473CA) must stay untouched!
        for (addr in listOf(0x473AE until 0x473AE + 24, 0x473CA until 0x473CA + 40)) {
            for (offset in addr) {
                assertEquals(originalBytes[offset], writtenBytes[offset], "Shared PFI axis byte 0x${offset.toString(16)} must stay untouched")
            }
        }
        // Re-parse and verify all 20 maps round-tripped cleanly
        val reparsed = BinParser.parseToList(FileInputStream(copyBin), defs404e)
            .associateBy { it.first.tableName }
        for ((def, _) in allWarmTargets) {
            val z = reparsed[def.tableName]?.second?.zAxis
            assertNotNull(z, "Reparsed ${def.tableName} must exist")
            val peak = z.flatMap { it.asList() }.max()
            assertTrue(peak in 0.1..0.997, "${def.tableName} peak=$peak must decode cleanly in 8-bit [0, 255/256]")
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `Dual Injection DS1 KRKATE slot scaling scales each slot by its own BIN value preserving E0 to E100 ratio`(
        @TempDir tempDir: File
    ) {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val copyBin = File(tempDir, "404E_krkate_ds1.bin").also { bin.copyTo(it, overwrite = true) }
        val (_, defs) = XdfParser.parseToList(FileInputStream(xdf))
        val maps = BinParser.parseToList(FileInputStream(copyBin), defs)
        val byAddr = maps.associateBy { it.first.zAxis.address }
        val pfiSlots = KrkteCalculator.enumerateDs1Slots(maps, isGdi = false)
        assertEquals(20, pfiSlots.totalCount)

        // Seed distinct E0 (0.200) and E100 (0.280) values on slot 0 first, then scale all 20 by 0.5x
        val gas0 = pfiSlots.gasolineSlots.first()
        val eth0 = pfiSlots.ethanolSlots.first()
        BinWriter.writeBatch(
            copyBin,
            listOf(
                gas0 to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.200))),
                eth0 to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.280)))
            )
        )
        val seededMaps = BinParser.parseToList(FileInputStream(copyBin), defs).associateBy { it.first.zAxis.address }
        val allDefs = pfiSlots.gasolineSlots + pfiSlots.ethanolSlots
        val scaledBatch = allDefs.map { def ->
            val cur = seededMaps[def.zAxis.address]!!.second.zAxis[0][0]
            def to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(cur * 0.5)))
        }
        BinWriter.writeBatch(copyBin, scaledBatch)
        val after = BinParser.parseToList(FileInputStream(copyBin), defs).associateBy { it.first.zAxis.address }
        val newGas0 = after[gas0.zAxis.address]!!.second.zAxis[0][0]
        val newEth0 = after[eth0.zAxis.address]!!.second.zAxis[0][0]
        assertEquals(0.100, newGas0, 0.001, "Gasoline 0 must scale 0.200 * 0.5 = 0.100")
        assertEquals(0.140, newEth0, 0.001, "Ethanol 0 must scale 0.280 * 0.5 = 0.140 (preserving 1.4x E100/E0 ratio)")
    }

    @Test
    @RequiresPrivateTestData
    fun `MED17 PidSimulator uses parallel 1000-hPa scaling and PidGainOptimizer optimizes KFLDRQ0_1_2 with atomic BIN write`(
        @TempDir tempDir: File
    ) {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val copyBin = File(tempDir, "404E_pid.bin").also { bin.copyTo(it, overwrite = true) }
        val (_, defs) = XdfParser.parseToList(FileInputStream(xdf))
        val maps = BinParser.parseToList(FileInputStream(copyBin), defs)

        val q0Pair = maps.first { it.first.tableDescription.startsWith("KFLDRQ0 ") }
        val q1Pair = maps.first { it.first.tableDescription.startsWith("KFLDRQ1 ") }
        val q2Pair = maps.first { it.first.tableDescription.startsWith("KFLDRQ2 ") }
        val imxPair = maps.first { it.first.tableDescription.startsWith("KFLDIMX ") }
        val drlPair = maps.first { it.first.tableDescription.startsWith("KFLDRL ") }

        // Build an overshooting MED17 WOT pull around 3500-4500 RPM (requested 2500 mbar, overshoots to 2640 mbar)
        val overshootPull = List(25) { i ->
            val rpm = 3000.0 + i * 80.0
            val req = 2500.0
            val act = when {
                i < 6 -> 2000.0 + i * 85.0    // rapid approach -> lde drops from +500 to +75
                i in 6..15 -> 2620.0          // +120 mbar overshoot (lde = -120 mbar!)
                else -> 2505.0
            }
            OptimizerCalculator.WotLogEntry(
                rpm = rpm, requestedLoad = 220.0, actualLoad = 215.0,
                requestedMap = req, actualMap = act, barometricPressure = 1000.0,
                wgdc = 65.0, throttleAngle = 99.0, timestampSec = i * 0.05
            )
        }

        // 1. PidSimulator physics check: when lde > 0 on MED17, P-term MUST be positive (old Q0 - Q2 bug gave -156%!)
        val sim = PidSimulator.simulate(
            pullEntries = overshootPull,
            kfldrq0 = q0Pair.second,
            kfldrq1 = q1Pair.second,
            kfldrq2 = q2Pair.second,
            kfldrl = drlPair.second,
            kfldimx = imxPair.second,
            platform = EcuPlatform.MED17
        )
        assertTrue(sim.states.first().ldptv > 0.0, "MED17 P-term must be positive when lde=+500 mbar, got ${sim.states.first().ldptv}")
        assertTrue(sim.diagnosis.overshootDetected, "Overshoot of 120 mbar must be detected")

        // 2. PidGainOptimizer must increase Q2 (D-gain) and reduce Q0/Q1 in overshoot cells, leaving untouched rows intact
        val opt = PidGainOptimizer.optimize(
            pulls = listOf(overshootPull),
            kfldrq0 = q0Pair.second,
            kfldrq1 = q1Pair.second,
            kfldrq2 = q2Pair.second,
            kfldrl = drlPair.second,
            kfldimx = imxPair.second,
            platform = EcuPlatform.MED17
        )
        assertNotNull(opt)
        assertTrue(opt.hasAnySuggestion, "Overshoot pull must yield PID gain suggestions")
        assertNotNull(opt.suggestedKfldrq2, "Overshoot must suggest KFLDRQ2 (D-gain) increase")
        assertNotNull(opt.suggestedKfldrq0, "Overshoot must suggest KFLDRQ0 (P-gain) trim")
        // Row 0 (1000 RPM) had zero samples -> must remain bit-for-bit untouched
        assertEquals(q0Pair.second.zAxis[0].toList(), opt.suggestedKfldrq0!!.zAxis[0].toList())
        assertEquals(q2Pair.second.zAxis[0].toList(), opt.suggestedKfldrq2!!.zAxis[0].toList())

        // 3. Atomic Z-only write of KFLDRQ0 + KFLDRQ1 + KFLDRQ2 onto real 404E BIN copy
        val writes = buildList {
            opt.suggestedKfldrq0?.let { add(q0Pair.first to Map3d(emptyArray(), emptyArray(), it.zAxis)) }
            opt.suggestedKfldrq1?.let { add(q1Pair.first to Map3d(emptyArray(), emptyArray(), it.zAxis)) }
            opt.suggestedKfldrq2?.let { add(q2Pair.first to Map3d(emptyArray(), emptyArray(), it.zAxis)) }
        }
        BinWriter.writeBatch(copyBin, writes)
        val afterMaps = BinParser.parseToList(FileInputStream(copyBin), defs)
        val afterQ2 = afterMaps.first { it.first.tableDescription.startsWith("KFLDRQ2 ") }.second
        assertEquals(q2Pair.second.xAxis.toList(), afterQ2.xAxis.toList(), "KFLDRQ2 lde X-axis must stay untouched")
        assertEquals(q2Pair.second.yAxis.toList(), afterQ2.yAxis.toList(), "KFLDRQ2 RPM Y-axis must stay untouched")
        assertTrue(
            afterQ2.zAxis.indices.any { r ->
                afterQ2.zAxis[r].indices.any { c -> afterQ2.zAxis[r][c] > q2Pair.second.zAxis[r][c] + 0.5 }
            },
            "Written KFLDRQ2 must persist increased D-gain cells to disk"
        )
    }

    @Test
    fun `PidGainOptimizer enforces ME7 Finding 10 (Q2 zero below 2500 RPM) and blocks I-gain raise during windup`() {
        val xLde = arrayOf(50.0, 100.0, 200.0, 400.0)
        val yRpm = arrayOf(1500.0, 2000.0, 3000.0, 4500.0)
        val q0 = Map3d(xLde, yRpm, Array(4) { Array(4) { 1.0 } })
        val q1 = Map3d(xLde, yRpm, Array(4) { Array(4) { 0.2 } })
        val q2 = Map3d(xLde, yRpm, Array(4) { r -> Array(4) { if (r < 2) 0.0 else 0.3 } })
        val imx = Map3d(arrayOf(500.0, 1500.0), yRpm, Array(4) { Array(2) { 70.0 } })

        // Windup pull: pinned at KFLDIMX ceiling (70%) while lde=+250 mbar
        val windupPull = List(16) { i ->
            OptimizerCalculator.WotLogEntry(
                rpm = 3000.0 + i * 20.0, requestedLoad = 190.0, actualLoad = 170.0,
                requestedMap = 2400.0, actualMap = 2150.0, barometricPressure = 1000.0,
                wgdc = 70.0, throttleAngle = 100.0, timestampSec = i * 0.05
            )
        }
        val windupOpt = PidGainOptimizer.optimize(
            pulls = listOf(windupPull), kfldrq0 = q0, kfldrq1 = q1, kfldrq2 = q2,
            kfldrl = null, kfldimx = imx, platform = EcuPlatform.ME7
        )
        assertNotNull(windupOpt)
        // KFLDRQ1 must NOT be raised when pinned at KFLDIMX ceiling!
        val q1Out = windupOpt.suggestedKfldrq1
        if (q1Out != null) {
            for (r in q1Out.zAxis.indices) {
                for (c in q1Out.zAxis[r].indices) {
                    assertTrue(q1Out.zAxis[r][c] <= q1.zAxis[r][c] + 1e-6, "Windup must never increase KFLDRQ1")
                }
            }
        }

        // Low-RPM overshoot pull at 2000 RPM on ME7: KFLDRQ2 must stay 0.0 below 2500 RPM!
        val lowRpmOvershoot = List(16) { i ->
            OptimizerCalculator.WotLogEntry(
                rpm = 2000.0, requestedLoad = 180.0, actualLoad = 185.0,
                requestedMap = 2000.0, actualMap = if (i < 4) 1980.0 else 2120.0,
                barometricPressure = 1000.0, wgdc = 50.0, throttleAngle = 100.0, timestampSec = i * 0.05
            )
        }
        val me7LowOpt = PidGainOptimizer.optimize(
            pulls = listOf(lowRpmOvershoot), kfldrq0 = q0, kfldrq1 = q1, kfldrq2 = q2,
            kfldrl = null, kfldimx = imx, platform = EcuPlatform.ME7
        )
        val q2Out = me7LowOpt?.suggestedKfldrq2
        if (q2Out != null) {
            assertTrue(q2Out.zAxis[0].all { it == 0.0 } && q2Out.zAxis[1].all { it == 0.0 }, "ME7 KFLDRQ2 must remain 0 below 2500 RPM")
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `dedicated DNWA profile resolves 100 percent of core maps including KFZW and 20 KFZW_SWITCH on 404H and 404L`() {
        val profiles = ProfileCatalog.loadBundledProfiles()
        val dnwa = profiles.firstOrNull { it.name.contains("DNWA") }
        assertNotNull(dnwa, "Bundled DNWA profile must load from profiles/index.txt")
        assertEquals(1333.0, dnwa.dualInjection.directInjectorFlowRateCcMin)
        assertEquals(145.0, dnwa.dualInjection.portInjectorFlowRateCcMin)
        assertEquals(20, dnwa.multiMapDefinitions["KFZW_SWITCH"]?.size)

        for (xdfPath in listOf("example/med17/404H/404H_normal.xdf", "example/med17/404L/404L_normal.xdf")) {
            val (_, defs) = XdfParser.parseToList(FileInputStream(PrivateTestData.file(xdfPath)))
            for (key in listOf("KFMIOP", "KFMIRL", "KFZWOP", "KFZW", "KFLDRL", "KFLDIMX", "KFLDRQ0", "KFLDRQ1", "KFLDRQ2", "RKW", "KRKTE_PFI", "KRKTE_GDI")) {
                val ref = dnwa.mapDefinitions[key] ?: error("Missing $key in DNWA profile")
                val resolved = ProfileCatalog.resolveMapRef(ref, defs)
                assertNotNull(resolved, "DNWA profile must resolve $key on $xdfPath")
            }
            val switchResolved = dnwa.multiMapDefinitions["KFZW_SWITCH"]!!.mapNotNull { ProfileCatalog.resolveMapRef(it, defs) }
            assertEquals(20, switchResolved.size, "DNWA profile must resolve all 20 KFZW_SWITCH maps on $xdfPath")
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `KFLMIOP log envelope and MED17 Optimizer fueling health summarize real 2025-01-21 E85 log accurately`() {
        val logFile = PrivateTestData.file("example/med17/logs/2025-01-21_16.24.32_log(1).csv")
        val (_, defs) = XdfParser.parseToList(FileInputStream(PrivateTestData.file("example/med17/404E/404E_normal.xdf")))
        val maps = BinParser.parseToList(FileInputStream(PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")), defs)
        val stockKfmiop = maps.first { it.first.tableName == "Opt eng tq" }.second

        // 1. KFLMIOP log envelope overlay
        val plsolLog = Med17LogParser().parseLogFile(Med17LogParser.LogType.PLSOL, logFile)
        val env = Kfmiop.summarizeMed17LogEnvelope(plsolLog, stockKfmiop)
        assertNotNull(env)
        assertTrue(env.wotSampleCount >= 20, "Must detect WOT samples")
        assertTrue(env.peakLoadPercent > 280.0, "High-boost log peak load=${env.peakLoadPercent}% must exceed stock 260% KFLMIOP ceiling")
        assertTrue(env.exceedsCurrentLoadCeiling, "Must flag stock 260% KFLMIOP load ceiling exceeded")
        assertNotNull(env.meanFupsrls, "Must extract mean fupsrls_w from log")
        assertTrue(env.meanFupsrls!! in 0.08..0.14, "fupsrls_w=${env.meanFupsrls} must be physically valid")

        // 2. Unified MED17 Optimizer Fueling/PFI Health
        val optRaw = Med17LogParser().parseLogFile(Med17LogParser.LogType.OPTIMIZER, logFile)
        val adapted = Med17LogAdapter.toMe7OptimizerFormat(optRaw)
        val optRes = OptimizerCalculator.analyzeMed17(
            values = adapted,
            kfldrlMap = maps.first { it.first.tableDescription.startsWith("KFLDRL ") }.second,
            kfldimxMap = maps.first { it.first.tableDescription.startsWith("KFLDIMX ") }.second,
            kfmiopMap = stockKfmiop,
            kfmirlMap = maps.first { it.first.tableName == "Tgt filling" }.second,
            kfldrq0Map = maps.first { it.first.tableDescription.startsWith("KFLDRQ0 ") }.second,
            kfldrq1Map = maps.first { it.first.tableDescription.startsWith("KFLDRQ1 ") }.second,
            kfldrq2Map = maps.first { it.first.tableDescription.startsWith("KFLDRQ2 ") }.second,
            fupsrlsValues = optRaw[Header.FUPSRLS_HEADER],
            rawMed17Values = optRaw
        )
        val fh = optRes.med17FuelingHealth
        assertNotNull(fh, "MED17 Optimizer must populate unified fueling/PFI health summary")
        assertEquals(2, fh.activeMapSwitch, "Must detect Map Switch 2")
        assertTrue(fh.ethanolPercent != null && fh.ethanolPercent!! > 80.0, "Must detect E83.5% ethanol")
        assertTrue(fh.maxDiOnTimeMs != null && fh.maxDiOnTimeMs!! > 6.0, "2025-01-21 DI on-time peaks >6.0 ms (${fh.maxDiOnTimeMs})")
        assertTrue(fh.alerts.any { it.contains("6.0 ms") }, "Must alert tuner when DI on-time exceeds 6.0 ms DAZA ceiling")
        assertNotNull(optRes.pidOptimization, "MED17 Optimizer must run PidGainOptimizer when KFLDRQ0/1/2 are configured")
    }
}
