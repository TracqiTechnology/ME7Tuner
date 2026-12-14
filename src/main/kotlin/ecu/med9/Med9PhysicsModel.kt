package ecu.med9

import domain.math.map.Map3d
import domain.model.plsol.Plsol
import domain.model.rlsol.Rlsol
import domain.model.simulator.PidSimulator
import ecu.api.EcuPhysicsModel
import ecu.me7.Me7PhysicsModel
import ecu.med17.Med17PhysicsModel

/**
 * Bosch MED9.x physics and boost-control laws (parallel `%/1000 hPa` LDRPID,
 * transposed `KFMIOP` default `(RPM on X, Load on Y)`, and ME7-style `KFURL`/`KFPBRK` VE model).
 */
object Med9PhysicsModel : EcuPhysicsModel {

    override val pidControlLaw: EcuPhysicsModel.PidControlLaw =
        EcuPhysicsModel.PidControlLaw.MED17_PARALLEL_PER_1000_HPA

    override val supportsMdnormScaling: Boolean = false
    override val usesAdaptiveVeModel: Boolean = false
    override val supportsNativeChecksums: Boolean = false
    override val defaultKfmiopRpmOnX: Boolean = true

    override val defaultDisplacementLiters: Double = 2.7
    override val defaultCylinders: Int = 6
    override val defaultGearRatios: DoubleArray = Me7PhysicsModel.defaultGearRatios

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
    ): EcuPhysicsModel.PidStepResult = Med17PhysicsModel.computePidStep(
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
    ): Double = Rlsol.rlsol(
        pu = params.baroMbar,
        ps = pressureMbar,
        tans = params.intakeTempC,
        tmot = params.coolantTempC,
        kfurl = params.kfurl,
        plsol = pressureMbar
    )

    override fun loadToPressure(
        loadPercent: Double,
        params: EcuPhysicsModel.LoadPressureParams
    ): Double = Plsol.plsol(
        pu = params.baroMbar,
        ps = params.baroMbar,
        tans = params.intakeTempC,
        tmot = params.coolantTempC,
        kfurl = params.kfurl,
        rlsol = loadPercent
    )
}
