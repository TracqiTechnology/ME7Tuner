package domain.model.simulator.plant

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Quantitative accuracy report from holding out an unseen revision's real logged pull
 * and comparing it against what [ClosedLoopEngineSimulator] predicts using a plant
 * calibrated ONLY on an earlier revision's logs.
 */
data class BacktestReport(
    val trainLabel: String,
    val testLabel: String,
    val testPullRpmRange: Pair<Double, Double>,
    val sampleCount: Int,
    val boostRmseMbar: Double,
    val boostBiasMbar: Double,
    val wgdcRmsePct: Double,
    val loadRmsePct: Double,
    val stftRmsePct: Double,
    val loggedPeakBoostMbar: Double,
    val predictedPeakBoostMbar: Double,
    val loggedDurationSec: Double,
    val predictedDurationSec: Double
)

/**
 * Validates simulator fidelity by calibrating [EnginePlantModel] on training logs/BIN
 * and predicting a held-out test pull (same revision or a different tuned revision!).
 */
object PlantBacktestValidator {

    /**
     * Fits the physical engine plant on [trainSamples] + [trainCalibration], then predicts
     * [testPull] using [testCalibration] without exposing [testPull] to the calibrator.
     */
    fun backtest(
        trainSamples: List<EngineLogSample>,
        trainCalibration: EcuCalibrationSnapshot,
        testPull: LoggedWotPull,
        testCalibration: EcuCalibrationSnapshot
    ): BacktestReport {
        val plant = EnginePlantCalibrator.calibrate(trainSamples, trainCalibration)
        return evaluateOnPull(plant, testPull, testCalibration, trainCalibration.label)
    }

    /** Evaluates an already-calibrated [plant] against a held-out [testPull] on [testCalibration]. */
    fun evaluateOnPull(
        plant: EnginePlantModel,
        testPull: LoggedWotPull,
        testCalibration: EcuCalibrationSnapshot,
        trainLabel: String = plant.baseCalibration.label
    ): BacktestReport {
        val replayed = ClosedLoopEngineSimulator.replayPullOverLoggedRpm(
            plant = plant,
            calibration = testCalibration,
            pull = testPull,
            referenceBase = plant.baseCalibration
        )

        var boostSq = 0.0
        var boostBias = 0.0
        var boostN = 0
        var wgdcSq = 0.0
        var wgdcN = 0
        var loadSq = 0.0
        var loadN = 0
        var stftSq = 0.0
        var stftN = 0

        val n = minOf(testPull.samples.size, replayed.steps.size)
        for (i in 0 until n) {
            val actual = testPull.samples[i]
            val sim = replayed.steps[i]
            if (actual.actualMapMbar.isFinite()) {
                val e = sim.pvdksMbar - actual.actualMapMbar
                boostSq += e * e
                boostBias += e
                boostN++
            }
            if (actual.wgdcPct.isFinite()) {
                val e = sim.wgdcPct - actual.wgdcPct
                wgdcSq += e * e
                wgdcN++
            }
            if (actual.actualLoadPct.isFinite()) {
                val e = sim.rlTruePct - actual.actualLoadPct
                loadSq += e * e
                loadN++
            }
            if (actual.stftFactor.isFinite() && actual.stftFactor in 0.7..1.3 &&
                (actual.closedLoopActive == true || (actual.closedLoopActive == null && abs(actual.stftFactor - 1.0) > 1e-4))
            ) {
                val actualStftPct = (actual.stftFactor - 1.0) * 100.0
                val e = sim.predictedStftPct - actualStftPct
                stftSq += e * e
                stftN++
            }
        }

        // Also run full dynamic pull to compare pull duration
        val first = testPull.samples.first()
        val dynCond = SimulationConditions(
            startRpm = testPull.startRpm,
            endRpm = testPull.peakRpm,
            baroMbar = first.baroMbar,
            iatC = first.iatC,
            coolantC = first.coolantC,
            gear = if (testPull.gear in 1..7) testPull.gear else plant.dyno.calibratedGear,
            initialPressureMbar = if (first.actualMapMbar.isFinite()) first.actualMapMbar else null
        )
        val dynSim = ClosedLoopEngineSimulator.simulatePull(plant, testCalibration, dynCond, plant.baseCalibration)

        val loggedPeakBoost = testPull.samples.map { it.relativeBoostMbar }.filter { it.isFinite() }.maxOrNull() ?: 0.0
        val predictedPeakBoost = replayed.steps.maxOfOrNull { it.relativeBoostMbar } ?: 0.0

        return BacktestReport(
            trainLabel = trainLabel,
            testLabel = testCalibration.label,
            testPullRpmRange = testPull.startRpm to testPull.peakRpm,
            sampleCount = n,
            boostRmseMbar = if (boostN > 0) sqrt(boostSq / boostN) else Double.NaN,
            boostBiasMbar = if (boostN > 0) boostBias / boostN else Double.NaN,
            wgdcRmsePct = if (wgdcN > 0) sqrt(wgdcSq / wgdcN) else Double.NaN,
            loadRmsePct = if (loadN > 0) sqrt(loadSq / loadN) else Double.NaN,
            stftRmsePct = if (stftN > 0) sqrt(stftSq / stftN) else Double.NaN,
            loggedPeakBoostMbar = loggedPeakBoost,
            predictedPeakBoostMbar = predictedPeakBoost,
            loggedDurationSec = testPull.durationSec,
            predictedDurationSec = dynSim.steps.lastOrNull()?.timeSec ?: 0.0
        )
    }
}
