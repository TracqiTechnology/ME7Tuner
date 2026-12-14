package ecu.med17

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
 * Closed-loop simulator adapter for Bosch MED17.x.
 *
 * Implements MED17's torque ceiling (`KLMDMXNMOT`/`KFMDRLMXNMOT` -> `KFLMIRL`, `KFRLXTSRN`),
 * native `psrs_w = rl / fupsrls_w + pbrints_w` + DS1 direct boost targets + `KFVNTUXS`/`KFVVTVATU`/`PVDSRXABS`,
 * speed-density `rl_w` estimation, 100% max WGDC, and wideband closed-loop WOT lambda.
 */
object Med17SimulatorAdapter : EcuSimulatorAdapter {

    override val supported: Boolean = true
    override val wotWidebandClosedLoop: Boolean = true
    override val maxWgdcPct: Double = 100.0
    override val defaultProfileResourcePath: String = "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json"
    override val defaultLogPlotterPreset: VehicleDynoProfile = VehicleDynoProfile.RS3_8V

    override fun effectiveKrkte(snapshot: EcuCalibrationSnapshot): Double? =
        snapshot.krktePfi ?: snapshot.krkteGdi ?: snapshot.krkte

    override fun defaultGearRatios(): DoubleArray = Med17PhysicsModel.defaultGearRatios

    override fun computeTargetLoadCeiling(
        rpm: Double,
        iatC: Double,
        calibration: EcuCalibrationSnapshot,
        referenceBase: EcuCalibrationSnapshot,
        plant: EnginePlantModel,
        conditions: SimulationConditions
    ): EcuSimulatorAdapter.TargetLoadResult {
        val candLdrxn = calibration.ldrxnAt(rpm)
        val baseIrlMax = referenceBase.kfmirlMaxLoadAt(rpm)
        val candIrlMax = calibration.kfmirlMaxLoadAt(rpm)
        val med17TqLimPct = calibration.med17MaxTorquePctAt(rpm, conditions.gear)
        val med17RlFromTorque = if (med17TqLimPct != null) {
            calibration.kfmirlAt(rpm, med17TqLimPct) ?: candIrlMax
        } else null
        val med17RlFromTemp = calibration.kfrlxtsrnAt(rpm, iatC)

        var torqueCapped = false
        val overrideLoad = conditions.targetLoadOverridePct
        val rlsol = when {
            overrideLoad != null -> overrideLoad
            med17RlFromTorque != null || med17RlFromTemp != null -> {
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

        return EcuSimulatorAdapter.TargetLoadResult(
            rlsol = rlsol,
            uncappedTarget = rlsol,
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
        val med17Fups = plant.airflow.med17FupsrlsAt(rpm)
        val med17Pbrints = plant.airflow.med17PbrintsAt(rpm) ?: 0.0
        val veScale = interpolateGrid(plant.airflow.rpmGrid, plant.airflow.veScaleByRpm, rpm).coerceIn(0.50, 1.85)
        val ecuKfurl = me7Cal.kfurlAt(rpm) * veScale

        var plsol = if (med17Fups != null) {
            val ds1Direct = if (conditions.targetLoadOverridePct == null) calibration.ds1BoostTargetAt(rpm) else null
            val rawMed17Ps = (rlsol / med17Fups + med17Pbrints).coerceIn(baroMbar, 5500.0)
            (ds1Direct ?: rawMed17Ps).coerceIn(baroMbar, 5500.0)
        } else {
            Plsol.pssol(
                pu = baroMbar,
                ps = pvdksIn.coerceAtLeast(100.0),
                tans = iatC,
                tmot = cltC,
                kfurl = ecuKfurl,
                rlsol = rlsol,
                kfprg = me7Cal.kfprgAt(rpm),
                fpbrkds = me7Cal.kfpbrkAt(rlsol.coerceIn(0.0, 480.0), rpm)
            ).coerceIn(baroMbar, 5500.0)
        }

        if (conditions.targetLoadOverridePct == null) {
            var pressureCeiling = 5500.0
            calibration.kfldhbnAt(rpm, iatC)?.let { pr -> pressureCeiling = min(pressureCeiling, baroMbar * pr) }
            calibration.kfvntuxsAt(rpm, baroMbar)?.let { pr -> pressureCeiling = min(pressureCeiling, baroMbar * pr) }
            calibration.kfvvtvatuAt(rpm, iatC)?.let { pr -> pressureCeiling = min(pressureCeiling, baroMbar * pr) }
            calibration.pvdsrxabs?.takeIf { it in 1200.0..5500.0 }?.let { absMax ->
                pressureCeiling = min(pressureCeiling, absMax)
            }
            if (plsol > pressureCeiling) {
                plsol = pressureCeiling.coerceAtLeast(baroMbar)
            }
        }

        return EcuSimulatorAdapter.TargetPressureResult(plsol = plsol, pssol = plsol, ecuKfurl = ecuKfurl)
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
        val med17Fups = plant.airflow.med17FupsrlsAt(rpm)
        val med17Pbrints = plant.airflow.med17PbrintsAt(rpm) ?: 0.0
        val rlEcu = if (med17Fups != null) {
            ((actualPressureMbar.coerceAtLeast(100.0) - med17Pbrints).coerceAtLeast(0.0) * med17Fups).coerceIn(5.0, 500.0)
        } else {
            Rlsol.rlsol(
                pu = baroMbar,
                ps = actualPressureMbar.coerceAtLeast(100.0),
                tans = iatC,
                tmot = cltC,
                kfurl = ecuKfurl,
                plsol = actualPressureMbar.coerceAtLeast(100.0),
                kfprg = me7Cal.kfprgAt(rpm),
                fpbrkds = me7Cal.kfpbrkAt(trueLoadPct.coerceIn(0.0, 480.0), rpm)
            ).coerceIn(5.0, 500.0)
        }
        return EcuSimulatorAdapter.MeasuredLoadResult(rlEcu = rlEcu, mlhfmRatio = 1.0)
    }
}
