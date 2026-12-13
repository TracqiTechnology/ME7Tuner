package domain.model.simulator.plant

import data.model.EcuPlatform
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import domain.model.simulator.Me7Simulator
import org.junit.jupiter.api.Test
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import java.io.FileInputStream
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Physics invariants, closed-loop tuning convergence tests, and held-out real-log backtests
 * for [EnginePlantCalibrator], [ClosedLoopEngineSimulator], and [PlantBacktestValidator]
 * across both ME7 and MED17.
 */
class ClosedLoopPlantSimulatorTest {

    // ── Helpers to construct clean synthetic calibrations & logs ───────────

    private fun map2d(x: DoubleArray, y: DoubleArray, fn: (Double, Double) -> Double): Map3d =
        Map3d(
            x.toTypedArray(),
            y.toTypedArray(),
            Array(y.size) { r -> Array(x.size) { c -> fn(x[c], y[r]) } }
        )

    private fun map1dRpm(rpms: DoubleArray, values: DoubleArray): Map3d =
        Map3d(
            arrayOf(0.0),
            rpms.toTypedArray(),
            Array(rpms.size) { r -> arrayOf(values[r]) }
        )

    private fun syntheticBaseCal(
        platform: EcuPlatform = EcuPlatform.ME7,
        ldrxnVal: Double = 185.0,
        kfmirlMax: Double = 210.0,
        kfldimxVal: Double = 85.0,
        krkte: Double = 0.080,
        rkwVal: Double = 1.0,
        kfzwOffset: Double = 0.0
    ): EcuCalibrationSnapshot {
        val rpms = doubleArrayOf(2000.0, 3000.0, 4000.0, 5000.0, 6000.0, 7000.0)
        val loads = doubleArrayOf(40.0, 80.0, 120.0, 160.0, 200.0, 240.0)
        val torques = doubleArrayOf(20.0, 40.0, 60.0, 80.0, 100.0)
        val duties = doubleArrayOf(0.0, 20.0, 40.0, 60.0, 80.0, 95.0)
        val relP = doubleArrayOf(0.0, 400.0, 800.0, 1200.0, 1600.0, 2000.0)
        val mlhfmV = DoubleArray(11) { it * 0.5 }
        val mlhfmFlow = Array(11) { i -> arrayOf((mlhfmV[i] * mlhfmV[i]) * 50.0) }

        return EcuCalibrationSnapshot(
            label = "Base",
            platform = platform,
            ldrxn = map1dRpm(rpms, DoubleArray(rpms.size) { ldrxnVal }),
            kfmiop = map2d(loads, rpms) { l, _ -> (l / kfmirlMax * 100.0).coerceIn(5.0, 100.0) },
            kfmirl = map2d(torques, rpms) { t, _ -> (t / 100.0) * kfmirlMax },
            kfldrl = map2d(duties, rpms) { d, _ -> d },
            kfldimx = map2d(relP, rpms) { _, _ -> kfldimxVal },
            mlhfm = Map3d(arrayOf(0.0), mlhfmV.toTypedArray(), mlhfmFlow),
            krkte = krkte,
            rkw = map2d(loads, rpms) { _, _ -> rkwVal },
            kfzw = map2d(loads, rpms) { l, r -> (28.0 - l * 0.09 + (r - 2000.0) * 0.0015) + kfzwOffset },
            kfzwop = map2d(loads, rpms) { l, r -> 34.0 - l * 0.08 + (r - 2000.0) * 0.0015 },
            displacementLiters = if (platform == EcuPlatform.MED17) 2.5 else 2.7,
            cylinders = if (platform == EcuPlatform.MED17) 5 else 6
        )
    }

    /** Generates a clean synthetic pull recorded on a known true physical turbo/VE/fuel plant. */
    private fun generateSyntheticLogs(
        baseTrimFactor: Double = 1.0,
        injectKnockAtHighLoad: Boolean = false
    ): List<EngineLogSample> {
        val samples = mutableListOf<EngineLogSample>()
        // Create 3 pulls at different WGDC levels so the turbo slope (p0 + ku * wgdc) is well-identified
        val wgdcLevels = listOf(35.0, 60.0, 82.0)
        for ((pIdx, wgdcTarget) in wgdcLevels.withIndex()) {
            var t = 0.0
            var rpm = 2200.0
            var pAbs = 1150.0
            val baro = 1013.0
            while (rpm <= 6600.0) {
                val pSs = baro + 350.0 + 16.0 * wgdcTarget // true plant: 350 + 16 * wgdc
                pAbs += (pSs - pAbs) * (0.04 / 0.20)
                val trueLoad = ((pAbs - 70.0) * 0.106).coerceAtLeast(30.0)
                val kr = if (injectKnockAtHighLoad && rpm in 4200.0..5600.0 && trueLoad > 140.0) 3.0 else 0.0
                samples += EngineLogSample(
                    timeSec = t,
                    rpm = rpm,
                    throttlePct = 100.0,
                    baroMbar = baro,
                    iatC = 25.0,
                    coolantC = 92.0,
                    requestedLoadPct = trueLoad,
                    actualLoadPct = trueLoad,
                    requestedMapMbar = pSs,
                    actualMapMbar = pAbs,
                    wgdcPct = wgdcTarget,
                    stftFactor = baseTrimFactor,
                    ltftFactor = 1.0,
                    closedLoopActive = true,
                    targetLambda = if (trueLoad > 120.0) 0.82 else 1.0,
                    // In closed loop, the ECU applies stftFactor so actualLambda tracks targetLambda
                    actualLambda = if (trueLoad > 120.0) 0.82 else 1.0,
                    timingDeg = 12.0,
                    maxKnockRetardDeg = kr,
                    gear = 3,
                    sourceFile = "synthetic_pull_$pIdx.csv"
                )
                rpm += 55.0
                t += 0.04
            }
        }
        return samples
    }

    // ── 1. Core Closed-Loop Physics Invariants ───────────────────────────

    @Test
    fun `raising LDRXN and KFMIRL increases boost, load, virtual dyno HP, and shortens pull time`() {
        val base = syntheticBaseCal(ldrxnVal = 165.0, kfmirlMax = 190.0, kfldimxVal = 90.0)
        val draft = syntheticBaseCal(ldrxnVal = 205.0, kfmirlMax = 230.0, kfldimxVal = 90.0).copy(label = "Stage 1 Draft")
        val plant = EnginePlantCalibrator.calibrate(generateSyntheticLogs(), base)

        val comparison = ClosedLoopEngineSimulator.compareBins(plant, base, draft)

        assertTrue(
            comparison.candidateResult.metrics.peakBoostMbar > comparison.baseResult.metrics.peakBoostMbar + 150.0,
            "Draft peak boost (${comparison.candidateResult.metrics.peakBoostMbar}) must exceed Base (${comparison.baseResult.metrics.peakBoostMbar})"
        )
        assertTrue(
            comparison.candidateResult.metrics.peakPowerHp > comparison.baseResult.metrics.peakPowerHp + 25.0,
            "Draft peak HP (${comparison.candidateResult.metrics.peakPowerHp}) must exceed Base (${comparison.baseResult.metrics.peakPowerHp})"
        )
        assertTrue(
            comparison.candidateResult.metrics.pullTimeSec < comparison.baseResult.metrics.pullTimeSec,
            "Higher power draft must complete pull faster (${comparison.candidateResult.metrics.pullTimeSec}s vs ${comparison.baseResult.metrics.pullTimeSec}s)"
        )
        assertTrue(comparison.mapChanges.any { it.mapName == "LDRXN" })
        assertTrue(comparison.mapChanges.any { it.mapName == "KFMIRL" })
    }

    @Test
    fun `raising LDRXN without raising KFMIRL triggers TORQUE_CAPPED diagnosis`() {
        val base = syntheticBaseCal(ldrxnVal = 170.0, kfmirlMax = 175.0)
        // Tuner raises LDRXN to 220% but forgets to raise KFMIRL (still capped at 175%)!
        val badDraft = syntheticBaseCal(ldrxnVal = 220.0, kfmirlMax = 175.0).copy(label = "Uncoordinated Draft")
        val plant = EnginePlantCalibrator.calibrate(generateSyntheticLogs(), base)

        val res = ClosedLoopEngineSimulator.simulatePull(plant, badDraft)
        assertTrue(res.metrics.torqueCappedSteps > 10, "Expected torque-capped steps when KFMIRL < LDRXN")
        assertEquals(Me7Simulator.ErrorSource.TORQUE_CAPPED, res.metrics.dominantBottleneck)
    }

    @Test
    fun `restrictive KFLDIMX induces boost shortfall and I-term windup while raising KFLDIMX resolves it`() {
        val base = syntheticBaseCal(ldrxnVal = 230.0, kfmirlMax = 250.0, kfldimxVal = 15.0)
        val fixed = syntheticBaseCal(ldrxnVal = 230.0, kfmirlMax = 250.0, kfldimxVal = 90.0).copy(label = "Fixed KFLDIMX")
        val plant = EnginePlantCalibrator.calibrate(generateSyntheticLogs(), base)

        val cmp = ClosedLoopEngineSimulator.compareBins(plant, base, fixed)
        assertEquals(Me7Simulator.ErrorSource.BOOST_SHORTFALL, cmp.baseResult.metrics.dominantBottleneck)
        assertTrue(cmp.baseResult.metrics.windupPctOfPull > 30.0, "Low KFLDIMX must clamp I-term")
        assertTrue(
            cmp.candidateResult.metrics.peakBoostMbar > cmp.baseResult.metrics.peakBoostMbar + 200.0,
            "Raising KFLDIMX must unlock boost delivery (base=${cmp.baseResult.metrics.peakBoostMbar}, fixed=${cmp.candidateResult.metrics.peakBoostMbar})"
        )
        assertTrue(
            cmp.candidateResult.metrics.meanAbsBoostErrorMbar < cmp.baseResult.metrics.meanAbsBoostErrorMbar,
            "Fixed KFLDIMX must reduce boost tracking error"
        )
    }

    // ── 2. Closed-Loop Fueling Convergence & Injector Swap ───────────────

    @Test
    fun `closed-loop MED17 RKW fuel correction drives +10 pct lean trim to 0 pct and flags unscaled injector swap`() {
        val base = syntheticBaseCal(platform = EcuPlatform.MED17, krkte = 0.060, rkwVal = 1.0)
        // Car runs +10% lean (fr_w = 1.10) on base tune
        val plant = EnginePlantCalibrator.calibrate(generateSyntheticLogs(baseTrimFactor = 1.10), base)

        // Step A: Simulate base -> confirm +10% STFT lean error
        val baseSim = ClosedLoopEngineSimulator.simulatePull(plant, base)
        assertEquals(10.0, baseSim.metrics.meanStftPct, 1.0)

        // Step B: Apply FuelTrim correction (+10% RKW -> 1.10) and re-simulate -> converges to 0%!
        val corrected = syntheticBaseCal(platform = EcuPlatform.MED17, krkte = 0.060, rkwVal = 1.10).copy(label = "RKW Corrected")
        val fixedSim = ClosedLoopEngineSimulator.simulatePull(plant, corrected, referenceBase = base)
        assertTrue(
            abs(fixedSim.metrics.meanStftPct) < 0.5,
            "Applying +10% RKW correction must drive STFT from +10% to ~0%, got ${fixedSim.metrics.meanStftPct}%"
        )

        // Step C: What-If physical injector swap (+36% larger injectors, e.g. 550->750cc) WITHOUT KRKTE scaling
        val swapRatio = 750.0 / 550.0
        val unscaledSwap = ClosedLoopEngineSimulator.simulatePull(
            plant, corrected,
            conditions = ClosedLoopEngineSimulator.defaultConditionsFor(plant).copy(hardwareInjectorFlowRatio = swapRatio),
            referenceBase = base
        )
        assertTrue(unscaledSwap.metrics.meanStftPct < -20.0, "Larger physical injectors without KRKTE scaling must run heavily rich")

        // Step D: Scale KRKTE by 550/750 -> back to 0% STFT!
        val scaledForSwap = corrected.copy(label = "KRKTE Scaled", krkte = 0.060 / swapRatio)
        val scaledSwapSim = ClosedLoopEngineSimulator.simulatePull(
            plant, scaledForSwap,
            conditions = ClosedLoopEngineSimulator.defaultConditionsFor(plant).copy(hardwareInjectorFlowRatio = swapRatio),
            referenceBase = base
        )
        assertTrue(
            abs(scaledSwapSim.metrics.meanStftPct) < 0.5,
            "Scaling KRKTE inversely with injector size must restore 0% trim, got ${scaledSwapSim.metrics.meanStftPct}%"
        )
    }

    // ── 3. Knock Risk Audit ──────────────────────────────────────────────

    @Test
    fun `advancing KFZW in a previously knock-active cell flags HIGH knock risk while retarding improves margin`() {
        val base = syntheticBaseCal(kfzwOffset = 0.0)
        val plant = EnginePlantCalibrator.calibrate(generateSyntheticLogs(injectKnockAtHighLoad = true), base)

        val aggressive = syntheticBaseCal(kfzwOffset = +2.5).copy(label = "Aggressive Timing")
        val aggCmp = ClosedLoopEngineSimulator.compareBins(plant, base, aggressive)
        assertTrue(aggCmp.knockAudit.any { it.level == KnockRiskLevel.HIGH }, "Advancing +2.5° over 3° KR must flag HIGH risk")
        assertTrue(aggCmp.candidateResult.metrics.highKnockRiskSteps > 0)

        val safer = syntheticBaseCal(kfzwOffset = -2.0).copy(label = "Conservative Timing")
        val safeCmp = ClosedLoopEngineSimulator.compareBins(plant, base, safer)
        assertTrue(safeCmp.knockAudit.none { it.level == KnockRiskLevel.HIGH }, "Retarding timing must not trigger HIGH knock risk")
    }

    // ── 4. Real ME7 Multi-Log Held-Out Backtest (Stock vs Stage 3+ & Mismatch Warning) ──

    @Test
    fun `real ME7 held-out pull backtest achieves physically accurate boost and load predictions`() {
        val xdfFile = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val binFile = File("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
        val logDir = File("example/me7/logs/me7")
        val logFiles = logDir.listFiles { f -> f.isFile && f.name.endsWith(".csv") }!!.sortedBy { it.name }

        val (_, defs) = FileInputStream(xdfFile).use { XdfParser.parseToList(it) }
        val stockCal = EcuCalibrationSnapshot.fromBin(binFile, defs, EcuPlatform.ME7, label = "551M Stock")

        // The public 551M BIN has stock LDRXN (~135%) and KFLDHBN (~1.88 PR), while the public ME7 logs
        // are from a 34 PSI Stage 3+ S4 (~280% load). Match the Stage 3+ load/PR limits for the held-out
        // backtest, and verify that pairing the stock BIN directly emits a Base-BIN mismatch warning.
        val rpmAxis = arrayOf(2000.0, 3000.0, 4000.0, 4500.0, 5000.0, 6000.0, 7000.0)
        val stage3Cal = stockCal.copy(
            label = "551M Stage 3+",
            ldrxn = Map3d(rpmAxis, arrayOf(0.0), arrayOf(arrayOf(110.0, 130.0, 200.0, 250.0, 252.0, 238.0, 236.0))),
            kfldhbn = Map3d(rpmAxis, arrayOf(10.0, 60.0), arrayOf(
                Array(rpmAxis.size) { 3.6 },
                Array(rpmAxis.size) { 3.4 }
            )),
            kfldimx = Map3d(arrayOf(0.0, 1000.0, 2500.0), rpmAxis, Array(rpmAxis.size) { arrayOf(95.0, 95.0, 95.0) }),
            kfmirl = Map3d(arrayOf(50.0, 100.0), rpmAxis, Array(rpmAxis.size) { arrayOf(150.0, 280.0) }),
            kfmiop = Map3d(arrayOf(100.0, 280.0), rpmAxis, Array(rpmAxis.size) { arrayOf(50.0, 100.0) })
        )

        val allSamples = PlantLogLoader.loadFiles(logFiles, EcuPlatform.ME7)
        // Exclude the 0%-WGDC wastegate-spring test log (20190120, tested separately below) so
        // the N75-controlled held-out backtest trains on active-N75 pulls of the same configuration.
        val n75Samples = allSamples.filter { !it.sourceFile.contains("20190120") }
        val allPulls = PlantLogLoader.segmentWotPulls(n75Samples)
        assertTrue(allPulls.size >= 2, "Expected >= 2 real ME7 WOT pulls across public N75 logs, found ${allPulls.size}")

        // Hold out the best WOT pull's entire source file for out-of-sample backtesting!
        val heldOutPull = allPulls.first()
        val trainSamples = n75Samples.filter { it.sourceFile != heldOutPull.sourceFile }
        assertTrue(trainSamples.isNotEmpty(), "Expected training logs from other ME7 files")

        val report = PlantBacktestValidator.backtest(trainSamples, stage3Cal, heldOutPull, stage3Cal)
        println(
            "ME7 BACKTEST [${heldOutPull.sourceFile} ${heldOutPull.startRpm.toInt()}-${heldOutPull.peakRpm.toInt()} RPM, n=${report.sampleCount}]: " +
                "boostRMSE=${String.format(java.util.Locale.ROOT, "%.1f", report.boostRmseMbar)} mbar, " +
                "loadRMSE=${String.format(java.util.Locale.ROOT, "%.1f", report.loadRmsePct)}%, " +
                "peakBoost logged=${String.format(java.util.Locale.ROOT, "%.0f", report.loggedPeakBoostMbar)} vs pred=${String.format(java.util.Locale.ROOT, "%.0f", report.predictedPeakBoostMbar)} mbar"
        )

        assertTrue(report.sampleCount >= 12)
        assertTrue(report.boostRmseMbar.isFinite() && report.boostRmseMbar < 180.0, "ME7 boost RMSE too high: ${report.boostRmseMbar}")
        assertTrue(report.loadRmsePct.isFinite() && report.loadRmsePct < 18.0, "ME7 load RMSE too high: ${report.loadRmsePct}")

        val mismatchedPlant = EnginePlantCalibrator.calibrate(trainSamples, stockCal)
        assertTrue(
            mismatchedPlant.summary.warnings.any { it.contains("exceeds Base BIN ceiling", ignoreCase = true) },
            "Expected mismatch warning when stock BIN is paired with Stage 3+ logs: ${mismatchedPlant.summary.warnings}"
        )
        val stockToStage3 = ClosedLoopEngineSimulator.compareBins(mismatchedPlant, stockCal, stage3Cal)
        assertTrue(
            stockToStage3.candidateResult.metrics.peakBoostMbar > stockToStage3.baseResult.metrics.peakBoostMbar + 500.0,
            "Stock 551M -> Stage 3+ must increase peak boost by > 500 mbar"
        )
    }

    // ── 5. External Boost Controller (0% WGDC / MBC) & LDRXN_1_A PSI Guard ─

    @Test
    fun `external boost controller with zero WGDC calibrates full 2500 mbar boost without 1400 mbar clamping`() {
        val base = syntheticBaseCal(ldrxnVal = 320.0, kfmirlMax = 340.0)
        val samples = (0..80).map { i ->
            val rpm = 2400.0 + i * 50.0
            val spool = ((rpm - 2200.0) / 1800.0).coerceIn(0.15, 1.0)
            val relBoost = 2550.0 * spool
            EngineLogSample(
                timeSec = i * 0.05,
                rpm = rpm,
                throttlePct = 100.0,
                baroMbar = 1000.0,
                iatC = 25.0,
                requestedLoadPct = 320.0 * spool,
                actualLoadPct = 310.0 * spool,
                requestedMapMbar = 1000.0 + relBoost,
                actualMapMbar = 1000.0 + relBoost,
                wgdcPct = 0.0,
                gear = 3,
                sourceFile = "ebc_pull.csv"
            )
        }
        val plant = EnginePlantCalibrator.calibrate(samples, base)
        assertTrue(plant.turbo.isExternalBoostControl, "0% WGDC under 2550 mbar boost must flag external boost control")
        assertTrue(
            plant.summary.warnings.any { it.contains("external/fixed boost control", ignoreCase = true) },
            "Expected external boost warning, got: ${plant.summary.warnings}"
        )
        val sim = ClosedLoopEngineSimulator.simulatePull(plant, base)
        assertTrue(
            sim.metrics.peakBoostMbar > 2350.0,
            "External boost plant must preserve full ~2550 mbar boost instead of clamping at 1400, got ${sim.metrics.peakBoostMbar}"
        )
    }

    @Test
    fun `LDRXN_1_A percent table wins over PSI display alias and KFLDHBN caps requested pressure`() {
        val rpmAxis = arrayOf(2000.0, 4000.0, 6000.0)
        val zAxisPct = data.parser.xdf.AxisDefinition(
            id = "z", type = 0, address = 0, indexCount = 3, sizeBits = 16,
            rowCount = 1, columnCount = 3, unit = "%", equation = "X", varId = "X", axisValues = emptyList()
        )
        val psiAliasDef = data.parser.xdf.TableDefinition(
            tableName = "LDRXN_1_A",
            tableDescription = "Maximum specified load (PSI)",
            xAxis = null,
            yAxis = null,
            zAxis = zAxisPct
        )
        val pctLoadDef = data.parser.xdf.TableDefinition(
            tableName = "LDRXN_1_A",
            tableDescription = "Maximum specified load",
            xAxis = null,
            yAxis = null,
            zAxis = zAxisPct
        )
        val mapList = listOf(
            psiAliasDef to Map3d(rpmAxis, arrayOf(0.0), arrayOf(arrayOf(25.0, 52.4, 52.4))),
            pctLoadDef to Map3d(rpmAxis, arrayOf(0.0), arrayOf(arrayOf(180.0, 370.0, 370.0)))
        )
        val snap = EcuCalibrationSnapshot.fromMapList(mapList, EcuPlatform.ME7, label = "5120 Test", profile = null)
        assertTrue(
            snap.ldrxnAt(5000.0) != null && abs(snap.ldrxnAt(5000.0)!! - 370.0) < 0.5,
            "LDRXN_1_A must pick 370% load table instead of 52.4 PSI alias, got ${snap.ldrxnAt(5000.0)}"
        )

        val highLdrxn = syntheticBaseCal(ldrxnVal = 260.0, kfmirlMax = 280.0)
        val hbnCapped = highLdrxn.copy(
            label = "HBN Capped",
            kfldhbn = Map3d(arrayOf(2000.0, 6500.0), arrayOf(10.0, 60.0), arrayOf(
                arrayOf(2.0, 2.0),
                arrayOf(2.0, 2.0)
            ))
        )
        val plant = EnginePlantCalibrator.calibrate(generateSyntheticLogs(), highLdrxn)
        val cmp = ClosedLoopEngineSimulator.compareBins(plant, highLdrxn, hbnCapped)
        assertTrue(
            cmp.candidateResult.metrics.peakBoostMbar < cmp.baseResult.metrics.peakBoostMbar - 250.0,
            "2.0 PR KFLDHBN ceiling must cap boost well below uncapped 260% LDRXN: " +
                "base=${cmp.baseResult.metrics.peakBoostMbar}, hbn=${cmp.candidateResult.metrics.peakBoostMbar}"
        )
    }

    // ── 6. Real MED17 Held-Out Backtest & Stock -> Stage 1/2/3 Progression ──

    @Test
    @RequiresPrivateTestData
    fun `real MED17 404E held-out DS1 backtest and Stock vs OTS Stage progression`() {
        val xdfFile = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val stockBin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val stage1Bin = PrivateTestData.file("example/med17/404E/ots/ots-stage-1.bin")
        val stage2Bin = PrivateTestData.file("example/med17/404E/ots/ots-stage-2.bin")
        val stage3Bin = PrivateTestData.file("example/med17/404E/ots/ots-stage-3-alpha.bin")
        val sameCarLog = PrivateTestData.file("example/med17/logs/stock-moderate/2023-05-19_21.31.12_log.csv")

        val (_, defs) = FileInputStream(xdfFile).use { XdfParser.parseToList(it) }
        val stockCal = EcuCalibrationSnapshot.fromBin(stockBin, defs, EcuPlatform.MED17, label = "404E Stock")
        val stage1Cal = EcuCalibrationSnapshot.fromBin(stage1Bin, defs, EcuPlatform.MED17, label = "OTS Stage 1")
        val stage2Cal = EcuCalibrationSnapshot.fromBin(stage2Bin, defs, EcuPlatform.MED17, label = "OTS Stage 2")
        val stage3Cal = EcuCalibrationSnapshot.fromBin(stage3Bin, defs, EcuPlatform.MED17, label = "OTS Stage 3")

        assertTrue(stockCal.klmdmxnmot != null && stockCal.kfrlxtsrn != null && stockCal.kfvntuxs != null && stockCal.pvdsrxabs != null)

        val carSamples = PlantLogLoader.loadFiles(listOf(sameCarLog), EcuPlatform.MED17)
        val carPulls = PlantLogLoader.segmentWotPulls(carSamples)
        assertTrue(carPulls.size >= 2, "Expected >= 2 same-car MED17 WOT pulls in ${sameCarLog.name}, got ${carPulls.size}")

        // Hold out one full WOT pull and evaluate on its matching OTS Stage 2 calibration
        val heldOutPull = carPulls.first()
        val heldOutTimes = heldOutPull.samples.map { it.timeSec }.toHashSet()
        val trainSamples = carSamples.filter { it.timeSec !in heldOutTimes }
        assertTrue(trainSamples.isNotEmpty())

        val report = PlantBacktestValidator.backtest(trainSamples, stage2Cal, heldOutPull, stage2Cal)
        println(
            "MED17 BACKTEST [${heldOutPull.sourceFile} ${heldOutPull.startRpm.toInt()}-${heldOutPull.peakRpm.toInt()} RPM, n=${report.sampleCount}]: " +
                "boostRMSE=${String.format(java.util.Locale.ROOT, "%.1f", report.boostRmseMbar)} mbar (bias=${String.format(java.util.Locale.ROOT, "%+.1f", report.boostBiasMbar)}), " +
                "loadRMSE=${String.format(java.util.Locale.ROOT, "%.1f", report.loadRmsePct)}%, " +
                "peakBoost logged=${String.format(java.util.Locale.ROOT, "%.0f", report.loggedPeakBoostMbar)} vs pred=${String.format(java.util.Locale.ROOT, "%.0f", report.predictedPeakBoostMbar)} mbar, " +
                "dur logged=${String.format(java.util.Locale.ROOT, "%.2f", report.loggedDurationSec)}s vs pred=${String.format(java.util.Locale.ROOT, "%.2f", report.predictedDurationSec)}s"
        )

        assertTrue(report.sampleCount >= 12)
        assertTrue(report.boostRmseMbar.isFinite() && report.boostRmseMbar < 130.0, "MED17 Stage 2 boost RMSE too high: ${report.boostRmseMbar}")
        assertTrue(report.loadRmsePct.isFinite() && report.loadRmsePct < 14.0, "MED17 Stage 2 load RMSE too high: ${report.loadRmsePct}")
        assertTrue(
            abs(report.predictedPeakBoostMbar - report.loggedPeakBoostMbar) < 80.0,
            "MED17 Stage 2 peak boost should match within 80 mbar: log=${report.loggedPeakBoostMbar} pred=${report.predictedPeakBoostMbar}"
        )

        // Verify monotonic Stock -> OTS Stage 1 -> OTS Stage 2 -> OTS Stage 3 progression!
        val plant = EnginePlantCalibrator.calibrate(carSamples, stockCal)
        val cmp1 = ClosedLoopEngineSimulator.compareBins(plant, stockCal, stage1Cal)
        val cmp2 = ClosedLoopEngineSimulator.compareBins(plant, stockCal, stage2Cal)
        val cmp3 = ClosedLoopEngineSimulator.compareBins(plant, stockCal, stage3Cal)

        val stockHp = cmp1.baseResult.metrics.peakPowerHp
        val stg1Hp = cmp1.candidateResult.metrics.peakPowerHp
        val stg2Hp = cmp2.candidateResult.metrics.peakPowerHp
        val stg3Hp = cmp3.candidateResult.metrics.peakPowerHp

        assertTrue(cmp2.mapChanges.any { it.mapName == "KLMDMXNMOT" }, "Stock -> Stage 2 must detect KLMDMXNMOT diff")
        assertTrue(cmp2.mapChanges.any { it.mapName == "KFRLXTSRN" }, "Stock -> Stage 2 must detect KFRLXTSRN diff")
        assertTrue(cmp2.mapChanges.any { it.mapName == "KFVNTUXS" }, "Stock -> Stage 2 must detect KFVNTUXS diff")
        assertTrue(
            cmp2.candidateResult.metrics.peakBoostMbar > cmp2.baseResult.metrics.peakBoostMbar + 120.0,
            "OTS Stage 2 must raise boost meaningfully over Stock: ${cmp2.baseResult.metrics.peakBoostMbar} -> ${cmp2.candidateResult.metrics.peakBoostMbar}"
        )
        assertTrue(
            stockHp < stg1Hp && stg1Hp < stg2Hp && stg2Hp < stg3Hp,
            "Expected monotonic Stock < Stage 1 < Stage 2 < Stage 3 HP: $stockHp < $stg1Hp < $stg2Hp < $stg3Hp"
        )
    }

    @Test
    fun `zeroed KFLDRL base tune supplemented with active WGDC logs preserves spring boost and models N75-enabled candidate`() {
        val baseBin = File("example/me7/bin/8D0907551M-0002.bin")
        val baseXdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val defs = baseXdf.inputStream().use { data.parser.xdf.XdfParser.parseToList(it).second }
        val stockSnap = EcuCalibrationSnapshot.fromBin(baseBin, defs, EcuPlatform.ME7, "N75 Active Candidate")

        // Base tune has KFLDRL zeroed out (deliberate wastegate-spring-only tune)
        val zeroKfldrl = stockSnap.kfldrl!!.let { m ->
            domain.math.map.Map3d(
                m.xAxis.copyOf(),
                m.yAxis.copyOf(),
                Array(m.zAxis.size) { r -> Array(m.zAxis[r].size) { 0.0 } }
            )
        }
        val springBaseSnap = stockSnap.copy(label = "Spring-Only Base", kfldrl = zeroKfldrl)

        // Base logs ran 0% WGDC making ~2550 mbar relative boost (wastegate spring pressure)
        val springBaseSamples = (0 until 60).map { i ->
            val rpm = 2400.0 + i * 65.0
            val spool = ((rpm - 2000.0) / 2200.0).coerceIn(0.25, 1.0)
            val relBoost = 2550.0 * spool
            EngineLogSample(
                timeSec = i * 0.05, rpm = rpm, throttlePct = 100.0, baroMbar = 1000.0, iatC = 25.0,
                requestedLoadPct = 320.0 * spool, actualLoadPct = 300.0 * spool,
                requestedMapMbar = 1000.0 + relBoost + 200.0, actualMapMbar = 1000.0 + relBoost,
                wgdcPct = 0.0, gear = 3, sourceFile = "spring_base.csv"
            )
        }

        // Earlier same-car logs ran 60-90% WGDC making ~3050 mbar relative boost
        val activeWgdcSamples = (0 until 60).map { i ->
            val rpm = 2400.0 + i * 65.0
            val spool = ((rpm - 2000.0) / 1800.0).coerceIn(0.35, 1.0)
            val wgdc = if (rpm < 4200.0) 90.0 else 65.0
            val relBoost = 3050.0 * spool
            EngineLogSample(
                timeSec = i * 0.05, rpm = rpm, throttlePct = 100.0, baroMbar = 1000.0, iatC = 25.0,
                requestedLoadPct = 350.0 * spool, actualLoadPct = 340.0 * spool,
                requestedMapMbar = 1000.0 + relBoost, actualMapMbar = 1000.0 + relBoost,
                wgdcPct = wgdc, gear = 3, sourceFile = "earlier_active_n75.csv"
            )
        }

        val plant = EnginePlantCalibrator.calibrate(
            samples = springBaseSamples,
            baseCalibration = springBaseSnap,
            supplementalTurboSamples = activeWgdcSamples,
            supplementalTurboSourceNote = "Turbo WGDC response calibrated from R309, R298."
        )
        assertTrue(!plant.turbo.isExternalBoostControl, "Supplemented zero-KFLDRL tune must not be flagged external boost")
        assertTrue(plant.summary.notes.any { it.contains("R309, R298") })

        // Compare spring-only base vs N75-enabled high-boost candidate (5120-style uncapped LDRXN/KFLDHBN/KFMIRL)
        val highLoadCand = stockSnap.copy(
            ldrxn = stockSnap.ldrxn?.let { m ->
                domain.math.map.Map3d(m.xAxis.copyOf(), m.yAxis.copyOf(), Array(m.zAxis.size) { Array(m.zAxis[0].size) { 360.0 } })
            },
            kfldhbn = stockSnap.kfldhbn?.let { m ->
                domain.math.map.Map3d(m.xAxis.copyOf(), m.yAxis.copyOf(), Array(m.zAxis.size) { Array(m.zAxis[0].size) { 4.8 } })
            },
            kfmirl = null,
            kfmiop = null
        )
        val cmp = ClosedLoopEngineSimulator.compareBins(plant, springBaseSnap, highLoadCand)
        assertEquals(0.0, cmp.baseResult.steps.maxOf { it.wgdcPct }, 1e-6, "Zeroed KFLDRL base must command 0% WGDC")
        assertTrue(
            cmp.baseResult.metrics.peakBoostMbar > 2350.0,
            "Base spring boost must stay near ~2550 mbar, got ${cmp.baseResult.metrics.peakBoostMbar}"
        )
        assertTrue(
            cmp.candidateResult.steps.maxOf { it.wgdcPct } > 30.0,
            "N75-enabled candidate must command real WGDC (>30%), got ${cmp.candidateResult.steps.maxOf { it.wgdcPct }}"
        )
        assertTrue(
            cmp.candidateResult.metrics.peakBoostMbar > cmp.baseResult.metrics.peakBoostMbar + 150.0,
            "N75-enabled candidate must build meaningfully more boost than 0% WGDC base: " +
                "${cmp.baseResult.metrics.peakBoostMbar} -> ${cmp.candidateResult.metrics.peakBoostMbar}"
        )
    }
}
