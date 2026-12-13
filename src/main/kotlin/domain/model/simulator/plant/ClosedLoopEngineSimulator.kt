package domain.model.simulator.plant

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import domain.model.plsol.Plsol
import domain.model.rlsol.Rlsol
import domain.model.simulator.Me7Simulator
import domain.model.simulator.PidSimulator
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

/** User-configurable "What-If" operating conditions for a simulated pull. */
data class SimulationConditions(
    val startRpm: Double = 2500.0,
    val endRpm: Double = 6500.0,
    val baroMbar: Double = 1013.0,
    val iatC: Double = 25.0,
    val coolantC: Double = 90.0,
    val gear: Int = 3,
    val dtSec: Double = 0.02, // 50 Hz Bosch LDR controller cycle
    /** Optional What-If physical injector swap ratio (`newPhysicalCc / basePhysicalCc`, e.g. 750/550 = 1.364). */
    val hardwareInjectorFlowRatio: Double = 1.0,
    /** Optional What-If max target load override (%, overrides LDRXN/baseline load ceiling when non-null). */
    val targetLoadOverridePct: Double? = null,
    /** Optional initial manifold pressure (mbar) at start of pull; null uses pre-spool default. */
    val initialPressureMbar: Double? = null
)

/** One 50 Hz time-step of a closed-loop simulated WOT pull. */
data class SimulatedStep(
    val timeSec: Double,
    val rpm: Double,
    // Link 1: torque & load target
    val targetLoadUncappedPct: Double,
    val rlsolPct: Double,
    val torqueCapped: Boolean,
    // Link 2: VE forward (rlsol -> pssol -> plsol)
    val pssolMbar: Double,
    val plsolMbar: Double,
    // Link 3: closed-loop boost PID <-> turbo plant
    val pvdksMbar: Double,
    val relativeBoostMbar: Double,
    val ldeMbar: Double,
    val wgdcPct: Double,
    val lditvPct: Double,
    val kfldimxLimitPct: Double,
    val pidMode: PidSimulator.PidMode,
    // Link 4: physical engine airflow vs ECU measured load
    val rlTruePct: Double,
    val rlEcuPct: Double,
    val airflowKgH: Double,
    // Link 5: fueling & lambda
    val targetLambda: Double,
    val predictedLambda: Double,
    val predictedStftPct: Double,
    // Link 6: ignition, knock risk, virtual dyno
    val timingDeg: Double,
    val timingDeltaDeg: Double,
    val optimalTimingDeg: Double,
    val knockRisk: KnockRiskLevel,
    val torqueNm: Double,
    val powerHp: Double,
    val dominantError: Me7Simulator.ErrorSource
)

/** High-level KPI metrics summarizing a simulated pull. */
data class PullMetrics(
    val peakBoostMbar: Double,
    val peakBoostPsi: Double,
    val peakLoadPct: Double,
    val peakTorqueNm: Double,
    val peakTorqueRpm: Double,
    val peakPowerHp: Double,
    val peakPowerRpm: Double,
    val pullTimeSec: Double,           // Time spent from 3000 (or startRpm) to 6500 (or endRpm)
    val maxOvershootMbar: Double,
    val meanAbsBoostErrorMbar: Double,
    val oscillationCount: Int,
    val windupPctOfPull: Double,
    val meanStftPct: Double,
    val maxAbsStftPct: Double,
    val worstLeanLambdaError: Double,  // max(predictedLambda - targetLambda)
    val highKnockRiskSteps: Int,
    val moderateKnockRiskSteps: Int,
    val torqueCappedSteps: Int,
    val dominantBottleneck: Me7Simulator.ErrorSource
)

/** Complete output of a closed-loop WOT pull simulation for a single BIN. */
data class PullSimulationResult(
    val calibrationLabel: String,
    val conditions: SimulationConditions,
    val steps: List<SimulatedStep>,
    val metrics: PullMetrics,
    val knockAudit: List<KnockRiskAssessment> = emptyList()
) {
    /**
     * Exports this simulated pull in [Me7LogFileContract.Header] format so it can be fed directly
     * back into MxT's Closed Loop, Open Loop, LDRPID, and Optimizer pipelines.
     */
    fun toMe7LogMap(): Map<Me7LogFileContract.Header, List<Double>> {
        val baro = conditions.baroMbar
        return mapOf(
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to steps.map { it.timeSec },
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to steps.map { it.rpm },
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to steps.map { 100.0 },
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to steps.map { baro },
            Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER to steps.map { conditions.iatC },
            Me7LogFileContract.Header.REQUESTED_LOAD_HEADER to steps.map { it.rlsolPct },
            Me7LogFileContract.Header.ENGINE_LOAD_HEADER to steps.map { it.rlTruePct },
            Me7LogFileContract.Header.ACTUAL_LOAD_HEADER to steps.map { it.rlTruePct },
            Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER to steps.map { it.pssolMbar },
            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to steps.map { it.pvdksMbar },
            Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to steps.map { it.wgdcPct },
            Me7LogFileContract.Header.SELECTED_GEAR_HEADER to steps.map { conditions.gear.toDouble() },
            Me7LogFileContract.Header.STFT_COLUMN_HEADER to steps.map { 1.0 + it.predictedStftPct / 100.0 },
            Me7LogFileContract.Header.LTFT_COLUMN_HEADER to steps.map { 1.0 },
            Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER to steps.map { 0.0 },
            Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER to steps.map { it.targetLambda },
            Me7LogFileContract.Header.WIDE_BAND_O2_HEADER to steps.map { it.predictedLambda },
            Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER to steps.map { it.airflowKgH / 3.6 }
        )
    }

    /**
     * Exports this simulated pull in [Med17LogFileContract.Header] format for MED17 E2E tests.
     */
    fun toMed17LogMap(): Map<Med17LogFileContract.Header, List<Double>> {
        val baro = conditions.baroMbar
        return mapOf(
            Med17LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to steps.map { it.timeSec },
            Med17LogFileContract.Header.RPM_COLUMN_HEADER to steps.map { it.rpm },
            Med17LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to steps.map { 100.0 },
            Med17LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to steps.map { baro },
            Med17LogFileContract.Header.INTAKE_TEMPERATURE_HEADER to steps.map { conditions.iatC },
            Med17LogFileContract.Header.REQUESTED_LOAD_HEADER to steps.map { it.rlsolPct },
            Med17LogFileContract.Header.ENGINE_LOAD_HEADER to steps.map { it.rlTruePct },
            Med17LogFileContract.Header.REQUESTED_PRESSURE_HEADER to steps.map { it.pssolMbar },
            Med17LogFileContract.Header.PRE_THROTTLE_PRESSURE_HEADER to steps.map { it.pvdksMbar },
            Med17LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to steps.map { it.pvdksMbar },
            Med17LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to steps.map { it.wgdcPct },
            Med17LogFileContract.Header.LDR_DUTY_CYCLE_HEADER to steps.map { it.wgdcPct },
            Med17LogFileContract.Header.SELECTED_GEAR_HEADER to steps.map { conditions.gear.toDouble() },
            Med17LogFileContract.Header.STFT_COLUMN_HEADER to steps.map { 1.0 + it.predictedStftPct / 100.0 },
            Med17LogFileContract.Header.STFT_MIXED_COLUMN_HEADER to steps.map { 1.0 + it.predictedStftPct / 100.0 },
            Med17LogFileContract.Header.LTFT_COLUMN_HEADER to steps.map { 1.0 },
            Med17LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER to steps.map { 1.0 },
            Med17LogFileContract.Header.REQUESTED_LAMBDA_HEADER to steps.map { it.targetLambda },
            Med17LogFileContract.Header.WIDE_BAND_O2_HEADER to steps.map { it.predictedLambda }
        )
    }
}

/** Side-by-side comparison of Base vs Candidate/Draft BIN simulated on the same physical engine plant. */
data class BinComparisonResult(
    val plant: EnginePlantModel,
    val baseResult: PullSimulationResult,
    val candidateResult: PullSimulationResult,
    val mapChanges: List<MapChangeSummary>,
    val knockAudit: List<KnockRiskAssessment>,
    val highlights: List<String>
)

/**
 * Closed-loop 50 Hz ECU + physical engine plant simulator for ME7 and MED17.
 *
 * Drives the identified [EnginePlantModel] in true closed loop: the candidate BIN's
 * torque structure (`LDRXN`/`KFMIOP`/`KFMIRL`), forward VE model (`PLSOL`/`KFURL`/`KFPRG`/`KFPBRK`),
 * dual-mode boost PID (`KFLDRL`/`KFLDIMX`/`KFLDRQ0-2`), fueling (`MLHFM`/`KRKTE`/`RKW`), and
 * ignition (`KFZW`/`KFZWOP`) interact dynamically with the physical turbo, engine airflow,
 * fueling, and drivetrain inertia models at every 20 ms step.
 */
object ClosedLoopEngineSimulator {

    private const val VPSSPLS = 1.016
    private const val MBAR_TO_PSI = 0.0145038
    private const val MAX_SIM_TIME_SEC = 20.0

    /**
     * Simulates BOTH [base] and [candidate] BINs on the same calibrated [plant] under identical
     * [conditions] and produces a full comparison with map diffs, knock audit, and takeaways.
     */
    fun compareBins(
        plant: EnginePlantModel,
        base: EcuCalibrationSnapshot,
        candidate: EcuCalibrationSnapshot,
        conditions: SimulationConditions = defaultConditionsFor(plant)
    ): BinComparisonResult {
        val baseRes = simulatePull(plant, base, conditions, referenceBase = base)
        val candRes = simulatePull(plant, candidate, conditions, referenceBase = base)
        val changes = base.diffAgainst(candidate)
        val knockAudit = plant.knock.auditKfzwTable(base, candidate)
        val highlights = buildHighlights(baseRes, candRes, candidate, changes, knockAudit)
        return BinComparisonResult(
            plant = plant,
            baseResult = baseRes,
            candidateResult = candRes,
            mapChanges = changes,
            knockAudit = knockAudit,
            highlights = highlights
        )
    }

    /** Sensible pull defaults derived from the car's calibrated plant summary. */
    fun defaultConditionsFor(plant: EnginePlantModel): SimulationConditions {
        val s = plant.summary
        val start = s.minLoggedRpm.coerceIn(2000.0, 3200.0)
        val end = s.maxLoggedRpm.coerceIn(max(start + 1500.0, 5500.0), 7200.0)
        return SimulationConditions(
            startRpm = start,
            endRpm = end,
            baroMbar = s.refBaroMbar,
            iatC = s.refIatC,
            gear = s.dominantGear.coerceIn(2, 5)
        )
    }

    /**
     * Runs a closed-loop 50 Hz WOT pull simulation for [calibration] on [plant].
     */
    fun simulatePull(
        plant: EnginePlantModel,
        calibration: EcuCalibrationSnapshot,
        conditions: SimulationConditions = defaultConditionsFor(plant),
        referenceBase: EcuCalibrationSnapshot = plant.baseCalibration
    ): PullSimulationResult {
        val dt = conditions.dtSec.coerceIn(0.005, 0.1)
        val startRpm = conditions.startRpm.coerceIn(1500.0, 6500.0)
        val endRpm = conditions.endRpm.coerceIn(startRpm + 300.0, 8000.0)
        val baro = conditions.baroMbar.coerceIn(650.0, 1120.0)
        val iat = conditions.iatC.coerceIn(-20.0, 110.0)
        val clt = conditions.coolantC.coerceIn(40.0, 120.0)

        var rpm = startRpm
        var timeSec = 0.0
        // Pre-spool initial pressure (slightly above atmospheric at WOT tip-in)
        var pvdks = conditions.initialPressureMbar ?: (baro + 0.30 * (plant.turbo.steadyStateAbsPressure(startRpm, 0.0, baro, iat) - baro))
        var lditv = 0.0
        var prevLde = 0.0
        var pidMode = PidSimulator.PidMode.DYNAMIC

        val steps = mutableListOf<SimulatedStep>()
        val me7Cal = calibration.toMe7CalibrationSet()

        while (rpm <= endRpm && timeSec <= MAX_SIM_TIME_SEC) {
            val step = stepOnce(
                timeSec = timeSec,
                rpm = rpm,
                pvdksIn = pvdks,
                lditvIn = lditv,
                prevLde = prevLde,
                pidModeIn = pidMode,
                dt = dt,
                baro = baro,
                iat = iat,
                clt = clt,
                plant = plant,
                calibration = calibration,
                me7Cal = me7Cal,
                referenceBase = referenceBase,
                conditions = conditions
            )
            steps += step.simulatedStep
            pvdks = step.nextPvdks
            lditv = step.nextLditv
            prevLde = step.simulatedStep.ldeMbar
            pidMode = step.nextPidMode

            val accel = plant.dyno.predictRpmAccel(rpm, step.simulatedStep.torqueNm, conditions.gear)
            rpm += accel * dt
            timeSec += dt
        }

        val metrics = computeMetrics(steps, startRpm, endRpm, dt)
        val audit = plant.knock.auditKfzwTable(referenceBase, calibration)
        return PullSimulationResult(
            calibrationLabel = calibration.label,
            conditions = conditions,
            steps = steps,
            metrics = metrics,
            knockAudit = audit
        )
    }

    /**
     * Replays a real logged pull's RPM/time trajectory through the closed-loop ECU + turbo/VE/fuel
     * plant (used by [PlantBacktestValidator] so backtest RMSE isn't distorted by gear/shift timing).
     */
    fun replayPullOverLoggedRpm(
        plant: EnginePlantModel,
        calibration: EcuCalibrationSnapshot,
        pull: LoggedWotPull,
        referenceBase: EcuCalibrationSnapshot = plant.baseCalibration
    ): PullSimulationResult {
        val pts = pull.samples
        if (pts.isEmpty()) {
            return PullSimulationResult(
                calibration.label,
                defaultConditionsFor(plant),
                emptyList(),
                emptyMetrics()
            )
        }
        val first = pts.first()
        val cond = SimulationConditions(
            startRpm = first.rpm,
            endRpm = pts.last().rpm,
            baroMbar = first.baroMbar,
            iatC = first.iatC,
            coolantC = first.coolantC,
            gear = if (pull.gear in 1..7) pull.gear else 3,
            initialPressureMbar = if (first.actualMapMbar.isFinite()) first.actualMapMbar else null
        )

        var pvdks = if (first.actualMapMbar.isFinite()) first.actualMapMbar else first.baroMbar
        var lditv = if (first.wgdcPct.isFinite()) (first.wgdcPct * 0.5).coerceIn(0.0, 80.0) else 0.0
        var prevLde = 0.0
        var pidMode = PidSimulator.PidMode.DYNAMIC
        val me7Cal = calibration.toMe7CalibrationSet()
        val steps = mutableListOf<SimulatedStep>()
        val t0 = first.timeSec

        for (i in pts.indices) {
            val s = pts[i]
            val dt = if (i == 0) 0.02 else (s.timeSec - pts[i - 1].timeSec).coerceIn(0.005, 0.25)
            val step = stepOnce(
                timeSec = s.timeSec - t0,
                rpm = s.rpm,
                pvdksIn = pvdks,
                lditvIn = lditv,
                prevLde = prevLde,
                pidModeIn = pidMode,
                dt = dt,
                baro = s.baroMbar,
                iat = s.iatC,
                clt = s.coolantC,
                plant = plant,
                calibration = calibration,
                me7Cal = me7Cal,
                referenceBase = referenceBase,
                conditions = cond
            )
            steps += step.simulatedStep
            pvdks = step.nextPvdks
            lditv = step.nextLditv
            prevLde = step.simulatedStep.ldeMbar
            pidMode = step.nextPidMode
        }

        val metrics = computeMetrics(steps, cond.startRpm, cond.endRpm, 0.02)
        return PullSimulationResult(calibration.label, cond, steps, metrics)
    }

    // ── Single 50 Hz closed-loop control + plant step ────────────────────

    private data class StepTransition(
        val simulatedStep: SimulatedStep,
        val nextPvdks: Double,
        val nextLditv: Double,
        val nextPidMode: PidSimulator.PidMode
    )

    private fun stepOnce(
        timeSec: Double,
        rpm: Double,
        pvdksIn: Double,
        lditvIn: Double,
        prevLde: Double,
        pidModeIn: PidSimulator.PidMode,
        dt: Double,
        baro: Double,
        iat: Double,
        clt: Double,
        plant: EnginePlantModel,
        calibration: EcuCalibrationSnapshot,
        me7Cal: Me7Simulator.CalibrationSet,
        referenceBase: EcuCalibrationSnapshot,
        conditions: SimulationConditions
    ): StepTransition {
        // ── Link 1: Torque & Load Ceilings -> rlsol ────────────────────
        val rawCandLdrxn = calibration.ldrxnAt(rpm)
        // ME7 KFTARX hot-IAT LDRXN derating (typically 1.00 at <=40°C, drops at >=60°C)
        val candLdrxn = if (rawCandLdrxn != null && calibration.platform == EcuPlatform.ME7) {
            val kftarxScale = calibration.kftarxAt(rpm, iat) ?: 1.0
            rawCandLdrxn * kftarxScale
        } else rawCandLdrxn
        val baseIrlMax = referenceBase.kfmirlMaxLoadAt(rpm)
        val candIrlMax = calibration.kfmirlMaxLoadAt(rpm)
        val med17TqLimPct = if (calibration.platform == EcuPlatform.MED17) {
            calibration.med17MaxTorquePctAt(rpm, conditions.gear)
        } else null
        val med17RlFromTorque = if (med17TqLimPct != null) {
            calibration.kfmirlAt(rpm, med17TqLimPct) ?: candIrlMax
        } else null
        val med17RlFromTemp = if (calibration.platform == EcuPlatform.MED17) {
            calibration.kfrlxtsrnAt(rpm, iat)
        } else null

        var torqueCapped = false
        val uncappedTarget = when {
            conditions.targetLoadOverridePct != null -> conditions.targetLoadOverridePct
            // MED17 Funktionsrahmen: WOT load = min(KFMIRL(maxTorquePct), KFRLXTSRN(rpm, iat))
            calibration.platform == EcuPlatform.MED17 && (med17RlFromTorque != null || med17RlFromTemp != null) -> {
                val tqRl = med17RlFromTorque ?: Double.POSITIVE_INFINITY
                val tempRl = med17RlFromTemp ?: Double.POSITIVE_INFINITY
                if (med17RlFromTorque != null && med17RlFromTemp != null && tqRl < tempRl * 0.96 && rpm >= 2800.0) {
                    torqueCapped = true
                }
                min(tqRl, tempRl)
            }
            candLdrxn != null -> candLdrxn
            plant.airflow.hasLoggedWotRlsol -> {
                val baseWot = plant.airflow.baselineWotLoadAt(rpm)
                val irlScale = if (baseIrlMax != null && candIrlMax != null && baseIrlMax > 20.0) {
                    (candIrlMax / baseIrlMax).coerceIn(0.6, 1.8)
                } else 1.0
                baseWot * irlScale
            }
            candIrlMax != null -> candIrlMax
            else -> 185.0
        }.coerceIn(40.0, 480.0)

        // Check ME7 torque structure cap through KFMIOP -> KFMIRL when LDRXN is explicitly mapped
        // (or when a draft lowers KFMIRL/KFMIOP relative to base). On MED17, KLMDMXNMOT/KFMDRLMXNMOT
        // already applied the torque ceiling directly through KFMIRL above.
        val enforceMe7TorqueCap = calibration.platform != EcuPlatform.MED17 && (
            candLdrxn != null ||
                conditions.targetLoadOverridePct != null ||
                (baseIrlMax != null && candIrlMax != null && candIrlMax < baseIrlMax * 0.98)
            )
        var rlsol = uncappedTarget
        if (enforceMe7TorqueCap && candIrlMax != null && candIrlMax < uncappedTarget * 0.97 && rpm >= 3000.0) {
            rlsol = candIrlMax
            torqueCapped = true
        }
        val iopMaxAxis = calibration.kfmiopMaxLoadAxis()
        if (enforceMe7TorqueCap && iopMaxAxis != null && calibration.kfmiop != null && calibration.kfmirl != null && rpm >= 3200.0) {
            val maxTqFromIop = calibration.kfmiopAt(rpm, min(uncappedTarget, iopMaxAxis))
            if (maxTqFromIop != null && maxTqFromIop > 0.0) {
                val loadFromIopTq = calibration.kfmirlAt(rpm, maxTqFromIop)
                if (loadFromIopTq != null && loadFromIopTq < rlsol * 0.95) {
                    rlsol = loadFromIopTq
                    torqueCapped = true
                }
            }
        }

        // ── Link 2: rlsol -> pssol -> plsol (+ pressure-ratio & absolute boost ceilings) ──
        val isMed17 = calibration.platform == EcuPlatform.MED17
        val med17Fups = if (isMed17) plant.airflow.med17FupsrlsAt(rpm) else null
        val med17Pbrints = if (isMed17) plant.airflow.med17PbrintsAt(rpm) ?: 0.0 else 0.0
        val veScale = interpolateGrid(plant.airflow.rpmGrid, plant.airflow.veScaleByRpm, rpm).coerceIn(0.50, 1.85)
        // On ME7, ECU computes pssol from its own calibrated KFURL/KFPRG/KFPBRK when KFURL is mapped;
        // on MED17, native FR psrs_w = rlsol / fupsrls_w + pbrints_w (no VPSSPLS = 1.016 factor!).
        val ecuKfurl = if (!isMed17 && calibration.kfurl != null) {
            me7Cal.kfurlAt(rpm)
        } else {
            me7Cal.kfurlAt(rpm) * veScale
        }
        var plsol: Double
        val pssol: Double
        if (isMed17 && med17Fups != null) {
            val ds1Direct = if (conditions.targetLoadOverridePct == null) calibration.ds1BoostTargetAt(rpm) else null
            val rawMed17Ps = (rlsol / med17Fups + med17Pbrints).coerceIn(baro, 5500.0)
            plsol = (ds1Direct ?: rawMed17Ps).coerceIn(baro, 5500.0)
        } else {
            val rawPssol = Plsol.pssol(
                pu = baro,
                ps = pvdksIn.coerceAtLeast(100.0),
                tans = iat,
                tmot = clt,
                kfurl = ecuKfurl,
                rlsol = rlsol,
                kfprg = me7Cal.kfprgAt(rpm),
                fpbrkds = me7Cal.kfpbrkAt(rlsol.coerceIn(0.0, 480.0), rpm)
            ).coerceIn(baro, 5500.0)
            plsol = if (isMed17) rawPssol else (rawPssol / VPSSPLS).coerceAtLeast(baro)
        }

        // Apply compressor pressure-ratio ceilings (ME7 KFLDHBN; MED17 KFVNTUXS, KFVVTVATU, PVDSRXABS)
        if (conditions.targetLoadOverridePct == null) {
            var pressureCeiling = 5500.0
            calibration.kfldhbnAt(rpm, iat)?.let { pr -> pressureCeiling = min(pressureCeiling, baro * pr) }
            calibration.kfvntuxsAt(rpm, baro)?.let { pr -> pressureCeiling = min(pressureCeiling, baro * pr) }
            calibration.kfvvtvatuAt(rpm, iat)?.let { pr -> pressureCeiling = min(pressureCeiling, baro * pr) }
            calibration.pvdsrxabs?.takeIf { it in 1200.0..5500.0 }?.let { absMax ->
                pressureCeiling = min(pressureCeiling, absMax)
            }
            if (plsol > pressureCeiling) {
                plsol = pressureCeiling.coerceAtLeast(baro)
            }
        }
        pssol = if (isMed17) plsol else (plsol * VPSSPLS).coerceAtLeast(baro)

        // ── Link 3: Closed-Loop Bosch LDRPID <-> TurboPlantModel ───────
        val lde = plsol - pvdksIn
        val relSetpointMbar = (plsol - baro).coerceAtLeast(0.0)
        val dynamicThreshold = max(50.0, relSetpointMbar * 0.06)

        val pidMode = when (pidModeIn) {
            PidSimulator.PidMode.DYNAMIC ->
                if (timeSec > 0.0 && prevLde > 0.0 && lde <= 0.0) PidSimulator.PidMode.QUASI_STATIONARY
                else PidSimulator.PidMode.DYNAMIC
            PidSimulator.PidMode.QUASI_STATIONARY ->
                if (lde > dynamicThreshold) PidSimulator.PidMode.DYNAMIC
                else PidSimulator.PidMode.QUASI_STATIONARY
        }

        val maxWgdcPct = if (isMed17) 100.0 else 95.0
        val nextLditv: Double
        val wgdc: Double
        val imxLimit: Double
        if (plant.turbo.isExternalBoostControl) {
            val rawImx = calibration.kfldimxAt(rpm, relSetpointMbar, plsol)
            val imxAmb = calibration.imxAmbOffsetAt(rpm, iat)
            imxLimit = rawImx?.takeIf { it.isFinite() && it > 0.0 }
                ?.let { (it + imxAmb).coerceIn(0.0, maxWgdcPct) } ?: 0.0
            nextLditv = 0.0
            wgdc = 0.0
        } else {
            val isDynamic = pidMode == PidSimulator.PidMode.DYNAMIC
            val q0Map = calibration.kfldrq0 ?: if (isDynamic) calibration.ldrq0dy else null
            val q1Map = calibration.kfldrq1 ?: if (isDynamic) calibration.ldrq1dy else calibration.ldrq1st
            val q0Raw = calibration.pidGainAt(calibration.kfldrq0, rpm, lde)
                ?: calibration.me7Pid1dGain(isDynamic, 'P', rpm)
            val q1Raw = calibration.pidGainAt(calibration.kfldrq1, rpm, lde)
                ?: calibration.me7Pid1dGain(isDynamic, 'I', rpm)
            val q2Raw = calibration.pidGainAt(calibration.kfldrq2, rpm, lde)
            // Normalize typical Bosch Q0/Q1/Q2 scaling consistently per map (no discontinuous jump at 0.5)
            val pGainDyn = normalizePidGain(q0Map, q0Raw, default = 5.5, maxGain = 18.0)
            val pGainStat = if (calibration.kfldrq0 == null && calibration.ldrq0s != null) {
                normalizePidGain(null, calibration.ldrq0s, default = pGainDyn * 0.35, maxGain = 18.0)
            } else {
                pGainDyn * 0.35
            }
            val iGainDyn = normalizePidGain(q1Map, q1Raw, default = 4.5, maxGain = 14.0)
            val iGainStat = if (calibration.kfldrq1 == null && calibration.ldrq1st != null) {
                normalizePidGain(calibration.ldrq1st, calibration.me7Pid1dGain(false, 'I', rpm), default = iGainDyn * 0.35, maxGain = 14.0)
            } else {
                iGainDyn * 0.35
            }
            val dGainDyn = normalizePidGain(calibration.kfldrq2, q2Raw, default = 0.6, maxGain = 8.0)

            val dtScale = dt / 0.02
            val ldptv: Double
            val ldrdtv: Double
            when (pidMode) {
                PidSimulator.PidMode.DYNAMIC -> {
                    ldptv = (pGainDyn - dGainDyn * 0.3).coerceAtLeast(0.5) * (lde / 100.0)
                    ldrdtv = if (timeSec > 0.0) dGainDyn * ((lde - prevLde) / 100.0) / dtScale.coerceAtLeast(0.25) else 0.0
                }
                PidSimulator.PidMode.QUASI_STATIONARY -> {
                    ldptv = pGainStat * (lde / 100.0)
                    ldrdtv = 0.0
                }
            }

            val effectiveIGain = if (pidMode == PidSimulator.PidMode.DYNAMIC) iGainDyn else iGainStat
            val rawImx = calibration.kfldimxAt(rpm, relSetpointMbar, plsol)
            val imxAmb = calibration.imxAmbOffsetAt(rpm, iat)
            imxLimit = ((rawImx?.takeIf { it.isFinite() && it > 0.0 } ?: maxWgdcPct) + imxAmb).coerceIn(0.0, maxWgdcPct)
            nextLditv = (lditvIn + effectiveIGain * (lde / 100.0) * dtScale).coerceIn(0.0, imxLimit)

            val ldtv = (ldptv + nextLditv + ldrdtv).coerceIn(0.0, maxWgdcPct)
            wgdc = (calibration.kfldrlAt(rpm, ldtv) ?: ldtv).coerceIn(0.0, maxWgdcPct)
        }

        // Advance physical turbo plant one step
        val pSteady = plant.turbo.steadyStateAbsPressure(rpm, wgdc, baro, iat)
        val alpha = (dt / plant.turbo.tauSec(rpm)).coerceIn(0.0, 1.0)
        val nextPvdks = (pvdksIn + (pSteady - pvdksIn) * alpha).coerceIn(baro * 0.8, 5500.0)

        // ── Link 4: Physical airflow & ECU measured load ───────────────
        val rlTrue = plant.airflow.trueLoadPct(rpm, pvdksIn, baro, iat, clt, referenceBase)
        val airflowKgH = plant.airflow.trueAirflowKgH(rpm, rlTrue)
        // On MAF-based ME7, MLHFM directly determines ECU measured load (rl_w); on speed-density MED17,
        // rl_w comes from native (ps - pbrints_w) * fupsrls_w.
        val mlhfmRatio = if (!isMed17) plant.fueling.mlhfmAirflowRatio(referenceBase, calibration, airflowKgH) else 1.0
        val rlEcu = if (isMed17 && med17Fups != null) {
            ((pvdksIn.coerceAtLeast(100.0) - med17Pbrints).coerceAtLeast(0.0) * med17Fups).coerceIn(5.0, 500.0)
        } else {
            val baseModelRl = Rlsol.rlsol(
                pu = baro,
                ps = pvdksIn.coerceAtLeast(100.0),
                tans = iat,
                tmot = clt,
                kfurl = ecuKfurl,
                plsol = pvdksIn.coerceAtLeast(100.0),
                kfprg = me7Cal.kfprgAt(rpm),
                fpbrkds = me7Cal.kfpbrkAt(rlTrue.coerceIn(0.0, 480.0), rpm)
            )
            (baseModelRl * mlhfmRatio).coerceIn(5.0, 500.0)
        }

        // ── Link 5: Fueling & Lambda ───────────────────────────────────
        val estimatedEgtC = 520.0 + rlTrue * 1.9 + (rpm - 2500.0).coerceAtLeast(0.0) * 0.035
        val baseTrim = plant.fueling.baseTrimFactorAt(rpm, rlTrue)
        val baseLoggedLam = plant.fueling.targetLambdaAt(rpm, rlTrue)
        val baseCalLam = referenceBase.targetLambdaAt(rpm, rlTrue, estimatedEgtC)
        val candCalLam = calibration.targetLambdaAt(rpm, rlTrue, estimatedEgtC)
        val targetLam = if (baseCalLam != null && candCalLam != null) {
            (baseLoggedLam + (candCalLam - baseCalLam)).coerceIn(0.62, 1.05)
        } else {
            baseLoggedLam
        }
        val fuelRatio = plant.fueling.commandedFuelRatio(
            base = referenceBase,
            candidate = calibration,
            rpm = rpm,
            loadPct = rlTrue,
            trueAirflowKgH = airflowKgH,
            hardwareInjectorFlowRatio = conditions.hardwareInjectorFlowRatio,
            targetLambda = targetLam,
            batteryVolts = plant.fueling.refBatteryVolts
        )
        val totalFuelErrorFactor = (baseTrim / fuelRatio).coerceIn(0.50, 1.60)
        // Closed-loop wideband (MED17 / ME7.5) absorbs up to ±25% via STFT before lambda drifts off target;
        // narrowband ME7.1 runs open-loop at WOT enrichment so lambda shifts directly with fueling error.
        val closedLoopWideband = isMed17 || plant.fueling.hasWidebandClosedLoopWot
        val predictedStftPct: Double
        val predictedLambda: Double
        if (closedLoopWideband) {
            val clampedStft = totalFuelErrorFactor.coerceIn(0.75, 1.25)
            predictedStftPct = (clampedStft - 1.0) * 100.0
            val uncompensatedResidual = totalFuelErrorFactor / clampedStft
            predictedLambda = (targetLam * uncompensatedResidual).coerceIn(0.55, 1.35)
        } else {
            predictedStftPct = (totalFuelErrorFactor - 1.0) * 100.0
            predictedLambda = (targetLam * totalFuelErrorFactor).coerceIn(0.55, 1.35)
        }

        // ── Link 6: Ignition, Knock Risk & Virtual Dyno ────────────────
        // On MAF-based ME7, editing MLHFM shifts ECU load lookup (rl_w) in KFZW/KFZWOP!
        val candLoadForTiming = if (!isMed17 && abs(mlhfmRatio - 1.0) > 1e-4) {
            (rlTrue * mlhfmRatio).coerceIn(5.0, 500.0)
        } else rlTrue
        val baseTiming = referenceBase.kfzwAt(rpm, rlTrue) ?: 10.0
        val candTiming = calibration.kfzwAt(rpm, candLoadForTiming) ?: baseTiming
        val optTiming = calibration.kfzwopAt(rpm, rlTrue) ?: (baseTiming + 6.0)
        val knockAssessment = plant.knock.assess(rpm, rlTrue, baseTiming, candTiming)

        val torqueNm = plant.dyno.predictTorqueNm(
            rpm = rpm,
            actualLoadPct = rlTrue,
            timingDeg = candTiming,
            optimalTimingDeg = optTiming,
            baseTimingDeg = baseTiming
        )
        val powerHp = DynoPlantModel.torqueToHp(torqueNm, rpm)

        // ── 4-Link Chain Diagnosis ─────────────────────────────────────
        val boostError = pssol - pvdksIn
        val veRatio = if (rlEcu > 5.0) rlTrue / rlEcu else 1.0
        val pssolErr = 0.0 // simulated pssol is self-consistent with candidate VE model
        val dominant = Me7Simulator.diagnoseChain(
            torqueLimited = torqueCapped,
            pssolError = pssolErr,
            boostError = if (rpm >= 3400.0) boostError else 0.0,
            kfpbrkCorrectionFactor = veRatio
        )

        val step = SimulatedStep(
            timeSec = timeSec,
            rpm = rpm,
            targetLoadUncappedPct = uncappedTarget,
            rlsolPct = rlsol,
            torqueCapped = torqueCapped,
            pssolMbar = pssol,
            plsolMbar = plsol,
            pvdksMbar = pvdksIn,
            relativeBoostMbar = (pvdksIn - baro).coerceAtLeast(0.0),
            ldeMbar = lde,
            wgdcPct = wgdc,
            lditvPct = nextLditv,
            kfldimxLimitPct = imxLimit,
            pidMode = pidMode,
            rlTruePct = rlTrue,
            rlEcuPct = rlEcu,
            airflowKgH = airflowKgH,
            targetLambda = targetLam,
            predictedLambda = predictedLambda,
            predictedStftPct = predictedStftPct,
            timingDeg = candTiming,
            timingDeltaDeg = candTiming - baseTiming,
            optimalTimingDeg = optTiming,
            knockRisk = knockAssessment.level,
            torqueNm = torqueNm,
            powerHp = powerHp,
            dominantError = dominant
        )

        return StepTransition(step, nextPvdks, nextLditv, pidMode)
    }

    /**
     * Normalizes Bosch PID gain table units (which vary between raw `%/100mbar` and `%/mbar`
     * across ME7/MED17 XDFs) into `duty-% per 100 mbar` consistently for the entire map,
     * eliminating the discontinuous per-cell jump when a cell crosses `0.5`.
     */
    private fun normalizePidGain(map: domain.math.map.Map3d?, raw: Double?, default: Double, maxGain: Double): Double {
        if (raw == null || !raw.isFinite() || raw <= 0.0) return default
        val mapMax = map?.zAxis
            ?.flatMap { it.asList() }
            ?.filter { it.isFinite() && it > 0.0 }
            ?.maxOrNull()
        val unitMultiplier = when {
            mapMax != null -> if (mapMax < 1.0) 100.0 else 1.0
            else -> if (raw < 1.0) 100.0 else 1.0
        }
        return (raw * unitMultiplier).coerceIn(0.2, maxGain)
    }

    // ── Metrics & Takeaways ──────────────────────────────────────────────

    private fun computeMetrics(
        steps: List<SimulatedStep>,
        startRpm: Double,
        endRpm: Double,
        dt: Double
    ): PullMetrics {
        if (steps.isEmpty()) return emptyMetrics()
        val peakBoostStep = steps.maxByOrNull { it.relativeBoostMbar }!!
        val peakLoad = steps.maxOf { it.rlTruePct }
        val peakTqStep = steps.maxByOrNull { it.torqueNm }!!
        val peakHpStep = steps.maxByOrNull { it.powerHp }!!

        // Pull time between 3000 RPM (or startRpm if higher) and endRpm
        val tLowRpm = max(startRpm, 3000.0)
        val tStart = steps.firstOrNull { it.rpm >= tLowRpm }?.timeSec ?: steps.first().timeSec
        val tEnd = steps.last().timeSec
        val pullTime = (tEnd - tStart).coerceAtLeast(0.0)

        // Boost control metrics after initial spool (>3300 RPM or after 25% of pull)
        val postSpool = steps.filter { it.rpm >= max(startRpm + 700.0, 3300.0) }.ifEmpty { steps }
        val maxOvershoot = postSpool.maxOf { max(0.0, -it.ldeMbar) }
        val meanAbsBoostErr = postSpool.map { abs(it.ldeMbar) }.average()
        var oscillations = 0
        var prevSign = 0.0
        for (s in postSpool) {
            if (abs(s.ldeMbar) > 25.0) {
                val sg = sign(s.ldeMbar)
                if (prevSign != 0.0 && sg != prevSign) oscillations++
                prevSign = sg
            }
        }
        val windupCount = postSpool.count { it.kfldimxLimitPct > 0.0 && it.lditvPct >= it.kfldimxLimitPct * 0.98 && it.ldeMbar > 35.0 }
        val windupPct = 100.0 * windupCount / max(1, postSpool.size)

        val meanStft = steps.map { it.predictedStftPct }.average()
        val maxAbsStft = steps.maxOf { abs(it.predictedStftPct) }
        val worstLean = steps.maxOf { it.predictedLambda - it.targetLambda }
        val highKr = steps.count { it.knockRisk == KnockRiskLevel.HIGH }
        val modKr = steps.count { it.knockRisk == KnockRiskLevel.MODERATE }
        val tqCapped = steps.count { it.torqueCapped }

        val dominantCounts = postSpool.groupingBy { it.dominantError }.eachCount()
        val bottleneck = dominantCounts.entries
            .filter { it.key != Me7Simulator.ErrorSource.ON_TARGET }
            .maxByOrNull { it.value }?.key
            ?: Me7Simulator.ErrorSource.ON_TARGET

        return PullMetrics(
            peakBoostMbar = peakBoostStep.relativeBoostMbar,
            peakBoostPsi = peakBoostStep.relativeBoostMbar * MBAR_TO_PSI,
            peakLoadPct = peakLoad,
            peakTorqueNm = peakTqStep.torqueNm,
            peakTorqueRpm = peakTqStep.rpm,
            peakPowerHp = peakHpStep.powerHp,
            peakPowerRpm = peakHpStep.rpm,
            pullTimeSec = pullTime,
            maxOvershootMbar = maxOvershoot,
            meanAbsBoostErrorMbar = meanAbsBoostErr,
            oscillationCount = oscillations,
            windupPctOfPull = windupPct,
            meanStftPct = meanStft,
            maxAbsStftPct = maxAbsStft,
            worstLeanLambdaError = worstLean,
            highKnockRiskSteps = highKr,
            moderateKnockRiskSteps = modKr,
            torqueCappedSteps = tqCapped,
            dominantBottleneck = bottleneck
        )
    }

    private fun emptyMetrics() = PullMetrics(
        0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0, 0.0, 0.0, 0.0, 0.0, 0, 0, 0,
        Me7Simulator.ErrorSource.ON_TARGET
    )

    private fun buildHighlights(
        base: PullSimulationResult,
        cand: PullSimulationResult,
        candidate: EcuCalibrationSnapshot,
        changes: List<MapChangeSummary>,
        knockAudit: List<KnockRiskAssessment>
    ): List<String> {
        val out = mutableListOf<String>()
        val bm = base.metrics
        val cm = cand.metrics

        val candKfldrlZeroed = candidate.kfldrl?.let { map ->
            val maxCell = map.zAxis.flatMap { row -> row.asList() }.filter { it.isFinite() }.maxOrNull()
            maxCell != null && maxCell <= 1.0
        } ?: false
        if (candKfldrlZeroed) {
            out += "Candidate BIN has KFLDRL set to 0% — boost runs on wastegate spring pressure (0% commanded WGDC)."
        }

        if (changes.isEmpty()) {
            out += "Base and Candidate BINs have identical mapped calibration tables."
        }

        val dBoost = cm.peakBoostMbar - bm.peakBoostMbar
        if (abs(dBoost) >= 15.0) {
            val sign = if (dBoost > 0) "+" else ""
            out += String.format(
                java.util.Locale.ROOT,
                "Peak boost shifts %s%.0f mbar (%s%.1f PSI): %.0f -> %.0f mbar.",
                sign, dBoost, sign, dBoost * MBAR_TO_PSI, bm.peakBoostMbar, cm.peakBoostMbar
            )
        }

        val dHp = cm.peakPowerHp - bm.peakPowerHp
        if (abs(dHp) >= 3.0) {
            val sign = if (dHp > 0) "+" else ""
            out += String.format(
                java.util.Locale.ROOT,
                "Virtual dyno predicts %s%.0f HP (%s%.0f Nm) and %+.2fs pull time.",
                sign, dHp, if (cm.peakTorqueNm >= bm.peakTorqueNm) "+" else "",
                cm.peakTorqueNm - bm.peakTorqueNm, cm.pullTimeSec - bm.pullTimeSec
            )
        }

        if (cm.torqueCappedSteps > 0) {
            out += "Torque structure cap detected: KFMIOP/KFMIRL caps requested load below target on ${cm.torqueCappedSteps} steps."
        }
        if (cm.maxOvershootMbar > 120.0) {
            out += String.format(
                java.util.Locale.ROOT,
                "Boost overshoot warning: peaks %.0f mbar above plsol — review KFLDRL/KFLDIMX.",
                cm.maxOvershootMbar
            )
        }
        if (cm.windupPctOfPull > 35.0 && cm.dominantBottleneck == Me7Simulator.ErrorSource.BOOST_SHORTFALL) {
            out += String.format(
                java.util.Locale.ROOT,
                "I-term clamped at KFLDIMX for %.0f%% of pull with boost shortfall — raise KFLDIMX or check turbo headroom.",
                cm.windupPctOfPull
            )
        }
        if (cm.worstLeanLambdaError > 0.04) {
            out += String.format(
                java.util.Locale.ROOT,
                "Fueling lean warning: predicted WOT lambda runs +%.3f leaner than target (max |STFT| %.1f%%).",
                cm.worstLeanLambdaError, cm.maxAbsStftPct
            )
        } else if (abs(bm.meanStftPct) - abs(cm.meanStftPct) >= 1.5) {
            out += String.format(
                java.util.Locale.ROOT,
                "Fuel trims improved: mean STFT moves from %+.1f%% to %+.1f%%.",
                bm.meanStftPct, cm.meanStftPct
            )
        }

        val highRiskCells = knockAudit.count { it.level == KnockRiskLevel.HIGH }
        if (highRiskCells > 0) {
            out += "Knock risk warning: $highRiskCells KFZW cell(s) advance timing over previously knock-active or unlogged load regions."
        }
        return out
    }
}
