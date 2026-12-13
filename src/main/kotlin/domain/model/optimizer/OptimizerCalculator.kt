package domain.model.optimizer

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import domain.math.Index
import domain.math.MonotoneCubicInterpolator
import domain.math.map.Map3d
import domain.model.ldrpid.KfldimxAxisConflict
import domain.model.simulator.Me7Simulator
import domain.model.simulator.MechanicalLimitDetector
import domain.model.simulator.PidSimulator
import domain.model.simulator.SafetyModeDetector
import domain.model.simulator.TransientDetector
import domain.model.simulator.EnvironmentalCorrector
import domain.model.simulator.ThrottleBodyChecker
import kotlin.math.abs

/**
 * Suggestion engine that analyzes WOT logs and recommends corrections to
 * all maps in the LDRXN → actual_load signal chain.
 *
 * Integrates the ME7 simulation engine to predict ECU behavior from
 * calibration maps and compare against actual log data.
 *
 * @see domain.model.simulator.Me7Simulator
 * @see documentation/TECHNICAL_BREAKDOWN.md
 */
object OptimizerCalculator {

    /** Conversion factor: 1 mbar = 0.0145038 PSI */
    private const val MBAR_TO_PSI = 0.0145038

    /** Proportional WGDC step (% per mbar of boost error) for off-target cells in feed-forward KFLDRL optimization. */
    private const val FEED_FORWARD_ERROR_GAIN_PCT_PER_MBAR = 0.04

    /** Maximum single-iteration WGDC adjustment (%) for off-target cells in feed-forward KFLDRL optimization. */
    private const val FEED_FORWARD_MAX_STEP_PCT = 25.0

    /**
     * Strategy used by the Optimizer to tune ME7/MED17 boost control maps (KFLDRL & KFLDIMX).
     */
    enum class BoostControlMode {
        /**
         * Auto-detect from KFLDIMX structure:
         * - Uniform rows across RPM (NefMoto topic 12352 / repurposed pre-control) → [FEED_FORWARD_PRECONTROL]
         * - RPM-varying KFLDIMX (stock Bosch FR PID) → [BOSCH_LINEARIZED_PID]
         */
        AUTO,

        /**
         * Repurposed feed-forward pre-control (NefMoto topic 12352 / README Stage 3):
         * KFLDIMX maps requested boost (plsolr_w) → controller duty (ldtvr_w) uniformly across RPM,
         * and KFLDRL(nmot, ldtvr_w) is the 2D feed-forward WGDC table optimized from WOT logs.
         */
        FEED_FORWARD_PRECONTROL,

        /**
         * Stock Bosch Funktionsrahmen PID:
         * KFLDRL linearizes valve duty (ldtvr_w → ldtvm) from a controlled-duty sweep (LDRPID tab);
         * the Optimizer tunes KFLDIMX(nmot, plsolr_w) from steady-state tracking samples.
         */
        BOSCH_LINEARIZED_PID
    }

    /** Single row of relevant WOT data extracted from a log. */
    data class WotLogEntry(
        val rpm: Double,
        val requestedLoad: Double,      // rlsol_w
        val actualLoad: Double,         // rl_w (or rl)
        val requestedMap: Double,       // pssol_w (mbar absolute)
        val actualMap: Double,          // pvdks_w (mbar absolute)
        val barometricPressure: Double, // pus_w (mbar)
        val wgdc: Double,               // ldtvm (%)
        val throttleAngle: Double,      // wdkba
        val intakeAirTemp: Double = 20.0,         // tans (°C), default standard conditions
        val maxRequestedPressure: Double? = null,  // pvdxs_w (mbar) — max allowed pressure from KFLDHBN/BGRLMXS
        val gear: Int? = null,                     // gangi — selected gear
        val loggedRelativeRequest: Double? = null, // plsolr_w (hPa), when the log has it
        /** The logged rl_w, which [actualLoad] is unless the log also has rl. The chain's headline averages it. */
        val engineLoadRlW: Double = actualLoad,
        /** The logged column [actualLoad] was read from: "rl" when the log has it, else "rl_w". */
        val actualLoadSource: String = "rl_w",
        /** Logged timestamp in seconds when present (used by PidSimulator for real dt integration). */
        val timestampSec: Double? = null
    ) {
        /** plsolr_w, the relative boost setpoint (hPa): the logged value, else pssol_w - pus_w. */
        val relativeRequestedMbar: Double get() = loggedRelativeRequest ?: (requestedMap - barometricPressure)

        /** Actual relative boost pressure in PSI (above atmospheric). */
        val relativeBoostPsi: Double get() = (actualMap - barometricPressure) * MBAR_TO_PSI

        /** Whether boost is within tolerance of target (tracking, not spooling). */
        fun isTracking(toleranceMbar: Double = 50.0): Boolean =
            abs(requestedMap - actualMap) <= toleranceMbar

        /** Whether the boost ceiling (KFLDHBN/BGRLMXS) appears to be limiting. */
        val boostCeilingLimiting: Boolean get() {
            val maxP = maxRequestedPressure ?: return false
            return maxP > 0 && abs(requestedMap - maxP) < 20.0
        }
    }

    /** Complete result bundle from the optimizer. */
    /**
     * Unified MED17 WOT fueling, PFI split, ethanol/map-switch, and HPFP rail health summary
     * surfaced in the Optimizer Overview tab so tuners see boost + fueling + DI headroom in one pass.
     */
    data class Med17FuelingHealthSummary(
        val activeMapSwitch: Int?,
        val ethanolPercent: Double?,
        val maxDiOnTimeMs: Double?,
        val diOverSixMsCount: Int,
        val meanWotPfiSharePct: Double?,
        val meanWotStftPct: Double?,
        val meanWotLambdaError: Double?,
        val minHpfpBar: Double?,
        val hpfpDroopPct: Double?,
        val alerts: List<String>
    )

    fun summarizeMed17FuelingHealth(
        rawMed17Values: Map<Med17LogFileContract.Header, List<Double>>?,
        minThrottleAngle: Double = 80.0
    ): Med17FuelingHealthSummary? {
        if (rawMed17Values.isNullOrEmpty()) return null
        val rpmCol = rawMed17Values[Med17LogFileContract.Header.RPM_COLUMN_HEADER].orEmpty()
        val wdkCol = rawMed17Values[Med17LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER].orEmpty()
        val n = minOf(rpmCol.size, wdkCol.size)
        if (n == 0) return null

        val diCol = rawMed17Values[Med17LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER].orEmpty()
        val pfiCol = rawMed17Values[Med17LogFileContract.Header.PFI_SPLIT_FACTOR_HEADER].orEmpty()
        val stftCol = rawMed17Values[Med17LogFileContract.Header.STFT_MIXED_COLUMN_HEADER].orEmpty()
        val actLamCol = rawMed17Values[Med17LogFileContract.Header.WIDE_BAND_O2_HEADER].orEmpty()
        val reqLamCol = rawMed17Values[Med17LogFileContract.Header.REQUESTED_LAMBDA_HEADER].orEmpty()
        val hpfpCol = rawMed17Values[Med17LogFileContract.Header.FUEL_PRESSURE_DIRECT_HEADER].orEmpty()

        val diVals = mutableListOf<Double>()
        var diOverSix = 0
        val pfiVals = mutableListOf<Double>()
        val stftPcts = mutableListOf<Double>()
        val lamErrors = mutableListOf<Double>()
        val hpfpBars = mutableListOf<Double>()

        for (i in 0 until n) {
            if (!rpmCol[i].isFinite() || !wdkCol[i].isFinite() || wdkCol[i] < minThrottleAngle) continue
            diCol.getOrNull(i)?.takeIf { it.isFinite() && it > 0.05 && it < 40.0 }?.let { di ->
                diVals.add(di)
                if (di > 6.0) diOverSix++
            }
            pfiCol.getOrNull(i)?.takeIf { it.isFinite() && it >= 0.0 }?.let { raw ->
                val pct = if (raw <= 1.05) raw * 100.0 else raw.coerceIn(0.0, 100.0)
                pfiVals.add(pct)
            }
            stftCol.getOrNull(i)?.takeIf { it.isFinite() && it in 0.5..1.5 }?.let { mult ->
                stftPcts.add((mult - 1.0) * 100.0)
            }
            val act = actLamCol.getOrNull(i)
            val req = reqLamCol.getOrNull(i)
            if (act != null && req != null && act.isFinite() && req.isFinite() && act in 0.5..1.5 && req in 0.5..1.5) {
                lamErrors.add(act - req)
            }
            hpfpCol.getOrNull(i)?.takeIf { it.isFinite() && it > 5.0 }?.let { raw ->
                val bar = when {
                    raw in 5.0..40.0 -> raw * 10.0
                    raw > 1000.0 -> raw / 1000.0
                    else -> raw
                }
                if (bar in 30.0..400.0) hpfpBars.add(bar)
            }
        }

        val activeSwitch = domain.model.pfi.PfiShareCalculator.extractLoggedMapSwitch(rawMed17Values, minThrottleAngle)
        val ethanolPct = domain.model.pfi.PfiShareCalculator.extractLoggedEthanolPercent(rawMed17Values, minThrottleAngle)
        val maxDi = diVals.maxOrNull()
        val meanPfi = pfiVals.takeIf { it.isNotEmpty() }?.average()
        val meanStft = stftPcts.takeIf { it.isNotEmpty() }?.average()
        val meanLamErr = lamErrors.takeIf { it.isNotEmpty() }?.average()
        val minHpfp = hpfpBars.minOrNull()
        val maxHpfp = hpfpBars.maxOrNull()
        val hpfpDroop = if (minHpfp != null && maxHpfp != null && maxHpfp > 50.0) {
            ((maxHpfp - minHpfp) / maxHpfp * 100.0).coerceAtLeast(0.0)
        } else null

        if (activeSwitch == null && ethanolPct == null && maxDi == null && meanPfi == null &&
            meanStft == null && meanLamErr == null && minHpfp == null) {
            return null
        }

        val alerts = mutableListOf<String>()
        if (maxDi != null && maxDi > 6.0) {
            alerts.add(
                String.format(
                    java.util.Locale.ROOT,
                    "DI on-time peaked at %.2f ms (%d WOT samples > 6.0 ms DAZA HPFP ceiling) — open Dual Injection → Split Calculator to auto-tune PFI share.",
                    maxDi, diOverSix
                )
            )
        }
        if (hpfpDroop != null && hpfpDroop > 10.0 && minHpfp != null) {
            alerts.add(
                String.format(
                    java.util.Locale.ROOT,
                    "HPFP rail pressure drooped %.1f%% (min %.0f bar) — shift more fuel to PFI or check HPFP headroom.",
                    hpfpDroop, minHpfp
                )
            )
        }
        if (meanStft != null && abs(meanStft) > 4.0) {
            alerts.add(
                String.format(
                    java.util.Locale.ROOT,
                    "Mean WOT STFT is %+.1f%% — run Calibration → Fuel Trim (rk_w) to bring trims within ±3%%.",
                    meanStft
                )
            )
        }
        if (meanLamErr != null && meanLamErr > 0.03) {
            alerts.add(
                String.format(
                    java.util.Locale.ROOT,
                    "Wideband averaged %+.3f λ leaner than requested at WOT — verify fueling trims and injector headroom.",
                    meanLamErr
                )
            )
        }

        return Med17FuelingHealthSummary(
            activeMapSwitch = activeSwitch,
            ethanolPercent = ethanolPct,
            maxDiOnTimeMs = maxDi,
            diOverSixMsCount = diOverSix,
            meanWotPfiSharePct = meanPfi,
            meanWotStftPct = meanStft,
            meanWotLambdaError = meanLamErr,
            minHpfpBar = minHpfp,
            hpfpDroopPct = hpfpDroop,
            alerts = alerts
        )
    }

    data class OptimizerResult(
        val suggestedKfldrl: Map3d?,
        val suggestedKfldimx: Map3d?,
        val kfpbrkMultipliers: Map3d?,
        val pressureErrors: List<Pair<Double, Double>>,
        val loadErrors: List<Pair<Double, Double>>,
        val warnings: List<String>,
        val wotEntries: List<WotLogEntry>,
        // Simulation engine results
        val simulationResults: List<Me7Simulator.SimulationResult> = emptyList(),
        val mechanicalLimits: MechanicalLimitDetector.MechanicalLimits = MechanicalLimitDetector.MechanicalLimits(),
        val simulatedPressureSeries: List<Pair<Double, Double>> = emptyList(),
        val simulatedLoadSeries: List<Pair<Double, Double>> = emptyList(),
        // Chain diagnosis (v2)
        val chainDiagnosis: ChainDiagnosis = ChainDiagnosis(),
        // v3: Full auto-calibration output
        val suggestedMaps: SuggestedMaps = SuggestedMaps(),
        val perRpmAnalysis: Map<String, List<RpmBreakpointAnalysis>> = emptyMap(),
        val prediction: PredictionResult? = null,
        val logSummaries: List<LogSummary> = emptyList(),
        // v4: Advanced analysis
        val pulls: List<PullSegmenter.WotPull> = emptyList(),
        val pullConsistency: Map<Int, String> = emptyMap(),
        val safetyModes: SafetyModeDetector.SafetyModeResult? = null,
        val transients: TransientDetector.TransientResult? = null,
        val environmental: EnvironmentalCorrector.EnvironmentalSummary? = null,
        val throttleCheck: ThrottleBodyChecker.ThrottleCheckResult? = null,
        val convergenceHistory: IterativeConvergence.ConvergenceHistory? = null,
        val kfurlSolverResult: KfurlSolver.SolverResult? = null,
        val pidSimulation: PidSimulator.PidSimulationResult? = null,
        val pidOptimization: PidGainOptimizer.PidOptimizationResult? = null,
        /** MED17: unified fueling / DI on-time / PFI share / HPFP health summary from WOT logs. */
        val med17FuelingHealth: Med17FuelingHealthSummary? = null,
        // v6: KFPRG solver
        val kfprgSolverResult: KfprgSolver.SolverResult? = null,
        /** Why no KFLDRL is suggested, when the configured KFLDRL cannot be calibrated from these logs. */
        val kfldrlRefusal: String? = null,
        /** Effective boost control strategy used for this analysis ([BoostControlMode.FEED_FORWARD_PRECONTROL] or [BoostControlMode.BOSCH_LINEARIZED_PID]). */
        val boostControlMode: BoostControlMode = BoostControlMode.BOSCH_LINEARIZED_PID,
        /** Strategy auto-detected from the BIN's KFLDIMX structure. */
        val detectedBoostControlMode: BoostControlMode = BoostControlMode.BOSCH_LINEARIZED_PID,
        /** Informational note explaining why KFLDIMX was kept unchanged (e.g., Feed-Forward Pre-Control mode or 0% WGDC logs). */
        val kfldimxNote: String? = null,
        /** MED17: which measured pressure the logs' actual boost came from. */
        val boostChannel: String? = null,
        /** LDRXN the analysis judged the logs against (%). */
        val ldrxnTarget: Double = 191.0,
        /** MAP tolerance the analysis judged MED17 boost tracking by (mbar). */
        val toleranceMbar: Double = 30.0,
        /**
         * #317: the other definition of KFLDIMX's load axis whose scale this result was binned and is to be
         * written on, or null for KFLDIMX's own axis. A KFLDIMX write encodes through [scaledKfldimx] of this.
         */
        val kfldimxAxis: KfldimxAxisConflict? = null
    )

    // ── Helpers ────────────────────────────────────────────────────────

    data class FilteredLogData(
        val wotEntries: List<WotLogEntry>,
        val mafValues: List<Double>?,
        val injectorOnTimes: List<Double>?,
        val wotRpms: List<Double>?,
        val mafVoltages: List<Double>?
    )

    fun filterWotEntriesWithOptionalData(
        values: Map<Me7LogFileContract.Header, List<Double>>,
        minThrottleAngle: Double = 80.0
    ): FilteredLogData {
        val emptyResult = FilteredLogData(emptyList(), null, null, null, null)
        val rpms = values[Me7LogFileContract.Header.RPM_COLUMN_HEADER] ?: return emptyResult
        val requestedLoads = values[Me7LogFileContract.Header.REQUESTED_LOAD_HEADER] ?: return emptyResult
        val actualLoads = values[Me7LogFileContract.Header.ENGINE_LOAD_HEADER] ?: return emptyResult
        val requestedMaps = values[Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER] ?: return emptyResult
        val actualMaps = values[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER] ?: return emptyResult
        val wgdcs = values[Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER] ?: return emptyResult
        val throttleAngles = values[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER] ?: return emptyResult
        val baroPressures = values[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER] ?: return emptyResult

        val altLoads = values[Me7LogFileContract.Header.ACTUAL_LOAD_HEADER]
        // ME7's 8-bit `rl` clips hard at 255 * 0.75 = 191.25%. On extreme 5120 / big-turbo builds
        // (5120-halved baro or 16-bit `rl_w` climbing above 275%), automatically switch to 16-bit `rl_w`
        // so VE/boost analysis sees true engine load while preserving the `rl` contract on classic logs.
        val is5120Baro = domain.model.me7.Hack5120Mode.detectHintFromBaro(baroPressures) != null
        val altSaturated = altLoads != null && altLoads.size == rpms.size &&
            actualLoads.indices.any { i ->
                throttleAngles[i] >= minThrottleAngle &&
                    altLoads[i] >= 190.5 &&
                    (actualLoads[i] > 275.0 || (is5120Baro && actualLoads[i] > altLoads[i] + 5.0))
            }
        val useAltLoads = altLoads != null && altLoads.size == rpms.size && !altSaturated

        val allMafValues = values[Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER]
        val hasMaf = allMafValues != null && allMafValues.size == rpms.size
        val allInjectorTimes = values[Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER]
        val hasInjector = allInjectorTimes != null && allInjectorTimes.size == rpms.size
        val allMafVoltages = values[Me7LogFileContract.Header.MAF_VOLTAGE_HEADER]
        val hasMafVoltage = allMafVoltages != null && allMafVoltages.size == rpms.size

        // Optional enrichment signals for enhanced diagnostics
        val allTimestamps = values[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]
        val hasTimestamps = allTimestamps != null && allTimestamps.size == rpms.size
        val allIntakeTemps = values[Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER]
        val hasIntakeTemp = allIntakeTemps != null && allIntakeTemps.size == rpms.size
        val allMaxPressures = values[Me7LogFileContract.Header.REQUESTED_PRESSURE_MAX_HEADER]
        val hasMaxPressure = allMaxPressures != null && allMaxPressures.size == rpms.size
        val allGears = values[Me7LogFileContract.Header.SELECTED_GEAR_HEADER]
        val hasGear = allGears != null && allGears.size == rpms.size
        val allRelativeRequests = values[Me7LogFileContract.Header.RELATIVE_REQUESTED_PRESSURE_HEADER]
        val hasRelativeRequest = allRelativeRequests != null && allRelativeRequests.size == rpms.size

        val entries = mutableListOf<WotLogEntry>()
        val wotMaf = if (hasMaf) mutableListOf<Double>() else null
        val wotInjector = if (hasInjector) mutableListOf<Double>() else null
        val wotRpms = if (hasInjector) mutableListOf<Double>() else null
        val wotMafVoltages = if (hasMafVoltage) mutableListOf<Double>() else null

        for (i in rpms.indices) {
            if (throttleAngles[i] >= minThrottleAngle) {
                val iatVal = if (hasIntakeTemp) allIntakeTemps!![i].takeIf { it.isFinite() } ?: 20.0 else 20.0
                val maxPVal = if (hasMaxPressure) allMaxPressures!![i].takeIf { it.isFinite() && it > 0.0 } else null
                val gearVal = if (hasGear) allGears!![i].takeIf { it.isFinite() && it >= 1.0 }?.toInt() else null
                val tsVal = if (hasTimestamps) allTimestamps!![i].takeIf { it.isFinite() } else null
                entries.add(
                    WotLogEntry(
                        rpm = rpms[i],
                        requestedLoad = requestedLoads[i],
                        actualLoad = if (useAltLoads) altLoads!![i] else actualLoads[i],
                        requestedMap = requestedMaps[i],
                        actualMap = actualMaps[i],
                        barometricPressure = baroPressures[i],
                        wgdc = wgdcs[i],
                        throttleAngle = throttleAngles[i],
                        intakeAirTemp = iatVal,
                        maxRequestedPressure = maxPVal,
                        gear = gearVal,
                        loggedRelativeRequest = if (hasRelativeRequest) allRelativeRequests!![i].takeUnless { it.isNaN() } else null,
                        engineLoadRlW = actualLoads[i],
                        actualLoadSource = if (useAltLoads) Me7LogFileContract.ACTUAL_LOAD_LABEL else Me7LogFileContract.ENGINE_LOAD_LABEL,
                        timestampSec = tsVal
                    )
                )
                wotMaf?.add(allMafValues!![i])
                wotInjector?.add(allInjectorTimes!![i])
                wotRpms?.add(rpms[i])
                wotMafVoltages?.add(allMafVoltages!![i])
            }
        }

        return FilteredLogData(entries, wotMaf, wotInjector, wotRpms, wotMafVoltages)
    }

    fun filterWotEntries(
        values: Map<Me7LogFileContract.Header, List<Double>>,
        minThrottleAngle: Double = 80.0
    ): List<WotLogEntry> {
        return filterWotEntriesWithOptionalData(values, minThrottleAngle).wotEntries
    }

    // ── Phase 1 : Boost Control (KFLDRL + KFLDIMX) with MapDelta ──────

    const val KFLDRL_DUTY_AXIS_REFUSAL =
        "No KFLDRL suggestion: its x axis is the controller duty ldtvr_w (%), not boost pressure. " +
            "The Funktionsrahmen calibrates KFLDRL from a controlled-duty dyno sweep (CWMDAPP, pvdkds " +
            "over ldtvm, 0 % to 95 %), which closed-loop WOT logs do not contain."

    const val KFLDIMX_FEED_FORWARD_NOTE =
        "Feed-Forward Pre-Control mode: KFLDIMX acts as the fixed requested-boost (plsolr_w) → " +
            "controller-duty (ldtvr_w) coordinate map and is kept unchanged. Boost corrections are written to KFLDRL."

    const val KFLDIMX_ZERO_WGDC_NOTE =
        "No KFLDIMX suggestion: logged WGDC stayed near 0% (zeroed KFLDRL or external boost control) — " +
            "overwriting KFLDIMX with 0% would disable PID I-term authority."

    /**
     * Auto-detect whether this BIN uses repurposed Feed-Forward Pre-Control (NefMoto topic 12352:
     * KFLDIMX rows are uniform across RPM so KFLDIMX maps plsolr_w → ldtvr_w and KFLDRL acts as the
     * 2D feed-forward WGDC map) or stock Bosch Linearized PID (RPM-varying KFLDIMX).
     */
    fun detectBoostControlMode(kfldimxMap: Map3d?, kfldrlMap: Map3d?): BoostControlMode {
        if (kfldrlMap == null || kfldimxMap == null) return BoostControlMode.BOSCH_LINEARIZED_PID
        val z = kfldimxMap.zAxis
        if (z.size < 2) return BoostControlMode.BOSCH_LINEARIZED_PID
        val cols = z[0].size
        if (cols < 2 || z.any { it.size != cols }) return BoostControlMode.BOSCH_LINEARIZED_PID

        val colMeans = DoubleArray(cols)
        for (c in 0 until cols) {
            var minV = Double.POSITIVE_INFINITY
            var maxV = Double.NEGATIVE_INFINITY
            var sum = 0.0
            var count = 0
            for (r in z.indices) {
                val v = z[r][c]
                if (!v.isFinite()) return BoostControlMode.BOSCH_LINEARIZED_PID
                if (v < minV) minV = v
                if (v > maxV) maxV = v
                sum += v
                count++
            }
            if (count == 0 || (maxV - minV) > 1.0) return BoostControlMode.BOSCH_LINEARIZED_PID
            colMeans[c] = sum / count
        }
        // Must span a meaningful duty range across boost breakpoints (not an all-flat/all-zero table)
        val dutySpan = colMeans.last() - colMeans.first()
        val nonDecreasing = (1 until cols).all { colMeans[it] >= colMeans[it - 1] - 0.5 }
        return if (dutySpan >= 5.0 && nonDecreasing) {
            BoostControlMode.FEED_FORWARD_PRECONTROL
        } else {
            BoostControlMode.BOSCH_LINEARIZED_PID
        }
    }

    /**
     * Resolve the effective boost control strategy ([BoostControlMode.FEED_FORWARD_PRECONTROL] or
     * [BoostControlMode.BOSCH_LINEARIZED_PID]) from a user selection and the available maps.
     */
    fun resolveBoostControlMode(
        requested: BoostControlMode,
        kfldimxMap: Map3d?,
        kfldrlMap: Map3d?
    ): BoostControlMode = when (requested) {
        BoostControlMode.AUTO -> detectBoostControlMode(kfldimxMap, kfldrlMap)
        BoostControlMode.FEED_FORWARD_PRECONTROL ->
            if (kfldrlMap != null && kfldimxMap != null) BoostControlMode.FEED_FORWARD_PRECONTROL
            else BoostControlMode.BOSCH_LINEARIZED_PID
        BoostControlMode.BOSCH_LINEARIZED_PID -> BoostControlMode.BOSCH_LINEARIZED_PID
    }

    /**
     * Bilinear 2D lookup on [map] at ([rpm] on yAxis, [xVal] on xAxis), clamped to axis bounds.
     */
    fun lookupMap2d(map: Map3d, rpm: Double, xVal: Double): Double {
        if (map.yAxis.isEmpty() || map.xAxis.isEmpty() || map.zAxis.isEmpty()) return 0.0
        val (r0, r1, rt) = bracketAxis(map.yAxis, rpm)
        val (c0, c1, ct) = bracketAxis(map.xAxis, xVal)
        val v00 = map.zAxis[r0][c0]
        val v01 = map.zAxis[r0][c1]
        val v10 = map.zAxis[r1][c0]
        val v11 = map.zAxis[r1][c1]
        val top = v00 + ct * (v01 - v00)
        val bot = v10 + ct * (v11 - v10)
        return top + rt * (bot - top)
    }

    private fun bracketAxis(axis: Array<Double>, value: Double): Triple<Int, Int, Double> {
        if (axis.size == 1 || value <= axis.first()) return Triple(0, 0, 0.0)
        if (value >= axis.last()) return Triple(axis.lastIndex, axis.lastIndex, 0.0)
        for (i in 0 until axis.lastIndex) {
            val a = axis[i]
            val b = axis[i + 1]
            if (value in a..b) {
                val span = b - a
                val t = if (span > 1e-9) (value - a) / span else 0.0
                return Triple(i, i + 1, t)
            }
        }
        return Triple(axis.lastIndex, axis.lastIndex, 0.0)
    }

    /**
     * Suggest KFLDRL feed-forward corrections by mapping each WOT sample's requested boost
     * (`plsolr_w`, hPa) through `KFLDIMX(nmot, plsolr_w)` → controller duty `ldtvr_w` (%), which
     * is KFLDRL's true X-axis in ME7/MED17.
     *
     * For each `(rpmIdx, dutyIdx)` bin:
     * - Tracking samples (`|actual - requested| <= toleranceMbar`) supply the exact steady-state
     *   WGDC (`ldtvm`) needed to hold target boost.
     * - Bins with only off-target samples take a bounded proportional WGDC step
     *   (`±0.04 %/mbar`, clamped to `±25%` per iteration and `[0, 95]%`) in the direction of the
     *   boost error, so even a zeroed KFLDRL or underboosting pull converges safely without jumping
     *   straight to 95%.
     * - Column 0 (`ldtvr_w ≈ 0%`) is preserved at 0% when already 0%, and unmeasured columns to
     *   the right of measured cells enforce non-decreasing monotonicity.
     */
    fun suggestKfldrlFeedForwardDelta(
        wotEntries: List<WotLogEntry>,
        kfldrlMap: Map3d,
        kfldimxMap: Map3d,
        toleranceMbar: Double = 30.0
    ): MapDelta {
        val rpmAxis = kfldrlMap.yAxis
        val dutyAxis = kfldrlMap.xAxis
        val rows = rpmAxis.size
        val cols = dutyAxis.size
        val suggested = Array(rows) { r -> Array(cols) { c -> kfldrlMap.zAxis[r][c] } }
        val sampleCounts = Array(rows) { IntArray(cols) }

        val trackingSum = Array(rows) { DoubleArray(cols) }
        val trackingCount = Array(rows) { IntArray(cols) }
        val offTargetSum = Array(rows) { DoubleArray(cols) }
        val offTargetCount = Array(rows) { IntArray(cols) }

        val boostEntries = wotEntries.filter { it.relativeBoostPsi > 0.0 }

        for (entry in boostEntries) {
            val ldtvr = lookupMap2d(kfldimxMap, entry.rpm, entry.relativeRequestedMbar).coerceIn(0.0, 100.0)
            val rpmIdx = Index.getInsertIndex(rpmAxis.toList(), entry.rpm)
            val dutyIdx = Index.getInsertIndex(dutyAxis.toList(), ldtvr)
            // Keep 0% controller duty anchored to wastegate spring when already 0%
            if (dutyAxis[dutyIdx] <= 0.5 && kfldrlMap.zAxis[rpmIdx][dutyIdx] <= 0.5) continue

            val errorMbar = entry.requestedMap - entry.actualMap
            if (abs(errorMbar) <= toleranceMbar) {
                trackingSum[rpmIdx][dutyIdx] += entry.wgdc.coerceIn(0.0, 95.0)
                trackingCount[rpmIdx][dutyIdx]++
            } else {
                val step = (errorMbar * FEED_FORWARD_ERROR_GAIN_PCT_PER_MBAR)
                    .coerceIn(-FEED_FORWARD_MAX_STEP_PCT, FEED_FORWARD_MAX_STEP_PCT)
                val targetWgdc = (entry.wgdc + step).coerceIn(0.0, 95.0)
                offTargetSum[rpmIdx][dutyIdx] += targetWgdc
                offTargetCount[rpmIdx][dutyIdx]++
            }
            sampleCounts[rpmIdx][dutyIdx]++
        }

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                suggested[r][c] = when {
                    trackingCount[r][c] > 0 -> trackingSum[r][c] / trackingCount[r][c]
                    offTargetCount[r][c] > 0 -> offTargetSum[r][c] / offTargetCount[r][c]
                    else -> kfldrlMap.zAxis[r][c]
                }
            }

            // Enforce non-decreasing monotonicity across measured columns before cubic smoothing
            val measured = (0 until cols).filter { sampleCounts[r][it] > 0 }
            for (k in 1 until measured.size) {
                val prev = measured[k - 1]
                val cur = measured[k]
                if (suggested[r][cur] < suggested[r][prev]) {
                    suggested[r][cur] = suggested[r][prev]
                }
            }

            if (measured.size >= 3) {
                val knownX = measured.map { dutyAxis[it] }.toDoubleArray()
                val knownY = measured.map { suggested[r][it] }.toDoubleArray()
                for (c in measured) {
                    suggested[r][c] = MonotoneCubicInterpolator.interpolate(knownX, knownY, dutyAxis[c]).coerceIn(0.0, 95.0)
                }
            }

            // Propagate monotonicity rightward into unmeasured high-duty columns after the first measured cell
            val firstMeasured = measured.firstOrNull()
            if (firstMeasured != null) {
                for (c in (firstMeasured + 1) until cols) {
                    if (sampleCounts[r][c] == 0 && suggested[r][c] < suggested[r][c - 1]) {
                        suggested[r][c] = suggested[r][c - 1]
                    }
                }
            }
        }

        val suggestedMap = Map3d(dutyAxis, rpmAxis, suggested)
        return MapDelta.build("KFLDRL", kfldrlMap, suggestedMap, sampleCounts)
    }

    /** Whether boosted WOT log samples stayed near 0% WGDC (zeroed KFLDRL during logging or external boost control). */
    private fun isZeroWgdcCondition(wotEntries: List<WotLogEntry>): Boolean {
        val boostEntries = wotEntries.filter { it.relativeBoostPsi > 0.0 }
        if (boostEntries.size < 10) return false
        val zeroCount = boostEntries.count { it.wgdc <= 0.5 }
        return zeroCount.toDouble() / boostEntries.size >= 0.90
    }

    /**
     * KFLDRL's x axis is the controller duty ldtvr_w (LDRPID block diagram: KFLDRL (SNM16LDUW, STV10LDSW)
     * fed by ldtvr_w, me7-raw.txt:143465-143472), whatever the XDF labels the axis (#174), so KFLDRL
     * cannot be suggested from boost pressure (ME7 Funktionsrahmen, me7-raw.txt:144358-144359):
     * "Dies wird mit dem Kennfeld KFLDRL erreicht, welches ein vom Regler eingehendes Tastverhältnis
     * über eine entgegengesetzt applizierte Nichtlinearität so transformiert, daß aus Reglersicht die
     * Regelstrecke linear erscheint." Its calibration (APP LDRPID 25.10, :144430-144442) is a dyno run
     * with the duty steered by CWMDAPP at fully open throttle beyond maximum boost: pvdkds = f(ldtvm),
     * a line through the 0 % and 95 % points, and the ldtvm read at each grid duty goes into KFLDRL.
     */

    /**
     * Suggest KFLDRL corrections and return a MapDelta with per-cell confidence.
     */
    fun suggestKfldrlDelta(
        wotEntries: List<WotLogEntry>,
        kfldrlMap: Map3d,
        toleranceMbar: Double = 30.0
    ): MapDelta {
        val rpmAxis = kfldrlMap.yAxis
        val pressureAxis = kfldrlMap.xAxis
        val suggested = Array(rpmAxis.size) { Array(pressureAxis.size) { 0.0 } }
        val sampleCounts = Array(rpmAxis.size) { IntArray(pressureAxis.size) }

        val wgdcSum = Array(rpmAxis.size) { DoubleArray(pressureAxis.size) }

        val boostEntries = wotEntries.filter { it.relativeBoostPsi > 0 }

        for (entry in boostEntries) {
            val rpmIdx = Index.getInsertIndex(rpmAxis.toList(), entry.rpm)
            val pressureIdx = Index.getInsertIndex(pressureAxis.toList(), entry.relativeBoostPsi)

            wgdcSum[rpmIdx][pressureIdx] += entry.wgdc
            sampleCounts[rpmIdx][pressureIdx]++
        }

        for (rpmIdx in rpmAxis.indices) {
            // Compute raw averages for bins with data
            for (pIdx in pressureAxis.indices) {
                if (sampleCounts[rpmIdx][pIdx] > 0) {
                    suggested[rpmIdx][pIdx] = wgdcSum[rpmIdx][pIdx] / sampleCounts[rpmIdx][pIdx]
                } else {
                    suggested[rpmIdx][pIdx] = kfldrlMap.zAxis[rpmIdx][pIdx]
                }
            }

            // Apply monotone cubic smoothing across measured bins
            val measuredIndices = pressureAxis.indices.filter { sampleCounts[rpmIdx][it] > 0 }
            if (measuredIndices.size >= 3) {
                val knownX = measuredIndices.map { pressureAxis[it] }.toDoubleArray()
                val knownY = measuredIndices.map { suggested[rpmIdx][it] }.toDoubleArray()
                for (pIdx in pressureAxis.indices) {
                    if (sampleCounts[rpmIdx][pIdx] > 0) {
                        // Re-evaluate measured bins through smooth curve
                        suggested[rpmIdx][pIdx] = MonotoneCubicInterpolator.interpolate(knownX, knownY, pressureAxis[pIdx])
                    }
                }
            }

            // Enforce monotonicity for unmeasured bins
            for (pIdx in 1 until pressureAxis.size) {
                if (suggested[rpmIdx][pIdx] < suggested[rpmIdx][pIdx - 1] && sampleCounts[rpmIdx][pIdx] == 0) {
                    suggested[rpmIdx][pIdx] = suggested[rpmIdx][pIdx - 1]
                }
            }
        }

        val suggestedMap = Map3d(pressureAxis, rpmAxis, suggested)
        return MapDelta.build("KFLDRL", kfldrlMap, suggestedMap, sampleCounts)
    }

    /**
     * Legacy suggestKfldrl that returns just the Map3d.
     */
    fun suggestKfldrl(
        wotEntries: List<WotLogEntry>,
        kfldrlMap: Map3d,
        toleranceMbar: Double = 30.0,
        rpmTolerance: Double = 200.0
    ): Map3d {
        return suggestKfldrlDelta(wotEntries, kfldrlMap, toleranceMbar).suggested
    }

    /**
     * Suggest KFLDIMX from steady-state (on-target) WGDC data.
     *
     * H3: FR reference (me7-raw.txt): "KFLDIMX: mit den stationären Tastverhältniswerten beschreiben"
     * (populate with steady-state duty cycle values). On a WOT pull, I is maxed out due to
     * integrator windup, so it simply follows IMX.
     *
     * Algorithm:
     * 1. Filter WOT entries where boost is on-target (|actual - requested| < tolerance) — these
     *    represent steady-state conditions where the PID I-term has converged to the WGDC needed.
     * 2. For each (RPM, pressure) bin, the max observed WGDC IS the steady-state I-limiter value.
     * 3. Add configurable overhead margin (default 5%, matching FR LDDIMXN typical range of 3-15%).
     * 4. A bin without steady-state data takes the KFLDRL suggestion plus overhead; without a KFLDRL
     *    suggestion it keeps its current value.
     *
     * M2 dependency: Uses spool vs tracking classification — only TRACKING samples inform KFLDIMX.
     */
    fun suggestKfldimxDelta(
        wotEntries: List<WotLogEntry>,
        suggestedKfldrlDelta: MapDelta?,
        kfldimxMap: Map3d,
        overheadPercent: Double = 8.0,
        trackingToleranceMbar: Double = 50.0,
        @Suppress("UNUSED_PARAMETER") kfldimxXUnit: String = "hPa", // ignored (#174): the axis is plsolr_w in hPa
        currentKfldrl: Map3d? = null,
        invertThroughKfldrl: Boolean = false
    ): MapDelta {
        val suggestedKfldrl = suggestedKfldrlDelta?.suggested
        val sampleCounts = Array(kfldimxMap.yAxis.size) { IntArray(kfldimxMap.xAxis.size) }

        // Separate on-target (tracking) entries from spool-up entries
        val trackingEntries = wotEntries.filter { it.isTracking(trackingToleranceMbar) && it.relativeBoostPsi > 0 }
        val hasEnoughTrackingData = trackingEntries.size >= 10

        val suggestedZ: Array<Array<Double>>

        if (hasEnoughTrackingData) {
            val steadyStateWgdc = Array(kfldimxMap.yAxis.size) { DoubleArray(kfldimxMap.xAxis.size) }
            val steadyCounts = Array(kfldimxMap.yAxis.size) { IntArray(kfldimxMap.xAxis.size) }

            for (entry in trackingEntries) {
                val rpmIdx = Index.getInsertIndex(kfldimxMap.yAxis.toList(), entry.rpm)
                val pressureIdx = Index.getInsertIndex(kfldimxMap.xAxis.toList(), entry.relativeRequestedMbar)
                val dutyForImx = if (invertThroughKfldrl && currentKfldrl != null) {
                    invertKfldrlDuty(currentKfldrl, entry.rpm, entry.wgdc)
                } else {
                    entry.wgdc
                }
                if (dutyForImx > steadyStateWgdc[rpmIdx][pressureIdx]) {
                    steadyStateWgdc[rpmIdx][pressureIdx] = dutyForImx
                }
                steadyCounts[rpmIdx][pressureIdx]++
            }

            val margin = 1.0 + overheadPercent / 100.0
            suggestedZ = Array(kfldimxMap.yAxis.size) { rpmIdx ->
                Array(kfldimxMap.xAxis.size) { pIdx ->
                    sampleCounts[rpmIdx][pIdx] = steadyCounts[rpmIdx][pIdx]
                    if (steadyCounts[rpmIdx][pIdx] > 0) {
                        (steadyStateWgdc[rpmIdx][pIdx] * margin).coerceIn(0.0, 100.0)
                    } else {
                        // No steady-state data for this bin — fall back to KFLDRL method
                        val kfldrlVal = suggestedKfldrl
                            ?.let { interpolateKfldrlValue(it, kfldimxMap, rpmIdx, pIdx) } ?: 0.0
                        if (kfldrlVal > 0) kfldrlVal * margin else kfldimxMap.zAxis[rpmIdx][pIdx]
                    }
                }
            }
        } else {
            // Fallback: Legacy KFLDRL × overhead method (insufficient tracking data)
            val multiplier = 1.0 + overheadPercent / 100.0
            suggestedZ = Array(kfldimxMap.yAxis.size) { rpmIdx ->
                Array(kfldimxMap.xAxis.size) { pIdx ->
                    sampleCounts[rpmIdx][pIdx] = suggestedKfldrlDelta
                        ?.let { interpolateKfldrlSamples(it, kfldimxMap, rpmIdx, pIdx) } ?: 0
                    val kfldrlVal = suggestedKfldrl
                        ?.let { interpolateKfldrlValue(it, kfldimxMap, rpmIdx, pIdx) } ?: 0.0
                    if (kfldrlVal > 0) kfldrlVal * multiplier else kfldimxMap.zAxis[rpmIdx][pIdx]
                }
            }
        }

        val suggestedMap = Map3d(kfldimxMap.xAxis, kfldimxMap.yAxis, suggestedZ)
        return MapDelta.build("KFLDIMX", kfldimxMap, suggestedMap, sampleCounts)
    }

    /**
     * Invert post-linearization WGDC (ldtvm / tvldste_w) back through KFLDRL(rpm, ldtvr_w) -> ldtvm
     * to recover the pre-KFLDRL controller duty (ldtvr_w) that KFLDIMX actually clamps.
     */
    fun invertKfldrlDuty(kfldrl: Map3d, rpm: Double, measuredActuatorDuty: Double): Double {
        if (kfldrl.xAxis.size < 2 || kfldrl.yAxis.isEmpty() || kfldrl.zAxis.isEmpty()) return measuredActuatorDuty
        val rpmIdx = Index.getInsertIndex(kfldrl.yAxis.toList(), rpm).coerceIn(0, kfldrl.zAxis.lastIndex)
        val outRow = kfldrl.zAxis[rpmIdx]
        val inAxis = kfldrl.xAxis
        if (outRow.size != inAxis.size) return measuredActuatorDuty
        if (measuredActuatorDuty <= outRow.first()) return inAxis.first().coerceIn(0.0, 100.0)
        if (measuredActuatorDuty >= outRow.last()) return inAxis.last().coerceIn(0.0, 100.0)
        for (i in 0 until outRow.size - 1) {
            val y0 = outRow[i]
            val y1 = outRow[i + 1]
            if (y1 > y0 && measuredActuatorDuty in y0..y1) {
                val t = (measuredActuatorDuty - y0) / (y1 - y0)
                return (inAxis[i] + t * (inAxis[i + 1] - inAxis[i])).coerceIn(0.0, 100.0)
            }
        }
        return measuredActuatorDuty.coerceIn(0.0, 100.0)
    }

    /** Look up KFLDRL value for a KFLDIMX bin, handling axis mismatch. */
    private fun interpolateKfldrlValue(
        suggestedKfldrl: Map3d, kfldimxMap: Map3d, rpmIdx: Int, pIdx: Int
    ): Double {
        return if (kfldimxMap.yAxis.size == suggestedKfldrl.yAxis.size &&
            kfldimxMap.xAxis.size == suggestedKfldrl.xAxis.size
        ) {
            suggestedKfldrl.zAxis[rpmIdx][pIdx]
        } else {
            val kfldrlRpmIdx = Index.getInsertIndex(suggestedKfldrl.yAxis.toList(), kfldimxMap.yAxis[rpmIdx])
            val kfldrlPIdx = Index.getInsertIndex(suggestedKfldrl.xAxis.toList(),
                kfldimxMap.xAxis[pIdx] * MBAR_TO_PSI)
            suggestedKfldrl.zAxis[kfldrlRpmIdx][kfldrlPIdx]
        }
    }

    /** Look up KFLDRL sample count for a KFLDIMX bin, handling axis mismatch. */
    private fun interpolateKfldrlSamples(
        kfldrlDelta: MapDelta, kfldimxMap: Map3d, rpmIdx: Int, pIdx: Int
    ): Int {
        return if (kfldimxMap.yAxis.size == kfldrlDelta.suggested.yAxis.size &&
            kfldimxMap.xAxis.size == kfldrlDelta.suggested.xAxis.size
        ) {
            kfldrlDelta.sampleCounts[rpmIdx][pIdx]
        } else {
            val kfldrlRpmIdx = Index.getInsertIndex(kfldrlDelta.suggested.yAxis.toList(), kfldimxMap.yAxis[rpmIdx])
            val kfldrlPIdx = Index.getInsertIndex(kfldrlDelta.suggested.xAxis.toList(),
                kfldimxMap.xAxis[pIdx] * MBAR_TO_PSI)
            if (kfldrlRpmIdx < kfldrlDelta.sampleCounts.size &&
                kfldrlPIdx < kfldrlDelta.sampleCounts[0].size)
                kfldrlDelta.sampleCounts[kfldrlRpmIdx][kfldrlPIdx] else 0
        }
    }

    /**
     * Legacy suggestKfldimx that returns just the Map3d.
     */
    fun suggestKfldimx(
        suggestedKfldrl: Map3d,
        kfldimxMap: Map3d,
        overheadPercent: Double = 8.0,
        @Suppress("UNUSED_PARAMETER") kfldimxXUnit: String = "hPa" // ignored (#174)
    ): Map3d {
        val multiplier = 1.0 + overheadPercent / 100.0
        if (kfldimxMap.yAxis.size == suggestedKfldrl.yAxis.size &&
            kfldimxMap.xAxis.size == suggestedKfldrl.xAxis.size
        ) {
            val suggested = Array(kfldimxMap.yAxis.size) { rpmIdx ->
                Array(kfldimxMap.xAxis.size) { pIdx ->
                    val v = suggestedKfldrl.zAxis[rpmIdx][pIdx]
                    if (v > 0) v * multiplier else kfldimxMap.zAxis[rpmIdx][pIdx]
                }
            }
            return Map3d(kfldimxMap.xAxis, kfldimxMap.yAxis, suggested)
        }
        val suggested = Array(kfldimxMap.yAxis.size) { rpmIdx ->
            val kfldrlRpmIdx = Index.getInsertIndex(suggestedKfldrl.yAxis.toList(), kfldimxMap.yAxis[rpmIdx])
            Array(kfldimxMap.xAxis.size) { pIdx ->
                val pressurePsi = kfldimxMap.xAxis[pIdx] * MBAR_TO_PSI
                val kfldrlPIdx = Index.getInsertIndex(suggestedKfldrl.xAxis.toList(), pressurePsi)
                val v = suggestedKfldrl.zAxis[kfldrlRpmIdx][kfldrlPIdx]
                if (v > 0) v * multiplier else kfldimxMap.zAxis[rpmIdx][pIdx]
            }
        }
        return Map3d(kfldimxMap.xAxis, kfldimxMap.yAxis, suggested)
    }

    // ── Phase 2 : VE Model (KFPBRK) with MapDelta ─────────────────────

    /**
     * Suggest KFPBRK corrections and return a MapDelta with per-cell confidence.
     */
    fun suggestKfpbrkDelta(
        wotEntries: List<WotLogEntry>,
        kfpbrkMap: Map3d,
        toleranceMbar: Double = 30.0,
        rpmTolerance: Double = 200.0,
        simulationResults: List<Me7Simulator.SimulationResult>? = null
    ): MapDelta? {
        val rpmAxis = kfpbrkMap.yAxis
        val xAxis = kfpbrkMap.xAxis
        val suggested = Array(rpmAxis.size) { Array(xAxis.size) { 0.0 } }
        val sampleCounts = Array(rpmAxis.size) { IntArray(xAxis.size) }
        var hasData = false

        for (rpmIdx in rpmAxis.indices) {
            val rpmTarget = rpmAxis[rpmIdx]

            if (simulationResults != null) {
                val simValid = simulationResults.filter { sr ->
                    abs(sr.rpm - rpmTarget) < rpmTolerance &&
                        abs(sr.actualPvdks - sr.actualPssol) <= toleranceMbar &&
                        sr.actualRl > 0 &&
                        sr.kfpbrkCorrectionFactor.isFinite() &&
                        sr.kfpbrkCorrectionFactor > 0
                }

                if (simValid.isNotEmpty()) {
                    hasData = true
                    val avgCorrection = simValid.map { it.kfpbrkCorrectionFactor }.average()
                    val safeCorrection = if (avgCorrection.isFinite()) avgCorrection else 1.0
                    for (xIdx in xAxis.indices) {
                        suggested[rpmIdx][xIdx] = kfpbrkMap.zAxis[rpmIdx][xIdx] * safeCorrection
                        sampleCounts[rpmIdx][xIdx] = simValid.size
                    }
                    continue
                }
            }

            val valid = wotEntries.filter { e ->
                abs(e.rpm - rpmTarget) < rpmTolerance &&
                    abs(e.actualMap - e.requestedMap) <= toleranceMbar &&
                    e.actualLoad > 0
            }

            if (valid.isEmpty()) {
                for (xIdx in xAxis.indices) {
                    suggested[rpmIdx][xIdx] = kfpbrkMap.zAxis[rpmIdx][xIdx]
                }
                continue
            }

            hasData = true
            val avgRatio = valid.map { e -> e.requestedLoad / e.actualLoad }.average()
            val safeRatio = if (avgRatio.isFinite()) avgRatio else 1.0

            for (xIdx in xAxis.indices) {
                suggested[rpmIdx][xIdx] = kfpbrkMap.zAxis[rpmIdx][xIdx] * safeRatio
                sampleCounts[rpmIdx][xIdx] = valid.size
            }
        }

        if (!hasData) return null
        val suggestedMap = Map3d(xAxis, rpmAxis, suggested)
        return MapDelta.build("KFPBRK", kfpbrkMap, suggestedMap, sampleCounts)
    }

    /**
     * Legacy suggestKfpbrk that returns just the Map3d.
     */
    fun suggestKfpbrk(
        wotEntries: List<WotLogEntry>,
        kfpbrkMap: Map3d,
        toleranceMbar: Double = 30.0,
        rpmTolerance: Double = 200.0,
        simulationResults: List<Me7Simulator.SimulationResult>? = null
    ): Map3d? {
        return suggestKfpbrkDelta(wotEntries, kfpbrkMap, toleranceMbar, rpmTolerance, simulationResults)?.suggested
    }

    // ── Phase 2b : KFMIOP/KFMIRL Suggestions (Link 1 Fix) ──────────────

    /**
     * Suggest KFMIOP corrections for RPMs where the torque structure caps rlsol.
     *
     * KFMIOP maps (load%, RPM) → torque. If at a given RPM rlsol < LDRXN * 0.95,
     * the torque structure is limiting load. We scale the maximum torque output at
     * that RPM so that the load request can reach LDRXN.
     *
     * Algorithm: for each RPM row, find the peak torque value. If samples at that
     * RPM are torque-limited, compute the ratio (LDRXN / avg_rlsol) and scale
     * all torque cells in that row proportionally.
     */
    fun suggestKfmiopDelta(
        simulationResults: List<Me7Simulator.SimulationResult>,
        kfmiopMap: Map3d,
        ldrxnTarget: Double,
        rpmTolerance: Double = 250.0,
        maxEncodable: Double? = null
    ): MapDelta? =
        suggestKfmiopRows(simulationResults, kfmiopMap, ldrxnTarget, rpmTolerance, maxEncodable).delta

    private fun torqueRowAboveMaximum(rpm: Double, factor: Double, peak: Double, max: Double): String {
        val rpmText = if (rpm % 1.0 == 0.0) rpm.toLong().toString() else "%.2f".format(java.util.Locale.ROOT, rpm)
        return "WARNING: KFMIOP row $rpmText rpm left unchanged: the logs ask for x${"%.3f".format(java.util.Locale.ROOT, factor)}, " +
            "which would take its largest torque to ${"%.1f".format(java.util.Locale.ROOT, peak)} %, above the maximum encodable " +
            "${"%.3f".format(java.util.Locale.ROOT, max)} %. KFMIOP torque is normalised to MDNORM, which sets the torque scale: " +
            "check MDNORM, or rescale KFMIOP with the KFMIOP tool, then run the Optimizer again."
    }

    /** KFMIOP suggestion plus the rows it left as they are (see [suggestKfmiopRows]). */
    data class KfmiopSuggestion(val delta: MapDelta?, val leftUnchanged: List<String>)

    fun suggestKfmiopRows(
        simulationResults: List<Me7Simulator.SimulationResult>,
        kfmiopMap: Map3d,
        ldrxnTarget: Double,
        rpmTolerance: Double = 250.0,
        maxEncodable: Double? = null
    ): KfmiopSuggestion {
        val leftUnchanged = mutableListOf<String>()
        val rpmAxis = kfmiopMap.yAxis
        val xAxis = kfmiopMap.xAxis
        val suggested = Array(rpmAxis.size) { r -> Array(xAxis.size) { c -> kfmiopMap.zAxis[r][c] } }
        val sampleCounts = Array(rpmAxis.size) { IntArray(xAxis.size) }
        var hasChanges = false

        for (rpmIdx in rpmAxis.indices) {
            val rpmTarget = rpmAxis[rpmIdx]
            val nearBy = simulationResults.filter { abs(it.rpm - rpmTarget) < rpmTolerance }
            if (nearBy.isEmpty()) continue

            val capped = nearBy.filter { it.torqueLimited }
            if (capped.isEmpty()) {
                // Not torque-limited at this RPM — keep original values
                for (xIdx in xAxis.indices) {
                    sampleCounts[rpmIdx][xIdx] = nearBy.size
                }
                continue
            }

            // Compute scale factor: how much we need to expand the torque range
            val avgRlsol = capped.map { it.rlsol }.average()
            if (avgRlsol <= 0) continue

            // Scale so the peak torque supports LDRXN instead of just avgRlsol
            val scaleFactor = ldrxnTarget / avgRlsol
            // Safety cap: don't scale more than 30%
            val safeFactor = scaleFactor.coerceAtMost(1.30)

            val peak = kfmiopMap.zAxis[rpmIdx].maxOrNull() ?: 0.0
            if (safeFactor > 1.005 && maxEncodable != null && peak * safeFactor > maxEncodable + 1e-9) {
                // #170: the scaled row would pass the largest value the map stores. Never clamp (#145) and
                // never scale down to fit: the row stays as it is and the tuner is told why.
                leftUnchanged += torqueRowAboveMaximum(rpmTarget, safeFactor, peak * safeFactor, maxEncodable)
                for (xIdx in xAxis.indices) {
                    sampleCounts[rpmIdx][xIdx] = nearBy.size
                }
            } else if (safeFactor > 1.005) {
                hasChanges = true
                for (xIdx in xAxis.indices) {
                    suggested[rpmIdx][xIdx] = kfmiopMap.zAxis[rpmIdx][xIdx] * safeFactor
                    sampleCounts[rpmIdx][xIdx] = capped.size
                }
            } else {
                for (xIdx in xAxis.indices) {
                    sampleCounts[rpmIdx][xIdx] = nearBy.size
                }
            }
        }

        if (!hasChanges) return KfmiopSuggestion(null, leftUnchanged)
        val suggestedMap = Map3d(xAxis, rpmAxis, suggested)
        return KfmiopSuggestion(MapDelta.build("KFMIOP", kfmiopMap, suggestedMap, sampleCounts), leftUnchanged)
    }

    /**
     * Suggest KFMIRL as the inverse of the suggested KFMIOP.
     *
     * KFMIRL maps (torque, RPM) -> load %. The Funktionsrahmen has it "invers zum Kennfeld KFMIOP"
     * (me7-raw.txt:128517). It is built with [domain.model.kfmirl.KfmirlInverse], the inverse the KFMIRL
     * screen uses (#171): linear per torque segment, rows paired by rpm value, column 0 and the cells KFMIOP
     * carries no information for kept from the base KFMIRL.
     */
    fun suggestKfmirlDelta(
        suggestedKfmiop: Map3d,
        kfmirlMap: Map3d
    ): MapDelta {
        val inverse = domain.model.kfmirl.KfmirlInverse.calculate(suggestedKfmiop, kfmirlMap)
        // Sample counts: use uniform count since inverse is a mathematical operation
        val sampleCounts = Array(kfmirlMap.yAxis.size) { IntArray(kfmirlMap.xAxis.size) { 100 } }
        return MapDelta.build("KFMIRL", kfmirlMap, inverse, sampleCounts)
    }

    // ── Phase 3 : Intervention Check ──────────────────────────────────

    fun checkInterventions(
        wotEntries: List<WotLogEntry>,
        ldrxnTarget: Double,
        isMed17: Boolean = false
    ): List<String> {
        val warnings = mutableListOf<String>()
        if (wotEntries.isEmpty()) return warnings

        val capped = wotEntries.filter { e -> e.requestedLoad < ldrxnTarget * 0.95 }
        if (capped.isNotEmpty()) {
            val pct = capped.size.toDouble() / wotEntries.size * 100
            val avgRlsol = capped.map { it.requestedLoad }.average()

            // H1: Distinguish KFLDHBN (boost ceiling) from torque structure limiting
            // FR: rlmax_w = min(rlmxko_w, ldrlts_w, ldrlms_w)
            // When pvdxs_w ≈ pvds_w, the boost ceiling (KFLDHBN/BGRLMXS) is the limiter
            val ceilingLimited = capped.filter { it.boostCeilingLimiting }
            val ceilingPct = if (capped.isNotEmpty()) ceilingLimited.size.toDouble() / capped.size * 100 else 0.0

            if (ceilingPct > 50.0) {
                warnings.add(
                    "Boost Ceiling Limiting: pvdxs_w (max requested pressure) ≈ pvds_w (requested pressure) in " +
                        "${String.format(java.util.Locale.ROOT, "%.0f", ceilingPct)}% of load-limited samples. " +
                        "KFLDHBN / BGRLMXS is capping boost request, not the torque structure. " +
                        "Increase KFLDHBN pressure ratio limit (ME7) or check BGRLMXS paths (MED17)."
                )
            } else {
                warnings.add(
                    if (isMed17) {
                        "Torque Intervention Detected: rlsol is below target load (${ldrxnTarget.format()}%) " +
                            "in ${String.format(java.util.Locale.ROOT, "%.1f", pct)}% of WOT samples (avg rlsol = ${avgRlsol.format()}%). " +
                            "Check KFMIOP/KFMIRL, KLMDMXNMOT, or DS1 torque/load limits."
                    } else {
                        "Torque Intervention Detected: rlsol is below LDRXN target (${ldrxnTarget.format()}) " +
                            "in ${String.format(java.util.Locale.ROOT, "%.1f", pct)}% of WOT samples (avg rlsol = ${avgRlsol.format()}). " +
                            "Check KFMIOP / KFMIZUFIL to ensure torque requests support this load."
                    }
                )
                if (!isMed17 && pct > 5.0) {
                    warnings.add(
                        "INFO: MAF Scaling Check: >${String.format(java.util.Locale.ROOT, "%.0f", pct)}% torque intervention often " +
                            "indicates MAF/MLHFM underscaling rather than KFMIOP miscalibration. " +
                            "An underscaled MAF causes actual torque (mibas) to read low, widening the gap " +
                            "between requested and actual torque. Verify MLHFM scaling before adjusting KFMIOP."
                    )
                }
            }
        }

        val boostMissing = wotEntries.filter { e -> e.actualMap < e.requestedMap - 50 }
        if (boostMissing.size > wotEntries.size * 0.5) {
            val avgError = boostMissing.map { it.requestedMap - it.actualMap }.average()
            warnings.add(
                "Boost Target Not Reached: Actual pressure is below requested pressure by an average of " +
                    "${avgError.format()} mbar in ${String.format(java.util.Locale.ROOT, "%.1f", boostMissing.size.toDouble() / wotEntries.size * 100)}% " +
                    "of WOT samples. This may indicate a mechanical limitation (turbo spool, wastegate, boost leak) " +
                    "or incorrect KFLDRL base duty cycle."
            )
        }

        return warnings
    }

    // ── Chart data ────────────────────────────────────────────────────

    fun computePressureErrors(wotEntries: List<WotLogEntry>): List<Pair<Double, Double>> {
        return wotEntries.map { e -> Pair(e.rpm, e.requestedMap - e.actualMap) }
    }

    fun computeLoadErrors(wotEntries: List<WotLogEntry>): List<Pair<Double, Double>> {
        return wotEntries.filter { it.actualLoad > 0 }
            .map { e -> Pair(e.rpm, e.requestedLoad / e.actualLoad) }
    }

    // ── Per-RPM Breakpoint Analysis ───────────────────────────────────

    /**
     * Build per-RPM analysis for each chain link.
     */
    fun buildPerRpmAnalysis(
        simulationResults: List<Me7Simulator.SimulationResult>,
        rpmBreakpoints: Array<Double>?,
        rpmTolerance: Double = 250.0
    ): Map<String, List<RpmBreakpointAnalysis>> {
        if (simulationResults.isEmpty()) return emptyMap()

        // If no breakpoints provided, derive from data (500 RPM bins)
        val breakpoints = rpmBreakpoints ?: run {
            val minRpm = simulationResults.minOf { it.rpm }
            val maxRpm = simulationResults.maxOf { it.rpm }
            val step = 500.0
            val list = mutableListOf<Double>()
            var rpm = (minRpm / step).toInt() * step
            while (rpm <= maxRpm + step) {
                list.add(rpm)
                rpm += step
            }
            list.toTypedArray()
        }

        val link1 = mutableListOf<RpmBreakpointAnalysis>()
        val link2 = mutableListOf<RpmBreakpointAnalysis>()
        val link3 = mutableListOf<RpmBreakpointAnalysis>()
        val link4 = mutableListOf<RpmBreakpointAnalysis>()

        for (bp in breakpoints) {
            val nearBy = simulationResults.filter { abs(it.rpm - bp) < rpmTolerance }
            if (nearBy.isEmpty()) continue
            val count = nearBy.size
            val confidence = when {
                count < 5 -> MapDelta.Confidence.LOW
                count <= 20 -> MapDelta.Confidence.MEDIUM
                else -> MapDelta.Confidence.HIGH
            }

            // Link 1: torque headroom
            link1.add(RpmBreakpointAnalysis(
                rpm = bp,
                sampleCount = count,
                avgError = nearBy.map { it.torqueHeadroom }.average(),
                maxError = nearBy.maxOf { it.torqueHeadroom },
                correction = nearBy.count { it.torqueLimited }.toDouble() / count * 100,
                confidence = confidence
            ))

            // Link 2: pssol error
            val finiteErrors = nearBy.map { it.pssolError }.filter { it.isFinite() }
            link2.add(RpmBreakpointAnalysis(
                rpm = bp,
                sampleCount = count,
                avgError = if (finiteErrors.isNotEmpty()) finiteErrors.average() else 0.0,
                maxError = if (finiteErrors.isNotEmpty()) finiteErrors.maxOf { abs(it) } else 0.0,
                correction = if (finiteErrors.isNotEmpty()) finiteErrors.average() else 0.0,
                confidence = confidence
            ))

            // Link 3: boost error
            link3.add(RpmBreakpointAnalysis(
                rpm = bp,
                sampleCount = count,
                avgError = nearBy.map { it.boostError }.average(),
                maxError = nearBy.maxOf { it.boostError },
                correction = nearBy.map { it.kfldrlCorrection }.average(),
                confidence = confidence
            ))

            // Link 4: VE mismatch
            link4.add(RpmBreakpointAnalysis(
                rpm = bp,
                sampleCount = count,
                avgError = nearBy.map { (it.kfpbrkCorrectionFactor - 1.0) * 100 }.average(),
                maxError = nearBy.maxOf { abs(it.kfpbrkCorrectionFactor - 1.0) * 100 },
                correction = nearBy.map { it.kfpbrkCorrectionFactor }.average(),
                confidence = confidence
            ))
        }

        return mapOf(
            "Link 1" to link1,
            "Link 2" to link2,
            "Link 3" to link3,
            "Link 4" to link4
        )
    }

    // ── Prediction Engine ─────────────────────────────────────────────

    /**
     * Predict what logs will look like after applying the suggested corrections.
     *
     * For each WOT entry:
     * - Estimate corrected pvdks from KFLDRL correction
     * - Estimate corrected rl_w from KFPBRK correction
     * - Re-run chain diagnosis on predicted values
     */
    fun predictOutcome(
        wotEntries: List<WotLogEntry>,
        simulationResults: List<Me7Simulator.SimulationResult>,
        suggestedMaps: SuggestedMaps,
        calibration: Me7Simulator.CalibrationSet,
        kfurl: Double
    ): PredictionResult {
        if (wotEntries.isEmpty() || simulationResults.isEmpty()) {
            return PredictionResult(
                predictedPressureSeries = emptyList(),
                predictedLoadSeries = emptyList(),
                currentAvgLoadDeficit = 0.0,
                predictedAvgLoadDeficit = 0.0,
                currentAvgPressureError = 0.0,
                predictedAvgPressureError = 0.0,
                predictedChainHealth = ChainDiagnosis(),
                convergenceImprovement = 0.0
            )
        }

        val predictedPressure = mutableListOf<Pair<Double, Double>>()
        val predictedLoad = mutableListOf<Pair<Double, Double>>()
        val predictedResults = mutableListOf<Me7Simulator.SimulationResult>()

        for (i in simulationResults.indices) {
            val sim = simulationResults[i]
            val entry = wotEntries[i]

            val boostImprovement = when {
                suggestedMaps.kfldrl != null -> 0.80
                suggestedMaps.kfldimx != null && suggestedMaps.kfldimx.cellsModified > 0 -> 0.45
                else -> 0.0
            }
            val correctedBoostError = sim.boostError * (1.0 - boostImprovement)
            val predictedPvdks = sim.actualPssol - correctedBoostError

            // Estimate corrected rl_w:
            // If KFPBRK correction factor is X, after correction it should be ~1.0
            val veImprovement = if (suggestedMaps.kfpbrk != null) 0.85 else 0.0
            val correctedVeError = (sim.kfpbrkCorrectionFactor - 1.0) * (1.0 - veImprovement)
            val predictedRl = if (sim.simulatedRlFromPressure > 0) {
                // Compute what rl_w would be at the predicted pressure with corrected VE
                val op = Me7Simulator.OperatingPoint(rpm = entry.rpm, barometricPressure = entry.barometricPressure)
                val rlAtPredictedPressure = Me7Simulator.computeRlFromPressure(
                    pressure = predictedPvdks, op = op, kfurl = kfurl,
                    previousPressure = entry.barometricPressure
                )
                rlAtPredictedPressure * (1.0 + correctedVeError)
            } else sim.actualRl

            predictedPressure.add(Pair(entry.rpm, predictedPvdks))
            predictedLoad.add(Pair(entry.rpm, predictedRl))

            // Build a predicted simulation result for chain diagnosis
            val predTorqueLimited = entry.requestedLoad < calibration.ldrxn * 0.95
                && entry.rpm >= 3500.0
            val predPssolError = sim.pssolError // PLSOL model doesn't change
            val predBoostError = correctedBoostError
            val predKfpbrkCorr = 1.0 + correctedVeError

            predictedResults.add(sim.copy(
                actualPvdks = predictedPvdks,
                boostError = predBoostError,
                actualRl = predictedRl,
                kfpbrkCorrectionFactor = predKfpbrkCorr,
                dominantError = Me7Simulator.diagnoseChain(predTorqueLimited, predPssolError, predBoostError, predKfpbrkCorr),
                totalLoadDeficit = calibration.ldrxn - predictedRl
            ))
        }

        val currentAvgLoadDeficit = simulationResults.map { it.totalLoadDeficit }.average()
        val predictedAvgLoadDeficit = predictedResults.map { it.totalLoadDeficit }.average()
        val currentAvgPressureError = simulationResults.map { it.boostError }.average()
        val predictedAvgPressureError = predictedResults.map { it.boostError }.average()

        val predictedChainHealth = buildChainDiagnosis(predictedResults, calibration.ldrxn, kfurl)

        val currentTotalError = abs(currentAvgLoadDeficit) + abs(currentAvgPressureError) / 10.0
        val predictedTotalError = abs(predictedAvgLoadDeficit) + abs(predictedAvgPressureError) / 10.0
        val improvement = if (currentTotalError > 0) {
            (1.0 - predictedTotalError / currentTotalError) * 100.0
        } else 0.0

        return PredictionResult(
            predictedPressureSeries = predictedPressure,
            predictedLoadSeries = predictedLoad,
            currentAvgLoadDeficit = currentAvgLoadDeficit,
            predictedAvgLoadDeficit = predictedAvgLoadDeficit,
            currentAvgPressureError = currentAvgPressureError,
            predictedAvgPressureError = predictedAvgPressureError,
            predictedChainHealth = predictedChainHealth,
            convergenceImprovement = improvement.coerceIn(0.0, 100.0)
        )
    }

    /**
     * Simplified MED17 prediction: boost-only.
     *
     * For each WOT entry, estimates the boost error reduction if the suggested
     * KFLDRL is applied. No VE model simulation — only boost control chain.
     * Conservative 80% improvement factor accounts for PID dynamics.
     */
    fun predictMed17Outcome(
        wotEntries: List<WotLogEntry>,
        syntheticSimResults: List<Me7Simulator.SimulationResult>,
        suggestedMaps: SuggestedMaps,
        ldrxnTarget: Double,
        toleranceMbar: Double
    ): PredictionResult? {
        val hasBoostSuggestion = suggestedMaps.kfldrl != null ||
            (suggestedMaps.kfldimx != null && suggestedMaps.kfldimx.cellsModified > 0)
        val hasTorqueSuggestion = suggestedMaps.kfmiop != null && suggestedMaps.kfmiop.cellsModified > 0
        if (wotEntries.isEmpty() || (!hasBoostSuggestion && !hasTorqueSuggestion)) return null

        val boostImprovement = when {
            suggestedMaps.kfldrl != null -> 0.80
            suggestedMaps.kfldimx != null && suggestedMaps.kfldimx.cellsModified > 0 -> 0.45
            else -> 0.0
        }
        val predictedPressure = mutableListOf<Pair<Double, Double>>()
        val predictedLoad = mutableListOf<Pair<Double, Double>>()
        val predictedSimResults = mutableListOf<Me7Simulator.SimulationResult>()

        for (i in wotEntries.indices) {
            val entry = wotEntries[i]
            val sim = syntheticSimResults[i]

            // Boost error: requested - actual pressure
            val boostError = maxOf(entry.requestedMap - entry.actualMap, 0.0)
            val correctedBoostError = boostError * (1.0 - boostImprovement)
            val predictedPvdks = entry.actualMap + (boostError - correctedBoostError)

            predictedPressure.add(Pair(entry.rpm, predictedPvdks))
            // Load prediction: no VE model, so keep actual load but note improvement
            predictedLoad.add(Pair(entry.rpm, entry.actualLoad))

            val isCapped = entry.rpm >= 3500.0 && entry.requestedLoad < ldrxnTarget * 0.95
            predictedSimResults.add(sim.copy(
                actualPvdks = predictedPvdks,
                boostError = correctedBoostError,
                dominantError = when {
                    isCapped -> Me7Simulator.ErrorSource.TORQUE_CAPPED
                    correctedBoostError > toleranceMbar -> Me7Simulator.ErrorSource.BOOST_SHORTFALL
                    else -> Me7Simulator.ErrorSource.ON_TARGET
                },
                totalLoadDeficit = if (isCapped) ldrxnTarget - entry.requestedLoad else 0.0
            ))
        }

        val currentAvgPressureError = syntheticSimResults.map { it.boostError }.average()
        val predictedAvgPressureError = predictedSimResults.map { it.boostError }.average()
        // Load deficit stays the same for MED17 (no VE model to correct)
        val currentAvgLoadDeficit = syntheticSimResults.map { it.totalLoadDeficit }.average()
        val predictedAvgLoadDeficit = currentAvgLoadDeficit

        val predictedChainHealth = buildMed17ChainDiagnosis(
            wotEntries.mapIndexed { idx, entry ->
                // Create synthetic entries with predicted pressure for chain diagnosis
                entry.copy(actualMap = predictedPressure[idx].second)
            },
            ldrxnTarget, toleranceMbar
        )

        val currentTotalError = abs(currentAvgPressureError)
        val predictedTotalError = abs(predictedAvgPressureError)
        val improvement = if (currentTotalError > 0) {
            (1.0 - predictedTotalError / currentTotalError) * 100.0
        } else 0.0

        return PredictionResult(
            predictedPressureSeries = predictedPressure,
            predictedLoadSeries = predictedLoad,
            currentAvgLoadDeficit = currentAvgLoadDeficit,
            predictedAvgLoadDeficit = predictedAvgLoadDeficit,
            currentAvgPressureError = currentAvgPressureError,
            predictedAvgPressureError = predictedAvgPressureError,
            predictedChainHealth = predictedChainHealth,
            convergenceImprovement = improvement.coerceIn(0.0, 100.0)
        )
    }

    // ── Chain Diagnosis ──────────────────────────────────────────────

    private fun boostShortfallAdvice(kfldrlSuggested: Boolean): String =
        if (kfldrlSuggested) "Apply suggested KFLDRL corrections to increase base duty cycle."
        else "Check the boost control calibration and hardware; no KFLDRL suggestion is offered."

    data class ChainDiagnosis(
        val torqueCappedPercent: Double = 0.0,
        val pssolErrorPercent: Double = 0.0,
        val boostShortfallPercent: Double = 0.0,
        val veMismatchPercent: Double = 0.0,
        val onTargetPercent: Double = 0.0,
        val dominantError: Me7Simulator.ErrorSource = Me7Simulator.ErrorSource.ON_TARGET,
        val avgTotalLoadDeficit: Double = 0.0,
        val recommendations: List<String> = emptyList()
    )

    fun buildChainDiagnosis(
        simulationResults: List<Me7Simulator.SimulationResult>,
        ldrxnTarget: Double,
        kfurl: Double,
        kfldrlSuggested: Boolean = true
    ): ChainDiagnosis {
        if (simulationResults.isEmpty()) return ChainDiagnosis()

        val total = simulationResults.size.toDouble()

        val torqueCapped = simulationResults.count { it.dominantError == Me7Simulator.ErrorSource.TORQUE_CAPPED }
        val pssolWrong = simulationResults.count { it.dominantError == Me7Simulator.ErrorSource.PSSOL_WRONG }
        val boostShort = simulationResults.count { it.dominantError == Me7Simulator.ErrorSource.BOOST_SHORTFALL }
        val veMismatch = simulationResults.count { it.dominantError == Me7Simulator.ErrorSource.VE_MISMATCH }
        val onTarget = simulationResults.count { it.dominantError == Me7Simulator.ErrorSource.ON_TARGET }

        val torquePct = torqueCapped / total * 100
        val pssolPct = pssolWrong / total * 100
        val boostPct = boostShort / total * 100
        val vePct = veMismatch / total * 100
        val okPct = onTarget / total * 100

        val errorCounts = mapOf(
            Me7Simulator.ErrorSource.TORQUE_CAPPED to torqueCapped,
            Me7Simulator.ErrorSource.PSSOL_WRONG to pssolWrong,
            Me7Simulator.ErrorSource.BOOST_SHORTFALL to boostShort,
            Me7Simulator.ErrorSource.VE_MISMATCH to veMismatch
        )
        val dominant = if (onTarget == simulationResults.size) {
            Me7Simulator.ErrorSource.ON_TARGET
        } else {
            errorCounts.maxByOrNull { it.value }?.key ?: Me7Simulator.ErrorSource.ON_TARGET
        }

        val avgDeficit = simulationResults.map { it.totalLoadDeficit }.average()

        val recs = mutableListOf<String>()

        // Count samples in the low-RPM torque ramp region for context
        val lowRpmSamples = simulationResults.count { it.rpm < 3500.0 }
        val lowRpmBelowLdrxn = simulationResults.count {
            it.rpm < 3500.0 && it.rlsol < ldrxnTarget * 0.95
        }

        if (torquePct > 20) {
            val torqueLimitedResults = simulationResults.filter { it.torqueLimited }
            val avgHeadroom = if (torqueLimitedResults.isNotEmpty()) {
                torqueLimitedResults.map { it.torqueHeadroom }.average()
            } else 0.0
            recs.add(
                "WARNING: Torque structure is capping load in ${String.format(java.util.Locale.ROOT, "%.0f", torquePct)}% of WOT samples (above 3500 RPM). " +
                    "rlsol averages ${String.format(java.util.Locale.ROOT, "%.1f", avgHeadroom)}% below LDRXN (${ldrxnTarget.format()}%). " +
                    "Increase KFMIOP/KFMIRL ranges to support the target load."
            )
        }

        // Add context about low-RPM torque ramp if significant
        if (lowRpmBelowLdrxn > 0 && lowRpmSamples > 0) {
            val lowRpmPct = lowRpmBelowLdrxn.toDouble() / total * 100
            recs.add(
                "INFO: ${lowRpmBelowLdrxn} samples (${String.format(java.util.Locale.ROOT, "%.0f", lowRpmPct)}%) are below 3500 RPM where " +
                    "rlsol < LDRXN is expected (KFMIOP torque ramp limits load at low RPM). " +
                    "This is normal ECU behavior, not a calibration issue."
            )
        }

        if (boostPct > 10) {
            val avgBoostError = simulationResults.filter { it.boostError > 0 }.map { it.boostError }.average()
            recs.add(
                "BOOST: Boost shortfall in ${String.format(java.util.Locale.ROOT, "%.0f", boostPct)}% of WOT samples. " +
                    "Actual pressure falls short of pvds_w by avg ${String.format(java.util.Locale.ROOT, "%.0f", avgBoostError)} mbar. " +
                    boostShortfallAdvice(kfldrlSuggested)
            )
        }

        if (vePct > 10) {
            val avgVeError = simulationResults.filter { abs(it.kfpbrkCorrectionFactor - 1.0) > 0.01 }
                .map { (it.kfpbrkCorrectionFactor - 1.0) * 100 }.average()
            recs.add(
                "VE: VE model mismatch in ${String.format(java.util.Locale.ROOT, "%.0f", vePct)}% of WOT samples. " +
                    "KFPBRK is off by avg ${String.format(java.util.Locale.ROOT, "%+.1f", avgVeError)}%. " +
                    "Apply suggested KFPBRK corrections so the ECU correctly converts pressure to load."
            )
        }

        if (pssolPct > 10) {
            val validErrors = simulationResults
                .map { it.pssolError }
                .filter { it.isFinite() && abs(it) > 10 }
            val avgPssolError = if (validErrors.isNotEmpty()) validErrors.average() else 0.0
            recs.add(
                "ERROR: PLSOL model predicts wrong pressure in ${String.format(java.util.Locale.ROOT, "%.0f", pssolPct)}% of WOT samples. " +
                    "Simulated pssol deviates from logged pssol by avg ${String.format(java.util.Locale.ROOT, "%+.0f", avgPssolError)} mbar. " +
                    "Check KFURL value (currently ${String.format(java.util.Locale.ROOT, "%.4f", kfurl)}) — it may not match your engine's VE."
            )
        }

        if (recs.isEmpty() && okPct > 80) {
            recs.add(
                "OK: Signal chain is healthy: ${String.format(java.util.Locale.ROOT, "%.0f", okPct)}% of WOT samples are on-target. " +
                    "LDRXN=${ldrxnTarget.format()}% is being achieved."
            )
        }

        return ChainDiagnosis(
            torqueCappedPercent = torquePct,
            pssolErrorPercent = pssolPct,
            boostShortfallPercent = boostPct,
            veMismatchPercent = vePct,
            onTargetPercent = okPct,
            dominantError = dominant,
            avgTotalLoadDeficit = avgDeficit,
            recommendations = recs
        )
    }

    /** MED17 torque check: rlsol is below 95 % of LDRXN at 3500 rpm or above. */
    fun isMed17TorqueCapped(entry: WotLogEntry, ldrxnTarget: Double): Boolean =
        entry.rpm >= Me7Simulator.TORQUE_RAMP_RPM_THRESHOLD &&
            entry.requestedLoad < ldrxnTarget * Me7Simulator.TORQUE_CAP_THRESHOLD

    /** MED17 boost check: the measured pressure is further than [toleranceMbar] from pvds_w, either way. */
    fun isMed17BoostOff(entry: WotLogEntry, toleranceMbar: Double): Boolean =
        abs(entry.requestedMap - entry.actualMap) > toleranceMbar

    /**
     * MED17-specific chain diagnosis. Unlike [buildChainDiagnosis] which uses mutually
     * exclusive SimulationResult.dominantError counts, this computes percentages
     * independently from the raw WOT entries. Torque-cap and boost-shortfall conditions
     * can overlap (an entry can be both capped AND short on boost).
     *
     * MED17 always reports pssolErrorPercent = 0 and veMismatchPercent = 0 because
     * MED17 uses adaptive fupsrl_w / pbrints_w, not static KFPBRK / KFURL.
     */
    fun buildMed17ChainDiagnosis(
        wotEntries: List<WotLogEntry>,
        ldrxnTarget: Double,
        toleranceMbar: Double,
        kfldrlSuggested: Boolean = true
    ): ChainDiagnosis {
        val med17InfoRec = "INFO: MED17 mode — PSSOL and VE model diagnostics are skipped. " +
            "MED17 uses adaptive fupsrl_w/pbrints_w, not static KFPBRK/KFURL."

        if (wotEntries.isEmpty()) return ChainDiagnosis(
            recommendations = listOf(med17InfoRec)
        )

        val total = wotEntries.size.toDouble()

        val torqueCapped = wotEntries.count { isMed17TorqueCapped(it, ldrxnTarget) }
        val boostShort = wotEntries.count { isMed17BoostOff(it, toleranceMbar) }

        val torquePct = torqueCapped / total * 100
        val boostPct = boostShort / total * 100
        val okPct = maxOf(100.0 - torquePct - boostPct, 0.0)

        val dominant = when {
            torquePct > boostPct && torquePct > 20 -> Me7Simulator.ErrorSource.TORQUE_CAPPED
            boostPct > torquePct && boostPct > 10 -> Me7Simulator.ErrorSource.BOOST_SHORTFALL
            torquePct > 20 -> Me7Simulator.ErrorSource.TORQUE_CAPPED
            boostPct > 10 -> Me7Simulator.ErrorSource.BOOST_SHORTFALL
            else -> Me7Simulator.ErrorSource.ON_TARGET
        }

        val avgDeficit = wotEntries.map { ldrxnTarget - it.actualLoad }.average()

        val recs = mutableListOf<String>()

        val lowRpmBelowLdrxn = wotEntries.count {
            it.rpm < 3500.0 && it.requestedLoad < ldrxnTarget * 0.95
        }

        if (torquePct > 20) {
            val torqueLimitedEntries = wotEntries.filter {
                it.rpm >= 3500.0 && it.requestedLoad < ldrxnTarget * 0.95
            }
            val avgHeadroom = if (torqueLimitedEntries.isNotEmpty()) {
                torqueLimitedEntries.map { ldrxnTarget - it.requestedLoad }.average()
            } else 0.0

            // H1: KFLDHBN vs KFMIOP differentiation
            // FR: rlmax_w = min(rlmxko_w, ldrlts_w, ldrlms_w)
            // When pvdxs_w (max allowed pressure) ≈ pvds_w (requested pressure), the
            // boost ceiling (KFLDHBN/BGRLMXS) is limiting, not the torque structure.
            val ceilingLimitedEntries = torqueLimitedEntries.filter { it.boostCeilingLimiting }
            val ceilingPct = if (torqueLimitedEntries.isNotEmpty()) {
                ceilingLimitedEntries.size.toDouble() / torqueLimitedEntries.size * 100
            } else 0.0

            if (ceilingPct > 50) {
                recs.add(
                    "WARNING: Boost ceiling (BGRLMXS/KFLDHBN) is limiting load in ${String.format(java.util.Locale.ROOT, "%.0f", torquePct)}% " +
                        "of WOT samples. pvdxs_w (max allowed pressure) matches pvds_w in ${String.format(java.util.Locale.ROOT, "%.0f", ceilingPct)}% " +
                        "of torque-limited entries. The load cap is NOT from KFMIOP/KFMIRL — it is the " +
                        "pressure ratio ceiling (BGRLMXS on MED17, KFLDHBN on ME7). " +
                        "Increase the pressure limit or check turbo protection settings."
                )
            } else {
                recs.add(
                    "WARNING: Torque structure is capping load in ${String.format(java.util.Locale.ROOT, "%.0f", torquePct)}% of WOT samples (above 3500 RPM). " +
                        "rlsol averages ${String.format(java.util.Locale.ROOT, "%.1f", avgHeadroom)}% below LDRXN (${ldrxnTarget.format()}%). " +
                        "Increase KFMIOP/KFMIRL ranges to support the target load."
                )
            }
        }

        if (lowRpmBelowLdrxn > 0) {
            val lowRpmPct = lowRpmBelowLdrxn / total * 100
            recs.add(
                "INFO: ${lowRpmBelowLdrxn} samples (${String.format(java.util.Locale.ROOT, "%.0f", lowRpmPct)}%) are below 3500 RPM where " +
                    "rlsol < LDRXN is expected (KFMIOP torque ramp limits load at low RPM). " +
                    "This is normal ECU behavior, not a calibration issue."
            )
        }

        if (boostPct > 10) {
            val boostErrors = wotEntries
                .filter { abs(it.requestedMap - it.actualMap) > toleranceMbar }
                .map { maxOf(it.requestedMap - it.actualMap, 0.0) }
            val avgBoostError = if (boostErrors.isNotEmpty()) boostErrors.average() else 0.0
            recs.add(
                "BOOST: Boost shortfall in ${String.format(java.util.Locale.ROOT, "%.0f", boostPct)}% of WOT samples. " +
                    "Actual pressure falls short of pvds_w by avg ${String.format(java.util.Locale.ROOT, "%.0f", avgBoostError)} mbar. " +
                    boostShortfallAdvice(kfldrlSuggested)
            )
        }

        if (recs.isEmpty() && okPct > 80) {
            recs.add(
                "OK: Signal chain is healthy: ${String.format(java.util.Locale.ROOT, "%.0f", okPct)}% of WOT samples are on-target. " +
                    "LDRXN=${ldrxnTarget.format()}% is being achieved."
            )
        }

        recs.add(med17InfoRec)

        return ChainDiagnosis(
            torqueCappedPercent = torquePct,
            pssolErrorPercent = 0.0,
            boostShortfallPercent = boostPct,
            veMismatchPercent = 0.0,
            onTargetPercent = okPct,
            dominantError = dominant,
            avgTotalLoadDeficit = avgDeficit,
            recommendations = recs
        )
    }

    // ── Top-level entry point ─────────────────────────────────────────

    fun analyze(
        values: Map<Me7LogFileContract.Header, List<Double>>,
        kfldrlMap: Map3d?,
        kfldimxMap: Map3d?,
        kfpbrkMap: Map3d?,
        kfmiopMap: Map3d? = null,
        kfmirlMap: Map3d? = null,
        ldrxnTarget: Double = 191.0,
        toleranceMbar: Double = 30.0,
        minThrottleAngle: Double = 80.0,
        kfldimxOverheadPercent: Double = 8.0,
        kfurl: Double = 0.106,
        kfurlMap: Map3d? = null,        // Finding 2: RPM-dependent KFURL Kennlinie
        logSummaries: List<LogSummary> = emptyList(),
        // v4: PID gain maps (optional)
        kfldrq0Map: Map3d? = null,
        kfldrq1Map: Map3d? = null,
        kfldrq2Map: Map3d? = null,
        ldrq0dy: Double = 1.0,
        // Ignored (#174): the axes are plsolr_w (hPa) and the controller duty, whatever the XDF labels them.
        @Suppress("UNUSED_PARAMETER") kfldimxXUnit: String = "hPa",
        @Suppress("UNUSED_PARAMETER") kfldrlXUnit: String = "",
        /** The largest value KFMIOP's z can store (#170); null when not known. */
        kfmiopMaxEncodable: Double? = null,
        /** When true, invert measured actuator duty (ldtvm) through KFLDRL⁻¹ to obtain pre-linearization I-limit. */
        invertThroughKfldrl: Boolean = false,
        /** Boost control optimization strategy (AUTO detects repurposed uniform KFLDIMX vs stock Bosch PID). */
        boostControlMode: BoostControlMode = BoostControlMode.AUTO
    ): OptimizerResult {
        val filteredData = filterWotEntriesWithOptionalData(values, minThrottleAngle)
        val wotEntries = filteredData.wotEntries

        // ── Boost Control Strategy Detection ─────────────────────
        val detectedMode = detectBoostControlMode(kfldimxMap, kfldrlMap)
        val effectiveMode = resolveBoostControlMode(boostControlMode, kfldimxMap, kfldrlMap)
        val isFeedForwardMode = effectiveMode == BoostControlMode.FEED_FORWARD_PRECONTROL

        val kfldrlRefusal = if (!isFeedForwardMode && kfldrlMap != null) KFLDRL_DUTY_AXIS_REFUSAL else null
        val activeKfldrlForSim = kfldrlMap?.takeIf { isFeedForwardMode }

        val calibration = Me7Simulator.CalibrationSet(
            kfpbrk = kfpbrkMap,
            kfldrl = activeKfldrlForSim,
            kfldimx = kfldimxMap,
            kfurl = kfurl,
            kfurlMap = kfurlMap,    // Finding 2: RPM-dependent KFURL
            ldrxn = ldrxnTarget
        )

        val simulationResults = Me7Simulator.simulateAll(wotEntries, calibration)

        // ── Mechanical limit detection ───────────────────────────
        val mechanicalLimits = MechanicalLimitDetector.detect(
            wotEntries = wotEntries,
            mafValues = filteredData.mafValues,
            injectorOnTimes = filteredData.injectorOnTimes,
            rpms = filteredData.wotRpms,
            mafVoltages = filteredData.mafVoltages
        )

        // ── v3: MapDelta-based suggestions ──────────────────────
        val kfldrlDelta = if (isFeedForwardMode && kfldrlMap != null && kfldimxMap != null) {
            suggestKfldrlFeedForwardDelta(wotEntries, kfldrlMap, kfldimxMap, toleranceMbar)
        } else null

        val zeroWgdcBlocked = !isFeedForwardMode && isZeroWgdcCondition(wotEntries)
        val kfldimxNote = when {
            isFeedForwardMode && kfldimxMap != null -> KFLDIMX_FEED_FORWARD_NOTE
            zeroWgdcBlocked && kfldimxMap != null -> KFLDIMX_ZERO_WGDC_NOTE
            else -> null
        }

        val kfldimxDelta = if (!isFeedForwardMode && !zeroWgdcBlocked && kfldimxMap != null) {
            suggestKfldimxDelta(
                wotEntries, kfldrlDelta, kfldimxMap, kfldimxOverheadPercent,
                currentKfldrl = kfldrlMap,
                invertThroughKfldrl = invertThroughKfldrl
            )
        } else null

        val kfpbrkDelta = if (kfpbrkMap != null) {
            suggestKfpbrkDelta(wotEntries, kfpbrkMap, toleranceMbar, simulationResults = simulationResults)
        } else null

        // ── v3: KFMIOP/KFMIRL suggestions (Link 1) ──────────────
        val kfmiopSuggestion = if (kfmiopMap != null && simulationResults.any { it.torqueLimited }) {
            suggestKfmiopRows(simulationResults, kfmiopMap, ldrxnTarget, maxEncodable = kfmiopMaxEncodable)
        } else null
        val kfmiopDelta = kfmiopSuggestion?.delta

        val kfmirlDelta = if (kfmiopDelta != null && kfmirlMap != null) {
            suggestKfmirlDelta(kfmiopDelta.suggested, kfmirlMap)
        } else null

        val suggestedMaps = SuggestedMaps(
            kfldrl = kfldrlDelta,
            kfldimx = kfldimxDelta,
            kfpbrk = kfpbrkDelta,
            kfmiop = kfmiopDelta,
            kfmirl = kfmirlDelta
        )

        // ── Legacy Map3d results (backward compat for existing tabs) ──
        val suggestedKfldrl = kfldrlDelta?.suggested
        val suggestedKfldimx = kfldimxDelta?.suggested
        val kfpbrkMultipliers = kfpbrkDelta?.suggested

        val pressureErrors = computePressureErrors(wotEntries)
        val loadErrors = computeLoadErrors(wotEntries)

        // ── Warnings ────────────────────────────────────────────
        val interventionWarnings = checkInterventions(wotEntries, ldrxnTarget)
        val allWarnings = interventionWarnings + mechanicalLimits.warnings + kfmiopSuggestion?.leftUnchanged.orEmpty()

        // ── Simulation chart series ─────────────────────────────
        val simulatedPressureSeries = simulationResults.map { Pair(it.rpm, it.simulatedPssol) }
        val simulatedLoadSeries = simulationResults
            .filter { it.simulatedRlFromPressure > 0 }
            .map { Pair(it.rpm, it.simulatedRlFromPressure) }

        // ── Chain diagnosis ─────────────────────────────────────
        val chainDiagnosis = buildChainDiagnosis(simulationResults, ldrxnTarget, kfurl, kfldrlDelta != null)

        // ── Per-RPM analysis ────────────────────────────────────
        val rpmBreakpoints = kfldrlMap?.yAxis
        val perRpmAnalysis = buildPerRpmAnalysis(simulationResults, rpmBreakpoints)

        // ── Prediction ──────────────────────────────────────────
        val prediction = if (wotEntries.isNotEmpty() && simulationResults.isNotEmpty()) {
            predictOutcome(wotEntries, simulationResults, suggestedMaps, calibration, kfurl)
        } else null

        // ── v4: Advanced analysis ─────────────────────────────
        // Phase 21: Per-pull segmentation
        val pulls = PullSegmenter.segmentPulls(wotEntries, ldrxnTarget = ldrxnTarget)
        val pullConsistency = PullSegmenter.checkConsistency(pulls)

        // Phase 17: Safety mode detection
        val safetyModes = SafetyModeDetector.detect(wotEntries)

        // Phase 16: Transient event detection
        val transients = TransientDetector.detect(wotEntries, ldrxnTarget)

        // Phase 18: Environmental conditions
        val environmental = EnvironmentalCorrector.analyzeSummary(wotEntries)

        // Phase 19: Throttle body check
        val throttleCheck = ThrottleBodyChecker.check(wotEntries, mechanicalLimits.turboMaxed)

        // Phase 22: KFURL solver
        val kfurlSolverResult = if (wotEntries.size >= 10) {
            KfurlSolver.solve(wotEntries)
        } else null

        // Phase 26: KFPRG solver — find optimal per-RPM residual gas values
        val kfprgSolverResult = if (wotEntries.size >= 10) {
            KfprgSolver.solve(
                wotEntries = wotEntries,
                kfurl = kfurlSolverResult?.optimalKfurl ?: kfurl,
                kfpbrkMap = kfpbrkMap
            )
        } else null

        // Phase 20: Iterative convergence (only if we have enough data and maps)
        val convergenceHistory = if (wotEntries.size >= 20 &&
            (kfldrlMap != null || kfpbrkMap != null)) {
            IterativeConvergence.converge(
                wotEntries = wotEntries,
                initialCalibration = calibration,
                kfldrlMap = activeKfldrlForSim,
                kfldimxMap = if (isFeedForwardMode) null else kfldimxMap,
                kfldimxLookupMap = if (isFeedForwardMode) kfldimxMap else null,
                kfpbrkMap = kfpbrkMap,
                kfmiopMap = kfmiopMap,
                kfmirlMap = kfmirlMap,
                ldrxnTarget = ldrxnTarget,
                toleranceMbar = toleranceMbar,
                kfldimxOverheadPercent = kfldimxOverheadPercent
            )
        } else null

        // Phase 15: PID dynamics simulation & closed-loop KFLDRQ0/Q1/Q2 gain optimization
        val pullEntryLists = pulls.mapNotNull { p ->
            if (p.sampleCount >= 5) wotEntries.subList(p.startIdx, (p.endIdx + 1).coerceAtMost(wotEntries.size))
            else null
        }.ifEmpty { if (wotEntries.size >= 5) listOf(wotEntries) else emptyList() }
        val pidOptimization = if (kfldrq0Map != null || kfldrq1Map != null || kfldrq2Map != null) {
            PidGainOptimizer.optimize(
                pulls = pullEntryLists,
                kfldrq0 = kfldrq0Map,
                kfldrq1 = kfldrq1Map,
                kfldrq2 = kfldrq2Map,
                kfldrl = kfldrlMap,
                kfldimx = kfldimxMap,
                platform = EcuPlatform.ME7,
                toleranceMbar = toleranceMbar
            )
        } else null
        val pidSimulation = if (kfldrq0Map != null || kfldrq1Map != null || kfldrq2Map != null) {
            val bestPull = pulls.filter { it.quality == PullSegmenter.PullQuality.GOOD }
                .maxByOrNull { it.sampleCount }
                ?: pulls.maxByOrNull { it.sampleCount }

            if (bestPull != null && bestPull.sampleCount >= 10) {
                val pullEntries = wotEntries.subList(
                    bestPull.startIdx,
                    (bestPull.endIdx + 1).coerceAtMost(wotEntries.size)
                )
                PidSimulator.simulate(
                    pullEntries = pullEntries,
                    kfldrq0 = kfldrq0Map,
                    kfldrq1 = kfldrq1Map,
                    kfldrq2 = kfldrq2Map,
                    kfldrl = kfldrlMap,
                    kfldimx = kfldimxMap,
                    ldrq0dy = ldrq0dy
                )
            } else pidOptimization?.baselineSimulation
        } else null

        // ── Collect v4 warnings ───────────────────────────────
        val v4Warnings = mutableListOf<String>()
        v4Warnings.addAll(safetyModes.warnings)
        v4Warnings.addAll(transients.warnings)
        v4Warnings.addAll(environmental.warnings)
        if (throttleCheck.restricted) {
            v4Warnings.add("WARNING: Throttle restriction: ${throttleCheck.detail}")
        }
        if (kfurlSolverResult != null && kfurlSolverResult.errorReductionPercent > 10) {
            v4Warnings.add("INFO: KFURL solver suggests ${String.format(java.util.Locale.ROOT, "%.4f", kfurlSolverResult.optimalKfurl)} " +
                "(current: $kfurl) — would reduce pssol RMSE by ${String.format(java.util.Locale.ROOT, "%.0f", kfurlSolverResult.errorReductionPercent)}%")
        }
        // Finding 2: Report per-RPM KFURL improvement if significant
        if (kfurlSolverResult?.perRpmKfurl != null && kfurlSolverResult.perRpmKfurl.improvementPercent > 5) {
            val perRpm = kfurlSolverResult.perRpmKfurl
            val rpmRange = perRpm.rpmValues.joinToString(", ") {
                "${it.first.toInt()}>${String.format(java.util.Locale.ROOT, "%.4f", it.second)}"
            }
            v4Warnings.add("INFO: RPM-dependent KFURL would improve pssol RMSE by additional " +
                "${String.format(java.util.Locale.ROOT, "%.1f", perRpm.improvementPercent)}% vs scalar. " +
                "Per-RPM values: $rpmRange (me7-raw.txt line 54368)")
        }
        // Phase 26: KFPRG solver warnings
        if (kfprgSolverResult != null && kfprgSolverResult.errorReductionPercent > 5) {
            v4Warnings.add("INFO: KFPRG solver suggests ${String.format(java.util.Locale.ROOT, "%.1f", kfprgSolverResult.optimalKfprg)} hPa " +
                "(default: 70.0) — would reduce VE model RMSE by ${String.format(java.util.Locale.ROOT, "%.0f", kfprgSolverResult.errorReductionPercent)}%")
        }
        if (kfprgSolverResult?.perRpmKfprg != null && kfprgSolverResult.perRpmKfprg.improvementPercent > 5) {
            val perRpm = kfprgSolverResult.perRpmKfprg
            val rpmRange = perRpm.rpmValues.joinToString(", ") {
                "${it.first.toInt()}>${String.format(java.util.Locale.ROOT, "%.1f", it.second)}"
            }
            v4Warnings.add("INFO: RPM-dependent KFPRG would improve VE model RMSE by additional " +
                "${String.format(java.util.Locale.ROOT, "%.1f", perRpm.improvementPercent)}% vs scalar. " +
                "Per-RPM values: $rpmRange hPa (me7-raw.txt line 54365)")
        }
        if (convergenceHistory != null && convergenceHistory.diverged) {
            v4Warnings.add("WARNING: Iterative convergence diverged — corrections may be oscillating. Consider reducing LDRXN target.")
        }
        pullConsistency.forEach { (pullIdx, note) ->
            v4Warnings.add("INFO: Pull ${pullIdx + 1}: $note")
        }
        pidSimulation?.diagnosis?.recommendations?.forEach { rec ->
            v4Warnings.add("INFO: PID: $rec")
        }

        // Data-mining-driven warnings (empirical from 324 tune versions, 185 logs)
        v4Warnings.addAll(buildConvergenceGuidance(wotEntries, suggestedMaps))
        v4Warnings.addAll(buildGearCoverageWarnings(wotEntries))

        // Physics-based boost diagnostics
        v4Warnings.addAll(buildHighRpmOverboostWarnings(wotEntries))
        v4Warnings.addAll(buildCamChangoverWarnings(wotEntries, isMed17 = false))

        val allWarningsV4 = allWarnings + v4Warnings

        return OptimizerResult(
            suggestedKfldrl = suggestedKfldrl,
            suggestedKfldimx = suggestedKfldimx,
            kfpbrkMultipliers = kfpbrkMultipliers,
            pressureErrors = pressureErrors,
            loadErrors = loadErrors,
            warnings = allWarningsV4,
            wotEntries = wotEntries,
            simulationResults = simulationResults,
            mechanicalLimits = mechanicalLimits,
            simulatedPressureSeries = simulatedPressureSeries,
            simulatedLoadSeries = simulatedLoadSeries,
            chainDiagnosis = chainDiagnosis,
            suggestedMaps = suggestedMaps,
            perRpmAnalysis = perRpmAnalysis,
            prediction = prediction,
            logSummaries = logSummaries,
            // v4
            pulls = pulls,
            pullConsistency = pullConsistency,
            safetyModes = safetyModes,
            transients = transients,
            environmental = environmental,
            throttleCheck = throttleCheck,
            convergenceHistory = convergenceHistory,
            kfurlSolverResult = kfurlSolverResult,
            pidSimulation = pidSimulation,
            pidOptimization = pidOptimization,
            kfprgSolverResult = kfprgSolverResult,
            kfldrlRefusal = kfldrlRefusal,
            boostControlMode = effectiveMode,
            detectedBoostControlMode = detectedMode,
            kfldimxNote = kfldimxNote,
            ldrxnTarget = ldrxnTarget,
            toleranceMbar = toleranceMbar
        )
    }

    private fun Double.format(): String = String.format(java.util.Locale.ROOT, "%.2f", this)

    /**
     * MED17 analysis path. Skips ME7-specific components (VE simulator, MAF-based
     * mechanical limit detection, KFPBRK, KfurlSolver, KfprgSolver, iterative
     * convergence) and uses synthetic torque-cap detection instead.
     *
     * MED17 (speed-density, no MAF) can only diagnose:
     * - Link 1: Torque structure capping (KFMIOP/KFMIRL)
     * - Link 3: Boost shortfall (KFLDRL)
     * Links 2 and 4 (VE model via KFURL/KFPBRK) are always 0%.
     */
    fun analyzeMed17(
        values: Map<Me7LogFileContract.Header, List<Double>>,
        kfldrlMap: Map3d?,
        kfldimxMap: Map3d?,
        kfmiopMap: Map3d? = null,
        kfmirlMap: Map3d? = null,
        ldrxnTarget: Double = 191.0,
        toleranceMbar: Double = 30.0,
        minThrottleAngle: Double = 80.0,
        kfldimxOverheadPercent: Double = 8.0,
        logSummaries: List<LogSummary> = emptyList(),
        kfldrq0Map: Map3d? = null,
        kfldrq1Map: Map3d? = null,
        kfldrq2Map: Map3d? = null,
        fupsrlsValues: List<Double>? = null,
        // Ignored (#174): the axes are plsolr_w (hPa) and the controller duty, whatever the XDF labels them.
        @Suppress("UNUSED_PARAMETER") kfldimxXUnit: String = "hPa",
        @Suppress("UNUSED_PARAMETER") kfldrlXUnit: String = "",
        /** The largest value KFMIOP's z can store (#170); null when not known. */
        kfmiopMaxEncodable: Double? = null,
        /** When true, invert measured actuator duty through KFLDRL⁻¹ to obtain pre-linearization I-limit. */
        invertThroughKfldrl: Boolean = false,
        /** Boost control optimization strategy (AUTO detects repurposed uniform KFLDIMX vs stock Bosch PID). */
        boostControlMode: BoostControlMode = BoostControlMode.AUTO,
        /** Optional raw MED17 channels for unified DI on-time, PFI share, STFT, and HPFP health summary. */
        rawMed17Values: Map<Med17LogFileContract.Header, List<Double>>? = null
    ): OptimizerResult {
        val filteredData = filterWotEntriesWithOptionalData(values, minThrottleAngle)
        val wotEntries = filteredData.wotEntries

        // ── KFLDRL / KFLDIMX suggestions (shared with ME7) ──────────
        val detectedMode = detectBoostControlMode(kfldimxMap, kfldrlMap)
        val effectiveMode = resolveBoostControlMode(boostControlMode, kfldimxMap, kfldrlMap)
        val isFeedForwardMode = effectiveMode == BoostControlMode.FEED_FORWARD_PRECONTROL

        val kfldrlRefusal = if (!isFeedForwardMode && kfldrlMap != null) KFLDRL_DUTY_AXIS_REFUSAL else null
        val kfldrlDelta = if (isFeedForwardMode && kfldrlMap != null && kfldimxMap != null) {
            suggestKfldrlFeedForwardDelta(wotEntries, kfldrlMap, kfldimxMap, toleranceMbar)
        } else null

        val zeroWgdcBlocked = !isFeedForwardMode && isZeroWgdcCondition(wotEntries)
        val kfldimxNote = when {
            isFeedForwardMode && kfldimxMap != null -> KFLDIMX_FEED_FORWARD_NOTE
            zeroWgdcBlocked && kfldimxMap != null -> KFLDIMX_ZERO_WGDC_NOTE
            else -> null
        }

        val kfldimxDelta = if (!isFeedForwardMode && !zeroWgdcBlocked && kfldimxMap != null) {
            suggestKfldimxDelta(
                wotEntries, kfldrlDelta, kfldimxMap, kfldimxOverheadPercent,
                currentKfldrl = kfldrlMap,
                invertThroughKfldrl = invertThroughKfldrl
            )
        } else null

        // ── Synthetic torque-cap detection (MED17 — no ME7 simulator) ──
        // Detect entries where rlsol < ldrxn*0.95 above 3500 RPM
        val syntheticTorqueLimited = wotEntries.filter { isMed17TorqueCapped(it, ldrxnTarget) }

        // Build synthetic SimulationResults for KFMIOP suggestion
        val syntheticSimResults = wotEntries.map { entry ->
            val isCapped = isMed17TorqueCapped(entry, ldrxnTarget)
            Me7Simulator.SimulationResult(
                rpm = entry.rpm,
                ldrxnTarget = ldrxnTarget,
                rlsol = entry.requestedLoad,
                torqueLimited = isCapped,
                torqueHeadroom = if (isCapped) ldrxnTarget - entry.requestedLoad else 0.0,
                simulatedPssol = 0.0,
                actualPssol = entry.requestedMap,
                pssolError = 0.0,
                simulatedPlsol = 0.0,
                actualPvdks = entry.actualMap,
                boostError = maxOf(entry.requestedMap - entry.actualMap, 0.0),
                predictedWgdc = 0.0,
                actualWgdc = entry.wgdc,
                kfldrlCorrection = 0.0,
                simulatedRlFromPressure = 0.0,
                actualRl = entry.actualLoad,
                kfpbrkCorrectionFactor = 1.0,
                dominantError = when {
                    isCapped -> Me7Simulator.ErrorSource.TORQUE_CAPPED
                    isMed17BoostOff(entry, toleranceMbar) -> Me7Simulator.ErrorSource.BOOST_SHORTFALL
                    else -> Me7Simulator.ErrorSource.ON_TARGET
                },
                totalLoadDeficit = if (isCapped) ldrxnTarget - entry.requestedLoad else 0.0
            )
        }

        val kfmiopSuggestion = if (kfmiopMap != null && syntheticSimResults.any { it.torqueLimited }) {
            suggestKfmiopRows(syntheticSimResults, kfmiopMap, ldrxnTarget, maxEncodable = kfmiopMaxEncodable)
        } else null
        val kfmiopDelta = kfmiopSuggestion?.delta

        val kfmirlDelta = if (kfmiopDelta != null && kfmirlMap != null) {
            suggestKfmirlDelta(kfmiopDelta.suggested, kfmirlMap)
        } else null

        val suggestedMaps = SuggestedMaps(
            kfldrl = kfldrlDelta,
            kfldimx = kfldimxDelta,
            kfpbrk = null,
            kfmiop = kfmiopDelta,
            kfmirl = kfmirlDelta
        )

        val suggestedKfldrl = kfldrlDelta?.suggested
        val suggestedKfldimx = kfldimxDelta?.suggested

        val pressureErrors = computePressureErrors(wotEntries)
        val loadErrors = computeLoadErrors(wotEntries)

        // ── Simplified chain diagnosis (2-link: torque + boost only) ─
        val chainDiagnosis = buildMed17ChainDiagnosis(wotEntries, ldrxnTarget, toleranceMbar, kfldrlDelta != null)

        // ── Per-RPM analysis ────────────────────────────────────────
        val rpmBreakpoints = kfldrlMap?.yAxis
        val perRpmAnalysis = buildPerRpmAnalysis(syntheticSimResults, rpmBreakpoints)

        // ── Warnings ────────────────────────────────────────────────
        val interventionWarnings = checkInterventions(wotEntries, ldrxnTarget, isMed17 = true)

        // ── v4: Advanced analysis ─────────────────────────────────
        val pulls = PullSegmenter.segmentPulls(wotEntries, ldrxnTarget = ldrxnTarget)
        val pullConsistency = PullSegmenter.checkConsistency(pulls)
        val safetyModes = SafetyModeDetector.detect(wotEntries)
        val transients = TransientDetector.detect(wotEntries, ldrxnTarget)
        val environmental = EnvironmentalCorrector.analyzeSummary(wotEntries)
        // ── Mechanical limit detection (turbo/MAP checks — no MAF data) ──
        val mechanicalLimits = MechanicalLimitDetector.detect(
            wotEntries = wotEntries,
            mafValues = null,
            injectorOnTimes = null,
            rpms = wotEntries.map { it.rpm },
            mafVoltages = null
        )
        val throttleCheck = ThrottleBodyChecker.check(wotEntries, turboMaxed = mechanicalLimits.turboMaxed)

        // PID dynamics & closed-loop KFLDRQ0/Q1/Q2 gain optimization (if gain maps available)
        val med17PullEntryLists = pulls.mapNotNull { p ->
            if (p.sampleCount >= 5) wotEntries.subList(p.startIdx, (p.endIdx + 1).coerceAtMost(wotEntries.size))
            else null
        }.ifEmpty { if (wotEntries.size >= 5) listOf(wotEntries) else emptyList() }
        val pidOptimization = if (kfldrq0Map != null || kfldrq1Map != null || kfldrq2Map != null) {
            PidGainOptimizer.optimize(
                pulls = med17PullEntryLists,
                kfldrq0 = kfldrq0Map,
                kfldrq1 = kfldrq1Map,
                kfldrq2 = kfldrq2Map,
                kfldrl = kfldrlMap,
                kfldimx = kfldimxMap,
                platform = EcuPlatform.MED17,
                toleranceMbar = toleranceMbar
            )
        } else null
        val pidSimulation = if (kfldrq0Map != null || kfldrq1Map != null || kfldrq2Map != null) {
            val bestPull = pulls.filter { it.quality == PullSegmenter.PullQuality.GOOD }
                .maxByOrNull { it.sampleCount }
                ?: pulls.maxByOrNull { it.sampleCount }

            if (bestPull != null && bestPull.sampleCount >= 10) {
                val pullEntries = wotEntries.subList(
                    bestPull.startIdx,
                    (bestPull.endIdx + 1).coerceAtMost(wotEntries.size)
                )
                PidSimulator.simulate(
                    pullEntries = pullEntries,
                    kfldrq0 = kfldrq0Map,
                    kfldrq1 = kfldrq1Map,
                    kfldrq2 = kfldrq2Map,
                    kfldrl = kfldrlMap,
                    kfldimx = kfldimxMap,
                    platform = EcuPlatform.MED17
                )
            } else pidOptimization?.baselineSimulation
        } else null

        // ── Collect warnings ────────────────────────────────────────
        val v4Warnings = mutableListOf<String>()
        v4Warnings.addAll(kfmiopSuggestion?.leftUnchanged.orEmpty())
        v4Warnings.addAll(mechanicalLimits.warnings)
        v4Warnings.addAll(safetyModes.warnings)
        v4Warnings.addAll(transients.warnings)
        v4Warnings.addAll(environmental.warnings)
        if (throttleCheck.restricted) {
            v4Warnings.add("WARNING: Throttle restriction: ${throttleCheck.detail}")
        }
        pullConsistency.forEach { (pullIdx, note) ->
            v4Warnings.add("INFO: Pull ${pullIdx + 1}: $note")
        }
        pidSimulation?.diagnosis?.recommendations?.forEach { rec ->
            v4Warnings.add("INFO: PID: $rec")
        }

        // fupsrls_w convergence check
        v4Warnings.addAll(checkFupsrlsConvergence(fupsrlsValues))

        // Altitude PID gain warning
        if (pidSimulation != null && environmental.avgBaroPressure < 950.0) {
            val altitudeM = (1 - Math.pow(environmental.avgBaroPressure / 1013.25, 0.190284)) * 44330
            v4Warnings.add("INFO: PID: High altitude (~${String.format(java.util.Locale.ROOT, "%.0f", altitudeM)}m, baro ${String.format(java.util.Locale.ROOT, "%.0f", environmental.avgBaroPressure)} mbar): " +
                "PID gains may need altitude adjustment. Consider KFLDRQ0H/Q1H/Q2H if available in your ECU.")
        }

        // Data-mining-driven warnings (empirical from 324 tune versions, 185 logs)
        v4Warnings.addAll(buildConvergenceGuidance(wotEntries, suggestedMaps))
        v4Warnings.addAll(buildGearCoverageWarnings(wotEntries))

        // Physics-based boost diagnostics
        v4Warnings.addAll(buildHighRpmOverboostWarnings(wotEntries))
        v4Warnings.addAll(buildCamChangoverWarnings(wotEntries, isMed17 = true))

        val allWarnings = interventionWarnings + v4Warnings

        // ── MED17 Simplified Prediction (boost-only) ────────────────
        val prediction = predictMed17Outcome(
            wotEntries, syntheticSimResults, suggestedMaps,
            ldrxnTarget, toleranceMbar
        )

        val med17FuelingHealth = summarizeMed17FuelingHealth(rawMed17Values, minThrottleAngle)

        return OptimizerResult(
            suggestedKfldrl = suggestedKfldrl,
            suggestedKfldimx = suggestedKfldimx,
            kfpbrkMultipliers = null,
            pressureErrors = pressureErrors,
            loadErrors = loadErrors,
            warnings = allWarnings,
            wotEntries = wotEntries,
            simulationResults = syntheticSimResults,
            mechanicalLimits = mechanicalLimits,
            simulatedPressureSeries = emptyList(),
            simulatedLoadSeries = emptyList(),
            chainDiagnosis = chainDiagnosis,
            suggestedMaps = suggestedMaps,
            perRpmAnalysis = perRpmAnalysis,
            prediction = prediction,
            logSummaries = logSummaries,
            pulls = pulls,
            pullConsistency = pullConsistency,
            safetyModes = safetyModes,
            transients = transients,
            environmental = environmental,
            throttleCheck = throttleCheck,
            convergenceHistory = null,
            kfurlSolverResult = null,
            pidSimulation = pidSimulation,
            pidOptimization = pidOptimization,
            med17FuelingHealth = med17FuelingHealth,
            kfprgSolverResult = null,
            kfldrlRefusal = kfldrlRefusal,
            boostControlMode = effectiveMode,
            detectedBoostControlMode = detectedMode,
            kfldimxNote = kfldimxNote,
            ldrxnTarget = ldrxnTarget,
            toleranceMbar = toleranceMbar
        )
    }

    // ── Data-mining-driven diagnostics ─────────────────────────────────

    /**
     * Empirical finding: Only 37% of logs achieve <50 mbar boost error.
     * Typical convergence requires 3–5 KFLDRL iterations.
     * Warn the user when persistent error suggests more iterations are needed.
     */
    fun buildConvergenceGuidance(
        wotEntries: List<WotLogEntry>,
        suggestedMaps: SuggestedMaps
    ): List<String> {
        if (wotEntries.isEmpty()) return emptyList()
        val warnings = mutableListOf<String>()

        val boostErrors = wotEntries.map { abs(it.requestedMap - it.actualMap) }
        val avgError = boostErrors.average()
        val trackingPct = wotEntries.count { it.isTracking(50.0) }.toDouble() / wotEntries.size * 100

        if (avgError > 100 && suggestedMaps.kfldrl != null) {
            warnings.add(
                "INFO: Convergence Guidance: Average boost error is ${String.format(java.util.Locale.ROOT, "%.0f", avgError)} mbar. " +
                    "Empirical data shows 3–5 KFLDRL iterations are typical to reach <50 mbar error, " +
                    "with each iteration reducing error by ~40 mbar on average. " +
                    "Only ${String.format(java.util.Locale.ROOT, "%.0f", trackingPct)}% of WOT samples are on-target (tracking)."
            )
        }

        // Warn when KFLDRL is suggested but KFLDIMX is not changing
        if (suggestedMaps.kfldrl != null && suggestedMaps.kfldimx != null) {
            val imxMaxDelta = suggestedMaps.kfldimx!!.let { delta ->
                delta.suggested.zAxis.zip(delta.current.zAxis).maxOfOrNull { (sRow, oRow) ->
                    sRow.zip(oRow).maxOfOrNull { abs(it.first - it.second) } ?: 0.0
                } ?: 0.0
            }
            if (imxMaxDelta < 1.0) {
                warnings.add(
                    "INFO: KFLDIMX Reminder: KFLDRL is changing but KFLDIMX shows minimal delta. " +
                        "Empirical data shows 62% of tuners neglect KFLDIMX when adjusting KFLDRL. " +
                        "KFLDIMX (I-limiter) must follow KFLDRL for stable steady-state boost."
                )
            }
        }

        return warnings
    }

    /**
     * Empirical finding: 3rd gear is 85%+ of WOT data; 2nd/4th have ~70% more boost error.
     * Warn when log data is gear-biased or has insufficient gear coverage.
     */
    fun buildGearCoverageWarnings(wotEntries: List<WotLogEntry>): List<String> {
        val gearEntries = wotEntries.filter { it.gear != null && it.gear in 1..6 }
        if (gearEntries.size < 20) return emptyList()

        val warnings = mutableListOf<String>()
        val gearCounts = gearEntries.groupBy { it.gear!! }
        val uniqueGears = gearCounts.keys
        val dominantGear = gearCounts.maxByOrNull { it.value.size }

        if (uniqueGears.size < 2) {
            warnings.add(
                "INFO: Gear Coverage: All ${gearEntries.size} WOT samples are in gear ${uniqueGears.first()}. " +
                    "Boost behavior varies significantly by gear — consider logging in at least 2 gears " +
                    "(3rd + 4th recommended) for better boost control calibration across the RPM range."
            )
        } else if (dominantGear != null) {
            val dominantPct = dominantGear.value.size.toDouble() / gearEntries.size * 100
            if (dominantPct > 90) {
                val gearList = gearCounts.entries.sortedByDescending { it.value.size }
                    .joinToString(", ") { "G${it.key}=${it.value.size}" }
                warnings.add(
                    "INFO: Gear Bias: ${String.format(java.util.Locale.ROOT, "%.0f", dominantPct)}% of WOT samples are in gear ${dominantGear.key} ($gearList). " +
                        "Boost error tends to be higher in underrepresented gears due to different load profiles."
                )
            }
        }

        return warnings
    }

    /**
     * Check fupsrls_w (live VE correction factor) for convergence.
     * High variance indicates the adaptive VE model hasn't settled, making
     * all pressure→load conversions unreliable.
     */
    private fun checkFupsrlsConvergence(fupsrlsValues: List<Double>?): List<String> {
        val valid = fupsrlsValues?.filter { it.isFinite() }.orEmpty()
        if (valid.isEmpty()) return emptyList()

        val mean = valid.average()
        if (mean == 0.0) return emptyList()

        val variance = valid.map { (it - mean) * (it - mean) }.average()
        val stddev = kotlin.math.sqrt(variance)
        val cv = stddev / kotlin.math.abs(mean)

        val warnings = mutableListOf<String>()
        if (cv > 0.05) {
            warnings.add("WARNING: VE adaptation (fupsrls_w) shows high variance — may not have converged. " +
                "Mean: ${String.format(java.util.Locale.ROOT, "%.3f", mean)}, range: ${String.format(java.util.Locale.ROOT, "%.3f", valid.min())}–${String.format(java.util.Locale.ROOT, "%.3f", valid.max())}, " +
                "CV: ${String.format(java.util.Locale.ROOT, "%.1f", cv * 100)}%. Allow more adaptation drives before tuning.")
        }
        return warnings
    }

    // ── Physics-based boost diagnostics ────────────────────────────────

    /**
     * Detect high-RPM overboost: when actual boost consistently exceeds requested at
     * high RPM, the turbos are outrunning the wastegate. The PID is commanding the
     * wastegate open but the turbo's exhaust energy at high RPM produces more boost
     * than the wastegate can bleed off.
     *
     * This is a universal turbo physics issue (not vehicle-specific) caused by the
     * exponential relationship between exhaust enthalpy and RPM.
     *
     * FR reference (me7-raw.txt): KFDLULS — Delta pressure for overboost protection.
     */
    fun buildHighRpmOverboostWarnings(wotEntries: List<WotLogEntry>): List<String> {
        if (wotEntries.size < 20) return emptyList()

        val maxRpm = wotEntries.maxOf { it.rpm }
        val highRpmThreshold = maxRpm * 0.8

        val highRpmEntries = wotEntries.filter { it.rpm >= highRpmThreshold }
        if (highRpmEntries.size < 10) return emptyList()

        // Overboost = actual > requested (negative error in our convention: requested - actual)
        val overboostEntries = highRpmEntries.filter { it.actualMap > it.requestedMap + 30 }
        val overboostPct = overboostEntries.size.toDouble() / highRpmEntries.size * 100

        if (overboostPct < 30) return emptyList()

        val avgOverboost = overboostEntries.map { it.actualMap - it.requestedMap }.average()
        val avgWgdc = overboostEntries.map { it.wgdc }.average()

        val warnings = mutableListOf<String>()

        // Check if error is getting worse with RPM (trending)
        val rpmBins = highRpmEntries.groupBy { (it.rpm / 200).toInt() * 200 }
            .filter { it.value.size >= 3 }
            .toSortedMap()

        val binErrors = rpmBins.map { (rpm, entries) ->
            rpm.toDouble() to entries.map { it.actualMap - it.requestedMap }.average()
        }

        val isTrending = binErrors.size >= 3 &&
            binErrors.last().second > binErrors.first().second + 50

        if (isTrending) {
            warnings.add(
                "WARNING: High-RPM Overboost: ${String.format(java.util.Locale.ROOT, "%.0f", overboostPct)}% of samples above " +
                    "${String.format(java.util.Locale.ROOT, "%.0f", highRpmThreshold)} RPM show overboosting by avg " +
                    "${String.format(java.util.Locale.ROOT, "%.0f", avgOverboost)} mbar (avg WGDC: ${String.format(java.util.Locale.ROOT, "%.0f", avgWgdc)}%). " +
                    "Error increases with RPM — turbos may be outrunning the wastegate. " +
                    "Consider tapering LDRXN above ${String.format(java.util.Locale.ROOT, "%.0f", highRpmThreshold)} RPM or " +
                    "reviewing KFLDRL high-RPM columns to reduce base duty cycle."
            )
        } else {
            warnings.add(
                "INFO: High-RPM Overboost: ${String.format(java.util.Locale.ROOT, "%.0f", overboostPct)}% of samples above " +
                    "${String.format(java.util.Locale.ROOT, "%.0f", highRpmThreshold)} RPM show overboosting by avg " +
                    "${String.format(java.util.Locale.ROOT, "%.0f", avgOverboost)} mbar. " +
                    "Review KFLDRL high-RPM columns and KFDLULS overboost protection threshold."
            )
        }

        return warnings
    }

    /**
     * Detect VVT cam changeover notch: a narrow RPM band where boost error abruptly
     * changes sign, caused by KFPBRK/KFNW cam position changes altering the
     * combustion chamber pressure correction factor.
     *
     * FR reference (me7-raw.txt): "KFPBRK — Correction factor for combustion chamber
     * pressure", "KFNW — cam changeover RPM". The cam changeover modifies the
     * pressure→load conversion, causing a transient mismatch in the PID's boost
     * request that appears as a notch in the boost curve.
     *
     * This is universal to any ME7 ECU with variable valve timing.
     */
    fun buildCamChangoverWarnings(wotEntries: List<WotLogEntry>, isMed17: Boolean = false): List<String> {
        if (wotEntries.size < 30) return emptyList()

        // Group by 200 RPM bins and compute mean signed boost error per bin
        val rpmBins = wotEntries
            .filter { it.rpm in 2000.0..5500.0 }
            .groupBy { (it.rpm / 200).toInt() * 200 }
            .filter { it.value.size >= 5 }
            .toSortedMap()

        if (rpmBins.size < 5) return emptyList()

        val binErrors = rpmBins.map { (rpm, entries) ->
            rpm to entries.map { it.requestedMap - it.actualMap }.average()
        }

        // Look for sign changes with large magnitude swing in a narrow RPM range
        val warnings = mutableListOf<String>()

        for (i in 1 until binErrors.size - 1) {
            val prev = binErrors[i - 1]
            val curr = binErrors[i]
            val next = binErrors[i + 1]

            // Notch: error dips negative (overboost) then recovers, or spikes positive then recovers
            val signChange = (prev.second > 0 && curr.second < -30 && next.second > -20) ||
                (prev.second < 0 && curr.second > 30 && next.second < 20)
            val magnitudeSwing = abs(curr.second - prev.second) > 60

            if (signChange && magnitudeSwing) {
                val notchRpm = curr.first
                warnings.add(
                    if (isMed17) {
                        "INFO: VVT Cam Changeover Notch: Boost error sign flip at ~${notchRpm} RPM " +
                            "(${String.format(java.util.Locale.ROOT, "%+.0f", prev.second)} → ${String.format(java.util.Locale.ROOT, "%+.0f", curr.second)} → " +
                            "${String.format(java.util.Locale.ROOT, "%+.0f", next.second)} mbar). " +
                            "Cam phasing transition alters volumetric efficiency (fupsrls_w). " +
                            "Review VVT cam changeover and KFLDRL/KFLDIMX around ${notchRpm} RPM."
                    } else {
                        "INFO: VVT Cam Changeover Notch: Boost error sign flip at ~${notchRpm} RPM " +
                            "(${String.format(java.util.Locale.ROOT, "%+.0f", prev.second)} → ${String.format(java.util.Locale.ROOT, "%+.0f", curr.second)} → " +
                            "${String.format(java.util.Locale.ROOT, "%+.0f", next.second)} mbar). " +
                            "This is likely caused by the KFPBRK/KFNW cam position change altering the " +
                            "pressure→load conversion. Consider moving the cam changeover RPM (KFNW/KFNWWL) " +
                            "above this region, or using KFLDHBN to limit boost request instead of LDRXN."
                    }
                )
                break
            }
        }

        return warnings
    }
}
