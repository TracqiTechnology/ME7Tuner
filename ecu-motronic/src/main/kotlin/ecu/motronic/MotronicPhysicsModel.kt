package ecu.motronic

import domain.math.map.Map3d
import domain.model.simulator.PidSimulator
import ecu.api.EcuPhysicsModel
import ecu.shared.BoschPidLaws

/**
 * Bosch Motronic 3.8x–5.9x physics model (no MAP sensor, load in ms/rev, ME7-style PID fallback).
 */
object MotronicPhysicsModel : EcuPhysicsModel {

    override val pidControlLaw: EcuPhysicsModel.PidControlLaw =
        EcuPhysicsModel.PidControlLaw.ME7_VELOCITY_PER_100_HPA

    override val supportsMdnormScaling: Boolean = false
    override val usesAdaptiveVeModel: Boolean = false
    override val supportsNativeChecksums: Boolean = false
    override val defaultKfmiopRpmOnX: Boolean = false

    override val defaultDisplacementLiters: Double = 2.7
    override val defaultCylinders: Int = 6
    override val defaultGearRatios: DoubleArray = BoschPidLaws.B5_S4_01E_GEAR_RATIOS

    override fun computePidStep(
        mode: PidSimulator.PidMode,
        stepIndex: Int,
        lde: Double,
        previousLde: Double,
        q0: Double,
        q1: Double,
        q2: Double,
        ldrq0s: Double,
        ldrq1st: Double,
        dtMs: Double,
        referenceCycleMs: Double
    ): EcuPhysicsModel.PidStepResult = BoschPidLaws.velocityPer100Step(
        mode = mode,
        stepIndex = stepIndex,
        lde = lde,
        previousLde = previousLde,
        q0 = q0,
        q1 = q1,
        q2 = q2,
        ldrq0s = ldrq0s,
        ldrq1st = ldrq1st,
        dtMs = dtMs,
        referenceCycleMs = referenceCycleMs
    )

    override fun validatePidDMap(kfldrq2: Map3d?, effectiveMaxP: Double): List<String> = emptyList()

    override fun enforcePidDConstraints(
        candidate: Double,
        rpm: Double,
        lde: Double,
        referencePMap: Map3d?
    ): Double = candidate

    override fun pressureToLoad(
        pressureMbar: Double,
        params: EcuPhysicsModel.LoadPressureParams
    ): Double = BoschPidLaws.staticVePressureToLoad(pressureMbar, params)

    override fun loadToPressure(
        loadPercent: Double,
        params: EcuPhysicsModel.LoadPressureParams
    ): Double = BoschPidLaws.staticVeLoadToPressure(loadPercent, params)
}
