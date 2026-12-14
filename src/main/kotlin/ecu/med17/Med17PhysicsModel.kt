package ecu.med17

import domain.math.map.Map3d
import domain.model.kfmiop.Kfmiop
import domain.model.plsol.Plsol
import domain.model.rlsol.Rlsol
import domain.model.simulator.PidSimulator
import ecu.api.EcuPhysicsModel

/**
 * Bosch MED17.x physics and boost-control laws (Funktionsrahmen LDRPID parallel `%/1000 hPa`,
 * BGRLSOL Bild PSRS `psrs_w = rl / fupsrls_w + pbrints_w`, `MDNORM` torque normalization).
 */
object Med17PhysicsModel : EcuPhysicsModel {

    override val pidControlLaw: EcuPhysicsModel.PidControlLaw =
        EcuPhysicsModel.PidControlLaw.MED17_PARALLEL_PER_1000_HPA

    override val supportsMdnormScaling: Boolean = true
    override val usesAdaptiveVeModel: Boolean = true
    override val supportsNativeChecksums: Boolean = false
    override val defaultKfmiopRpmOnX: Boolean = false

    override val defaultDisplacementLiters: Double = 2.48
    override val defaultCylinders: Int = 5
    // Audi RS3 / TTRS DQ500 7-speed DSG total drive ratios (FD1=4.769 for G1/4/5; FD2=3.444 for G2/3/6/7)
    override val defaultGearRatios: DoubleArray = doubleArrayOf(5.78, 16.99, 8.70, 5.78, 4.87, 3.76, 2.62, 2.19)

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
    ): EcuPhysicsModel.PidStepResult {
        // Bosch MED17 LDRPID: KFLDRQ0/Q1/Q2(nmot, lde) are 2D maps scaled in %/1000 hPa
        // with independent parallel P, I, D terms (low-lde columns already encode gentle
        // quasi-stationary gains; do NOT subtract Q2 from Q0 as ME7 velocity form does).
        val dtScale = if (dtMs > 0.0) (referenceCycleMs / dtMs).coerceIn(0.1, 4.0) else 1.0
        val ldptv = q0 * lde / 1000.0
        val ldrdtv = if (stepIndex > 0) {
            q2 * (lde - previousLde) * dtScale / 1000.0
        } else 0.0
        val deltaLditv = if (stepIndex > 0) {
            val dtSteps = (dtMs / referenceCycleMs).coerceIn(0.1, 10.0)
            q1 * previousLde * dtSteps / 1000.0
        } else 0.0

        return EcuPhysicsModel.PidStepResult(
            ldptv = ldptv,
            deltaLditv = deltaLditv,
            ldrdtv = ldrdtv
        )
    }

    override fun validatePidDMap(kfldrq2: Map3d?, effectiveMaxP: Double): List<String> = emptyList()

    override fun isPidDForbiddenAtRpm(rpm: Double): Boolean = false

    override fun enforcePidDConstraints(
        candidate: Double,
        rpm: Double,
        lde: Double,
        referencePMap: Map3d?
    ): Double = candidate

    override fun pressureToLoad(
        pressureMbar: Double,
        params: EcuPhysicsModel.LoadPressureParams
    ): Double = if (params.useNativeMed17Model) {
        (pressureMbar - params.pbrintsMbar) * params.fupsrls
    } else {
        Rlsol.rlsol(
            pu = params.baroMbar,
            ps = pressureMbar,
            tans = params.intakeTempC,
            tmot = params.coolantTempC,
            kfurl = params.kfurl,
            plsol = pressureMbar
        )
    }

    override fun loadToPressure(
        loadPercent: Double,
        params: EcuPhysicsModel.LoadPressureParams
    ): Double = if (params.useNativeMed17Model) {
        Plsol.psrs(loadPercent, params.fupsrls, params.pbrintsMbar)
    } else {
        Kfmiop.loadToPressure(loadPercent)
    }
}
