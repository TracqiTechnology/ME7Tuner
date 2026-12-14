package ecu.api

import domain.model.logplotter.VehicleDynoProfile
import domain.model.simulator.Me7Simulator
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EnginePlantModel
import domain.model.simulator.plant.SimulationConditions

/**
 * Encapsulates ECU-family-specific closed-loop simulator behavior (torque/load ceilings,
 * pressure conversion, ECU load estimation, fuel scaling factor weighting, and drivetrain geometry).
 */
interface EcuSimulatorAdapter {

    /** Target relative load (`rlsol`, %), pre-cap target, and whether the torque structure capped it. */
    data class TargetLoadResult(
        val rlsol: Double,
        val uncappedTarget: Double,
        val torqueCapped: Boolean
    )

    /** ECU measured relative load (`rl_w`, %) and MAF scaling ratio for timing lookup. */
    data class MeasuredLoadResult(
        val rlEcu: Double,
        val mlhfmRatio: Double = 1.0
    )

    /** Target pre-throttle (`plsol`) and manifold (`pssol`) absolute pressures (hPa). */
    data class TargetPressureResult(
        val plsol: Double,
        val pssol: Double,
        val ecuKfurl: Double
    )

    /** True when closed-loop engine simulation is supported for this ECU family. */
    val supported: Boolean

    /** True when WOT runs closed-loop wideband lambda control by default (MED17; ME7.5 wideband). */
    val wotWidebandClosedLoop: Boolean

    /** Maximum WGDC ceiling (%) permitted by the ECU boost controller (100% MED17, 95% ME7/MED9). */
    val maxWgdcPct: Double

    /** Primary bundled `.mxtprofile.json` resource path for headless snapshot loading. */
    val defaultProfileResourcePath: String

    /** Default virtual dyno preset for the Log Plotter when no custom profile is set. */
    val defaultLogPlotterPreset: VehicleDynoProfile

    /** Default effective scalar KRKTE/KRKATE used for scaling ratios. */
    fun effectiveKrkte(snapshot: EcuCalibrationSnapshot): Double?

    /** Default drivetrain gear ratios (`[default, 1st, 2nd, ..., top]`) when car profile omits them. */
    fun defaultGearRatios(): DoubleArray

    /**
     * Link 1: Compute ECU target relative cylinder charge (`rlsol`, %) at [rpm] from this ECU
     * family's torque/load ceiling maps (`LDRXN`/`KFTARX`/`KFMIOP`/`KFMIRL` on ME7;
     * `KLMDMXNMOT`/`KFMDRLMXNMOT`/`KFRLXTSRN`/`KFLMIRL` on MED17).
     */
    fun computeTargetLoadCeiling(
        rpm: Double,
        iatC: Double,
        calibration: EcuCalibrationSnapshot,
        referenceBase: EcuCalibrationSnapshot,
        plant: EnginePlantModel,
        conditions: SimulationConditions
    ): TargetLoadResult

    /**
     * Link 2: Convert target load (`rlsol`, %) to pre-throttle (`plsol`) and manifold (`pssol`)
     * setpoint pressures (hPa abs), applying platform-authentic pressure-ratio ceilings.
     */
    fun computeTargetPressures(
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
    ): TargetPressureResult

    /**
     * Link 4: Compute the ECU's measured relative load (`rl_w`, %) at an operating point.
     */
    fun computeEcuMeasuredLoad(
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
    ): MeasuredLoadResult
}
