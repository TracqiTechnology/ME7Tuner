package ecu.shared

import domain.model.logplotter.VehicleDynoProfile
import domain.model.plsol.Plsol
import domain.model.rlsol.Rlsol
import domain.model.simulator.Me7Simulator
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EnginePlantModel
import domain.model.simulator.plant.SimulationConditions
import domain.model.simulator.plant.interpolateGrid
import ecu.api.EcuSimulatorAdapter
import kotlin.math.min

/**
 * Reusable ME7-style closed-loop simulator adapter (`LDRXN * KFTARX` load ceiling,
 * `KFMIOP <-> KFMIRL` torque cap, `KFURL`/`KFPRG`/`KFPBRK` + `VPSSPLS` pressure conversion,
 * `KFLDHBN` compressor ratio cap, and MAF `MLHFM`-scaled `rl_w` measurement) shared by
 * `:ecu-me7`, `:ecu-med9`, and `:ecu-motronic`.
 */
open class Me7StyleSimulatorAdapter(
    override val defaultProfileResourcePath: String = "/profiles/MBox.mxtprofile.json",
    override val defaultLogPlotterPreset: VehicleDynoProfile = VehicleDynoProfile.B5_S4,
    private val applyKftarx: Boolean = true
) : EcuSimulatorAdapter {

    override val supported: Boolean = true
    override val wotWidebandClosedLoop: Boolean = false
    override val maxWgdcPct: Double = 95.0

    override fun effectiveKrkte(snapshot: EcuCalibrationSnapshot): Double? =
        snapshot.krkte ?: snapshot.krktePfi ?: snapshot.krkteGdi

    override fun defaultGearRatios(): DoubleArray = BoschPidLaws.B5_S4_01E_GEAR_RATIOS

    override fun computeTargetLoadCeiling(
        rpm: Double,
        iatC: Double,
        calibration: EcuCalibrationSnapshot,
        referenceBase: EcuCalibrationSnapshot,
        plant: EnginePlantModel,
        conditions: SimulationConditions
    ): EcuSimulatorAdapter.TargetLoadResult {
        val rawCandLdrxn = calibration.ldrxnAt(rpm)
        val candLdrxn = if (rawCandLdrxn != null && applyKftarx) {
            val kftarxScale = calibration.kftarxAt(rpm, iatC) ?: 1.0
            rawCandLdrxn * kftarxScale
        } else rawCandLdrxn

        val baseIrlMax = referenceBase.kfmirlMaxLoadAt(rpm)
        val candIrlMax = calibration.kfmirlMaxLoadAt(rpm)

        var torqueCapped = false
        val uncappedTarget = when {
            conditions.targetLoadOverridePct != null -> conditions.targetLoadOverridePct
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

        val enforceMe7TorqueCap = candLdrxn != null ||
            conditions.targetLoadOverridePct != null ||
            (baseIrlMax != null && candIrlMax != null && candIrlMax < baseIrlMax * 0.98)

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

        return EcuSimulatorAdapter.TargetLoadResult(
            rlsol = rlsol,
            uncappedTarget = uncappedTarget,
            torqueCapped = torqueCapped
        )
    }

    override fun computeTargetPressures(
        rpm: Double,
        rlsol: Double,
        pvdksIn: Double,
        baroMbar: Double,
        iatC: Double,
        cltC: Double,
        calibration: EcuCalibrationSnapshot,
        me7Cal: Me7Simulator.CalibrationSet,
        plant: EnginePlantModel,
        conditions: SimulationConditions
    ): EcuSimulatorAdapter.TargetPressureResult {
        val veScale = interpolateGrid(plant.airflow.rpmGrid, plant.airflow.veScaleByRpm, rpm).coerceIn(0.50, 1.85)
        val ecuKfurl = if (calibration.kfurl != null) {
            me7Cal.kfurlAt(rpm)
        } else {
            me7Cal.kfurlAt(rpm) * veScale
        }
        val rawPssol = Plsol.pssol(
            pu = baroMbar,
            ps = pvdksIn.coerceAtLeast(100.0),
            tans = iatC,
            tmot = cltC,
            kfurl = ecuKfurl,
            rlsol = rlsol,
            kfprg = me7Cal.kfprgAt(rpm),
            fpbrkds = me7Cal.kfpbrkAt(rlsol.coerceIn(0.0, 480.0), rpm)
        ).coerceIn(baroMbar, 5500.0)
        var plsol = (rawPssol / VPSSPLS).coerceAtLeast(baroMbar)

        if (conditions.targetLoadOverridePct == null) {
            var pressureCeiling = 5500.0
            calibration.kfldhbnAt(rpm, iatC)?.let { pr -> pressureCeiling = min(pressureCeiling, baroMbar * pr) }
            if (plsol > pressureCeiling) {
                plsol = pressureCeiling.coerceAtLeast(baroMbar)
            }
        }
        val pssol = (plsol * VPSSPLS).coerceAtLeast(baroMbar)
        return EcuSimulatorAdapter.TargetPressureResult(plsol = plsol, pssol = pssol, ecuKfurl = ecuKfurl)
    }

    override fun computeEcuMeasuredLoad(
        actualPressureMbar: Double,
        rpm: Double,
        baroMbar: Double,
        iatC: Double,
        cltC: Double,
        trueLoadPct: Double,
        ecuKfurl: Double,
        airflowKgH: Double,
        calibration: EcuCalibrationSnapshot,
        referenceBase: EcuCalibrationSnapshot,
        me7Cal: Me7Simulator.CalibrationSet,
        plant: EnginePlantModel
    ): EcuSimulatorAdapter.MeasuredLoadResult {
        val mlhfmRatio = plant.fueling.mlhfmAirflowRatio(referenceBase, calibration, airflowKgH)
        val baseModelRl = Rlsol.rlsol(
            pu = baroMbar,
            ps = actualPressureMbar.coerceAtLeast(100.0),
            tans = iatC,
            tmot = cltC,
            kfurl = ecuKfurl,
            plsol = actualPressureMbar.coerceAtLeast(100.0),
            kfprg = me7Cal.kfprgAt(rpm),
            fpbrkds = me7Cal.kfpbrkAt(trueLoadPct.coerceIn(0.0, 480.0), rpm)
        )
        return EcuSimulatorAdapter.MeasuredLoadResult(
            rlEcu = (baseModelRl * mlhfmRatio).coerceIn(5.0, 500.0),
            mlhfmRatio = mlhfmRatio
        )
    }

    companion object {
        private const val VPSSPLS = 1.016
    }
}
